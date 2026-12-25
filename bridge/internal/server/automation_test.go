package server

import (
	"context"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

// levelServer runs a bridge whose tool is a shell script; "" = none.
func levelServer(t *testing.T, script string) (url, dir string) {
	t.Helper()
	if runtime.GOOS == "windows" {
		t.Skip("shell script")
	}
	dir = t.TempDir()
	cfg := config.Default()
	cfg.Token = token
	if script != "" {
		tool := filepath.Join(dir, "tool")
		if err := os.WriteFile(tool, []byte("#!/bin/sh\ncd '"+dir+"'\n"+script+"\n"), 0o700); err != nil {
			t.Fatal(err)
		}
		cfg.Automation.LevelCommand = []string{tool, "level"}
	}
	s := New(cfg, nil, nil, func(context.Context) []provider.Status { return nil })
	ts := httptest.NewServer(s.Handler())
	t.Cleanup(ts.Close)
	return ts.URL, dir
}

func TestAutomationLevel(t *testing.T) {
	url, dir := levelServer(t, `echo "$@" >> calls; [ -n "$2" ] && echo "$2" > saved
echo "{\"level\": $(cat saved 2>/dev/null || echo 2), \"other\": \"private text\"}"`)
	auth := "Bearer " + token
	if _, m := do(t, "GET", url+"/v1/health", auth, nil); m["capabilities"].(map[string]any)["automation_level"] != true {
		t.Error("not advertised")
	}
	if resp, m := do(t, "GET", url+"/v1/automation/level", auth, nil); resp.StatusCode != 200 || m["level"] != float64(2) || len(m) != 1 {
		t.Fatal(resp.StatusCode, m)
	}
	for _, n := range []string{"3", "1"} {
		if resp, m := do(t, "PUT", url+"/v1/automation/level", auth, []byte(`{"level":`+n+`}`)); resp.StatusCode != 200 || len(m) != 1 {
			t.Fatal(resp.StatusCode, m)
		}
	}
	if resp, m := do(t, "GET", url+"/v1/automation/level", auth, nil); resp.StatusCode != 200 || m["level"] != float64(1) {
		t.Fatal(resp.StatusCode, m)
	}
	before, _ := os.ReadFile(filepath.Join(dir, "calls"))
	for _, bad := range []string{`{"level":0}`, `{"level":4}`, `{"level":"3"}`, `{"level":2.5}`, `{}`, ``, `{"level":3,"command":"x"}`, `{"level":3}{}`, `{"level":3} ` + strings.Repeat(" ", 2000)} {
		if resp, _ := do(t, "PUT", url+"/v1/automation/level", auth, []byte(bad)); resp.StatusCode != 400 {
			t.Errorf("%.30q: %d", bad, resp.StatusCode)
		}
	}
	for _, method := range []string{"GET", "PUT"} {
		if resp, _ := do(t, method, url+"/v1/automation/level", "Bearer wrong", []byte(`{"level":3}`)); resp.StatusCode != 401 {
			t.Error("no token needed", resp.StatusCode)
		}
	}
	if after, _ := os.ReadFile(filepath.Join(dir, "calls")); string(after) != string(before) {
		t.Errorf("a refused request ran the tool: %s", after)
	}
}

func TestAutomationLevelFailures(t *testing.T) {
	auth := "Bearer " + token
	for name, script := range map[string]string{
		"fails": "echo '{\"level\": 3}'; exit 1", "no JSON": "echo secret", "out of range": "echo '{\"level\": 7}'",
		"did not save": "echo '{\"level\": 2}'", "too much": "echo '{\"level\": 3, \"x\": \"'; yes | head -c 100000; echo '\"}'",
	} {
		url, _ := levelServer(t, script)
		resp, m := do(t, "PUT", url+"/v1/automation/level", auth, []byte(`{"level":3}`))
		if resp.StatusCode != 502 || m["error_code"] != "level_failed" || strings.Contains(m["error_message"].(string), "secret") {
			t.Errorf("%s: %d %v", name, resp.StatusCode, m)
		}
	}
	url, _ := levelServer(t, "")
	if resp, _ := do(t, "GET", url+"/v1/automation/level", auth, nil); resp.StatusCode != 404 {
		t.Error("without a tool:", resp.StatusCode)
	}
	if _, m := do(t, "GET", url+"/v1/health", auth, nil); m["capabilities"].(map[string]any)["automation_level"] != false {
		t.Error("advertised without a tool")
	}
}
