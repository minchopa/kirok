package config

import (
	"os"
	"path/filepath"
	"testing"
	"time"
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
	if !md.Enabled || md.Dir != "~/Notes" || md.IncludeTranscript == nil || *md.IncludeTranscript || md.IncludeCall || loaded.Sinks.Notion.Enabled || loaded.Sinks.Hindsight.Enabled {
		t.Fatal("sink settings lost")
	}
}
