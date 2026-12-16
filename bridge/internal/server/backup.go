package server

import (
	"bytes"
	"errors"
	"io"
	"log"
	"net/http"
	"strconv"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/backup"
)

// Backup transfer tuning. Large uploads and downloads bypass decodeJSON
// (2MB) and the server-wide 60s Read/WriteTimeout: every chunk of progress
// pushes both connection deadlines forward, so a slow but live transfer
// finishes while a stalled one is cut after the idle window.
const (
	backupReadIdle   = 60 * time.Second
	backupWriteIdle  = 90 * time.Second
	backupChunk      = 1 << 20
	backupMaxUploads = 2
)

type backupTiming struct {
	readIdle, writeIdle time.Duration
	chunk               int64
}

func (s *Server) registerBackup(mux *http.ServeMux) {
	mux.HandleFunc("GET /v1/backups", s.handleBackupList)
	mux.HandleFunc("POST /v1/backups/objects/check", s.handleBackupCheck)
	mux.HandleFunc("PUT /v1/backups/objects/{sha256}", s.handleBlobPut(backup.KindObject))
	mux.HandleFunc("GET /v1/backups/objects/{sha256}", s.handleBlobGet(backup.KindObject))
	mux.HandleFunc("PUT /v1/backups/audio/{sha256}", s.handleBlobPut(backup.KindAudio))
	mux.HandleFunc("GET /v1/backups/audio/{sha256}", s.handleBlobGet(backup.KindAudio))
	mux.HandleFunc("PUT /v1/backups/sets/{device_id}/snapshots/{snapshot_id}", s.handleSnapshotPut)
	mux.HandleFunc("GET /v1/backups/sets/{device_id}/snapshots/{snapshot_id}", s.handleSnapshotGet)
	mux.HandleFunc("DELETE /v1/backups/sets/{device_id}", s.handleSetDelete)
	mux.HandleFunc("DELETE /v1/backups/sets/{device_id}/snapshots/{snapshot_id}", s.handleSnapshotDelete)
}

// backupStore returns the store or writes 503 backup_disabled.
func (s *Server) backupStore(w http.ResponseWriter) *backup.Store {
	if s.backup == nil {
		writeError(w, http.StatusServiceUnavailable, "backup_disabled", "backup is not enabled on this bridge")
		return nil
	}
	return s.backup
}

// deadlines pushes the connection deadlines forward on progress.
type deadlines struct {
	rc     *http.ResponseController
	t      backupTiming
	since  int64
	lastAt time.Time
}

func newDeadlines(w http.ResponseWriter, t backupTiming) *deadlines {
	d := &deadlines{rc: http.NewResponseController(w), t: t}
	d.extend()
	return d
}

func (d *deadlines) extend() {
	now := time.Now()
	_ = d.rc.SetReadDeadline(now.Add(d.t.readIdle))
	_ = d.rc.SetWriteDeadline(now.Add(d.t.writeIdle))
	d.since, d.lastAt = 0, now
}

// progress extends after every chunk, and also after any progress once a
// quarter of the idle window has passed, so a slow but live link survives.
func (d *deadlines) progress(n int) {
	if n <= 0 {
		return
	}
	d.since += int64(n)
	if d.since >= d.t.chunk || time.Since(d.lastAt) >= d.t.readIdle/4 {
		d.extend()
	}
}

type deadlineReader struct {
	r io.Reader
	d *deadlines
}

func (r *deadlineReader) Read(p []byte) (int, error) {
	if int64(len(p)) > r.d.t.chunk {
		p = p[:r.d.t.chunk]
	}
	n, err := r.r.Read(p)
	r.d.progress(n)
	return n, err
}

// deadlineSeeker feeds http.ServeContent and extends the write deadline as
// the file is read (each read is followed by a write of the same bytes).
type deadlineSeeker struct {
	io.ReadSeeker
	d *deadlines
}

func (r *deadlineSeeker) Read(p []byte) (int, error) {
	n, err := r.ReadSeeker.Read(p)
	r.d.progress(n)
	return n, err
}

func writeBackupError(w http.ResponseWriter, err error) {
	var miss *backup.MissingError
	var shrink *backup.ShrinkError
	var bad *backup.ManifestError
	switch {
	case errors.As(err, &miss):
		writeJSON(w, http.StatusConflict, map[string]any{
			"error_code": "missing_objects", "error_message": "upload the missing blobs, then commit again",
			"missing_objects": miss.Objects, "missing_audio": miss.Audio,
		})
	case errors.As(err, &shrink):
		writeJSON(w, http.StatusConflict, map[string]any{
			"error_code": "suspicious_shrink", "error_message": "live recordings dropped by more than half; resend with ?confirm_shrink=1 after the user confirms",
			"previous_recordings": shrink.Previous, "recordings": shrink.Current,
		})
	case errors.As(err, &bad):
		writeError(w, http.StatusBadRequest, "bad_request", bad.Error())
	case errors.Is(err, backup.ErrBadID):
		writeError(w, http.StatusBadRequest, "bad_request", "invalid sha256, device_id or snapshot_id")
	case errors.Is(err, backup.ErrNotFound):
		writeError(w, http.StatusNotFound, "not_found", "no such backup")
	case errors.Is(err, backup.ErrHashMismatch):
		writeError(w, http.StatusUnprocessableEntity, "hash_mismatch", "body does not match the sha256 in the URL")
	case errors.Is(err, backup.ErrIncomplete):
		writeError(w, http.StatusBadRequest, "incomplete_body", "body ended before Content-Length")
	case errors.Is(err, backup.ErrTooLarge):
		writeError(w, http.StatusRequestEntityTooLarge, "body_too_large", "body exceeds the backup size limit")
	case errors.Is(err, backup.ErrQuota):
		writeError(w, http.StatusInsufficientStorage, "backup_quota_exceeded", "backup storage limit or minimum free space reached")
	case errors.Is(err, backup.ErrAudioDisabled):
		writeError(w, http.StatusForbidden, "audio_disabled", "audio backup is disabled on this bridge")
	case errors.Is(err, backup.ErrUnsupportedFormat):
		writeError(w, http.StatusUnprocessableEntity, "unsupported_format", "this bridge cannot read that backup format; update kirok-bridge")
	default:
		// Never echo filesystem errors (they contain paths).
		log.Printf("backup: internal error: %T", err)
		writeError(w, http.StatusInternalServerError, "backup_failed", "backup storage error")
	}
}

type backupSnapshotJSON struct {
	ID          string    `json:"id"`
	CreatedAt   string    `json:"created_at"`
	CommittedAt time.Time `json:"committed_at"`
	Recordings  int       `json:"recordings"`
	Tombstones  int       `json:"tombstones"`
	Audio       int       `json:"audio"`
	Bytes       int64     `json:"bytes"`
	AppVersion  string    `json:"app_version"`
	Format      int       `json:"format"`
}

func snapshotJSON(si backup.SnapshotInfo) backupSnapshotJSON {
	return backupSnapshotJSON{ID: si.ID, CreatedAt: si.CreatedAt, CommittedAt: si.CommittedAt, Recordings: si.Recordings, Tombstones: si.Tombstones, Audio: si.Audio, Bytes: si.Bytes, AppVersion: si.AppVersion, Format: si.Format}
}

func (s *Server) handleBackupList(w http.ResponseWriter, r *http.Request) {
	st := s.backupStore(w)
	if st == nil {
		return
	}
	sets, err := st.List()
	if err != nil {
		writeBackupError(w, err)
		return
	}
	type setJSON struct {
		DeviceID     string               `json:"device_id"`
		DeviceName   string               `json:"device_name"`
		LastCommitAt time.Time            `json:"last_commit_at"`
		Snapshots    []backupSnapshotJSON `json:"snapshots"`
	}
	out := []setJSON{}
	for _, set := range sets {
		sj := setJSON{DeviceID: set.DeviceID, DeviceName: set.DeviceName, LastCommitAt: set.LastCommitAt, Snapshots: []backupSnapshotJSON{}}
		for _, si := range set.Snapshots {
			sj.Snapshots = append(sj.Snapshots, snapshotJSON(si))
		}
		out = append(out, sj)
	}
	used, limit := st.Usage()
	writeJSON(w, http.StatusOK, map[string]any{"sets": out, "usage_bytes": used, "limit_bytes": limit, "format": backup.Format})
}

func (s *Server) handleBackupCheck(w http.ResponseWriter, r *http.Request) {
	st := s.backupStore(w)
	if st == nil {
		return
	}
	var req struct {
		Objects []string `json:"objects"`
		Audio   []string `json:"audio"`
	}
	if !decodeJSON(w, r, &req) {
		return
	}
	if len(req.Objects) > backup.MaxCheckItems || len(req.Audio) > backup.MaxCheckItems {
		writeError(w, http.StatusBadRequest, "bad_request", "at most 5000 hashes per list per request")
		return
	}
	mo, ma, err := st.Check(req.Objects, req.Audio)
	if err != nil {
		writeBackupError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"missing_objects": mo, "missing_audio": ma})
}

func (s *Server) handleBlobPut(kind backup.Kind) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		st := s.backupStore(w)
		if st == nil {
			return
		}
		sha := r.PathValue("sha256")
		if !backup.ValidHash(sha) {
			writeBackupError(w, backup.ErrBadID)
			return
		}
		if kind == backup.KindAudio && !st.AllowAudio() {
			writeBackupError(w, backup.ErrAudioDisabled)
			return
		}
		// Already stored: answer without reading the body (idempotent retry).
		if ok, err := st.Touch(kind, sha); err != nil || ok {
			if err != nil {
				writeBackupError(w, err)
				return
			}
			writeJSON(w, http.StatusOK, map[string]string{"status": "exists"})
			return
		}
		if r.ContentLength < 0 {
			writeError(w, http.StatusLengthRequired, "length_required", "Content-Length is required")
			return
		}
		limit := st.Limit(kind)
		if r.ContentLength > limit {
			writeBackupError(w, backup.ErrTooLarge)
			return
		}
		select {
		case s.backupSem <- struct{}{}:
			defer func() { <-s.backupSem }()
		default:
			w.Header().Set("Retry-After", "5")
			writeError(w, http.StatusTooManyRequests, "busy", "too many backup uploads in progress")
			return
		}
		start := time.Now()
		dl := newDeadlines(w, s.backupTiming)
		body := &deadlineReader{r: http.MaxBytesReader(w, r.Body, limit), d: dl}
		created, err := st.PutBlob(kind, sha, r.ContentLength, body)
		dl.extend() // room to send the response after fsync
		if err != nil {
			log.Printf("backup: put %s rejected bytes=%d dur=%s", kind, r.ContentLength, time.Since(start).Round(time.Millisecond))
			writeBackupError(w, err)
			return
		}
		if !created {
			writeJSON(w, http.StatusOK, map[string]string{"status": "exists"})
			return
		}
		log.Printf("backup: put %s stored bytes=%d dur=%s", kind, r.ContentLength, time.Since(start).Round(time.Millisecond))
		writeJSON(w, http.StatusCreated, map[string]any{"status": "created", "bytes": r.ContentLength})
	}
}

func (s *Server) handleBlobGet(kind backup.Kind) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		st := s.backupStore(w)
		if st == nil {
			return
		}
		sha := r.PathValue("sha256")
		f, _, err := st.OpenBlob(kind, sha)
		if err != nil {
			writeBackupError(w, err)
			return
		}
		defer f.Close()
		dl := newDeadlines(w, s.backupTiming)
		h := w.Header()
		h.Set("Content-Type", "application/octet-stream")
		// Content-addressed: the hash is a strong validator for If-Range.
		// No Last-Modified, because GC touches mtimes.
		h.Set("ETag", `"`+sha+`"`)
		http.ServeContent(w, r, "", time.Time{}, &deadlineSeeker{ReadSeeker: f, d: dl})
	}
}

func (s *Server) handleSnapshotPut(w http.ResponseWriter, r *http.Request) {
	st := s.backupStore(w)
	if st == nil {
		return
	}
	dev, id := r.PathValue("device_id"), r.PathValue("snapshot_id")
	if !backup.ValidDevice(dev) || !backup.ValidSnapshot(id) {
		writeBackupError(w, backup.ErrBadID)
		return
	}
	if r.ContentLength > backup.MaxSnapshotBytes {
		writeBackupError(w, backup.ErrTooLarge)
		return
	}
	start := time.Now()
	dl := newDeadlines(w, s.backupTiming)
	var buf bytes.Buffer
	_, err := buf.ReadFrom(&deadlineReader{r: http.MaxBytesReader(w, r.Body, backup.MaxSnapshotBytes), d: dl})
	if err != nil {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			writeBackupError(w, backup.ErrTooLarge)
		} else {
			writeError(w, http.StatusBadRequest, "bad_request", "could not read body")
		}
		return
	}
	res, err := st.Commit(dev, id, buf.Bytes(), r.URL.Query().Get("confirm_shrink") == "1")
	dl.extend()
	if err != nil {
		log.Printf("backup: commit rejected bytes=%d dur=%s", buf.Len(), time.Since(start).Round(time.Millisecond))
		writeBackupError(w, err)
		return
	}
	si := res.Snapshot
	log.Printf("backup: commit recordings=%d tombstones=%d audio=%d bytes=%d replaced=%t pruned=%d expired_sets=%d gc_removed=%d gc_freed=%d dur=%s",
		si.Recordings, si.Tombstones, si.Audio, si.Bytes, res.Replaced, res.Pruned, res.Expired, res.GCRemoved, res.GCFreed, time.Since(start).Round(time.Millisecond))
	code := http.StatusCreated
	if res.Replaced {
		code = http.StatusOK
	}
	writeJSON(w, code, map[string]any{"status": "committed", "snapshot": snapshotJSON(si), "replaced": res.Replaced, "pruned": res.Pruned, "usage_bytes": res.UsageBytes})
}

func (s *Server) handleSnapshotGet(w http.ResponseWriter, r *http.Request) {
	st := s.backupStore(w)
	if st == nil {
		return
	}
	data, si, err := st.ReadSnapshot(r.PathValue("device_id"), r.PathValue("snapshot_id"))
	if err != nil {
		writeBackupError(w, err)
		return
	}
	dl := newDeadlines(w, s.backupTiming)
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("X-Kirok-Snapshot-Id", si.ID)
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	http.ServeContent(w, r, "", time.Time{}, &deadlineSeeker{ReadSeeker: bytes.NewReader(data), d: dl})
}

func (s *Server) handleSetDelete(w http.ResponseWriter, r *http.Request) {
	st := s.backupStore(w)
	if st == nil {
		return
	}
	res, err := st.DeleteSet(r.PathValue("device_id"))
	s.writeDeleteResult(w, res, err)
}

func (s *Server) handleSnapshotDelete(w http.ResponseWriter, r *http.Request) {
	st := s.backupStore(w)
	if st == nil {
		return
	}
	res, err := st.DeleteSnapshot(r.PathValue("device_id"), r.PathValue("snapshot_id"))
	s.writeDeleteResult(w, res, err)
}

func (s *Server) writeDeleteResult(w http.ResponseWriter, res *backup.DeleteResult, err error) {
	if res == nil && err != nil {
		writeBackupError(w, err)
		return
	}
	if err != nil {
		// Manifests are gone; only the immediate GC failed (next GC retries).
		log.Printf("backup: delete gc skipped: %v", err)
	}
	log.Printf("backup: delete snapshots=%d sets=%d blobs=%d freed=%d", res.Snapshots, res.Sets, res.Blobs, res.Freed)
	writeJSON(w, http.StatusOK, res)
}
