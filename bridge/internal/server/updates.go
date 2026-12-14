package server

import (
	"context"
	"net/http"
	"strconv"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/updates"
)

func (s *Server) handleUpdates(w http.ResponseWriter, r *http.Request) {
	cfg := s.updates.Config
	if !cfg.Enabled {
		writeError(w, 503, "updates_disabled", "updates are disabled")
		return
	}
	name := r.PathValue("name")
	if name != "" && !updates.Allowed(name) {
		http.NotFound(w, r)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), time.Duration(cfg.TimeoutSec)*time.Second)
	defer cancel()
	deadline, _ := ctx.Deadline()
	_ = http.NewResponseController(w).SetWriteDeadline(deadline.Add(10 * time.Second))
	rel, err := s.updates.Latest(ctx)
	if err != nil {
		writeError(w, 502, "updates_failed", "release lookup failed")
		return
	}
	if name == "" {
		writeJSON(w, 200, rel)
		return
	}
	for _, a := range rel.Assets {
		if a.Name != name {
			continue
		}
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("Content-Length", strconv.FormatInt(a.Size, 10))
		if r.Method == http.MethodHead {
			return
		}
		stream := &assetStream{w: w}
		if err := s.updates.Download(ctx, a, stream); err != nil {
			// Once bytes have been sent, abort instead of appending JSON to an APK.
			if stream.started {
				panic(http.ErrAbortHandler)
			}
			w.Header().Del("Content-Length")
			writeError(w, 502, "updates_failed", "asset download failed")
		}
		return
	}
	http.NotFound(w, r)
}

type assetStream struct {
	w       http.ResponseWriter
	started bool
}

func (s *assetStream) Write(p []byte) (int, error) {
	s.started = true
	return s.w.Write(p)
}
