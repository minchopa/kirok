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
