package config

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/sinks"
	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

func TestSaveLoadPermissions(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "kirok-bridge")
	path := filepath.Join(dir, "config.yaml")

	cfg, err := Load(path) // missing → defaults
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Listen != "127.0.0.1:8787" || cfg.Providers["agy"].Model != "gemini-4-hydrogen-medium" || cfg.TimeoutSec != 180 {
		t.Fatalf("defaults: %+v", cfg)
	}
	cfg.Token = "secret"
	cfg.FallbackOrder = []string{"claude", "agy"}
	if err := Save(path, cfg); err != nil {
		t.Fatal(err)
	}
	st, _ := os.Stat(path)
	if st.Mode().Perm() != 0o600 {
		t.Errorf("config mode = %o, want 600", st.Mode().Perm())
	}
	dst, _ := os.Stat(dir)
	if dst.Mode().Perm() != 0o700 {
		t.Errorf("dir mode = %o, want 700", dst.Mode().Perm())
	}
	got, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if got.Token != "secret" || got.FallbackOrder[0] != "claude" || got.Providers["codex"].Binary != "codex" {
		t.Errorf("roundtrip: %+v", got)
	}
}

func TestLoadRejectsUnknownProvider(t *testing.T) {
	path := filepath.Join(t.TempDir(), "c.yaml")
	os.WriteFile(path, []byte("fallback_order: [agy, gpt]\n"), 0o600)
	if _, err := Load(path); err == nil {
		t.Error("expected error")
	}
}

func TestPartialFileKeepsDefaults(t *testing.T) {
	path := filepath.Join(t.TempDir(), "c.yaml")
	os.WriteFile(path, []byte("token: abc\nproviders:\n  claude:\n    model: sonnet\n"), 0o600)
	cfg, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Providers["claude"].Binary != "claude" || cfg.Providers["claude"].Model != "sonnet" || cfg.Providers["agy"].Model == "" {
		t.Errorf("merge: %+v", cfg.Providers)
	}
}

func TestAskTimeout(t *testing.T) {
	path := filepath.Join(t.TempDir(), "c.yaml")
	cfg, _ := Load(path)
	if cfg.AskTimeout() != 45*time.Second {
		t.Errorf("default ask timeout = %s", cfg.AskTimeout())
	}
	os.WriteFile(path, []byte("token: abc\nask_timeout_sec: 30\n"), 0o600)
	cfg, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.AskTimeoutSec != 30 || cfg.AskTimeout() != 30*time.Second {
		t.Errorf("ask_timeout_sec not loaded: %d", cfg.AskTimeoutSec)
	}
	os.WriteFile(path, []byte("token: abc\n"), 0o600)
	cfg, _ = Load(path)
	if cfg.AskTimeoutSec != 45 {
		t.Errorf("missing ask_timeout_sec should default to 45, got %d", cfg.AskTimeoutSec)
	}
}

func TestSinksRoundTrip(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.yaml")
	cfg := Default()
	cfg.Sinks.Markdown.Enabled = true
	cfg.Sinks.Markdown.Dir = "~/Notes"
	cfg.Sinks.Markdown.IncludeTranscript = new(bool)
	if err := Save(path, cfg); err != nil {
		t.Fatal(err)
	}
	loaded, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	md := loaded.Sinks.Markdown
	if !md.Enabled || md.Dir != "~/Notes" || md.IncludeTranscript == nil || *md.IncludeTranscript || md.IncludeCall != nil || md.CallsEnabled() || loaded.Sinks.Notion.Enabled || loaded.Sinks.Hindsight.Enabled {
		t.Fatal("sink settings lost")
	}
}

func TestSummaryHourlyDefaultAndOverride(t *testing.T) {
	if Default().Summary.MaxJobsPerHour != DefaultMaxSummaryJobsPerHour || DefaultMaxSummaryJobsPerHour != 30 {
		t.Fatal("default hourly limit")
	}
	path := filepath.Join(t.TempDir(), "config.yaml")
	if err := os.WriteFile(path, []byte("token: t\nsummary:\n  max_jobs_per_hour: 5\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := Load(path)
	if err != nil || cfg.Summary.MaxJobsPerHour != 5 {
		t.Fatal(cfg, err)
	}
	// 0 turns the limit off and must survive a save, e.g. by `kirok-bridge pair`.
	cfg.Summary.MaxJobsPerHour = 0
	if err := Save(path, cfg); err != nil {
		t.Fatal(err)
	}
	if cfg, err = Load(path); err != nil || cfg.Summary.MaxJobsPerHour != 0 {
		t.Fatal("hourly limit 0 was lost on save")
	}
	if err := os.WriteFile(path, []byte("token: t\nsummary:\n  max_jobs_per_hour: -1\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := Load(path); err == nil {
		t.Fatal("negative hourly limit should be rejected")
	}
}

func TestCallsAliasAndExplicitFalse(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.yaml")
	data := "token: t\nsinks:\n  markdown:\n    enabled: true\n    dir: ~/Notes\n    calls: false\n  hindsight:\n    enabled: true\n    calls: true\n"
	if err := os.WriteFile(path, []byte(data), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Sinks.Markdown.CallsEnabled() {
		t.Fatal("explicit calls:false not preserved")
	}
	if !cfg.Sinks.Hindsight.CallsEnabled() {
		t.Fatal("explicit calls:true not preserved")
	}
}

// Review P1: an existing config without include_call/calls must not start saving call
// recordings after an upgrade.
func TestUpgradedConfigWithoutCallKeySavesNoCalls(t *testing.T) {
	t.Setenv("KIROK_NOTION_TOKEN", "")
	var hits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { hits.Add(1) }))
	defer srv.Close()
	dir := t.TempDir()
	notes := filepath.Join(dir, "notes")
	path := filepath.Join(dir, "config.yaml")
	data := "token: t\nsinks:\n  markdown:\n    enabled: true\n    dir: " + notes + "\n  hindsight:\n    enabled: true\n    url: " + srv.URL + "\n"
	if err := os.WriteFile(path, []byte(data), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Sinks.Markdown.CallsEnabled() || cfg.Sinks.Hindsight.CallsEnabled() || cfg.Sinks.Notion.CallsEnabled() {
		t.Fatal("unspecified include_call must default to false")
	}
	d := sinks.New(cfg.Sinks)
	if len(d.Names()) != 2 {
		t.Fatal(d.Names())
	}
	for i := 0; i < 3; i++ {
		r := sinks.NewRecord("", "abcdef:v3:1", "auto", "transcript", summary.Meta{}, nil)
		r.Result = json.RawMessage(`{"type":"memo","title":"t","summary":"s"}`)
		switch i {
		case 0:
			r.Meta.FolderType = "call"
		case 1:
			r.Result = json.RawMessage(`{"type":"call","title":"t","summary":"s"}`)
		case 2:
			r.Variant = "call"
		}
		if n := d.Dispatch(r); n != 0 {
			t.Fatalf("call signal %d dispatched to %d sinks", i, n)
		}
	}
	d.Close()
	if entries, _ := os.ReadDir(notes); len(entries) != 0 || hits.Load() != 0 {
		t.Fatalf("calls saved: markdown %d, hindsight %d", len(entries), hits.Load())
	}
}

func TestTranscribeConfigDefaultsAndValidation(t *testing.T) {
	cfg := Default()
	if cfg.Transcribe.Model != "CohereLabs/cohere-transcribe-2.0-nano" || cfg.Transcribe.TranscriptMode != "clean" {
		t.Fatalf("unexpected transcribe defaults: %+v", cfg.Transcribe)
	}
	path := filepath.Join(t.TempDir(), "config.yaml")
	if err := os.WriteFile(path, []byte("token: t\ntranscribe:\n  enabled: true\n  transcript_mode: Verbatim \n"), 0o600); err != nil {
		t.Fatal(err)
	}
	loaded, err := Load(path)
	if err != nil || !loaded.Transcribe.Enabled || loaded.Transcribe.TranscriptMode != "verbatim" {
		t.Fatalf("load verbatim: %+v err=%v", loaded, err)
	}
	if err := os.WriteFile(path, []byte("token: t\ntranscribe:\n  enabled: true\n  transcript_mode: invalid\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := Load(path); err == nil {
		t.Fatal("invalid transcript_mode should be rejected")
	}
}

// A destination that is no longer documented keeps working for those who set it up.
func TestUndocumentedSinkSurvivesLoadSaveAndOrder(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.yaml")
	data := "token: t\nsinks:\n  hindsight:\n    enabled: true\n    url: http://127.0.0.1:1234\n    bank: mine\n    include_call: true\n    include_transcript: true\n"
	if err := os.WriteFile(path, []byte(data), 0o600); err != nil {
		t.Fatal(err)
	}
	check := func(when string) *Config {
		cfg, err := Load(path)
		if err != nil {
			t.Fatal(when, err)
		}
		h := cfg.Sinks.Hindsight
		if !h.Enabled || h.URL != "http://127.0.0.1:1234" || h.Bank != "mine" || !h.CallsEnabled() || h.IncludeTranscript == nil || !*h.IncludeTranscript {
			t.Fatalf("%s: %+v", when, h)
		}
		return cfg
	}
	cfg := check("loaded")
	if err := Save(path, cfg); err != nil {
		t.Fatal(err)
	}
	cfg = check("saved")
	if err := cfg.SaveOrder(path, []string{"codex", "claude", "agy"}); err != nil {
		t.Fatal(err)
	}
	check("order saved")
}

func TestAutomationSettingSurvivesSaving(t *testing.T) {
	path := filepath.Join(t.TempDir(), "c.yaml")
	os.WriteFile(path, []byte("token: abc\nautomation:\n  level_command: [/opt/tool, level]\n"), 0o600)
	cfg, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := Save(path, cfg); err != nil {
		t.Fatal(err)
	}
	if cfg, err = Load(path); err != nil || len(cfg.Automation.LevelCommand) != 2 {
		t.Fatalf("%+v %v", cfg, err)
	}
	for _, bad := range []string{"[tool, level]", "['']", "[/opt/tool, '']"} {
		os.WriteFile(path, []byte("automation:\n  level_command: "+bad+"\n"), 0o600)
		if _, err := Load(path); err == nil {
			t.Errorf("%s accepted", bad)
		}
	}
}
