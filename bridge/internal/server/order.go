package server

import (
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

// maxOrderBytes caps the body of PUT /v1/providers/order.
const maxOrderBytes = 4 << 10

type providerOrder struct {
	FallbackOrder []string `json:"fallback_order"`
}

// AllowProviderOrder lets a paired phone change the provider order, saved to
// the config file at path. Call before Handler.
func (s *Server) AllowProviderOrder(path string) { s.configPath = path }

// handleProviderOrder changes the order for the jobs that follow. Queued and
// running jobs keep the order they were accepted with.
func (s *Server) handleProviderOrder(w http.ResponseWriter, r *http.Request) {
	var req providerOrder
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxOrderBytes))
	dec.DisallowUnknownFields() // the order is the only thing this request may change
	err := dec.Decode(&req)
	if err == nil {
		if err = dec.Decode(&struct{}{}); err == io.EOF {
			err = nil
		} else if err == nil {
			err = errors.New("trailing data")
		}
	}
	var tooLarge *http.MaxBytesError
	switch {
	case errors.As(err, &tooLarge):
		writeError(w, http.StatusRequestEntityTooLarge, "body_too_large", "request body too large")
		return
	case err != nil:
		writeError(w, http.StatusBadRequest, "bad_request", "expected {\"fallback_order\": [...]} and nothing else")
		return
	}
	switch err := s.cfg.SaveOrder(s.configPath, req.FallbackOrder); {
	case errors.Is(err, config.ErrBadOrder):
		writeError(w, http.StatusBadRequest, "bad_order", err.Error())
	case errors.Is(err, config.ErrConfigChanged):
		writeError(w, http.StatusConflict, "config_changed", err.Error())
	case err != nil:
		// The error may quote the config file, which holds the token: neither logged nor sent.
		log.Print("providers: the new order could not be saved")
		writeError(w, http.StatusInternalServerError, "save_failed", "the config file could not be saved")
	default:
		log.Printf("providers: order=%v", req.FallbackOrder)
		writeJSON(w, http.StatusOK, providerOrder{FallbackOrder: req.FallbackOrder})
	}
}
