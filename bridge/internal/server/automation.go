package server

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"os/exec"
	"strconv"
	"time"
)

const (
	maxLevelBytes  = 1 << 10 // body of PUT /v1/automation/level
	maxLevelOutput = 16 << 10
	levelTimeout   = 8 * time.Second
	minLevel       = 1
	maxLevel       = 3
)

type automationLevel struct {
	Level int `json:"level"`
}

var errLevel = errors.New("the level command failed")

// limited keeps the first bytes and drops the rest.
type limited struct{ bytes.Buffer }

func (l *limited) Write(p []byte) (int, error) {
	if room := maxLevelOutput - l.Len(); room > 0 {
		l.Buffer.Write(p[:min(room, len(p))])
	}
	return len(p), nil
}

// runLevel runs the configured tool, one at a time. Nothing the tool prints
// leaves this function except the number.
func (s *Server) runLevel(ctx context.Context, set int) (int, error) {
	ctx, cancel := context.WithTimeout(ctx, levelTimeout)
	defer cancel()
	select {
	case s.levelSem <- struct{}{}:
		defer func() { <-s.levelSem }()
	case <-ctx.Done():
		return 0, errLevel
	}
	command := s.cfg.Automation.LevelCommand
	args := append([]string(nil), command[1:]...)
	if set != 0 {
		args = append(args, strconv.Itoa(set))
	}
	cmd := exec.CommandContext(ctx, command[0], args...)
	var out limited
	cmd.Stdout = &out
	cmd.WaitDelay = time.Second
	if cmd.Run() != nil {
		return 0, errLevel
	}
	var got automationLevel
	if json.Unmarshal(out.Bytes(), &got) != nil || got.Level < minLevel || got.Level > maxLevel || set != 0 && got.Level != set {
		return 0, errLevel
	}
	return got.Level, nil
}

func (s *Server) handleGetLevel(w http.ResponseWriter, r *http.Request) { s.answerLevel(w, r, 0) }

func (s *Server) handlePutLevel(w http.ResponseWriter, r *http.Request) {
	var req automationLevel
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxLevelBytes))
	dec.DisallowUnknownFields() // the level is the only thing this request may change
	err := dec.Decode(&req)
	if err == nil && dec.Decode(&struct{}{}) != io.EOF {
		err = errors.New("trailing data")
	}
	if err != nil || req.Level < minLevel || req.Level > maxLevel {
		writeError(w, http.StatusBadRequest, "bad_level", "expected {\"level\": 1, 2 or 3} and nothing else")
		return
	}
	s.answerLevel(w, r, req.Level)
}

func (s *Server) answerLevel(w http.ResponseWriter, r *http.Request, set int) {
	level, err := s.runLevel(r.Context(), set)
	if err != nil {
		log.Print("automation: the level command failed")
		writeError(w, http.StatusBadGateway, "level_failed", "the automation tool on the PC did not answer with a level")
		return
	}
	if set != 0 {
		log.Printf("automation: level=%d", level)
	}
	writeJSON(w, http.StatusOK, automationLevel{Level: level})
}
