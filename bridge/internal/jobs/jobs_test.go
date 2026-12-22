package jobs

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

const memoJSON = `{"title":"t","type":"memo","summary":"s","keywords":["k"],"memo_details":{"cleaned_body":"b","ideas":[],"next_actions":[]}}`

type mockProvider struct {
	name  string
	calls atomic.Int32
	fn    func(ctx context.Context, req provider.Request) (json.RawMessage, error)
}

func (m *mockProvider) Name() string { return m.name }
func (m *mockProvider) Run(ctx context.Context, req provider.Request) (json.RawMessage, error) {
	m.calls.Add(1)
	return m.fn(ctx, req)
}

func ok(context.Context, provider.Request) (json.RawMessage, error) {
	return json.RawMessage(memoJSON), nil
}

func fail(code string) func(context.Context, provider.Request) (json.RawMessage, error) {
	return func(context.Context, provider.Request) (json.RawMessage, error) {
		return nil, provider.Errorf(code, "mock %s", code)
	}
}

func newManager(t *testing.T, ps ...*mockProvider) (*Manager, context.CancelFunc) {
	t.Helper()
	byName := map[string]*mockProvider{}
	for _, p := range ps {
		byName[p.name] = p
	}
	m := New(func(name string) provider.Provider {
		if p, ok := byName[name]; ok {
			return p
		}
		return nil
	}, 8, 2*time.Second, 24*time.Hour)
	ctx, cancel := context.WithCancel(context.Background())
	go m.Run(ctx)
	t.Cleanup(cancel)
	return m, cancel
}

func sub(key string, order ...string) Submission {
	return Submission{IdempotencyKey: key, Template: "auto", Transcript: "안녕", Order: order}
}

func wait(t *testing.T, m *Manager, id string) View {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		v, _ := m.Get(id)
		if v.Status == StatusDone || v.Status == StatusFailed {
			return v
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("job %s did not finish", id)
	return View{}
}

func TestFallbackToNextProvider(t *testing.T) {
	agy := &mockProvider{name: "agy", fn: fail(provider.CodeAuthExpired)}
	claude := &mockProvider{name: "claude", fn: ok}
	codex := &mockProvider{name: "codex", fn: ok}
	m, _ := newManager(t, agy, claude, codex)
	v, existing, err := m.Submit(sub("k1", "agy", "claude", "codex"))
	if err != nil || existing || v.Status != StatusQueued {
		t.Fatalf("submit: %+v %v %v", v, existing, err)
	}
	v = wait(t, m, v.JobID)
	if v.Status != StatusDone || v.ProviderUsed != "claude" {
		t.Fatalf("got %+v", v)
	}
	if codex.calls.Load() != 0 {
		t.Error("codex should not run after claude succeeded")
	}
	if len(v.Attempts) != 2 || v.Attempts[0].ErrorCode != provider.CodeAuthExpired {
		t.Errorf("attempts = %+v", v.Attempts)
	}
	if !strings.Contains(string(v.Result), `"memo_details"`) {
		t.Errorf("result = %s", v.Result)
	}
}

func TestInvalidOutputFallsBack(t *testing.T) {
	agy := &mockProvider{name: "agy", fn: func(context.Context, provider.Request) (json.RawMessage, error) {
		return json.RawMessage(`{"title":"x"}`), nil
	}}
	codex := &mockProvider{name: "codex", fn: ok}
	m, _ := newManager(t, agy, codex)
	v, _, _ := m.Submit(sub("k", "agy", "codex"))
	v = wait(t, m, v.JobID)
	if v.Status != StatusDone || v.ProviderUsed != "codex" || v.Attempts[0].ErrorCode != provider.CodeInvalidOutput {
		t.Fatalf("got %+v", v)
	}
}

func TestAllFail(t *testing.T) {
	agy := &mockProvider{name: "agy", fn: fail(provider.CodeRateLimited)}
	claude := &mockProvider{name: "claude", fn: fail(provider.CodeAuthExpired)}
	m, _ := newManager(t, agy, claude)
	v, _, _ := m.Submit(sub("k", "agy", "claude"))
	v = wait(t, m, v.JobID)
	if v.Status != StatusFailed || v.ErrorCode != provider.CodeRateLimited || string(v.Result) != "null" {
		t.Fatalf("got %+v", v)
	}
	if !strings.Contains(v.ErrorMessage, "agy:") || !strings.Contains(v.ErrorMessage, "claude:") {
		t.Errorf("error message should list every attempt: %s", v.ErrorMessage)
	}
}

func TestAllFailReportsTemporaryCode(t *testing.T) {
	cases := []struct{ first, second, want string }{
		{provider.CodeAuthExpired, provider.CodeRateLimited, provider.CodeRateLimited},
		{provider.CodeInvalidOutput, provider.CodeTimeout, provider.CodeTimeout},
		{provider.CodeTimeout, provider.CodeRateLimited, provider.CodeTimeout},
		{provider.CodeAuthExpired, provider.CodeInvalidOutput, provider.CodeAuthExpired},
	}
	for _, c := range cases {
		m, _ := newManager(t, &mockProvider{name: "agy", fn: fail(c.first)}, &mockProvider{name: "claude", fn: fail(c.second)})
		v, _, _ := m.Submit(sub("k", "agy", "claude"))
		v = wait(t, m, v.JobID)
		if v.Status != StatusFailed || v.ErrorCode != c.want || v.Attempts[0].ErrorCode != c.first || v.Attempts[1].ErrorCode != c.second {
			t.Errorf("%+v: got %+v", c, v)
		}
	}
}

func TestTimeoutCode(t *testing.T) {
	slow := &mockProvider{name: "agy", fn: func(ctx context.Context, _ provider.Request) (json.RawMessage, error) {
		<-ctx.Done()
		return nil, provider.Errorf(provider.CodeTimeout, "slow")
	}}
	m, _ := newManager(t, slow)
	m.timeout = 50 * time.Millisecond
	v, _, _ := m.Submit(sub("k", "agy"))
	v = wait(t, m, v.JobID)
	if v.ErrorCode != provider.CodeTimeout {
		t.Fatalf("got %+v", v)
	}
}

func TestIdempotency(t *testing.T) {
	release := make(chan struct{})
	p := &mockProvider{name: "agy", fn: func(ctx context.Context, r provider.Request) (json.RawMessage, error) {
		<-release
		return ok(ctx, r)
	}}
	m, _ := newManager(t, p)
	v1, ex1, _ := m.Submit(sub("same", "agy"))
	v2, ex2, _ := m.Submit(sub("same", "agy"))
	if ex1 || !ex2 || v1.JobID != v2.JobID {
		t.Fatalf("in-flight duplicate should return the same job: %v %v %s %s", ex1, ex2, v1.JobID, v2.JobID)
	}
	close(release)
	wait(t, m, v1.JobID)
	v3, ex3, _ := m.Submit(sub("same", "agy"))
	if !ex3 || v3.Status != StatusDone || v3.JobID != v1.JobID || v3.Result == nil {
		t.Fatalf("done duplicate should return cached result: %+v", v3)
	}
	if p.calls.Load() != 1 {
		t.Errorf("provider ran %d times, want 1", p.calls.Load())
	}
}

func TestIdempotencyScopedByTemplate(t *testing.T) {
	p := &mockProvider{name: "agy", fn: ok}
	m, _ := newManager(t, p)
	a := Submission{IdempotencyKey: "k", Template: "memo", Transcript: "x", Order: []string{"agy"}}
	v1, _, _ := m.Submit(a)
	wait(t, m, v1.JobID)
	a.Template = "auto"
	v2, existing, _ := m.Submit(a)
	if existing || v2.JobID == v1.JobID {
		t.Error("different template must not hit the cache")
	}
}

func TestFailedKeyIsRetried(t *testing.T) {
	var n atomic.Int32
	p := &mockProvider{name: "agy", fn: func(ctx context.Context, r provider.Request) (json.RawMessage, error) {
		if n.Add(1) == 1 {
			return nil, provider.Errorf(provider.CodeAuthExpired, "login")
		}
		return ok(ctx, r)
	}}
	m, _ := newManager(t, p)
	v1, _, _ := m.Submit(sub("k", "agy"))
	wait(t, m, v1.JobID)
	v2, existing, _ := m.Submit(sub("k", "agy"))
	if existing || v2.JobID == v1.JobID {
		t.Fatal("a failed key must be re-enqueued as a new job")
	}
	if v := wait(t, m, v2.JobID); v.Status != StatusDone {
		t.Fatalf("retry: %+v", v)
	}
}

func TestTTLExpiry(t *testing.T) {
	p := &mockProvider{name: "agy", fn: ok}
	m, _ := newManager(t, p)
	var mu sync.Mutex
	now := time.Now()
	m.mu.Lock()
	m.now = func() time.Time { mu.Lock(); defer mu.Unlock(); return now }
	m.mu.Unlock()
	v, _, _ := m.Submit(sub("k", "agy"))
	wait(t, m, v.JobID)
	mu.Lock()
	now = now.Add(25 * time.Hour)
	mu.Unlock()
	if _, found := m.Get(v.JobID); found {
		t.Error("job should expire after TTL")
	}
	v2, existing, _ := m.Submit(sub("k", "agy"))
	if existing || v2.JobID == v.JobID {
		t.Error("expired key should create a new job")
	}
}

func TestSingleWorkerConcurrency(t *testing.T) {
	var cur, max atomic.Int32
	p := &mockProvider{name: "agy", fn: func(ctx context.Context, r provider.Request) (json.RawMessage, error) {
		c := cur.Add(1)
		for {
			m := max.Load()
			if c <= m || max.CompareAndSwap(m, c) {
				break
			}
		}
		time.Sleep(20 * time.Millisecond)
		cur.Add(-1)
		return ok(ctx, r)
	}}
	m, _ := newManager(t, p)
	var ids []string
	for i := 0; i < 5; i++ {
		v, _, err := m.Submit(sub(string(rune('a'+i)), "agy"))
		if err != nil {
			t.Fatal(err)
		}
		ids = append(ids, v.JobID)
	}
	for _, id := range ids {
		wait(t, m, id)
	}
	if max.Load() != 1 {
		t.Errorf("max concurrent runs = %d, want 1", max.Load())
	}
}

func TestQueueFull(t *testing.T) {
	block := make(chan struct{})
	defer close(block)
	p := &mockProvider{name: "agy", fn: func(ctx context.Context, r provider.Request) (json.RawMessage, error) {
		<-block
		return ok(ctx, r)
	}}
	m := New(func(string) provider.Provider { return p }, 1, time.Second, time.Hour)
	// No worker running: the first job fills the 1-slot queue.
	if _, _, err := m.Submit(sub("a", "agy")); err != nil {
		t.Fatal(err)
	}
	if _, _, err := m.Submit(sub("b", "agy")); err != ErrQueueFull {
		t.Fatalf("want ErrQueueFull, got %v", err)
	}
}

func TestPromptClearedAfterRun(t *testing.T) {
	p := &mockProvider{name: "agy", fn: ok}
	m, _ := newManager(t, p)
	v, _, _ := m.Submit(Submission{IdempotencyKey: "k", Template: "memo", Transcript: "비밀 전사문", Order: []string{"agy"}})
	wait(t, m, v.JobID)
	m.mu.Lock()
	defer m.mu.Unlock()
	if j := m.jobs[v.JobID]; j.prompt != "" || j.schema != nil {
		t.Error("transcript prompt must be dropped from memory once the job finishes")
	}
}

func TestResolveOrder(t *testing.T) {
	cfg := config.Default()
	got, _ := ResolveOrder(cfg, "", nil)
	if strings.Join(got, ",") != "agy,claude,codex" {
		t.Errorf("default = %v", got)
	}
	got, _ = ResolveOrder(cfg, "codex", nil)
	if strings.Join(got, ",") != "codex,agy,claude" {
		t.Errorf("preferred first = %v", got)
	}
	got, _ = ResolveOrder(cfg, "claude", []string{"codex", "claude"})
	if strings.Join(got, ",") != "claude,codex" {
		t.Errorf("request order = %v", got)
	}
	pc := cfg.Providers["agy"]
	pc.Disabled = true
	cfg.Providers["agy"] = pc
	got, _ = ResolveOrder(cfg, "", nil)
	if strings.Join(got, ",") != "claude,codex" {
		t.Errorf("disabled skipped = %v", got)
	}
	if _, err := ResolveOrder(cfg, "gpt", nil); err == nil {
		t.Error("unknown provider must error")
	}
	if _, err := ResolveOrder(cfg, "", []string{"agy"}); err == nil {
		t.Error("only-disabled order must error")
	}
}

func TestErrorMessagesAreSanitized(t *testing.T) {
	const secret = "TRANSCRIPT-SECRET stderr dump"
	raw := func(code string) func(context.Context, provider.Request) (json.RawMessage, error) {
		return func(context.Context, provider.Request) (json.RawMessage, error) {
			return nil, &provider.Error{Code: code, Message: secret}
		}
	}
	agy := &mockProvider{name: "agy", fn: raw(provider.CodeRateLimited)}
	claude := &mockProvider{name: "claude", fn: func(context.Context, provider.Request) (json.RawMessage, error) {
		return json.RawMessage(`{"title":"` + secret + `"}`), nil // fails validation
	}}
	codex := &mockProvider{name: "codex", fn: func(context.Context, provider.Request) (json.RawMessage, error) {
		return nil, errors.New(secret) // not a *provider.Error
	}}
	m, _ := newManager(t, agy, claude, codex)
	v, _, _ := m.Submit(sub("k", "agy", "claude", "codex"))
	v = wait(t, m, v.JobID)
	b, _ := json.Marshal(v)
	if strings.Contains(string(b), "TRANSCRIPT-SECRET") {
		t.Fatalf("job view leaks provider output: %s", b)
	}
	want := []string{provider.MsgRateLimited, provider.MsgInvalidOutput, provider.MsgExecFailed}
	for i, a := range v.Attempts {
		if a.ErrorMessage != want[i] {
			t.Errorf("attempt %d message = %q, want %q", i, a.ErrorMessage, want[i])
		}
	}
	if v.ErrorMessage != "agy: provider rate limited | claude: invalid summary output | codex: provider execution failed" {
		t.Errorf("error_message = %q", v.ErrorMessage)
	}
}

func TestCacheEntryCap(t *testing.T) {
	p := &mockProvider{name: "agy", fn: ok}
	m, _ := newManager(t, p)
	var tick int64
	m.mu.Lock()
	m.maxCacheEntries = 3
	base := time.Now()
	m.now = func() time.Time { tick++; return base.Add(time.Duration(tick) * time.Second) }
	m.mu.Unlock()

	var ids []string
	for i := 0; i < 5; i++ {
		v, _, err := m.Submit(sub(fmt.Sprintf("key-%d", i), "agy"))
		if err != nil {
			t.Fatal(err)
		}
		wait(t, m, v.JobID)
		ids = append(ids, v.JobID)
	}
	m.mu.Lock()
	n, nk := len(m.jobs), len(m.byKey)
	m.mu.Unlock()
	if n != 3 || nk != 3 {
		t.Fatalf("cache holds %d jobs / %d keys, want 3", n, nk)
	}
	for i, id := range ids {
		_, found := m.Get(id)
		if found != (i >= 2) {
			t.Errorf("job %d present=%v; oldest jobs must be evicted first", i, found)
		}
	}
	// An evicted key is no longer answered from cache.
	v, existing, err := m.Submit(sub("key-0", "agy"))
	if err != nil || existing {
		t.Fatalf("evicted key must start a new job: %+v %v %v", v, existing, err)
	}
	wait(t, m, v.JobID)
}

func TestCacheCapKeepsPendingJobs(t *testing.T) {
	release := make(chan struct{})
	p := &mockProvider{name: "agy", fn: func(ctx context.Context, r provider.Request) (json.RawMessage, error) {
		<-release
		return json.RawMessage(memoJSON), nil
	}}
	m, _ := newManager(t, p)
	m.mu.Lock()
	m.maxCacheEntries = 1
	m.mu.Unlock()
	var ids []string
	for i := 0; i < 3; i++ {
		v, _, err := m.Submit(sub(fmt.Sprintf("p-%d", i), "agy"))
		if err != nil {
			t.Fatal(err)
		}
		ids = append(ids, v.JobID)
	}
	for _, id := range ids {
		if _, found := m.Get(id); !found {
			t.Errorf("queued/running job %s must not be evicted", id)
		}
	}
	close(release)
	wait(t, m, ids[2])
}

func TestIdempotencyScopedByMindmap(t *testing.T) {
	const withMM = `{"title":"t","type":"memo","summary":"s","keywords":["k"],"memo_details":{"cleaned_body":"b","ideas":[],"next_actions":[]},"mindmap":{"label":"루트","children":[{"label":"주제","t":"00:12","children":[]}]}}`
	var schemas []string
	p := &mockProvider{name: "agy", fn: func(_ context.Context, r provider.Request) (json.RawMessage, error) {
		schemas = append(schemas, string(r.Schema))
		return json.RawMessage(withMM), nil
	}}
	m, _ := newManager(t, p)
	a := Submission{IdempotencyKey: "k", Template: "memo", Transcript: "x", Order: []string{"agy"}}
	v1, _, _ := m.Submit(a)
	v1 = wait(t, m, v1.JobID)
	if strings.Contains(string(v1.Result), "mindmap") {
		t.Errorf("mindmap returned without include_mindmap: %s", v1.Result)
	}
	a.IncludeMindmap = true
	v2, existing, _ := m.Submit(a)
	if existing || v2.JobID == v1.JobID {
		t.Fatal("include_mindmap=true must not be answered from the mindmap-less cache entry")
	}
	v2 = wait(t, m, v2.JobID)
	if !strings.Contains(string(v2.Result), `"mindmap"`) {
		t.Errorf("mindmap missing: %s", v2.Result)
	}
	v3, existing, _ := m.Submit(a)
	if !existing || v3.JobID != v2.JobID {
		t.Error("same key + same options should hit the cache")
	}
	if len(schemas) != 2 || strings.Contains(schemas[0], "mindmap") || !strings.Contains(schemas[1], "mindmap") {
		t.Errorf("schemas: %v", schemas)
	}
	if cacheKey("k", "memo", false) == cacheKey("k", "memo", true) {
		t.Error("cacheKey must include includeMindmap")
	}
}

func TestCacheKeyV3(t *testing.T) {
	if cacheKeyFor("k", "memo", summary.Options{IncludeMindmap: true}) != cacheKey("k", "memo", true) {
		t.Error("without v0.3 inputs the key must equal the v0.2 key")
	}
	a := cacheKeyFor("k", "custom", summary.Options{Custom: &summary.CustomTemplate{Name: "a", Instructions: "x"}})
	b := cacheKeyFor("k", "custom", summary.Options{Custom: &summary.CustomTemplate{Name: "a", Instructions: "y"}})
	c := cacheKeyFor("k", "memo", summary.Options{Glossary: []summary.GlossaryTerm{{Term: "t"}}})
	d := cacheKeyFor("k", "memo", summary.Options{Language: "en"})
	if a == b || c == d || c == cacheKey("k", "memo", false) {
		t.Error("every v0.3 input must change the key")
	}
}

func TestAutoSpeakerCacheKeys(t *testing.T) {
	seen := map[string]bool{}
	for _, o := range []summary.Options{{}, {AutoIncludeInterview: true}, {SpeakerIDs: summary.DecodeSpeakers([]byte(`["a"]`))}, {SpeakerIDs: summary.DecodeSpeakers([]byte(`["b"]`))}, {Meta: summary.Meta{Counterparty: "김민수"}}} {
		k := cacheKeyFor("key", "auto", o)
		if seen[k] {
			t.Fatal("cache collision")
		}
		seen[k] = true
	}
}
