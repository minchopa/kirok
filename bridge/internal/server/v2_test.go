package server

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/ask"
	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/jobs"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

const askOK = `{"answer":"금요일까지 견적서를 보내야 합니다.","citations":[{"t":"03:12","quote":"금요일까지 보내드릴게요"}],"follow_ups":["상대가 할 일은?"]}`

type ctxProvider struct {
	name string
	fn   func(ctx context.Context, r provider.Request) (json.RawMessage, error)
}

func (p ctxProvider) Name() string { return p.name }
func (p ctxProvider) Run(ctx context.Context, r provider.Request) (json.RawMessage, error) {
	return p.fn(ctx, r)
}

// newAskServer starts a server whose providers run fn. tune adjusts the
// executor; srvTune adjusts the http.Server (e.g. short timeouts) before
// it starts.
func newAskServer(t *testing.T, fn func(ctx context.Context, name string, r provider.Request) (json.RawMessage, error), tune func(*ask.Executor), srvTune func(*http.Server)) *httptest.Server {
	t.Helper()
	cfg := config.Default()
	cfg.Token = token
	factory := func(name string) provider.Provider {
		return ctxProvider{name: name, fn: func(ctx context.Context, r provider.Request) (json.RawMessage, error) { return fn(ctx, name, r) }}
	}
	m := jobs.New(factory, 8, 2*time.Second, time.Hour)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	go m.Run(ctx)
	a := ask.New(factory, 2*time.Second)
	a.BusyWait = 50 * time.Millisecond
	if tune != nil {
		tune(a)
	}
	health := func(context.Context) []provider.Status { return nil }
	ts := httptest.NewUnstartedServer(New(cfg, m, a, health).Handler())
	if srvTune != nil {
		srvTune(ts.Config)
	}
	ts.Start()
	t.Cleanup(ts.Close)
	return ts
}

func askBody(extra map[string]any) []byte {
	m := map[string]any{
		"question":   "내가 할 일만 정리해줘",
		"transcript": "[03:12] 나: 금요일까지 보내드릴게요",
		"summary":    "견적서 관련 통화",
		"history":    []map[string]string{{"role": "user", "text": "누구랑 통화했어?"}, {"role": "assistant", "text": "김팀장입니다."}},
		"meta":       map[string]any{"title_hint": "견적", "duration_sec": 751, "speakers": []string{"나", "김팀장"}},
	}
	for k, v := range extra {
		if v == nil {
			delete(m, k)
			continue
		}
		m[k] = v
	}
	b, _ := json.Marshal(m)
	return b
}

func TestHealthCapabilities(t *testing.T) {
	ts := newTestServer(t, nil)
	_, m := do(t, "GET", ts.URL+"/v1/health", "Bearer "+token, nil)
	if m["version"] != Version || Version != "0.10.0" {
		t.Errorf("version = %v", m["version"])
	}
	c, ok := m["capabilities"].(map[string]any)
	if !ok {
		t.Fatalf("capabilities missing: %v", m)
	}
	if c["ask"] != true || c["mindmap"] != true {
		t.Errorf("capabilities = %v", c)
	}
	var tpls []string
	for _, x := range c["templates"].([]any) {
		tpls = append(tpls, x.(string))
	}
	if strings.Join(tpls, ",") != "auto,call,meeting,lecture,memo,interview,brief,custom" {
		t.Errorf("templates = %v", tpls)
	}
	for _, k := range []string{"custom_template", "notes", "glossary", "evidence", "summary_language", "ask_multi", "polish"} {
		if c[k] != true {
			t.Errorf("v0.3 capability %s = %v", k, c[k])
		}
	}
	if lim, ok := c["limits"].(map[string]any); !ok || lim["notes"] != float64(50) || lim["sources"] != float64(40) {
		t.Errorf("limits = %v", c["limits"])
	}
	// Existing fields are untouched.
	if _, ok := m["providers"]; !ok || m["ok"] != true || m["fallback_order"] == nil {
		t.Errorf("v1 fields missing: %v", m)
	}
}

func TestAskDisabledWithoutExecutor(t *testing.T) {
	cfg := config.Default()
	cfg.Token = token
	m := jobs.New(func(string) provider.Provider { return nil }, 1, time.Second, time.Hour)
	ts := httptest.NewServer(New(cfg, m, nil, func(context.Context) []provider.Status { return nil }).Handler())
	defer ts.Close()
	_, h := do(t, "GET", ts.URL+"/v1/health", "Bearer "+token, nil)
	if h["capabilities"].(map[string]any)["ask"] != false {
		t.Error("ask must not be advertised without an executor")
	}
	resp, _ := do(t, "POST", ts.URL+"/v1/ask", "Bearer "+token, askBody(nil))
	if resp.StatusCode != http.StatusNotFound {
		t.Errorf("status %d", resp.StatusCode)
	}
}

func pollDone(t *testing.T, url, id string) map[string]any {
	t.Helper()
	var v map[string]any
	for i := 0; i < 300; i++ {
		_, v = do(t, "GET", url+"/v1/summaries/"+id, "Bearer "+token, nil)
		if v["status"] == "done" || v["status"] == "failed" {
			return v
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("job did not finish: %v", v)
	return nil
}

func TestSubmitIncludeMindmap(t *testing.T) {
	const withMM = `{"title":"t","type":"call","summary":"s","keywords":[],"call_details":{"counterparty":"","purpose":"","commitments":[],"my_todos":[],"their_todos":[]},"mindmap":{"label":"택배","children":[{"label":"배송 일정","t":"00:03","children":[{"label":"내일 3시","t":"","children":["기사님 방문"]}]}]}}`
	var mu sync.Mutex
	var schemas, prompts []string
	ts := newTestServer(t, func(_ string, r provider.Request) (json.RawMessage, error) {
		mu.Lock()
		schemas, prompts = append(schemas, string(r.Schema)), append(prompts, r.Prompt)
		mu.Unlock()
		return json.RawMessage(withMM), nil
	})
	auth := "Bearer " + token
	_, m := do(t, "POST", ts.URL+"/v1/summaries", auth, body("mm", nil))
	v := pollDone(t, ts.URL, m["job_id"].(string))
	if _, ok := v["result"].(map[string]any)["mindmap"]; ok {
		t.Error("v1 request must not get a mindmap")
	}
	resp, m := do(t, "POST", ts.URL+"/v1/summaries", auth, body("mm", map[string]any{"include_mindmap": true}))
	if resp.StatusCode != http.StatusAccepted {
		t.Fatalf("include_mindmap with a cached key must run a new job, got %d %v", resp.StatusCode, m)
	}
	v = pollDone(t, ts.URL, m["job_id"].(string))
	mm, ok := v["result"].(map[string]any)["mindmap"].(map[string]any)
	if !ok || mm["label"] != "택배" {
		t.Fatalf("mindmap missing: %v", v["result"])
	}
	mu.Lock()
	defer mu.Unlock()
	if strings.Contains(schemas[0], "mindmap") || !strings.Contains(schemas[1], "mindmap") || !strings.Contains(prompts[1], "mindmap:") {
		t.Error("schema/prompt must only carry mindmap when requested")
	}
}

func TestSubmitNewTemplates(t *testing.T) {
	const brief = `{"title":"t","type":"brief","summary":"s","keywords":[],"brief_details":{"one_liner":"한 줄","key_points":["a"],"action_items":[]}}`
	ts := newTestServer(t, func(string, provider.Request) (json.RawMessage, error) { return json.RawMessage(brief), nil })
	_, m := do(t, "POST", ts.URL+"/v1/summaries", "Bearer "+token, body("b", map[string]any{"template": "brief"}))
	v := pollDone(t, ts.URL, m["job_id"].(string))
	if v["status"] != "done" || v["result"].(map[string]any)["brief_details"] == nil {
		t.Fatalf("brief: %v", v)
	}
	resp, _ := do(t, "POST", ts.URL+"/v1/summaries", "Bearer "+token, body("i", map[string]any{"template": "interview"}))
	if resp.StatusCode != http.StatusAccepted {
		t.Errorf("interview template rejected: %d", resp.StatusCode)
	}
}

func TestAskSuccess(t *testing.T) {
	var got provider.Request
	ts := newAskServer(t, func(_ context.Context, name string, r provider.Request) (json.RawMessage, error) {
		got = r
		return json.RawMessage(askOK), nil
	}, nil, nil)
	resp, m := do(t, "POST", ts.URL+"/v1/ask", "Bearer "+token, askBody(map[string]any{"fallback_order": []string{"claude"}}))
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status %d %v", resp.StatusCode, m)
	}
	for _, k := range []string{"answer", "citations", "follow_ups", "provider_used", "elapsed_ms"} {
		if _, ok := m[k]; !ok {
			t.Errorf("missing %s in %v", k, m)
		}
	}
	if m["provider_used"] != "claude" || len(m["citations"].([]any)) != 1 {
		t.Errorf("resp = %v", m)
	}
	for _, want := range []string{"<question>\n내가 할 일만 정리해줘\n</question>", "<summary>\n견적서 관련 통화", "<history>\n", "김팀장입니다"} {
		if !strings.Contains(got.Prompt, want) {
			t.Errorf("prompt lacks %q", want)
		}
	}
	if !strings.Contains(string(got.Schema), "follow_ups") {
		t.Error("ask schema not passed to the provider")
	}
}

func TestAskValidation(t *testing.T) {
	ts := newAskServer(t, func(context.Context, string, provider.Request) (json.RawMessage, error) {
		return json.RawMessage(askOK), nil
	}, nil, nil)
	auth := "Bearer " + token
	cases := map[string][]byte{
		"bad json":         []byte(`{`),
		"no question":      askBody(map[string]any{"question": nil}),
		"long question":    askBody(map[string]any{"question": strings.Repeat("가", 1001)}),
		"empty transcript": askBody(map[string]any{"transcript": " "}),
		"bad role":         askBody(map[string]any{"history": []map[string]string{{"role": "system", "text": "x"}}}),
		"bad provider":     askBody(map[string]any{"provider": "gpt"}),
	}
	for name, b := range cases {
		resp, m := do(t, "POST", ts.URL+"/v1/ask", auth, b)
		if resp.StatusCode != http.StatusBadRequest || m["error_code"] != "bad_request" {
			t.Errorf("%s: %d %v", name, resp.StatusCode, m)
		}
	}
	huge := askBody(map[string]any{"transcript": strings.Repeat("가", (2<<20)/3+10)})
	resp, m := do(t, "POST", ts.URL+"/v1/ask", auth, huge)
	if resp.StatusCode != http.StatusRequestEntityTooLarge || m["error_code"] != "body_too_large" {
		t.Errorf("oversized: %d %v", resp.StatusCode, m)
	}
	var hist []map[string]string
	for i := 0; i < 10; i++ {
		hist = append(hist, map[string]string{"role": "user", "text": strings.Repeat("나", 3000)})
	}
	resp, _ = do(t, "POST", ts.URL+"/v1/ask", auth, askBody(map[string]any{"history": hist, "app_version": "2.0"}))
	if resp.StatusCode != http.StatusOK {
		t.Errorf("long history must be truncated, not rejected: %d", resp.StatusCode)
	}
}

func TestAskBusy(t *testing.T) {
	release := make(chan struct{})
	started := make(chan struct{}, 1)
	ts := newAskServer(t, func(ctx context.Context, _ string, _ provider.Request) (json.RawMessage, error) {
		started <- struct{}{}
		select {
		case <-release:
		case <-ctx.Done():
		}
		return json.RawMessage(askOK), nil
	}, nil, nil)
	first := make(chan int, 1)
	go func() {
		resp, _ := do(t, "POST", ts.URL+"/v1/ask", "Bearer "+token, askBody(nil))
		first <- resp.StatusCode
	}()
	<-started
	resp, m := do(t, "POST", ts.URL+"/v1/ask", "Bearer "+token, askBody(nil))
	if resp.StatusCode != http.StatusTooManyRequests || m["error_code"] != "busy" || resp.Header.Get("Retry-After") != "5" {
		t.Errorf("busy: %d %v Retry-After=%q", resp.StatusCode, m, resp.Header.Get("Retry-After"))
	}
	close(release)
	if c := <-first; c != http.StatusOK {
		t.Errorf("first request: %d", c)
	}
}

func TestAskTimeout(t *testing.T) {
	ts := newAskServer(t, func(ctx context.Context, _ string, _ provider.Request) (json.RawMessage, error) {
		<-ctx.Done()
		return nil, provider.Errorf(provider.CodeTimeout, "slow")
	}, func(a *ask.Executor) { a.PerProvider, a.Overall = 50*time.Millisecond, 80*time.Millisecond }, nil)
	resp, m := do(t, "POST", ts.URL+"/v1/ask", "Bearer "+token, askBody(nil))
	if resp.StatusCode != http.StatusGatewayTimeout || m["error_code"] != "timeout" {
		t.Errorf("timeout: %d %v", resp.StatusCode, m)
	}
}

func TestAskProviderFailureIsSanitized(t *testing.T) {
	const marker = "RAW-STDERR-TRANSCRIPT-MARKER"
	ts := newAskServer(t, func(context.Context, string, provider.Request) (json.RawMessage, error) {
		return nil, &provider.Error{Code: provider.CodeAuthExpired, Message: marker}
	}, nil, nil)
	req, _ := http.NewRequest("POST", ts.URL+"/v1/ask", bytes.NewReader(askBody(map[string]any{"fallback_order": []string{"agy", "claude"}})))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	raw, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadGateway || strings.Contains(string(raw), marker) {
		t.Fatalf("%d %s", resp.StatusCode, raw)
	}
	var m map[string]string
	json.Unmarshal(raw, &m)
	if m["error_code"] != "auth_expired" || m["error_message"] != "agy: provider authentication expired | claude: provider authentication expired" {
		t.Errorf("got %v", m)
	}
}

// TestAskOutlivesServerTimeouts pins the per-handler deadline extension:
// with the server's Read/WriteTimeout shorter than the answer time, the
// answer must still arrive (and the request context must not be cancelled
// by the read deadline). Removing SetWriteDeadline in handleAsk makes
// this fail with EOF.
func TestAskOutlivesServerTimeouts(t *testing.T) {
	const serverTimeout = 200 * time.Millisecond
	ts := newAskServer(t, func(ctx context.Context, _ string, _ provider.Request) (json.RawMessage, error) {
		select {
		case <-time.After(3 * serverTimeout):
			return json.RawMessage(askOK), nil
		case <-ctx.Done():
			return nil, provider.Errorf(provider.CodeProviderUnavailable, "cancelled")
		}
	}, nil, func(s *http.Server) {
		s.ReadTimeout = serverTimeout
		s.WriteTimeout = serverTimeout
	})
	req, _ := http.NewRequest("POST", ts.URL+"/v1/ask", bytes.NewReader(askBody(map[string]any{"fallback_order": []string{"agy"}})))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("connection cut before the answer: %v", err)
	}
	defer resp.Body.Close()
	var m map[string]any
	if err := json.NewDecoder(resp.Body).Decode(&m); err != nil {
		t.Fatalf("body cut: %v", err)
	}
	if resp.StatusCode != http.StatusOK || m["answer"] == nil {
		t.Fatalf("status %d %v", resp.StatusCode, m)
	}
}

func TestAskTrailingBody(t *testing.T) {
	ts := newAskServer(t, func(context.Context, string, provider.Request) (json.RawMessage, error) {
		return json.RawMessage(askOK), nil
	}, nil, nil)
	valid := string(askBody(nil))
	for _, tc := range []struct {
		body   string
		status int
		code   string
	}{
		{valid + "}", 400, "bad_request"}, {valid + "]", 400, "bad_request"}, {valid + " {}", 400, "bad_request"}, {valid + " junk", 400, "bad_request"},
		{valid + strings.Repeat(" ", MaxBodyBytes), 413, "body_too_large"},
		{strings.Repeat(" ", MaxBodyBytes) + valid, 413, "body_too_large"},
		{valid + " \n", 200, ""},
	} {
		resp, m := do(t, "POST", ts.URL+"/v1/ask", "Bearer "+token, []byte(tc.body))
		if resp.StatusCode != tc.status || tc.code != "" && m["error_code"] != tc.code {
			t.Errorf("want %d got %d %v", tc.status, resp.StatusCode, m)
		}
	}
}

func TestAskBodyDeadline(t *testing.T) {
	for _, stall := range []bool{true, false} {
		t.Run(fmt.Sprintf("stall=%t", stall), func(t *testing.T) {
			const budget = 600 * time.Millisecond
			entered := make(chan struct{})
			release := make(chan struct{})
			var executor *ask.Executor
			remaining := make(chan time.Duration, 2)
			ts := newAskServer(t, func(ctx context.Context, name string, r provider.Request) (json.RawMessage, error) {
				if strings.Contains(r.Prompt, "lane-holder") {
					close(entered)
					<-release
					return json.RawMessage(askOK), nil
				}
				d, _ := ctx.Deadline()
				remaining <- time.Until(d)
				if name == "agy" {
					time.Sleep(50 * time.Millisecond)
					return nil, provider.Errorf(provider.CodeTimeout, "slow")
				}
				<-ctx.Done()
				return nil, ctx.Err()
			}, func(a *ask.Executor) { executor = a; a.Overall = budget; a.BusyWait = budget }, func(s *http.Server) { s.WriteTimeout = 50 * time.Millisecond; s.ReadTimeout = 50 * time.Millisecond })
			if !stall {
				go func() {
					_, _ = executor.Ask(context.Background(), ask.Request{Question: "lane-holder"}, []string{"agy"})
				}()
				<-entered
				time.AfterFunc(300*time.Millisecond, func() { close(release) })
			}
			conn, err := net.DialTimeout("tcp", ts.Listener.Addr().String(), time.Second)
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			conn.SetDeadline(time.Now().Add(2 * time.Second))
			body := askBody(map[string]any{"fallback_order": []string{"agy", "claude"}})
			fmt.Fprintf(conn, "POST /v1/ask HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer %s\r\nContent-Length: %d\r\n\r\n{", token, len(body))
			if !stall {
				time.Sleep(150 * time.Millisecond)
				conn.Write(body[1:])
			}
			resp, err := http.ReadResponse(bufio.NewReader(conn), nil)
			if err != nil {
				t.Fatal(err)
			}
			defer resp.Body.Close()
			var m map[string]any
			if err := json.NewDecoder(resp.Body).Decode(&m); err != nil || resp.StatusCode != 504 || m["error_code"] != "timeout" {
				t.Fatalf("%d %v %v", resp.StatusCode, m, err)
			}
			if !stall && (len(remaining) != 2 || <-remaining > 400*time.Millisecond) {
				t.Fatal("body and queue time must reduce fallback budget")
			}
		})
	}
}
