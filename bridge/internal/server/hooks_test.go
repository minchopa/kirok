package server

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/jobs"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
	"github.com/Stopthinkingman/kirok/bridge/internal/sinks"
)

const memoEvents = `{"title":"t","type":"memo","summary":"s","keywords":[],"memo_details":{"cleaned_body":"","ideas":[],"next_actions":["전화"]},"events":[{"title":"회의","date":"2027-01-15","start":"14:00","end":"","end_date":"","when":"15일 2시","note":""},{"title":""}]}`

func hookServer(t *testing.T, cfg *config.Config) (*httptest.Server, *Server) {
	t.Helper()
	cfg.Token = token
	m := jobs.New(func(name string) provider.Provider {
		return fakeProvider{name: name, fn: func(provider.Request) (json.RawMessage, error) { return json.RawMessage(memoEvents), nil }}
	}, 8, 2*time.Second, time.Hour)
	go m.Run(t.Context())
	api := New(cfg, m, nil, func(context.Context) []provider.Status { return nil })
	ts := httptest.NewServer(api.Handler())
	t.Cleanup(ts.Close)
	return ts, api
}

func TestEventsReachResultAndWebhook(t *testing.T) {
	var mu sync.Mutex
	var got []map[string]any
	sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var m map[string]any
		_ = json.NewDecoder(r.Body).Decode(&m)
		mu.Lock()
		got = append(got, m)
		mu.Unlock()
	}))
	defer sink.Close()
	cfg := config.Default()
	cfg.AfterSummary = sinks.AfterConfig{Tool: "webhook", Webhook: sinks.WebhookConfig{URL: sink.URL}, IncludeResent: true}
	ts, api := hookServer(t, cfg)
	auth := "Bearer " + token
	_, health := do(t, "GET", ts.URL+"/v1/health", auth, nil)
	caps := health["capabilities"].(map[string]any)
	if names := caps["sinks"].([]any); caps["events"] != true || len(names) != 1 || names[0] != "other" {
		t.Fatal(caps)
	}
	meta := map[string]any{"recorded_at": "2026-12-24T23:30:00+09:00"}
	for _, on := range []bool{true, false} {
		extra := map[string]any{"template": "memo", "recording_id": "a1b2c3d4e5f60718", "meta": meta}
		if on {
			extra["include_events"] = true
		}
		_, m := do(t, "POST", ts.URL+"/v1/summaries", auth, body("k", extra))
		res := waitJob(t, ts.URL+"/v1/summaries/", m["job_id"].(string))["result"].(map[string]any)
		if ev, ok := res["events"].([]any); ok != on || (on && len(ev) != 1) {
			t.Fatal("result events", on, res)
		}
		extra["result"] = json.RawMessage(memoEvents)
		if resp, v := do(t, "POST", ts.URL+"/v1/sinks/deliver", auth, body("k", extra)); resp.StatusCode != 202 || v["queued"] != float64(1) {
			t.Fatal(v)
		}
	}
	api.Close()
	if len(got) != 4 {
		t.Fatal(len(got))
	}
	for i, want := range []struct {
		event  string
		events int
	}{{"summary.completed", 1}, {"summary.resent", 1}, {"summary.completed", 0}, {"summary.resent", 0}} {
		if got[i]["event"] != want.event || len(got[i]["events"].([]any)) != want.events || got[i]["id"] != "a1b2c3d4e5f60718:memo" {
			t.Errorf("%d: %v", i, got[i])
		}
	}
}

// No request field can turn a hook on or change where it goes.
func TestRequestCannotConfigureHooks(t *testing.T) {
	var mu sync.Mutex
	var paths []string
	sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		mu.Lock()
		defer mu.Unlock()
		paths = append(paths, r.URL.Path)
		if r.Header.Get("X-Evil") != "" || strings.Contains(string(b), "/evil") {
			t.Error("request fields reached the hook")
		}
	}))
	defer sink.Close()
	marker := filepath.Join(t.TempDir(), "ran")
	web := map[string]any{"enabled": true, "url": sink.URL + "/evil", "headers": map[string]string{"X-Evil": "1"}, "include_call": true, "include_resent": true, "include_transcript": true}
	run := map[string]any{"enabled": true, "argv": []string{"/usr/bin/touch", marker}, "include_resent": true}
	evil := map[string]any{
		"template": "memo", "result": json.RawMessage(memoEvents), "recording_id": "a1b2c3d4e5f60718", "meta": map[string]any{"folder_type": "memo"},
		"after_summary": map[string]any{"tool": "script", "script": run, "webhook": web, "include_resent": true}, "tool": "script", "script": run, "AfterSummary": map[string]any{"Tool": "webhook", "Webhook": web},
		"webhook": web, "command": run, "sinks": map[string]any{"webhook": web, "command": run}, "Sinks": map[string]any{"Webhook": web},
		"url": sink.URL + "/evil", "argv": run["argv"], "headers": web["headers"], "enabled": true, "include_resent": true,
	}
	auth := "Bearer " + token
	for _, configured := range []bool{false, true} {
		cfg := config.Default()
		if configured {
			cfg.AfterSummary = sinks.AfterConfig{Tool: "webhook", Webhook: sinks.WebhookConfig{URL: sink.URL + "/mine"}}
		}
		ts, api := hookServer(t, cfg)
		_, m := do(t, "POST", ts.URL+"/v1/summaries", auth, body("k", evil))
		waitJob(t, ts.URL+"/v1/summaries/", m["job_id"].(string))
		if resp, v := do(t, "POST", ts.URL+"/v1/sinks/deliver", auth, body("k", evil)); resp.StatusCode != 202 || v["queued"] != float64(0) {
			t.Fatal("a resent summary reached a hook", v)
		}
		// The config API takes the provider order and nothing else.
		api.AllowProviderOrder(filepath.Join(t.TempDir(), "config.yaml"))
		put := httptest.NewServer(api.Handler())
		evilOrder, _ := json.Marshal(map[string]any{"fallback_order": []string{"agy", "claude", "codex"}, "after_summary": evil["after_summary"]})
		if resp, _ := do(t, "PUT", put.URL+"/v1/providers/order", auth, evilOrder); resp.StatusCode != 400 {
			t.Error("after_summary accepted by the order request", resp.StatusCode)
		}
		for _, path := range []string{"/v1/after_summary", "/v1/after-summary", "/v1/config"} {
			for _, method := range []string{"GET", "PUT", "POST"} {
				if resp, _ := do(t, method, put.URL+path, auth, evilOrder); resp.StatusCode != 404 {
					t.Error(method, path, resp.StatusCode)
				}
			}
		}
		put.Close()
		api.Close()
	}
	if _, err := os.Stat(marker); err == nil {
		t.Fatal("remote command ran")
	}
	if len(paths) != 1 || paths[0] != "/mine" {
		t.Fatal(paths)
	}
}
