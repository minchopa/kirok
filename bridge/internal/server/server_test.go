package server

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/ask"
	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/jobs"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

const token = "test-token-abcdefghijklmnopqrstuvwxyz"

const callJSON = `{"title":"t","type":"call","summary":"s","keywords":[],"call_details":{"counterparty":"","purpose":"","commitments":[],"my_todos":[],"their_todos":[]},"meeting_details":null,"lecture_details":null,"memo_details":null}`

type fakeProvider struct {
	name string
	fn   func(provider.Request) (json.RawMessage, error)
}

func (f fakeProvider) Name() string { return f.name }
func (f fakeProvider) Run(_ context.Context, r provider.Request) (json.RawMessage, error) {
	return f.fn(r)
}

func newTestServer(t *testing.T, fn func(name string, r provider.Request) (json.RawMessage, error)) *httptest.Server {
	t.Helper()
	cfg := config.Default()
	cfg.Token = token
	m := jobs.New(func(name string) provider.Provider {
		return fakeProvider{name: name, fn: func(r provider.Request) (json.RawMessage, error) { return fn(name, r) }}
	}, 8, 2*time.Second, time.Hour)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	go m.Run(ctx)
	health := func(context.Context) []provider.Status {
		return []provider.Status{
			{Name: "agy", Installed: true, BinaryPath: "/x/agy", Version: "1.0"},
			{Name: "claude", Installed: false},
			{Name: "codex", Installed: true, BinaryPath: "/x/codex", Version: "2.0"},
		}
	}
	a := ask.New(func(name string) provider.Provider {
		return fakeProvider{name: name, fn: func(r provider.Request) (json.RawMessage, error) { return fn(name, r) }}
	}, 2*time.Second)
	ts := httptest.NewServer(New(cfg, m, a, health).Handler())
	t.Cleanup(ts.Close)
	return ts
}

func do(t *testing.T, method, url, auth string, body []byte) (*http.Response, map[string]any) {
	t.Helper()
	req, _ := http.NewRequest(method, url, bytes.NewReader(body))
	if auth != "" {
		req.Header.Set("Authorization", auth)
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var m map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&m)
	return resp, m
}

func body(key string, extra map[string]any) []byte {
	m := map[string]any{
		"idempotency_key": key,
		"template":        "call",
		"transcript":      "화자1: 내일 3시에 갈게요.",
		"meta":            map[string]any{"title_hint": "택배", "folder_type": "Call", "duration_sec": 42, "recorded_at": "2026-12-13T10:00:00+09:00", "speakers": []string{"나", "기사님"}},
	}
	for k, v := range extra {
		m[k] = v
	}
	b, _ := json.Marshal(m)
	return b
}

func TestAuthRequired(t *testing.T) {
	ts := newTestServer(t, func(string, provider.Request) (json.RawMessage, error) { return json.RawMessage(callJSON), nil })
	for _, auth := range []string{"", "Bearer wrong", "Bearer " + token + "x", "Basic " + token, token} {
		for _, c := range []struct{ m, p string }{{"GET", "/v1/health"}, {"POST", "/v1/summaries"}, {"GET", "/v1/summaries/job_x"}, {"POST", "/v1/ask"}} {
			resp, m := do(t, c.m, ts.URL+c.p, auth, body("k", nil))
			if resp.StatusCode != http.StatusUnauthorized || m["error_code"] != "unauthorized" {
				t.Errorf("%s %s auth=%q: status %d", c.m, c.p, auth, resp.StatusCode)
			}
		}
	}
	resp, _ := do(t, "GET", ts.URL+"/v1/health", "bearer "+token, nil)
	if resp.StatusCode != http.StatusOK {
		t.Errorf("case-insensitive scheme should be accepted, got %d", resp.StatusCode)
	}
	resp, m := do(t, "GET", ts.URL+"/healthz", "", nil)
	if resp.StatusCode != http.StatusOK || len(m) != 1 {
		t.Errorf("healthz should be open and minimal: %d %v", resp.StatusCode, m)
	}
}

func TestUnpairedRejectsAll(t *testing.T) {
	cfg := config.Default() // no token
	m := jobs.New(func(string) provider.Provider { return nil }, 1, time.Second, time.Hour)
	ts := httptest.NewServer(New(cfg, m, nil, nil).Handler())
	defer ts.Close()
	resp, _ := do(t, "GET", ts.URL+"/v1/health", "Bearer ", nil)
	if resp.StatusCode != http.StatusUnauthorized {
		t.Errorf("empty configured token must never authorize, got %d", resp.StatusCode)
	}
}

func TestHealth(t *testing.T) {
	ts := newTestServer(t, nil)
	resp, m := do(t, "GET", ts.URL+"/v1/health", "Bearer "+token, nil)
	if resp.StatusCode != 200 {
		t.Fatal(resp.StatusCode)
	}
	ps := m["providers"].(map[string]any)
	agy := ps["agy"].(map[string]any)
	if agy["installed"] != true || agy["binary_path"] != "/x/agy" || agy["version"] != "1.0" {
		t.Errorf("agy = %v", agy)
	}
	if ps["claude"].(map[string]any)["installed"] != false {
		t.Error("claude should be not installed")
	}
}

func TestSubmitPollAndIdempotency(t *testing.T) {
	var gotPrompt string
	ts := newTestServer(t, func(name string, r provider.Request) (json.RawMessage, error) {
		gotPrompt = r.Prompt
		if name == "agy" {
			return nil, provider.Errorf(provider.CodeRateLimited, "quota")
		}
		return json.RawMessage(callJSON), nil
	})
	auth := "Bearer " + token
	resp, m := do(t, "POST", ts.URL+"/v1/summaries", auth, body("idem-1", map[string]any{"provider": "agy", "fallback_order": []string{"agy", "claude"}}))
	if resp.StatusCode != http.StatusAccepted || m["status"] != "queued" {
		t.Fatalf("submit: %d %v", resp.StatusCode, m)
	}
	id := m["job_id"].(string)
	var v map[string]any
	for i := 0; i < 200; i++ {
		_, v = do(t, "GET", ts.URL+"/v1/summaries/"+id, auth, nil)
		if v["status"] == "done" || v["status"] == "failed" {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if v["status"] != "done" || v["provider_used"] != "claude" {
		t.Fatalf("poll: %v", v)
	}
	if v["result"].(map[string]any)["type"] != "call" {
		t.Errorf("result: %v", v["result"])
	}
	if !strings.Contains(gotPrompt, "<transcript>") || !strings.Contains(gotPrompt, "내일 3시에 갈게요") {
		t.Error("prompt should wrap the transcript")
	}

	resp, m = do(t, "POST", ts.URL+"/v1/summaries", auth, body("idem-1", nil))
	if resp.StatusCode != http.StatusOK || m["job_id"] != id || m["status"] != "done" || m["result"] == nil {
		t.Fatalf("idempotent replay: %d %v", resp.StatusCode, m)
	}
	resp, m = do(t, "POST", ts.URL+"/v1/summaries", auth, body("idem-1", map[string]any{"template": "memo"}))
	if resp.StatusCode != http.StatusAccepted || m["job_id"] == id {
		t.Fatalf("same key with a different template must be a new job: %d %v", resp.StatusCode, m)
	}

	resp, _ = do(t, "GET", ts.URL+"/v1/summaries/job_nope", auth, nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Errorf("unknown job: %d", resp.StatusCode)
	}
}

func TestJobViewAlwaysHasAllFields(t *testing.T) {
	block := make(chan struct{})
	t.Cleanup(func() { close(block) })
	ts := newTestServer(t, func(string, provider.Request) (json.RawMessage, error) {
		<-block
		return json.RawMessage(callJSON), nil
	})
	auth := "Bearer " + token
	_, m := do(t, "POST", ts.URL+"/v1/summaries", auth, body("fields", nil))
	_, v := do(t, "GET", ts.URL+"/v1/summaries/"+m["job_id"].(string), auth, nil)
	for _, k := range []string{"job_id", "status", "provider_used", "error_code", "error_message", "result", "attempts"} {
		if _, ok := v[k]; !ok {
			t.Errorf("field %s missing from %v", k, v)
		}
	}
	if v["result"] != nil || v["error_code"] != "" {
		t.Errorf("pending job: result should be null and error_code empty: %v", v)
	}
}

func TestFailedJobReportsErrorCode(t *testing.T) {
	ts := newTestServer(t, func(string, provider.Request) (json.RawMessage, error) {
		return nil, provider.Errorf(provider.CodeAuthExpired, "please log in")
	})
	auth := "Bearer " + token
	_, m := do(t, "POST", ts.URL+"/v1/summaries", auth, body("f", map[string]any{"fallback_order": []string{"claude"}}))
	id := m["job_id"].(string)
	var v map[string]any
	for i := 0; i < 200; i++ {
		_, v = do(t, "GET", ts.URL+"/v1/summaries/"+id, auth, nil)
		if v["status"] == "failed" {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if v["status"] != "failed" || v["error_code"] != "auth_expired" || v["error_message"] == "" {
		t.Fatalf("got %v", v)
	}
}

func TestBodyLimitAndValidation(t *testing.T) {
	ts := newTestServer(t, func(string, provider.Request) (json.RawMessage, error) { return json.RawMessage(callJSON), nil })
	auth := "Bearer " + token
	huge := body("big", map[string]any{"transcript": strings.Repeat("가", (2<<20)/3+10)})
	if len(huge) <= MaxBodyBytes {
		t.Fatal("test body not large enough")
	}
	resp, m := do(t, "POST", ts.URL+"/v1/summaries", auth, huge)
	if resp.StatusCode != http.StatusRequestEntityTooLarge || m["error_code"] != "body_too_large" {
		t.Errorf("oversized body: %d %v", resp.StatusCode, m)
	}
	cases := map[string][]byte{
		"bad json":         []byte(`{`),
		"no key":           body("", nil),
		"bad template":     body("k", map[string]any{"template": "poem"}),
		"empty transcript": body("k", map[string]any{"transcript": "  "}),
		"bad provider":     body("k", map[string]any{"provider": "gpt"}),
		"bad order":        body("k", map[string]any{"fallback_order": []string{"agy", "llama"}}),
	}
	for name, b := range cases {
		resp, m := do(t, "POST", ts.URL+"/v1/summaries", auth, b)
		if resp.StatusCode != http.StatusBadRequest || m["error_code"] != "bad_request" {
			t.Errorf("%s: %d %v", name, resp.StatusCode, m)
		}
	}
	resp, _ = do(t, "POST", ts.URL+"/v1/summaries", auth, body("ok", map[string]any{"template": ""}))
	if resp.StatusCode != http.StatusAccepted {
		t.Errorf("empty template should default to auto, got %d", resp.StatusCode)
	}
	resp, _ = do(t, "POST", ts.URL+"/v1/summaries", auth, body("fwd", map[string]any{"app_version": "1.2.0"}))
	if resp.StatusCode != http.StatusAccepted {
		t.Errorf("unknown fields must be ignored for forward compatibility, got %d", resp.StatusCode)
	}
}

func TestFailedJobResponseHasNoRawProviderOutput(t *testing.T) {
	const marker = "RAW-STDERR-TRANSCRIPT-MARKER"
	ts := newTestServer(t, func(string, provider.Request) (json.RawMessage, error) {
		return nil, &provider.Error{Code: provider.CodeRateLimited, Message: marker}
	})
	auth := "Bearer " + token
	_, m := do(t, "POST", ts.URL+"/v1/summaries", auth, body("leak", map[string]any{"fallback_order": []string{"claude"}}))
	id := m["job_id"].(string)
	var raw []byte
	for i := 0; i < 200; i++ {
		req, _ := http.NewRequest("GET", ts.URL+"/v1/summaries/"+id, nil)
		req.Header.Set("Authorization", auth)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		buf := new(bytes.Buffer)
		buf.ReadFrom(resp.Body)
		resp.Body.Close()
		raw = buf.Bytes()
		if strings.Contains(string(raw), `"status":"failed"`) {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if !strings.Contains(string(raw), `"status":"failed"`) {
		t.Fatalf("job did not fail: %s", raw)
	}
	if strings.Contains(string(raw), marker) {
		t.Fatalf("HTTP response leaks raw provider output: %s", raw)
	}
	if !strings.Contains(string(raw), `"error_message":"claude: provider rate limited"`) || !strings.Contains(string(raw), `"error_message":"provider rate limited"`) {
		t.Errorf("want fixed messages in response: %s", raw)
	}
}

func TestSinkDeliveryIsolation(t *testing.T) {
	var calls atomic.Int32
	sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		w.WriteHeader(400)
	}))
	defer sink.Close()
	cfg := config.Default()
	cfg.Token = token
	cfg.Sinks.Hindsight.URL = sink.URL
	cfg.Sinks.Hindsight.Enabled = true
	on := true
	cfg.Sinks.Hindsight.IncludeCall = &on
	m := jobs.New(func(name string) provider.Provider {
		return fakeProvider{name: name, fn: func(provider.Request) (json.RawMessage, error) { return json.RawMessage(callJSON), nil }}
	}, 8, time.Second, time.Hour)
	go m.Run(t.Context())
	api := New(cfg, m, nil, func(context.Context) []provider.Status { return nil })
	ts := httptest.NewServer(api.Handler())
	defer ts.Close()
	auth := "Bearer " + token
	_, health := do(t, "GET", ts.URL+"/v1/health", auth, nil)
	if names := health["capabilities"].(map[string]any)["sinks"].([]any); len(names) != 1 || names[0] != "hindsight" {
		t.Fatal(names)
	}
	for _, key := range []string{"skip", "save", "save"} {
		_, view := do(t, "POST", ts.URL+"/v1/summaries", auth, body(key, map[string]any{"no_sink": key == "skip"}))
		id := view["job_id"].(string)
		for i := 0; i < 200; i++ {
			v, _ := m.Get(id)
			if v.Status == "done" {
				break
			}
			time.Sleep(time.Millisecond)
		}
		if v, _ := m.Get(id); v.Status != "done" || len(v.Result) == 0 {
			t.Fatal("summary affected")
		}
	}
	for _, skip := range []bool{true, false} {
		resp, v := do(t, "POST", ts.URL+"/v1/sinks/deliver", auth, body("manual", map[string]any{"result": json.RawMessage(callJSON), "no_sink": skip}))
		if resp.StatusCode != 202 || v["queued"] != map[bool]float64{true: 0, false: 1}[skip] {
			t.Fatal(v)
		}
	}
	api.Close()
	if calls.Load() != 2 {
		t.Fatalf("deliveries %d", calls.Load())
	}
}

func TestAutoCallFolderDelivery(t *testing.T) {
	for _, include := range []bool{false, true} {
		var calls atomic.Int32
		sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { calls.Add(1); w.WriteHeader(200) }))
		cfg := config.Default()
		cfg.Token = "tok-123"
		cfg.Sinks.Hindsight.URL = sink.URL
		cfg.Sinks.Hindsight.Enabled = true
		inc := include
		cfg.Sinks.Hindsight.IncludeCall = &inc
		api := New(cfg, nil, nil, func(context.Context) []provider.Status { return nil })
		ts := httptest.NewServer(api.Handler())
		auth := "Bearer " + cfg.Token
		_, health := do(t, "GET", ts.URL+"/v1/health", auth, nil)
		caps := health["capabilities"].(map[string]any)
		if caps["auto_interview"] != true || caps["speaker_labels"] != true {
			t.Fatal(caps)
		}
		for _, typ := range []string{"meeting", "interview"} {
			result, _ := json.Marshal(map[string]any{"type": typ, "title": "test", "summary": "test", "keywords": []string{}, typ + "_details": map[string]any{}})
			data := body(typ, map[string]any{"template": "auto", "result": json.RawMessage(result)})
			var req submitRequest
			if err := json.Unmarshal(data, &req); err != nil {
				t.Fatal(err)
			}
			api.onDone(req)("test", result)
			resp, v := do(t, "POST", ts.URL+"/v1/sinks/deliver", auth, data)
			if resp.StatusCode != 202 || v["queued"] != map[bool]float64{false: 0, true: 1}[include] {
				t.Fatal(v)
			}
		}
		ts.Close()
		api.Close()
		sink.Close()
		if calls.Load() != map[bool]int32{false: 0, true: 4}[include] {
			t.Fatal(include, calls.Load())
		}
	}
}

// Red-team P1: a per-recording opt-out (no_sink) keeps a call away from every sink, even
// sinks that explicitly include calls, on both the job completion and manual deliver paths.
func TestNoSinkCallReachesNoSink(t *testing.T) {
	var hits atomic.Int32
	sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { hits.Add(1) }))
	defer sink.Close()
	cfg := config.Default()
	cfg.Token = token
	on := true
	cfg.Sinks.Markdown.Enabled = true
	cfg.Sinks.Markdown.Dir = t.TempDir()
	cfg.Sinks.Markdown.IncludeCall = &on
	cfg.Sinks.Hindsight.Enabled = true
	cfg.Sinks.Hindsight.URL = sink.URL
	cfg.Sinks.Hindsight.IncludeCall = &on
	api := New(cfg, nil, nil, func(context.Context) []provider.Status { return nil })
	ts := httptest.NewServer(api.Handler())
	defer ts.Close()
	auth := "Bearer " + token
	meta := map[string]any{"folder_type": "call"}
	skip := body("skip", map[string]any{"no_sink": true, "meta": meta, "result": json.RawMessage(callJSON)})
	var req submitRequest
	if err := json.Unmarshal(skip, &req); err != nil {
		t.Fatal(err)
	}
	if done := api.onDone(req); done != nil {
		done("test", json.RawMessage(callJSON))
		t.Fatal("no_sink job still has a sink callback")
	}
	if resp, v := do(t, "POST", ts.URL+"/v1/sinks/deliver", auth, skip); resp.StatusCode != 202 || v["queued"] != float64(0) {
		t.Fatal(v)
	}
	// Control: the same call without no_sink reaches both explicit-true sinks.
	if resp, v := do(t, "POST", ts.URL+"/v1/sinks/deliver", auth, body("keep", map[string]any{"meta": meta, "result": json.RawMessage(callJSON)})); resp.StatusCode != 202 || v["queued"] != float64(2) {
		t.Fatal(v)
	}
	api.Close()
	if entries, _ := os.ReadDir(cfg.Sinks.Markdown.Dir); len(entries) != 1 || hits.Load() != 1 {
		t.Fatalf("markdown %d hindsight %d, want only the control delivery", len(entries), hits.Load())
	}
}
