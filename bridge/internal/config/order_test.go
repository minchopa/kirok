package config

import (
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"testing"
)

const orderFile = `# my bridge
listen: 127.0.0.1:9999
token: secret-token # keep
future_key:
  nested: [1, 2]
fallback_order:
  - agy # quick
  - claude
  - codex
providers:
  codex:
    binary: /opt/codex
    disabled: true
sinks:
  markdown:
    enabled: true
    dir: ~/Notes
  hindsight:
    enabled: false
    bank: mine
`

func writeConfig(t *testing.T, data string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "config.yaml")
	if err := os.WriteFile(path, []byte(data), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func mustLoad(t *testing.T, path string) *Config {
	t.Helper()
	cfg, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	return cfg
}

func read(t *testing.T, path string) string {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func TestSaveOrderKeepsEverythingElse(t *testing.T) {
	path := writeConfig(t, orderFile)
	if err := os.Chmod(path, 0o644); err != nil {
		t.Fatal(err)
	}
	cfg := mustLoad(t, path)
	order := []string{"codex", "agy", "claude"}
	if err := cfg.SaveOrder(path, order); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(cfg.Order(), order) {
		t.Fatalf("order in effect %v", cfg.Order())
	}
	text := read(t, path)
	for _, want := range []string{"# my bridge", "secret-token # keep", "future_key", "nested: [1, 2]", "- agy # quick", "bank: mine", "/opt/codex"} {
		if !strings.Contains(text, want) {
			t.Errorf("lost %q in\n%s", want, text)
		}
	}
	got, was := mustLoad(t, path), mustLoad(t, writeConfig(t, orderFile))
	if !reflect.DeepEqual(got.FallbackOrder, order) {
		t.Fatalf("saved order %v", got.FallbackOrder)
	}
	if got.Token != was.Token || !reflect.DeepEqual(got.Providers, was.Providers) || !reflect.DeepEqual(got.Sinks, was.Sinks) || got.Listen != was.Listen {
		t.Fatal("something besides the order changed")
	}
	if st, _ := os.Stat(path); runtime.GOOS != "windows" && st.Mode().Perm() != 0o600 {
		t.Fatalf("mode %v", st.Mode())
	}
	if left, _ := filepath.Glob(filepath.Join(filepath.Dir(path), ".config-*")); len(left) != 0 {
		t.Fatalf("temporary files left: %v", left)
	}
}

func TestSaveOrderAcceptsOnlyAPermutation(t *testing.T) {
	// codex is not in use here, so it is as unknown to the request as any other name.
	path := writeConfig(t, "token: t\nfallback_order: [agy, claude]\n")
	cfg := mustLoad(t, path)
	before := read(t, path)
	for _, bad := range [][]string{nil, {}, {"agy"}, {"agy", "agy"}, {"agy", "claude", "claude"}, {"agy", "claude", "codex"}, {"agy", "codex"}, {"agy", "/bin/sh"}, {"agy", ""}} {
		if err := cfg.SaveOrder(path, bad); !errors.Is(err, ErrBadOrder) {
			t.Errorf("%v: %v", bad, err)
		}
	}
	if read(t, path) != before || !reflect.DeepEqual(cfg.Order(), []string{"agy", "claude"}) {
		t.Fatal("a refused order changed something")
	}
}

func TestSaveOrderWithoutTheKeyOrWithDuplicates(t *testing.T) {
	for _, data := range []string{"token: t\n", "token: t\nfallback_order:\n", "token: t\nfallback_order: []\n", "token: t\nfallback_order: [agy, claude, agy, codex]\n", "x: &o [agy, claude, codex]\ntoken: t\nfallback_order: *o\n"} {
		path := writeConfig(t, data)
		cfg := mustLoad(t, path)
		if err := cfg.SaveOrder(path, []string{"claude", "codex", "agy"}); err != nil {
			t.Fatalf("%q: %v", data, err)
		}
		if got := mustLoad(t, path); !reflect.DeepEqual(got.FallbackOrder, []string{"claude", "codex", "agy"}) || got.Token != "t" {
			t.Fatalf("%q: %+v", data, got.FallbackOrder)
		}
	}
}

// The user edited the file but has not restarted the bridge.
func TestSaveOrderKeepsLaterEdits(t *testing.T) {
	path := writeConfig(t, orderFile)
	cfg := mustLoad(t, path)
	edited := strings.Replace(orderFile, "secret-token", "new-token", 1)
	if err := os.WriteFile(path, []byte(edited), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := cfg.SaveOrder(path, []string{"claude", "agy", "codex"}); err != nil {
		t.Fatal(err)
	}
	if got := mustLoad(t, path); got.Token != "new-token" {
		t.Fatalf("token %q", got.Token)
	}
	// A provider taken out of the order by hand must not come back.
	removed := "token: t\nfallback_order: [claude]\n"
	if err := os.WriteFile(path, []byte(removed), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := cfg.SaveOrder(path, []string{"codex", "agy", "claude"}); !errors.Is(err, ErrConfigChanged) {
		t.Fatalf("err %v", err)
	}
	if read(t, path) != removed || cfg.Order()[0] != "claude" {
		t.Fatal("a refused order changed something")
	}
	// An edit that lands between reading and replacing is not lost either.
	if err := replaceFile(path, []byte("something older"), []byte("x")); !errors.Is(err, ErrConfigChanged) || read(t, path) != removed {
		t.Fatalf("err %v", err)
	}
}

func TestSaveOrderFailureKeepsTheOrderInEffect(t *testing.T) {
	path := writeConfig(t, orderFile)
	cfg := mustLoad(t, path)
	for name, breakIt := range map[string]func(){
		"two documents": func() { os.WriteFile(path, []byte(orderFile+"---\nother: 1\n"), 0o600) },
		"invalid":       func() { os.WriteFile(path, []byte("token: [\n"), 0o600) },
		"missing":       func() { os.Remove(path) },
	} {
		breakIt()
		if err := cfg.SaveOrder(path, []string{"codex", "claude", "agy"}); err == nil {
			t.Errorf("%s: no error", name)
		}
		if cfg.Order()[0] != "agy" {
			t.Fatalf("%s: order in effect changed", name)
		}
	}
}

func TestSaveOrderKeepsASymlink(t *testing.T) {
	target := writeConfig(t, orderFile)
	link := filepath.Join(t.TempDir(), "config.yaml")
	if err := os.Symlink(target, link); err != nil {
		t.Skip(err)
	}
	cfg := mustLoad(t, link)
	if err := cfg.SaveOrder(link, []string{"claude", "agy", "codex"}); err != nil {
		t.Fatal(err)
	}
	if st, err := os.Lstat(link); err != nil || st.Mode()&os.ModeSymlink == 0 {
		t.Fatalf("the link was replaced: %v %v", st, err)
	}
	if got := mustLoad(t, target); got.FallbackOrder[0] != "claude" {
		t.Fatalf("target order %v", got.FallbackOrder)
	}
}
