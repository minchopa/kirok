// Package jobs queues summarization jobs, runs them one at a time with
// provider fallback, and keeps results in memory only (idempotency cache
// with TTL). Optional sinks receive fresh summaries.
package jobs

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/correct"
	"github.com/Stopthinkingman/kirok/bridge/internal/polish"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

// Job states.
const (
	StatusQueued  = "queued"
	StatusRunning = "running"
	StatusDone    = "done"
	StatusFailed  = "failed"
)

// DefaultMaxCacheEntries caps how many finished jobs stay in memory, on
// top of the TTL, so a flood of unique idempotency keys cannot grow the
// cache without bound.
const DefaultMaxCacheEntries = 500

// ErrQueueFull is returned when the queue cannot accept more jobs.
var ErrQueueFull = errors.New("job queue is full")

// RateLimitedError is returned when the global hourly summary job cap is reached.
type RateLimitedError struct{ RetryAfter time.Duration }

func (e *RateLimitedError) Error() string { return "summary hourly limit reached" }

// Attempt records one provider try.
type Attempt struct {
	Provider     string `json:"provider"`
	ErrorCode    string `json:"error_code,omitempty"`
	ErrorMessage string `json:"error_message,omitempty"`
}

// View is the public snapshot of a job. Every field is always present in
// JSON (empty string / null when not applicable) so strict clients can
// decode it without optional handling.
type View struct {
	JobID        string          `json:"job_id"`
	Status       string          `json:"status"`
	ProviderUsed string          `json:"provider_used"`
	ErrorCode    string          `json:"error_code"`
	ErrorMessage string          `json:"error_message"`
	Result       json.RawMessage `json:"result"`
	Attempts     []Attempt       `json:"attempts"`
}

// Job kinds (both share the one serial queue and the memory cache).
const (
	KindSummary = "summary"
	KindPolish  = "polish"
	KindCorrect = "correct"
)

type job struct {
	onDone func(string, json.RawMessage)
	View
	key      string
	kind     string
	validate func(raw []byte) (json.RawMessage, error)
	order    []string
	prompt   string // cleared as soon as the job finishes
	schema   []byte
	finished time.Time
}

// Submission is a validated request.
type Submission struct {
	OnDone         func(string, json.RawMessage)
	IdempotencyKey string
	Template       string
	Transcript     string
	Meta           summary.Meta
	IncludeMindmap bool
	Order          []string // resolved provider order

	// v0.3 (optional; validated by summary.CheckOptions before Submit).
	Custom               *summary.CustomTemplate
	Notes                []summary.Note
	Glossary             []summary.GlossaryTerm
	Language             string
	AutoIncludeInterview bool
	SpeakerIDs           []summary.SpeakerID
	IncludeEvidence      bool
}

// Options returns the summary options of s (evidence prepared against the
// transcript's utterance markers).
func (s Submission) Options() summary.Options {
	o := summary.Options{
		IncludeMindmap: s.IncludeMindmap, Custom: s.Custom, Notes: s.Notes, Glossary: s.Glossary,
		AutoIncludeInterview: s.AutoIncludeInterview, SpeakerIDs: s.SpeakerIDs, Transcript: s.Transcript, Meta: s.Meta, Language: s.Language, IncludeEvidence: s.IncludeEvidence,
	}
	summary.PrepareEvidence(&o, s.Transcript)
	return o
}

// PolishSubmission is a validated /v1/polish request.
type PolishSubmission struct {
	IdempotencyKey string
	Request        polish.Request
	Order          []string
}

// CorrectSubmission is a validated /v1/correct request.
type CorrectSubmission struct {
	IdempotencyKey string
	Request        correct.Request
	Order          []string
}

// Factory builds a provider by name.
type Factory func(name string) provider.Provider

// Manager owns the queue and the in-memory job table.
type Manager struct {
	factory Factory
	timeout time.Duration
	ttl     time.Duration
	now     func() time.Time
	// maxCacheEntries bounds finished jobs kept in memory (oldest evicted).
	maxCacheEntries int
	// hourlyLimit caps accepted summary jobs per rolling hour (0 = default/unlimited only if explicitly configured 0? default 30 in config).
	hourlyLimit int
	accepted    []time.Time

	queue chan *job

	mu    sync.Mutex
	jobs  map[string]*job
	byKey map[string]*job
}

// New creates a Manager. queueSize bounds pending jobs; timeout bounds
// each CLI run; ttl is how long finished jobs stay retrievable.
func New(factory Factory, queueSize int, timeout, ttl time.Duration) *Manager {
	if queueSize <= 0 {
		queueSize = 32
	}
	return &Manager{
		factory: factory,
		timeout: timeout,
		ttl:     ttl,
		now:     time.Now,

		maxCacheEntries: DefaultMaxCacheEntries,
		queue:           make(chan *job, queueSize),
		jobs:            map[string]*job{},
		byKey:           map[string]*job{},
	}
}

// SetHourlyLimit sets the rolling hourly summary job cap (0 disables the cap).
func (m *Manager) SetHourlyLimit(n int) {
	m.mu.Lock()
	m.hourlyLimit = n
	m.mu.Unlock()
}

// pruneRateLocked drops accepted timestamps older than one hour.
func (m *Manager) pruneRateLocked(now time.Time) {
	cut := now.Add(-time.Hour)
	i := 0
	for i < len(m.accepted) && !m.accepted[i].After(cut) {
		i++
	}
	if i > 0 {
		m.accepted = append(m.accepted[:0], m.accepted[i:]...)
	}
}

// ResolveOrder merges the requested provider, the requested fallback
// order and the configured default into a deduplicated, enabled list.
func ResolveOrder(cfg *config.Config, preferred string, requested []string) ([]string, error) {
	base := requested
	if len(base) == 0 {
		base = cfg.FallbackOrder
	}
	if len(base) == 0 {
		base = config.DefaultFallbackOrder
	}
	candidates := base
	if preferred != "" {
		candidates = append([]string{preferred}, base...)
	}
	seen := map[string]bool{}
	var out []string
	for _, p := range candidates {
		if !config.KnownProvider(p) {
			return nil, fmt.Errorf("unknown provider %q", p)
		}
		if seen[p] || cfg.Providers[p].Disabled {
			continue
		}
		seen[p] = true
		out = append(out, p)
	}
	if len(out) == 0 {
		return nil, errors.New("no enabled provider in fallback order")
	}
	return out, nil
}

func newID() string {
	var b [12]byte
	if _, err := rand.Read(b[:]); err != nil {
		panic(err)
	}
	return "job_" + hex.EncodeToString(b[:])
}

// Submit enqueues s, or returns the existing job for the same
// idempotency key (unless that job failed, in which case it is retried).
// The bool reports whether an existing job was returned.
func (m *Manager) Submit(s Submission) (View, bool, error) {
	opts := s.Options()
	prompt, err := summary.Prompt(s.Template, s.Transcript, s.Meta, opts)
	if err != nil {
		return View{}, false, err
	}
	schema, err := summary.Schema(s.Template, opts)
	if err != nil {
		return View{}, false, err
	}
	template := s.Template
	validate := func(raw []byte) (json.RawMessage, error) { return summary.Validate(template, opts, raw) }
	return m.enqueue(KindSummary, cacheKeyFor(s.IdempotencyKey, s.Template, opts), prompt, schema, validate, s.Order, s.OnDone)
}

// SubmitPolish enqueues a polish job on the same serial queue.
func (m *Manager) SubmitPolish(s PolishSubmission) (View, bool, error) {
	req := s.Request
	prompt := polish.Prompt(req)
	validate := func(raw []byte) (json.RawMessage, error) { return polish.Validate(req, raw) }
	b, _ := json.Marshal(req)
	sum := sha256.Sum256(b)
	key := "polish\x00" + hex.EncodeToString(sum[:]) + "\x00" + s.IdempotencyKey
	return m.enqueue(KindPolish, key, prompt, polish.Schema(), validate, s.Order, nil)
}

// SubmitCorrect enqueues an AI correction (guess) job on the same serial queue.
func (m *Manager) SubmitCorrect(s CorrectSubmission) (View, bool, error) {
	req := s.Request
	prompt := correct.Prompt(req)
	validate := func(raw []byte) (json.RawMessage, error) { return correct.Validate(req, raw) }
	b, _ := json.Marshal(req)
	sum := sha256.Sum256(b)
	key := "correct\x00" + hex.EncodeToString(sum[:]) + "\x00" + s.IdempotencyKey
	return m.enqueue(KindCorrect, key, prompt, correct.Schema(req.NameOnly), validate, s.Order, nil)
}

func (m *Manager) enqueue(kind, key, prompt string, schema []byte, validate func([]byte) (json.RawMessage, error), order []string, onDone func(string, json.RawMessage)) (View, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.gcLocked()
	if j, ok := m.byKey[key]; ok && j.Status != StatusFailed {
		return m.viewLocked(j), true, nil
	}
	now := m.now()
	if kind == KindSummary && m.hourlyLimit > 0 {
		m.pruneRateLocked(now)
		if len(m.accepted) >= m.hourlyLimit {
			retry := m.accepted[0].Add(time.Hour).Sub(now)
			if retry < time.Second {
				retry = time.Second
			}
			return View{}, false, &RateLimitedError{RetryAfter: retry}
		}
	}
	j := &job{
		View:     View{JobID: newID(), Status: StatusQueued},
		key:      key,
		onDone:   onDone,
		kind:     kind,
		validate: validate,
		order:    order,
		prompt:   prompt,
		schema:   schema,
	}
	select {
	case m.queue <- j:
	default:
		return View{}, false, ErrQueueFull
	}
	if kind == KindSummary {
		m.accepted = append(m.accepted, now)
	}
	m.jobs[j.JobID] = j
	m.byKey[j.key] = j
	return m.viewLocked(j), false, nil
}

// Get returns the summary job with id.
func (m *Manager) Get(id string) (View, bool) { return m.GetKind(id, KindSummary) }

// GetKind returns the job with id when it is of kind (a polish id is not
// visible under /v1/summaries and vice versa).
func (m *Manager) GetKind(id, kind string) (View, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.gcLocked()
	j, ok := m.jobs[id]
	if !ok || j.kind != kind {
		return View{}, false
	}
	return m.viewLocked(j), true
}

func (m *Manager) viewLocked(j *job) View {
	v := j.View
	v.Attempts = append([]Attempt{}, j.Attempts...)
	if v.Result == nil {
		v.Result = json.RawMessage("null")
	}
	return v
}

// cacheKey scopes idempotency by template and options so "다시 요약" with
// a different type, or a request that now wants a mindmap, is not answered
// from an old result that lacks it.
func cacheKey(idempotencyKey, template string, includeMindmap bool) string {
	k := template + "\x00" + idempotencyKey
	if includeMindmap {
		k = "mm\x00" + k
	}
	return k
}

// cacheKeyFor extends cacheKey with a hash of every v0.3 input (custom
// template text, notes, glossary, language, evidence). Without v0.3 inputs
// it is exactly the v0.2 key.
func cacheKeyFor(idempotencyKey, template string, o summary.Options) string {
	k := cacheKey(idempotencyKey, template, o.IncludeMindmap)
	if h := o.ExtrasHash(); h != "" {
		k = "x:" + h + "\x00" + k
	}
	return k
}

// gcLocked drops finished jobs older than the TTL, then evicts the oldest
// finished jobs beyond maxCacheEntries. Queued/running jobs are never
// evicted (the queue itself is bounded).
func (m *Manager) gcLocked() {
	now := m.now()
	var finished []*job
	for id, j := range m.jobs {
		if j.finished.IsZero() {
			continue
		}
		if now.Sub(j.finished) > m.ttl {
			m.dropLocked(id, j)
			continue
		}
		finished = append(finished, j)
	}
	if m.maxCacheEntries <= 0 || len(finished) <= m.maxCacheEntries {
		return
	}
	sort.Slice(finished, func(a, b int) bool { return finished[a].finished.Before(finished[b].finished) })
	for _, j := range finished[:len(finished)-m.maxCacheEntries] {
		m.dropLocked(j.JobID, j)
	}
}

func (m *Manager) dropLocked(id string, j *job) {
	delete(m.jobs, id)
	if m.byKey[j.key] == j {
		delete(m.byKey, j.key)
	}
}

// Run processes jobs one at a time until ctx is done.
func (m *Manager) Run(ctx context.Context) {
	gc := time.NewTicker(10 * time.Minute)
	defer gc.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-gc.C:
			m.mu.Lock()
			m.gcLocked()
			m.mu.Unlock()
		case j := <-m.queue:
			m.process(ctx, j)
		}
	}
}

// primaryCode picks the code reported for a job whose providers all failed. A
// temporary failure of any provider wins, because the job can succeed later
// even if another CLI needs a login; otherwise the preferred (first) provider's
// failure is reported.
func primaryCode(attempts []Attempt) string {
	for _, a := range attempts {
		if a.ErrorCode == provider.CodeRateLimited || a.ErrorCode == provider.CodeTimeout {
			return a.ErrorCode
		}
	}
	return attempts[0].ErrorCode
}

func (m *Manager) process(ctx context.Context, j *job) {
	m.mu.Lock()
	j.Status = StatusRunning
	prompt, schema, order, validate, kind := j.prompt, j.schema, j.order, j.validate, j.kind
	m.mu.Unlock()

	var attempts []Attempt
	var result json.RawMessage
	used := ""
	for _, name := range order {
		if ctx.Err() != nil {
			attempts = append(attempts, Attempt{Provider: name, ErrorCode: provider.CodeProviderUnavailable, ErrorMessage: provider.MsgShuttingDown})
			break
		}
		if code, msg, skip := provider.SkipReason(name); skip {
			log.Printf("job %s: skipping provider %s: %s", j.JobID, name, code)
			attempts = append(attempts, Attempt{Provider: name, ErrorCode: code, ErrorMessage: msg})
			continue
		}
		p := m.factory(name)
		if p == nil {
			attempts = append(attempts, Attempt{Provider: name, ErrorCode: provider.CodeProviderUnavailable, ErrorMessage: provider.MsgNotConfigured})
			continue
		}
		rctx, cancel := context.WithTimeout(ctx, m.timeout)
		raw, err := p.Run(rctx, provider.Request{Prompt: prompt, Schema: schema})
		cancel()
		if err == nil {
			var verr error
			raw, verr = validate(raw)
			if verr != nil {
				// verr may quote model output; keep it out of logs and responses.
				err = provider.Errorf(provider.CodeInvalidOutput, "%s validation failed", kind)
			}
		}
		if err != nil {
			code := provider.CodeOf(err)
			provider.RecordError(name, provider.PublicMessage(err))
			// Internal log: provider, code and (for provider errors) the
			// CLI-output-free internal message only. Unknown error types
			// are not printed since their text is not vetted.
			var pe *provider.Error
			if errors.As(err, &pe) {
				log.Printf("job %s: provider %s failed: %s: %s", j.JobID, name, pe.Code, pe.Message)
			} else {
				log.Printf("job %s: provider %s failed: %s", j.JobID, name, code)
			}
			attempts = append(attempts, Attempt{Provider: name, ErrorCode: code, ErrorMessage: provider.PublicMessage(err)})
			continue
		}
		attempts = append(attempts, Attempt{Provider: name})
		result, used = raw, name
		provider.RecordSuccess(name)
		break
	}

	m.mu.Lock()
	onDone := j.onDone
	j.onDone = nil
	defer func() {
		m.mu.Unlock()
		if kind == KindSummary && result != nil && onDone != nil {
			onDone(used, result)
		}
	}()
	j.prompt, j.schema, j.validate = "", nil, nil
	j.Attempts = attempts
	j.finished = m.now()
	defer m.gcLocked() // enforce the cache cap as soon as a job finishes
	if result != nil {
		j.Status = StatusDone
		j.ProviderUsed = used
		j.Result = result
		return
	}
	j.Status = StatusFailed
	// Every attempt is listed in Attempts; see primaryCode for the summary code.
	if len(attempts) > 0 {
		j.ErrorCode = primaryCode(attempts)
		msgs := make([]string, 0, len(attempts))
		for _, a := range attempts {
			msgs = append(msgs, a.Provider+": "+a.ErrorMessage)
		}
		j.ErrorMessage = strings.Join(msgs, " | ")
	} else {
		j.ErrorCode = provider.CodeProviderUnavailable
		j.ErrorMessage = "no provider attempted"
	}
}
