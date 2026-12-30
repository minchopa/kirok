// Package server exposes the bridge HTTP API. Every /v1/* route requires
// the paired Bearer token (constant-time compare). /web/* is the browser
// side with its own login (web.go).
package server

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"log"
	"math"
	"net/http"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/Stopthinkingman/kirok/bridge/internal/ask"
	"github.com/Stopthinkingman/kirok/bridge/internal/backup"
	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/correct"
	"github.com/Stopthinkingman/kirok/bridge/internal/jobs"
	"github.com/Stopthinkingman/kirok/bridge/internal/library"
	"github.com/Stopthinkingman/kirok/bridge/internal/polish"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
	"github.com/Stopthinkingman/kirok/bridge/internal/readable"
	"github.com/Stopthinkingman/kirok/bridge/internal/sinks"
	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
	"github.com/Stopthinkingman/kirok/bridge/internal/transcribe"
	"github.com/Stopthinkingman/kirok/bridge/internal/updates"
)

// MaxBodyBytes caps POST bodies.
const MaxBodyBytes = 2 << 20

// MaxKeyLen caps idempotency keys.
const MaxKeyLen = 256

// Version is the bridge version reported by /v1/health. Override at build
// time with -ldflags "-X main.Version=0.3.1".
var Version = "0.10.0"

// HealthFunc reports provider status (injected for tests).
type HealthFunc func(ctx context.Context) []provider.Status

// Server is the HTTP handler.
type Server struct {
	updates    updates.Client
	dispatcher *sinks.Dispatcher
	cfg        *config.Config
	jobs       *jobs.Manager
	ask        *ask.Executor

	// backup is nil when backup is disabled or failed its startup checks.
	backup       *backup.Store
	backupSem    chan struct{}
	backupTiming backupTiming

	// Both are nil when off. library and webAuth go together.
	library  *library.Store
	webAuth  *webAuth
	readable *readable.Store
	docSem   chan struct{}

	hc *healthCache

	// configPath is where a new provider order is saved; empty = the order cannot be changed.
	configPath string

	levelSem chan struct{} // one level command at a time
}

// New builds a Server. health may be nil to use provider.Check. a may be
// nil, which disables /v1/ask (and advertises ask=false).
func New(cfg *config.Config, m *jobs.Manager, a *ask.Executor, health HealthFunc) *Server {
	if health == nil {
		health = func(ctx context.Context) []provider.Status {
			st := provider.Check(ctx, cfg)
			if ctx.Err() != context.Canceled {
				provider.UpdateHealth(st)
			}
			return st
		}
	}
	if m != nil {
		m.SetHourlyLimit(cfg.Summary.MaxJobsPerHour)
	}
	s := &Server{updates: updates.Client{Config: cfg.Updates, Run: updates.GH(cfg.Updates.GHPath)}, dispatcher: sinks.New(cfg.Sinks), cfg: cfg, jobs: m, ask: a,
		hc:           newHealthCache(health, func() []provider.Status { return provider.Unchecked(cfg) }),
		levelSem:     make(chan struct{}, 1),
		backupSem:    make(chan struct{}, backupMaxUploads),
		backupTiming: backupTiming{readIdle: backupReadIdle, writeIdle: backupWriteIdle, chunk: backupChunk},
	}
	s.dispatcher.AddAfter(cfg.AfterSummary, cfg.Sinks.Markdown.Dir, AfterCLI(cfg))
	s.backup = openBackup(cfg)
	s.library, s.webAuth = openLibrary(cfg)
	s.readable = openReadable(cfg)
	s.docSem = make(chan struct{}, maxDocUploads)
	return s
}

// openBackup opens the backup store when enabled. Any failure (invalid
// settings, unwritable directory) is logged and leaves backup off, so
// capabilities.backup is never advertised for a store that cannot write.
func openBackup(cfg *config.Config) *backup.Store {
	if !cfg.Backup.Enabled {
		return nil
	}
	if err := cfg.Backup.Validate(cfg.Sinks.Markdown.Dir); err != nil {
		log.Printf("backup: disabled: %v", err)
		return nil
	}
	opt, err := backup.OptionsFrom(cfg.Backup)
	if err != nil {
		log.Printf("backup: disabled: %v", err)
		return nil
	}
	opt.MarkdownDir = cfg.Sinks.Markdown.Dir
	st, err := backup.Open(opt)
	if err != nil {
		log.Printf("backup: disabled: %v", err)
		return nil
	}
	used, limit := st.Usage()
	log.Printf("backup: enabled usage=%d limit=%d audio=%t", used, limit, st.AllowAudio())
	return st
}

// Handler returns the routed, authenticated handler.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/health", s.handleHealth)
	mux.HandleFunc("GET /v1/updates/latest", s.handleUpdates)
	mux.HandleFunc("GET /v1/updates/asset/{name}", s.handleUpdates)
	mux.HandleFunc("POST /v1/transcribe", s.handleTranscribe)
	mux.HandleFunc("POST /v1/sinks/deliver", s.handleDeliver)
	mux.HandleFunc("POST /v1/summaries", s.handleSubmit)
	mux.HandleFunc("GET /v1/summaries/{id}", s.handleGet)
	mux.HandleFunc("POST /v1/polish", s.handlePolish)
	mux.HandleFunc("GET /v1/polish/{id}", s.handleGetPolish)
	mux.HandleFunc("POST /v1/correct", s.handleCorrect)
	mux.HandleFunc("GET /v1/correct/{id}", s.handleGetCorrect)
	if s.ask != nil {
		mux.HandleFunc("POST /v1/ask", s.handleAsk)
	}
	if s.configPath != "" {
		mux.HandleFunc("PUT /v1/providers/order", s.handleProviderOrder)
	}
	if len(s.cfg.Automation.LevelCommand) > 0 {
		mux.HandleFunc("GET /v1/automation/level", s.handleGetLevel)
		mux.HandleFunc("PUT /v1/automation/level", s.handlePutLevel)
	}
	s.registerBackup(mux)
	s.registerLibrary(mux)
	// Unauthenticated liveness probe; reveals nothing.
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	})
	return s.secure(mux)
}

func (s *Server) secure(next http.Handler) http.Handler {
	var web http.Handler
	if s.library != nil {
		web = s.webHandler()
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		if web != nil && isWebPath(r.URL) {
			web.ServeHTTP(w, r)
			return
		}
		if r.URL.Path != "/healthz" && !s.authorized(r) {
			w.Header().Set("WWW-Authenticate", `Bearer realm="kirok-bridge"`)
			writeError(w, http.StatusUnauthorized, "unauthorized", "missing or invalid bearer token")
			return
		}
		next.ServeHTTP(w, r)
	})
}

func (s *Server) authorized(r *http.Request) bool {
	if s.cfg.Token == "" {
		return false // unpaired bridge rejects everything
	}
	h := r.Header.Get("Authorization")
	const prefix = "Bearer "
	if len(h) < len(prefix) || !strings.EqualFold(h[:len(prefix)], prefix) {
		return false
	}
	got := []byte(strings.TrimSpace(h[len(prefix):]))
	return subtle.ConstantTimeCompare(got, []byte(s.cfg.Token)) == 1
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	st := provider.Decorate(s.hc.get(r.Context()))
	providers := map[string]provider.Status{}
	for _, p := range st {
		providers[p.Name] = p
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":             true,
		"providers":      providers,
		"fallback_order": s.cfg.Order(),
		"version":        Version,
		"capabilities": map[string]any{
			"auto_interview": true, "speaker_labels": true,
			"updates":          s.updates.Config.Enabled,
			"transcribe":       s.cfg.Transcribe.Enabled && s.cfg.Transcribe.Validate() == nil,
			"transcribe_model": s.cfg.Transcribe.Model,
			"sinks":            s.dispatcher.PublicNames(),
			"provider_order":   s.configPath != "",
			"automation_level": len(s.cfg.Automation.LevelCommand) > 0,
			"ask":              s.ask != nil,
			"mindmap":          true,
			"templates":        summary.Templates(),
			"custom_template":  true,
			"notes":            true,
			"glossary":         true,
			"evidence":         true,
			"events":           true,
			"summary_language": true,
			"ask_multi":        s.ask != nil,
			"polish":           true,
			"correct":          true,
			"backup":           s.backup != nil,
			"backup_audio":     s.backup != nil && s.backup.AllowAudio(),
			"backup_format":    backup.Format,
			"library":          s.library != nil,
			"readable":         s.readable != nil,
			"limits": map[string]int{
				"notes": summary.MaxNotes, "glossary": summary.MaxGlossary,
				"sources": ask.MaxSources, "custom_instructions": summary.MaxCustomInstructions,
				"polish_utterances":  polish.MaxUtterances,
				"correct_utterances": correct.MaxUtterances,
				"backup_object_mb":   s.cfg.Backup.MaxObjectMB,
				"backup_audio_mb":    s.cfg.Backup.MaxAudioMB,
			},
		},
	})
}

type submitRequest struct {
	AutoIncludeInterview bool            `json:"auto_include_interview"`
	SpeakerIDs           json.RawMessage `json:"speaker_ids"`
	RecordingID          string          `json:"recording_id"`
	NoSink               bool            `json:"no_sink"`
	IdempotencyKey       string          `json:"idempotency_key"`
	Provider             string          `json:"provider"`
	FallbackOrder        []string        `json:"fallback_order"`
	Template             string          `json:"template"`
	Transcript           string          `json:"transcript"`
	Meta                 summary.Meta    `json:"meta"`
	IncludeMindmap       bool            `json:"include_mindmap"`

	// v0.3 (optional).
	CustomTemplate  *summary.CustomTemplate `json:"custom_template"`
	Notes           []summary.Note          `json:"notes"`
	Glossary        []summary.GlossaryTerm  `json:"glossary"`
	Language        string                  `json:"language"`
	IncludeEvidence bool                    `json:"include_evidence"`
	IncludeEvents   bool                    `json:"include_events"`
}

func (s *Server) handleSubmit(w http.ResponseWriter, r *http.Request) {
	var req submitRequest
	if !decodeJSON(w, r, &req) {
		return
	}
	if req.IdempotencyKey == "" || len(req.IdempotencyKey) > MaxKeyLen || !utf8.ValidString(req.IdempotencyKey) {
		writeError(w, http.StatusBadRequest, "bad_request", "idempotency_key is required (max 256 bytes)")
		return
	}
	if req.Template == "" {
		req.Template = summary.TemplateAuto
	}
	if !summary.ValidTemplate(req.Template) {
		writeError(w, http.StatusBadRequest, "bad_request", "template must be auto, call, meeting, lecture, memo, interview, brief or custom")
		return
	}
	opts := summary.Options{SpeakerIDs: summary.DecodeSpeakers(req.SpeakerIDs), AutoIncludeInterview: req.AutoIncludeInterview, Custom: req.CustomTemplate, Notes: req.Notes, Glossary: req.Glossary, Language: req.Language, IncludeEvidence: req.IncludeEvidence, IncludeEvents: req.IncludeEvents}
	if err := summary.CheckOptions(req.Template, &opts); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	if strings.TrimSpace(req.Transcript) == "" || !utf8.ValidString(req.Transcript) {
		writeError(w, http.StatusBadRequest, "bad_request", "transcript must be non-empty UTF-8 text")
		return
	}
	order, err := jobs.ResolveOrder(s.cfg, req.Provider, req.FallbackOrder)
	if err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	v, existing, err := s.jobs.Submit(jobs.Submission{
		OnDone:         s.onDone(req),
		IdempotencyKey: req.IdempotencyKey,
		Template:       req.Template,
		Transcript:     req.Transcript,
		Meta:           req.Meta,
		IncludeMindmap: req.IncludeMindmap,
		Order:          order,

		SpeakerIDs: opts.SpeakerIDs, AutoIncludeInterview: opts.AutoIncludeInterview,
		Custom:          opts.Custom,
		Notes:           opts.Notes,
		Glossary:        opts.Glossary,
		Language:        opts.Language,
		IncludeEvidence: opts.IncludeEvidence,
		IncludeEvents:   opts.IncludeEvents,
	})
	var rateLimited *jobs.RateLimitedError
	switch {
	case errors.As(err, &rateLimited):
		secs := int(math.Ceil(rateLimited.RetryAfter.Seconds()))
		if secs < 1 {
			secs = 1
		}
		w.Header().Set("Retry-After", strconv.Itoa(secs))
		writeError(w, http.StatusTooManyRequests, "rate_limited", "summary hourly limit reached")
		return
	case errors.Is(err, jobs.ErrQueueFull):
		w.Header().Set("Retry-After", "60")
		writeError(w, http.StatusServiceUnavailable, "queue_full", err.Error())
		return
	case err != nil:
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	if existing {
		log.Printf("summaries: idempotent hit job=%s status=%s", v.JobID, v.Status)
	} else {
		// Counts and sizes only: never template names, notes or glossary text.
		log.Printf("summaries: queued job=%s template=%s mindmap=%t evidence=%t events=%t notes=%d glossary=%d lang=%q order=%v bytes=%d",
			v.JobID, req.Template, req.IncludeMindmap, req.IncludeEvidence, req.IncludeEvents, len(opts.Notes), len(opts.Glossary), opts.Language, order, len(req.Transcript))
	}
	if existing && v.Status == jobs.StatusDone {
		writeJSON(w, http.StatusOK, v)
		return
	}
	writeJSON(w, http.StatusAccepted, map[string]string{"job_id": v.JobID, "status": v.Status})
}

type askRequest struct {
	Question      string       `json:"question"`
	Transcript    string       `json:"transcript"`
	Summary       string       `json:"summary"`
	History       []ask.Turn   `json:"history"`
	Meta          summary.Meta `json:"meta"`
	Provider      string       `json:"provider"`
	FallbackOrder []string     `json:"fallback_order"`

	// v0.3 (optional).
	Sources  []ask.Source           `json:"sources"`
	Glossary []summary.GlossaryTerm `json:"glossary"`
}

type polishRequest struct {
	IdempotencyKey string                 `json:"idempotency_key"`
	Utterances     []polish.Utterance     `json:"utterances"`
	Glossary       []summary.GlossaryTerm `json:"glossary"`
	Provider       string                 `json:"provider"`
	FallbackOrder  []string               `json:"fallback_order"`
}

func (s *Server) handlePolish(w http.ResponseWriter, r *http.Request) {
	var req polishRequest
	if !decodeJSON(w, r, &req) {
		return
	}
	if req.IdempotencyKey == "" || len(req.IdempotencyKey) > MaxKeyLen || !utf8.ValidString(req.IdempotencyKey) {
		writeError(w, http.StatusBadRequest, "bad_request", "idempotency_key is required (max 256 bytes)")
		return
	}
	pr := polish.Request{Utterances: req.Utterances, Glossary: req.Glossary}
	if err := polish.Check(&pr); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	order, err := jobs.ResolveOrder(s.cfg, req.Provider, req.FallbackOrder)
	if err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	v, existing, err := s.jobs.SubmitPolish(jobs.PolishSubmission{IdempotencyKey: req.IdempotencyKey, Request: pr, Order: order})
	var rateLimited *jobs.RateLimitedError
	switch {
	case errors.As(err, &rateLimited):
		secs := int(math.Ceil(rateLimited.RetryAfter.Seconds()))
		if secs < 1 {
			secs = 1
		}
		w.Header().Set("Retry-After", strconv.Itoa(secs))
		writeError(w, http.StatusTooManyRequests, "rate_limited", "summary hourly limit reached")
		return
	case errors.Is(err, jobs.ErrQueueFull):
		w.Header().Set("Retry-After", "60")
		writeError(w, http.StatusServiceUnavailable, "queue_full", err.Error())
		return
	case err != nil:
		writeError(w, http.StatusBadRequest, "bad_request", "invalid polish request")
		return
	}
	if !existing {
		log.Printf("polish: queued job=%s utterances=%d glossary=%d order=%v", v.JobID, len(pr.Utterances), len(pr.Glossary), order)
	}
	if existing && v.Status == jobs.StatusDone {
		writeJSON(w, http.StatusOK, v)
		return
	}
	writeJSON(w, http.StatusAccepted, map[string]string{"job_id": v.JobID, "status": v.Status})
}

func (s *Server) handleGetPolish(w http.ResponseWriter, r *http.Request) {
	v, ok := s.jobs.GetKind(r.PathValue("id"), jobs.KindPolish)
	if !ok {
		writeError(w, http.StatusNotFound, "not_found", "unknown or expired job id")
		return
	}
	writeJSON(w, http.StatusOK, v)
}

func (s *Server) handleCorrect(w http.ResponseWriter, r *http.Request) {
	var req polishRequest // same wire shape: idempotency_key, utterances, glossary, provider, fallback_order
	if !decodeJSON(w, r, &req) {
		return
	}
	if req.IdempotencyKey == "" || len(req.IdempotencyKey) > MaxKeyLen || !utf8.ValidString(req.IdempotencyKey) {
		writeError(w, http.StatusBadRequest, "bad_request", "idempotency_key is required (max 256 bytes)")
		return
	}
	cr := correct.Request{Utterances: req.Utterances, Glossary: req.Glossary}
	if err := correct.Check(&cr); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	order, err := jobs.ResolveOrder(s.cfg, req.Provider, req.FallbackOrder)
	if err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	v, existing, err := s.jobs.SubmitCorrect(jobs.CorrectSubmission{IdempotencyKey: req.IdempotencyKey, Request: cr, Order: order})
	switch {
	case errors.Is(err, jobs.ErrQueueFull):
		w.Header().Set("Retry-After", "60")
		writeError(w, http.StatusServiceUnavailable, "queue_full", err.Error())
		return
	case err != nil:
		writeError(w, http.StatusBadRequest, "bad_request", "invalid correct request")
		return
	}
	if !existing {
		// Counts only: never utterance text, glossary terms or candidates.
		log.Printf("correct: queued job=%s utterances=%d glossary=%d order=%v", v.JobID, len(cr.Utterances), len(cr.Glossary), order)
	}
	if existing && v.Status == jobs.StatusDone {
		writeJSON(w, http.StatusOK, v)
		return
	}
	writeJSON(w, http.StatusAccepted, map[string]string{"job_id": v.JobID, "status": v.Status})
}

func (s *Server) handleGetCorrect(w http.ResponseWriter, r *http.Request) {
	v, ok := s.jobs.GetKind(r.PathValue("id"), jobs.KindCorrect)
	if !ok {
		writeError(w, http.StatusNotFound, "not_found", "unknown or expired job id")
		return
	}
	writeJSON(w, http.StatusOK, v)
}

// decodeJSON reads one JSON object (body capped at MaxBodyBytes) and
// writes the 400/413 response itself on failure.
func decodeJSON(w http.ResponseWriter, r *http.Request, v any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, MaxBodyBytes)
	// Unknown fields are ignored so newer app versions can add fields.
	dec := json.NewDecoder(r.Body)
	err := dec.Decode(v)
	trailing := err == nil
	if trailing {
		err = dec.Decode(&struct{}{})
	}
	// A socket read deadline may fire before the context timer.
	if d, ok := r.Context().Deadline(); ok && !time.Now().Before(d) {
		writeError(w, http.StatusGatewayTimeout, provider.CodeTimeout, provider.MsgTimeout)
		return false
	}
	if trailing && err == io.EOF {
		return true
	}
	var mbe *http.MaxBytesError
	switch {
	case errors.As(err, &mbe):
		writeError(w, http.StatusRequestEntityTooLarge, "body_too_large", "request body exceeds 2MB")
	case trailing:
		writeError(w, http.StatusBadRequest, "bad_request", "trailing data after JSON object")
	default:
		writeError(w, http.StatusBadRequest, "bad_request", "invalid JSON: "+err.Error())
	}
	return false
}

func (s *Server) handleAsk(w http.ResponseWriter, r *http.Request) {
	reqStart := time.Now()
	overallDeadline := reqStart.Add(s.ask.Overall)
	ctx, cancel := context.WithDeadline(r.Context(), overallDeadline)
	defer cancel()
	r = r.WithContext(ctx)
	rc := http.NewResponseController(w)
	// A context alone cannot interrupt a blocked socket read. Reserve
	// another 15s for the timeout response (90s total by default).
	if err := rc.SetWriteDeadline(overallDeadline.Add(15 * time.Second)); err != nil {
		log.Printf("ask: cannot extend write deadline: %v", err)
	}
	if err := rc.SetReadDeadline(overallDeadline); err != nil {
		log.Printf("ask: cannot set read deadline: %v", err)
	}
	var in askRequest
	if !decodeJSON(w, r, &in) {
		return
	}
	req := ask.Request{Question: in.Question, Transcript: in.Transcript, Summary: in.Summary, History: in.History, Meta: in.Meta, Sources: in.Sources, Glossary: in.Glossary}
	if err := ask.Normalize(&req); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	order, err := jobs.ResolveOrder(s.cfg, in.Provider, in.FallbackOrder)
	if err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", err.Error())
		return
	}
	resp, err := s.ask.Ask(r.Context(), req, order)
	var f *ask.Failure
	switch {
	case !time.Now().Before(overallDeadline):
		writeError(w, http.StatusGatewayTimeout, provider.CodeTimeout, provider.MsgTimeout)
	case err == nil:
		writeJSON(w, http.StatusOK, resp)
	case errors.Is(err, ask.ErrBusy):
		w.Header().Set("Retry-After", "5")
		writeError(w, http.StatusTooManyRequests, "busy", "another question is being answered")
	case errors.As(err, &f):
		writeError(w, f.Status, f.Code, f.Message)
	case r.Context().Err() != nil:
		// Client went away; nothing useful to write.
	default:
		writeError(w, http.StatusBadGateway, provider.CodeProviderUnavailable, provider.MsgExecFailed)
	}
}

func (s *Server) handleGet(w http.ResponseWriter, r *http.Request) {
	v, ok := s.jobs.Get(r.PathValue("id"))
	if !ok {
		writeError(w, http.StatusNotFound, "not_found", "unknown or expired job id")
		return
	}
	writeJSON(w, http.StatusOK, v)
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, code int, errCode, msg string) {
	writeJSON(w, code, map[string]string{"error_code": errCode, "error_message": msg})
}

func (s *Server) Close() {
	s.hc.close()
	s.dispatcher.Close()
	if s.backup != nil {
		s.backup.Close()
	}
}
func (s *Server) onDone(req submitRequest) func(string, json.RawMessage) {
	record := s.payload(req)
	if record == nil {
		return nil
	}
	return func(provider string, result json.RawMessage) {
		record.Provider = provider
		record.Result = result
		s.dispatcher.Dispatch(*record)
	}
}

func (s *Server) payload(req submitRequest) *sinks.Record {
	if req.NoSink || len(s.dispatcher.Names()) == 0 {
		return nil
	}
	r := sinks.NewRecord(req.RecordingID, req.IdempotencyKey, req.Template, req.Transcript, req.Meta, req.CustomTemplate)
	return &r
}

func (s *Server) handleDeliver(w http.ResponseWriter, r *http.Request) {
	var req struct {
		submitRequest
		Result json.RawMessage `json:"result"`
	}
	if !decodeJSON(w, r, &req) {
		return
	}
	if req.Template == "" {
		req.Template = summary.TemplateAuto
	}
	if !summary.ValidTemplate(req.Template) || (req.Template == "custom" && (req.CustomTemplate == nil || strings.TrimSpace(req.CustomTemplate.Name) == "")) || (req.RecordingID == "" && req.IdempotencyKey == "" && strings.TrimSpace(req.Transcript) == "") {
		writeError(w, 400, "bad_request", "template and recording identity required")
		return
	}
	result, err := summary.Validate(req.Template, summary.Options{AutoIncludeInterview: true, IncludeMindmap: true, IncludeEvents: req.IncludeEvents, Custom: req.CustomTemplate}, req.Result)
	if err != nil {
		writeError(w, 400, "bad_request", "invalid summary result")
		return
	}
	n := 0
	if record := s.payload(req.submitRequest); record != nil {
		record.Provider = req.Provider
		record.Resent = true
		record.Result = result
		n = s.dispatcher.Dispatch(*record)
	}
	writeJSON(w, 202, map[string]int{"queued": n})
}

func (s *Server) handleTranscribe(w http.ResponseWriter, r *http.Request) {
	result, status, code := transcribe.Run(w, r, s.cfg.Transcribe)
	if code != "" {
		writeError(w, status, code, http.StatusText(status))
		return
	}
	writeJSON(w, status, result)
}
