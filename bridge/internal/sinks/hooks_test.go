package sinks

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

// captureLog returns the log text written until the test ends.
func captureLog(t *testing.T) func() string {
	t.Helper()
	var mu sync.Mutex
	var buf bytes.Buffer
	old := log.Writer()
	log.SetOutput(writerFunc(func(p []byte) (int, error) { mu.Lock(); defer mu.Unlock(); return buf.Write(p) }))
	t.Cleanup(func() { log.SetOutput(old) })
	return func() string { mu.Lock(); defer mu.Unlock(); return buf.String() }
}

type writerFunc func([]byte) (int, error)

func (f writerFunc) Write(p []byte) (int, error) { return f(p) }

func TestHookBody(t *testing.T) {
	r := NewRecord("a1b2c3d4e5f60718", "", "auto", "", summary.Meta{Counterparty: "박대리"}, nil)
	r.Result = json.RawMessage(`{"title":"t","type":"meeting","summary":"s","keywords":["k"],"events":[{"title":"회의"}],"meeting_details":{"action_items":[{"task":"보고","owner":"김","due":"금요일"},{"task":" "}]}}`)
	b, err := hookBody(r)
	if err != nil {
		t.Fatal(err)
	}
	const want = `{"version":1,"event":"summary.completed","id":"a1b2c3d4e5f60718:auto",` +
		`"recording":{"id":"a1b2c3d4e5f60718","title_hint":"","recorded_at":"","duration_sec":0,"folder_type":"","speakers":[]},` +
		`"template":"auto","provider":"","title":"t","type":"meeting","summary":"s","keywords":["k"],"events":[{"title":"회의"}],` +
		`"tasks":[{"task":"보고","owner":"김","due":"금요일","source":"action_items"}],"result":`
	if string(b) != want+string(r.Result)+"}" {
		t.Fatalf("got %s", b)
	}

	tasks := func(result string) []hookTask {
		r.Result = json.RawMessage(result)
		b, err := hookBody(r)
		if err != nil {
			t.Fatal(err)
		}
		var p hookPayload
		if json.Unmarshal(b, &p) != nil || p.Events == nil || p.Keywords == nil || p.Tasks == nil {
			t.Fatal("lists must never be null")
		}
		return p.Tasks
	}
	got := tasks(`{"type":"call","call_details":{"counterparty":"이과장","my_todos":["전화"],"their_todos":["송금"]}}`)
	if len(got) != 2 || got[0] != (hookTask{"전화", "", "", "my_todos"}) || got[1] != (hookTask{"송금", "이과장", "", "their_todos"}) {
		t.Fatal(got)
	}
	if got = tasks(`{"type":"call","call_details":{"their_todos":["송금"]}}`); got[0].Owner != "박대리" {
		t.Fatal(got)
	}
	for source, typ := range map[string]string{"action_items": "custom", "next_actions": "memo", "follow_ups": "interview"} {
		if got = tasks(`{"type":"` + typ + `","` + typ + `_details":{"` + source + `":["할 일"]}}`); len(got) != 1 || got[0].Source != source {
			t.Fatal(source, got)
		}
	}
	if got = tasks(`{"type":"lecture","lecture_details":{}}`); len(got) != 0 {
		t.Fatal(got)
	}
}

func TestWebhookSignatureRetryAndTranscript(t *testing.T) {
	t.Setenv(WebhookSecretEnv, "s3cret")
	for _, include := range []bool{false, true} {
		var mu sync.Mutex
		var bodies, ids []string
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			b, _ := io.ReadAll(r.Body)
			mac := hmac.New(sha256.New, []byte("s3cret"))
			mac.Write(b)
			if r.Method != "POST" || r.Header.Get("Content-Type") != "application/json" || r.Header.Get("X-Kirok-Signature") != "sha256="+hex.EncodeToString(mac.Sum(nil)) {
				t.Error("request", r.Method, r.Header)
			}
			mu.Lock()
			defer mu.Unlock()
			bodies, ids = append(bodies, string(b)), append(ids, r.Header.Get("X-Kirok-Delivery"))
			if len(bodies) == 1 {
				w.WriteHeader(503)
			}
		}))
		d := New(Config{})
		d.AddAfter(AfterConfig{Tool: "webhook", Webhook: WebhookConfig{srv.URL + "/hook"}, IncludeTranscript: include}, "", nil)
		d.Dispatch(sample())
		d.Close()
		srv.Close()
		if len(bodies) != 2 || bodies[0] != bodies[1] || ids[0] == "" || ids[0] != ids[1] {
			t.Fatal("one retry with the same body and delivery id", ids)
		}
		if strings.Contains(bodies[0], "private transcript") != include || strings.Contains(bodies[0], `"transcript"`) != include {
			t.Fatal("transcript", include)
		}
	}
	// Without a secret there is no signature.
	os.Unsetenv(WebhookSecretEnv)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if _, ok := r.Header["X-Kirok-Signature"]; ok {
			t.Error("signed without a secret")
		}
	}))
	defer srv.Close()
	if err := (webhook{srv.URL}).Deliver(t.Context(), sample()); err != nil {
		t.Fatal(err)
	}
}

func TestWebhookRedirectAndRetryAfter(t *testing.T) {
	var hits atomic.Int32
	target := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { hits.Add(1) }))
	defer target.Close()
	status := http.StatusTemporaryRedirect
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Location", target.URL)
		w.Header().Set("Retry-After", "999999999999")
		w.WriteHeader(status)
	}))
	defer srv.Close()
	err := (webhook{srv.URL}).Deliver(t.Context(), sample())
	if e, ok := err.(httpError); !ok || e.status != 307 || hits.Load() != 0 {
		t.Fatal("redirect followed", err)
	}
	status = 503
	err = (webhook{srv.URL}).Deliver(t.Context(), sample())
	if e := err.(httpError); e.retry != maxRetryAfter {
		t.Fatal(e.retry)
	}
}

// A hook that hangs, fails or panics neither delays Dispatch nor another
// sink, and the log names only the sink and the kind of error.
func TestHookFailuresAreIsolated(t *testing.T) {
	logs := captureLog(t)
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/bad-secret-path" {
			w.WriteHeader(400)
			io.WriteString(w, "server output")
			return
		}
		<-release
	}))
	defer srv.Close()
	defer close(release)
	var c Config
	c.Markdown.Enabled, c.Markdown.Dir = true, t.TempDir()
	d := New(c)
	d.AddAfter(AfterConfig{Tool: "webhook", TimeoutSec: 1, Webhook: WebhookConfig{srv.URL + "/hang"}}, "", nil)
	d.add(webhook{srv.URL + "/bad-secret-path"}, Options{Enabled: true}, false)
	d.add(panicSink{}, Options{Enabled: true}, false)
	start := time.Now()
	if n := d.Dispatch(sample()); n != 4 || time.Since(start) > 500*time.Millisecond {
		t.Fatal("dispatch", n, time.Since(start))
	}
	deadline := time.Now().Add(5 * time.Second)
	for !strings.Contains(logs(), "timeout") && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if e, _ := os.ReadDir(c.Markdown.Dir); len(e) != 1 {
		t.Fatal("markdown was held up")
	}
	d.cancel() // stop the remaining retries
	d.Close()
	got := logs()
	for _, want := range []string{"sink webhook failed: timeout", "sink webhook failed: http_400", "sink panics failed"} {
		if !strings.Contains(got, want) {
			t.Errorf("log misses %q: %s", want, got)
		}
	}
	for _, leak := range []string{"127.0.0.1", "secret-path", "server output", "overview", "boom"} {
		if strings.Contains(got, leak) {
			t.Errorf("log leaks %q", leak)
		}
	}
}

type panicSink struct{}

func (panicSink) Name() string                          { return "panics" }
func (panicSink) Deliver(context.Context, Record) error { panic("boom") }

func TestHooksOffResentAndCalls(t *testing.T) {
	for _, tool := range []string{"", "off", "false", " OFF "} {
		off := New(Config{})
		off.AddAfter(AfterConfig{Tool: tool, Webhook: WebhookConfig{"http://127.0.0.1:1"}, Script: ScriptConfig{[]string{"/bin/true"}}}, "", nil)
		if len(off.Names()) != 0 || off.Dispatch(sample()) != 0 {
			t.Fatal("off must be off", tool)
		}
		off.Close()
	}
	var hits atomic.Int32
	events := make(chan string, 4)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		var p hookPayload
		_ = json.NewDecoder(r.Body).Decode(&p)
		events <- p.Event + " " + p.ID
	}))
	defer srv.Close()
	for _, resent := range []bool{false, true} {
		d := New(Config{})
		d.AddAfter(AfterConfig{Tool: "webhook", Webhook: WebhookConfig{srv.URL}, IncludeResent: resent}, "", nil)
		if got := d.PublicNames(); len(got) != 1 || got[0] != OtherName {
			t.Fatal(got)
		}
		r := sample()
		r.Resent = true
		if n := d.Dispatch(r); n != map[bool]int{true: 1}[resent] {
			t.Fatal("resent", resent, n)
		}
		r.Resent, r.Meta.FolderType = false, "call"
		if d.Dispatch(r) != 0 {
			t.Fatal("call sent without include_call")
		}
		d.Close()
	}
	if hits.Load() != 1 || <-events != "summary.resent abcdef:auto" {
		t.Fatal("resent event")
	}
}

func TestAfterValidate(t *testing.T) {
	abs, _ := os.Executable()
	notes := t.TempDir()
	web := func(u string, sec int) AfterConfig {
		return AfterConfig{Tool: "webhook", TimeoutSec: sec, Webhook: WebhookConfig{u}}
	}
	run := func(sec int, argv ...string) AfterConfig {
		return AfterConfig{Tool: "script", TimeoutSec: sec, Script: ScriptConfig{argv}}
	}
	orca := func(path, to string) AfterConfig { return AfterConfig{Tool: "orca", Orca: OrcaConfig{path, to}} }
	for i, c := range []AfterConfig{
		{}, {Tool: "off", TimeoutSec: 9999}, web("https://example.com/hook", 0), web("http://127.0.0.1:5678/x", 60), run(0, abs), run(300, abs, "--x"),
		orca(abs, "bot:helper"), {Tool: "claude"}, {Tool: "Codex", TimeoutSec: 600}, {Tool: "agy", Dir: "~/drafts"},
	} {
		if err := c.Validate(notes); err != nil {
			t.Error(i, err)
		}
	}
	for i, c := range []AfterConfig{
		{Tool: "gemini"}, {Tool: "command"}, {Tool: "true"},
		web("", 0), web("example.com/hook", 0), web("ftp://example.com/s3cret", 0), web("file:///s3cret", 0), web("https://", 0), web("http://:80/s3cret", 0),
		web("https://s3cret@example.com", 0), web("https://a:s3cret@example.com", 0), web("https://exa mple.com/s3cret", 0), web("https://example.com", 61), web("https://example.com", -1),
		run(0), run(0, ""), run(0, "s3cret"), run(0, "./s3cret"), run(0, abs, "a\x00b"), run(301, abs), run(-1, abs),
		orca("", "bot:x"), orca("orca", "bot:x"), orca(abs, ""), orca(abs, "--body"), orca(abs, "bot:x\ny"),
		{Tool: "claude", Dir: "drafts"}, {Tool: "claude", Dir: notes}, {Tool: "claude", TimeoutSec: 601},
	} {
		if err := c.Validate(notes); err == nil || strings.Contains(err.Error(), "s3cret") {
			t.Errorf("%d: %v", i, err)
		}
	}
	for tool := range map[string]bool{"claude": true, "codex": true, "agy": true} {
		if (AfterConfig{Tool: tool}).Validate("") == nil {
			t.Error(tool, "needs a folder")
		}
	}
}
