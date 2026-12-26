// Package sinks delivers completed summaries independently of the job queue.
package sinks

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

type Options struct {
	Enabled bool `yaml:"enabled"`
	// IncludeCall / Calls (alias) default to false for every sink: call recordings are delivered
	// only to sinks that explicitly set true, so upgrading an existing config never opts calls in.
	IncludeCall       *bool `yaml:"include_call,omitempty"`
	Calls             *bool `yaml:"calls,omitempty"`
	IncludeTranscript *bool `yaml:"include_transcript,omitempty"`
}

// CallsEnabled reports whether call recordings are included (default false; only explicit true).
func (o Options) CallsEnabled() bool {
	if o.IncludeCall != nil {
		return *o.IncludeCall
	}
	if o.Calls != nil {
		return *o.Calls
	}
	return false
}

type Config struct {
	Markdown struct {
		Options `yaml:",inline"`
		Dir     string `yaml:"dir"`
	} `yaml:"markdown"`
	Hindsight struct {
		Options `yaml:",inline"`
		URL     string `yaml:"url"`
		Bank    string `yaml:"bank"`
	} `yaml:"hindsight"`
	Notion struct {
		Options      `yaml:",inline"`
		DataSourceID string `yaml:"data_source_id"`
	} `yaml:"notion"`
}

type Record struct {
	ID, Variant, Provider, Transcript string
	Meta                              summary.Meta
	Result                            json.RawMessage
	// Resent marks a summary saved again through /v1/sinks/deliver.
	Resent bool
}

func hash(s string) string { return fmt.Sprintf("%x", sha256.Sum256([]byte(s))) }
func NewRecord(id, key, template, transcript string, meta summary.Meta, custom *summary.CustomTemplate) Record {
	if id == "" {
		id, _, _ = strings.Cut(key, ":")
	}
	if id == "" {
		id = hash(transcript)
	}
	if strings.Trim(id, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-") != "" {
		id = hash(id)
	}
	if template == "custom" && custom != nil {
		template = "custom-" + hash(strings.TrimSpace(custom.Name))[:6]
	}
	return Record{ID: id[:min(len(id), 16)], Variant: template, Meta: meta, Transcript: transcript}
}

func (r Record) key() string { return "kirok:" + r.ID + ":" + r.Variant }

type Sink interface {
	Name() string
	Deliver(context.Context, Record) error
}

type worker struct {
	Sink
	calls, transcript bool
	resent            bool // also takes summaries saved again
	timeout           time.Duration
	tries             int
	queue             chan Record
}

// OtherName stands for a destination without a public name.
const OtherName = "other"

type Dispatcher struct {
	ctx     context.Context
	cancel  context.CancelFunc
	mu      sync.Mutex
	workers []*worker
	closed  bool
	wg      sync.WaitGroup
}

func New(c Config) *Dispatcher {
	ctx, cancel := context.WithCancel(context.Background())
	d := &Dispatcher{ctx: ctx, cancel: cancel}
	d.add(markdown{c.Markdown.Dir}, c.Markdown.Options, true)
	d.add(hindsight{c.Hindsight.URL, c.Hindsight.Bank}, c.Hindsight.Options, false)
	d.add(notion{"https://api.notion.com/v1", c.Notion.DataSourceID}, c.Notion.Options, false)
	return d
}

func (d *Dispatcher) add(s Sink, o Options, transcript bool) {
	if !o.Enabled {
		return
	}
	if o.IncludeTranscript != nil {
		transcript = *o.IncludeTranscript
	}
	d.start(&worker{Sink: s, calls: o.CallsEnabled(), transcript: transcript, resent: true, timeout: 20 * time.Second, tries: 4})
}

func (d *Dispatcher) start(w *worker) {
	w.queue = make(chan Record, 32)
	d.workers = append(d.workers, w)
	d.wg.Go(func() {
		for r := range w.queue {
			if d.ctx.Err() != nil {
				return
			}
			w.send(d.ctx, r)
		}
	})
}

func (d *Dispatcher) Names() []string {
	names := []string{}
	for _, w := range d.workers {
		names = append(names, w.Name())
	}
	return names
}

// PublicNames is what /v1/health tells the app: the destinations it has a
// label for by name, any further one as OtherName.
func (d *Dispatcher) PublicNames() []string {
	names := []string{}
	for _, n := range d.Names() {
		if n != "markdown" && n != "notion" {
			n = OtherName
		}
		if !slices.Contains(names, n) {
			names = append(names, n)
		}
	}
	return names
}

func (d *Dispatcher) Dispatch(r Record) int {
	var header struct{ Type string }
	if json.Unmarshal(r.Result, &header) != nil {
		return 0
	}
	// The call folder remains private even when auto selects interview or meeting.
	call := strings.EqualFold(strings.TrimSpace(r.Meta.FolderType), "call") || header.Type == "call" || r.Variant == "call"
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.closed {
		return 0
	}
	n := 0
	for _, w := range d.workers {
		if call && !w.calls {
			continue
		}
		if r.Resent && !w.resent {
			continue
		}
		item := r
		if !w.transcript {
			item.Transcript = ""
		}
		select {
		case w.queue <- item:
		default:
			select {
			case <-w.queue:
				log.Printf("sink %s queue full, dropped oldest", w.Name())
			default:
			}
			w.queue <- item
		}
		n++
	}
	return n
}

func (d *Dispatcher) Close() {
	d.mu.Lock()
	if !d.closed {
		d.closed = true
		for _, w := range d.workers {
			close(w.queue)
		}
	}
	d.mu.Unlock()
	done := make(chan struct{})
	go func() { d.wg.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(10 * time.Second):
	}
	d.cancel()
	// Cancelling kills a program that is still running. Wait for that, and
	// for agy to delete its saved conversation (see provider.Agy).
	select {
	case <-done:
	case <-time.After(25 * time.Second):
	}
}

func (w *worker) send(parent context.Context, r Record) {
	defer func() {
		if recover() != nil {
			log.Printf("sink %s failed", w.Name())
		}
	}()
	var delay time.Duration
	for i := 0; i < w.tries; i++ {
		select {
		case <-parent.Done():
			return
		case <-time.After(delay):
		}
		ctx, cancel := context.WithTimeout(parent, w.timeout)
		err := w.Deliver(ctx, r)
		cancel()
		if err == nil {
			return
		}
		delay = time.Second << (2 * i)
		if e, ok := err.(httpError); ok {
			delay = max(delay, e.retry)
			if e.status < 500 && e.status != 429 && e.status != 408 {
				i = w.tries
			}
		}
		log.Printf("sink %s failed: %s", w.Name(), ErrorCode(err))
	}
}

// CodeError is a delivery failure whose text is safe to log.
type CodeError string

func (e CodeError) Error() string { return string(e) }

// ErrorCode names the kind of err without any of its text, which may hold
// addresses or file names.
func ErrorCode(err error) string {
	var code CodeError
	var status httpError
	switch {
	case errors.As(err, &code):
		return string(code)
	case errors.As(err, &status):
		return fmt.Sprintf("http_%d", status.status)
	case errors.Is(err, context.DeadlineExceeded):
		return "timeout"
	case errors.Is(err, context.Canceled):
		return "canceled"
	}
	return "delivery_error"
}
