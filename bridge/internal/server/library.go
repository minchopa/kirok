package server

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/backup"
	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/library"
	"github.com/Stopthinkingman/kirok/bridge/internal/readable"
	"github.com/Stopthinkingman/kirok/bridge/internal/safefs"
)

// Uploads held in memory at the same time (library and readable files).
const maxDocUploads = 3

// openLibrary and openReadable never create a folder and never stop the
// bridge: with a bad setting the feature is off and says so in the log.
func openLibrary(cfg *config.Config) (*library.Store, *webAuth) {
	if !cfg.Web.Enabled {
		return nil, nil
	}
	dir, err := cfg.WebDir()
	if err == nil {
		var st *library.Store
		if st, err = library.New(dir); err == nil {
			return st, newWebAuth(dir, cfg.Token)
		}
	}
	log.Printf("web: disabled: %s", safefs.Reason(err))
	return nil, nil
}

// TidyTrash empties the web library's trash of what is past its time, until ctx ends.
func (s *Server) TidyTrash(ctx context.Context) {
	if s.library == nil {
		return
	}
	t := time.NewTicker(time.Hour)
	defer t.Stop()
	for {
		s.library.Expire()
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

func openReadable(cfg *config.Config) *readable.Store {
	if !cfg.Readable.Enabled {
		return nil
	}
	dir, err := cfg.ReadableDir()
	if err == nil {
		var st *readable.Store
		if st, err = readable.New(dir); err == nil {
			return st
		}
	}
	log.Printf("readable: disabled: %s", safefs.Reason(err))
	return nil
}

func (s *Server) registerLibrary(mux *http.ServeMux) {
	lib := func(h http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if s.library == nil {
				writeError(w, http.StatusServiceUnavailable, "library_disabled", "the web library is not enabled on this bridge")
				return
			}
			h(w, r)
		}
	}
	mux.HandleFunc("GET /v1/library/{device}", lib(s.handleLibrarySync))
	mux.HandleFunc("DELETE /v1/library/{device}", lib(s.handleLibraryDelete))
	mux.HandleFunc("PUT /v1/library/{device}/info", lib(s.handleLibraryInfo))
	mux.HandleFunc("PUT /v1/library/{device}/docs/{uid}", lib(s.handleDocPut))
	mux.HandleFunc("DELETE /v1/library/{device}/docs/{uid}", lib(s.handleDocDelete))
	mux.HandleFunc("POST /v1/library/{device}/edits/{edit}/result", lib(s.handleEditResult))
	mux.HandleFunc("POST /v1/web/login-code", lib(s.handleLoginCode))

	files := func(h http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if s.readable == nil {
				writeError(w, http.StatusServiceUnavailable, "readable_disabled", "readable files are not enabled on this bridge")
				return
			}
			if !backup.ValidDevice(r.PathValue("device")) {
				writeError(w, http.StatusBadRequest, "bad_request", "invalid device id")
				return
			}
			h(w, r)
		}
	}
	mux.HandleFunc("GET /v1/readable/{device}", files(s.handleReadableList))
	mux.HandleFunc("PUT /v1/readable/{device}/{name}", files(s.handleReadablePut))
	mux.HandleFunc("DELETE /v1/readable/{device}/{name}", files(s.handleReadableDelete))
}

func writeStoreError(w http.ResponseWriter, err error) {
	var in *library.InputError
	switch {
	case errors.As(err, &in):
		writeError(w, http.StatusBadRequest, "bad_request", in.Reason)
	case errors.Is(err, library.ErrBadID), errors.Is(err, readable.ErrBadName):
		writeError(w, http.StatusBadRequest, "bad_request", "invalid id or file name")
	case errors.Is(err, library.ErrNotFound):
		writeError(w, http.StatusNotFound, "not_found", "no such recording or device")
	case errors.Is(err, library.ErrHash), errors.Is(err, readable.ErrHash):
		writeError(w, http.StatusUnprocessableEntity, "hash_mismatch", "body does not match X-Content-SHA256")
	case errors.Is(err, library.ErrRev):
		writeError(w, http.StatusConflict, "rev_mismatch", "it was changed in the meantime")
	case errors.Is(err, library.ErrNotEditable):
		writeError(w, http.StatusConflict, "not_editable", "this field cannot be edited for this recording")
	case errors.Is(err, library.ErrNotTrashed):
		writeError(w, http.StatusConflict, "not_trashed", "only a recording in the trash can be purged")
	default:
		log.Printf("library: storage error: %s", safefs.Reason(err))
		writeError(w, http.StatusInternalServerError, "storage_failed", "could not read or write the storage folder")
	}
}

// readUpload reads a whole body of at most limit bytes together with its
// declared hash. Like the backup it is not bound by the 2 MB and 60 s limits.
func (s *Server) readUpload(w http.ResponseWriter, r *http.Request, limit int64) (body []byte, sha string, dl *deadlines, ok bool) {
	sha = r.Header.Get("X-Content-SHA256")
	if !backup.ValidHash(sha) {
		writeError(w, http.StatusBadRequest, "bad_request", "X-Content-SHA256 must be a lowercase hex SHA-256")
		return
	}
	tooLarge := func() {
		writeError(w, http.StatusRequestEntityTooLarge, "body_too_large", "body exceeds the size limit")
	}
	if r.ContentLength > limit {
		tooLarge()
		return
	}
	select {
	case s.docSem <- struct{}{}:
		defer func() { <-s.docSem }()
	default:
		w.Header().Set("Retry-After", "5")
		writeError(w, http.StatusTooManyRequests, "busy", "too many uploads in progress")
		return
	}
	dl = newDeadlines(w, s.backupTiming)
	body, err := io.ReadAll(&deadlineReader{r: http.MaxBytesReader(w, r.Body, limit), d: dl})
	var mbe *http.MaxBytesError
	switch {
	case errors.As(err, &mbe):
		tooLarge()
	case err != nil:
		writeError(w, http.StatusBadRequest, "incomplete_body", "could not read the body")
	default:
		return body, sha, dl, true
	}
	return
}

// writeBig sends a JSON answer that may take longer than the 60 s limit.
func (s *Server) writeBig(w http.ResponseWriter, code int, v any) {
	var buf bytes.Buffer
	if err := json.NewEncoder(&buf).Encode(v); err != nil {
		writeStoreError(w, err)
		return
	}
	dl := newDeadlines(w, s.backupTiming)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(code)
	for buf.Len() > 0 {
		n, err := w.Write(buf.Next(64 << 10))
		if err != nil {
			return
		}
		dl.progress(n)
	}
}

func (s *Server) handleLibrarySync(w http.ResponseWriter, r *http.Request) {
	docs, edits, err := s.library.Sync(r.PathValue("device"))
	if err != nil {
		writeStoreError(w, err)
		return
	}
	s.writeBig(w, http.StatusOK, map[string]any{"docs": docs, "edits": edits})
}

func done(w http.ResponseWriter, err error) {
	if err != nil {
		writeStoreError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) handleDocPut(w http.ResponseWriter, r *http.Request) {
	dev, uid := r.PathValue("device"), r.PathValue("uid")
	if !backup.ValidDevice(dev) || !library.ValidID(uid) {
		writeStoreError(w, library.ErrBadID)
		return
	}
	body, sha, dl, ok := s.readUpload(w, r, library.MaxDocBytes)
	if !ok {
		return
	}
	err := s.library.PutDoc(dev, uid, sha, body)
	dl.extend()
	log.Printf("library: put doc=%s bytes=%d ok=%t", uid[:8], len(body), err == nil)
	done(w, err)
}

func (s *Server) handleDocDelete(w http.ResponseWriter, r *http.Request) {
	err := s.library.DeleteDoc(r.PathValue("device"), r.PathValue("uid"))
	log.Printf("library: delete doc ok=%t", err == nil)
	done(w, err)
}

func (s *Server) handleLibraryDelete(w http.ResponseWriter, r *http.Request) {
	err := s.library.DeleteDevice(r.PathValue("device"))
	log.Printf("library: delete device ok=%t", err == nil)
	done(w, err)
}

func (s *Server) handleLibraryInfo(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Name     string `json:"name"`
		SyncedAt string `json:"synced_at"`
	}
	if decodeJSON(w, r, &req) {
		done(w, s.library.SetInfo(r.PathValue("device"), req.Name, req.SyncedAt))
	}
}

func (s *Server) handleEditResult(w http.ResponseWriter, r *http.Request) {
	var req library.Result
	if !decodeJSON(w, r, &req) {
		return
	}
	done(w, s.library.Finish(r.PathValue("device"), r.PathValue("edit"), req))
}

func (s *Server) handleReadableList(w http.ResponseWriter, r *http.Request) {
	files, err := s.readable.Files(r.PathValue("device"))
	if err != nil {
		writeStoreError(w, err)
		return
	}
	s.writeBig(w, http.StatusOK, map[string]any{"files": files})
}

func (s *Server) handleReadablePut(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !readable.ValidName(name) {
		writeStoreError(w, readable.ErrBadName)
		return
	}
	body, sha, dl, ok := s.readUpload(w, r, readable.MaxFileBytes)
	if !ok {
		return
	}
	err := s.readable.Put(r.PathValue("device"), name, sha, body)
	dl.extend()
	log.Printf("readable: put bytes=%d ok=%t", len(body), err == nil)
	done(w, err)
}

func (s *Server) handleReadableDelete(w http.ResponseWriter, r *http.Request) {
	err := s.readable.Delete(r.PathValue("device"), r.PathValue("name"))
	log.Printf("readable: delete ok=%t", err == nil)
	done(w, err)
}
