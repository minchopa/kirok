package config

import (
	"os"
	"path/filepath"
	"testing"
)

func TestUpdatesConfig(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.yaml")
	load := func(data string) (*Config, error) {
		if err := os.WriteFile(path, []byte("updates:\n  "+data+"\n"), 0600); err != nil {
			t.Fatal(err)
		}
		return Load(path)
	}
	cfg, err := load("enabled: true")
	if err != nil || cfg.Updates != (UpdatesConfig{Enabled: true, Repo: "Stopthinkingman/kirok", TimeoutSec: 120}) {
		t.Fatal("defaults", err)
	}
	for _, bad := range []string{"repo: a/..", "repo: a/b/c", "repo: ../kirok", "repo: a/b?token", "repo: -a/b", "timeout_sec: 0"} {
		if _, err := load(bad); err == nil {
			t.Fatal(bad)
		}
	}
}
