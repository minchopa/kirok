package server

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/jobs"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

func TestHourlyLimitReturns429WithRetryAfter(t *testing.T) {
	cfg := config.Default()
	cfg.Token = token
	cfg.Summary.MaxJobsPerHour = 1
	m := jobs.New(func(name string) provider.Provider {
		return fakeProvider{name: name, fn: func(provider.Request) (json.RawMessage, error) { return json.RawMessage(callJSON), nil }}
	}, 8, time.Second, time.Hour)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go m.Run(ctx)
	api := New(cfg, m, nil, func(context.Context) []provider.Status { return nil })
	ts := httptest.NewServer(api.Handler())
	defer ts.Close()
	defer api.Close()
	auth := "Bearer " + token
	resp, _ := do(t, "POST", ts.URL+"/v1/summaries", auth, body("first", nil))
	if resp.StatusCode != http.StatusAccepted {
		t.Fatalf("first: %d", resp.StatusCode)
	}
	resp, v := do(t, "POST", ts.URL+"/v1/summaries", auth, body("second", nil))
	if resp.StatusCode != http.StatusTooManyRequests || v["error_code"] != "rate_limited" {
		t.Fatalf("second: %d %v", resp.StatusCode, v)
	}
	ra, err := strconv.Atoi(resp.Header.Get("Retry-After"))
	if err != nil || ra < 1 || ra > 3600 {
		t.Fatalf("Retry-After: %q", resp.Header.Get("Retry-After"))
	}
}

func TestHealthDecoratesProviderRuntimeFields(t *testing.T) {
	provider.ResetRuntime()
	t.Cleanup(provider.ResetRuntime)
	provider.RecordSuccess("claude")
	provider.RecordError("codex", provider.MsgExecFailed)
	cfg := config.Default()
	cfg.Token = token
	api := New(cfg, nil, nil, func(context.Context) []provider.Status {
		return []provider.Status{
			{Name: "claude", Installed: true, BinaryPath: "/x", Version: "1"},
			{Name: "codex", Installed: true, BinaryPath: "/x", Version: "1"},
		}
	})
	defer api.Close()
	ts := httptest.NewServer(api.Handler())
	defer ts.Close()
	_, v := do(t, "GET", ts.URL+"/v1/health", "Bearer "+token, nil)
	provs := v["providers"].(map[string]any)
	claude := provs["claude"].(map[string]any)
	if claude["last_ok_at"] == nil || claude["last_ok_at"] == "" {
		t.Fatalf("claude last_ok_at missing: %v", claude)
	}
	codex := provs["codex"].(map[string]any)
	if codex["last_error"] != provider.MsgExecFailed {
		t.Fatalf("codex last_error missing: %v", codex)
	}
}
