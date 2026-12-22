package provider

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

func fakeLoginCLI(t *testing.T, body string) string {
	t.Helper()
	dir := t.TempDir()
	path := filepath.Join(dir, "cli")
	script := "#!/bin/sh\nif [ \"$1\" = \"--version\" ]; then echo '1.2.3'; exit 0; fi\n" + body
	if err := os.WriteFile(path, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestSelfCheckLoginAndSkip(t *testing.T) {
	ResetRuntime()
	t.Cleanup(ResetRuntime)
	cfg := config.Default()
	cfg.Providers[config.ProviderClaude] = config.ProviderConfig{Binary: fakeLoginCLI(t, `if [ "$1" = "auth" ]; then echo '{"loggedIn":false}'; exit 1; fi; exit 1`)}
	cfg.Providers[config.ProviderCodex] = config.ProviderConfig{Binary: fakeLoginCLI(t, `if [ "$1" = "login" ]; then echo 'Logged in using ChatGPT'; exit 0; fi; exit 1`)}
	cfg.FallbackOrder = []string{config.ProviderClaude, config.ProviderCodex}
	st := Check(context.Background(), cfg)
	UpdateHealth(st)
	if len(st) < 2 {
		t.Fatal(st)
	}
	var claude, codex *Status
	for i := range st {
		switch st[i].Name {
		case config.ProviderClaude:
			claude = &st[i]
		case config.ProviderCodex:
			codex = &st[i]
		}
	}
	if claude == nil || claude.LoggedIn == nil || *claude.LoggedIn || claude.Error == "" {
		t.Fatalf("claude should be not logged in: %+v", claude)
	}
	if codex == nil || codex.LoggedIn == nil || !*codex.LoggedIn || codex.Error != "" {
		t.Fatalf("codex should be logged in: %+v", codex)
	}
	if code, _, skip := SkipReason(config.ProviderClaude); !skip || code != CodeAuthExpired {
		t.Fatal("claude should be skipped", code, skip)
	}
	if _, _, skip := SkipReason(config.ProviderCodex); skip {
		t.Fatal("codex should not be skipped")
	}
	RecordSuccess(config.ProviderCodex)
	dec := Decorate(st)
	for _, s := range dec {
		if s.Name == config.ProviderCodex && s.LastOKAt == "" {
			t.Fatal("last_ok_at missing")
		}
		if s.Name == config.ProviderClaude && s.LastError == "" {
			t.Fatal("last_error missing")
		}
	}
	_ = time.Now
}

func byName(t *testing.T, st []Status, name string) Status {
	t.Helper()
	for _, s := range st {
		if s.Name == name {
			return s
		}
	}
	t.Fatalf("%s missing in %+v", name, st)
	return Status{}
}

func TestCancelledCheckIsUnconfirmedNotUnavailable(t *testing.T) {
	ResetRuntime()
	t.Cleanup(ResetRuntime)
	cfg := config.Default()
	for _, n := range config.DefaultFallbackOrder {
		cfg.Providers[n] = config.ProviderConfig{Binary: fakeLoginCLI(t, "exit 1")}
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	st := Check(ctx, cfg)
	UpdateHealth(st)
	for i, n := range config.DefaultFallbackOrder {
		if st[i].Name != n {
			t.Fatalf("order changed: %+v", st)
		}
		if !st[i].Unconfirmed || !st[i].Installed || st[i].LoggedIn != nil || st[i].Error != MsgUnconfirmed {
			t.Errorf("%s = %+v", n, st[i])
		}
		if code, _, skip := SkipReason(n); skip {
			t.Errorf("%s skipped with %s after a cancelled check", n, code)
		}
	}
	for _, s := range Decorate(st) {
		if s.LastError != "" {
			t.Errorf("%s last_error = %q", s.Name, s.LastError)
		}
	}
}

func TestLoginCheckTimeoutIsUnconfirmed(t *testing.T) {
	ResetRuntime()
	t.Cleanup(ResetRuntime)
	old := loginTimeout
	loginTimeout = 100 * time.Millisecond
	t.Cleanup(func() { loginTimeout = old })
	cfg := config.Default()
	cfg.Providers[config.ProviderClaude] = config.ProviderConfig{Binary: fakeLoginCLI(t, "exec sleep 30")}
	// A missing binary is a confirmed failure and is still skipped.
	cfg.Providers[config.ProviderCodex] = config.ProviderConfig{Binary: filepath.Join(t.TempDir(), "none")}
	st := Check(context.Background(), cfg)
	UpdateHealth(st)
	if s := byName(t, st, config.ProviderClaude); !s.Unconfirmed || s.LoggedIn != nil {
		t.Fatalf("claude = %+v", s)
	}
	if _, _, skip := SkipReason(config.ProviderClaude); skip {
		t.Fatal("a timed-out login check must not skip the CLI")
	}
	if code, _, skip := SkipReason(config.ProviderCodex); !skip || code != CodeProviderUnavailable {
		t.Fatal("missing CLI should be skipped", code, skip)
	}
}

// Each CLI's version command waits until all of them have started, so a
// sequential check would never finish it.
func TestCheckRunsInParallel(t *testing.T) {
	dir := t.TempDir()
	cfg := config.Default()
	for _, n := range config.DefaultFallbackOrder {
		path := filepath.Join(dir, n)
		script := "#!/bin/sh\nif [ \"$1\" = \"--version\" ]; then\n  : > '" + dir + "/started-" + n + "'\n" +
			"  while [ \"$(ls '" + dir + "' | grep -c '^started-')\" -lt 3 ]; do sleep 0.02; done\n  echo 9.9; exit 0\nfi\necho 'logged in'; exit 0\n"
		if err := os.WriteFile(path, []byte(script), 0o755); err != nil {
			t.Fatal(err)
		}
		cfg.Providers[n] = config.ProviderConfig{Binary: path}
	}
	for _, s := range Check(context.Background(), cfg) {
		if s.Unconfirmed || s.Version != "9.9" {
			t.Errorf("%s = %+v", s.Name, s)
		}
	}
}
