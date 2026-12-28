package config

import (
	"os"
	"path/filepath"
	"testing"
)

func TestWebConfig(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	path := filepath.Join(home, "c.yaml")
	load := func(y string) *Config {
		t.Helper()
		_ = os.WriteFile(path, []byte("token: x\n"+y), 0o600)
		c, err := Load(path)
		if err != nil {
			t.Fatal(err) // a clash must never stop the bridge
		}
		return c
	}
	c := load("")
	web, err1 := c.WebDir()
	read, err2 := c.ReadableDir()
	if !c.Web.Enabled || !c.Readable.Enabled || err1 != nil || err2 != nil || web != filepath.Join(home, ".local/share/kirok-bridge/library") || read != filepath.Join(home, "Kirok") {
		t.Fatalf("old file: %+v %+v %v %v", c.Web, c.Readable, err1, err2)
	}
	c = load("web:\n  enabled: false\nreadable:\n  dir: ~/Docs\n")
	if err := Save(path, c); err != nil { // the pair flow
		t.Fatal(err)
	}
	if again, err := Load(path); err != nil || again.Web.Enabled || again.Web.Dir != DefaultWebDir || !again.Readable.Enabled || again.Readable.Dir != "~/Docs" {
		t.Fatalf("%+v %v", again, err)
	}

	if err := os.Symlink(filepath.Join(home, "real"), filepath.Join(home, "link")); err != nil {
		t.Skip(err)
	}
	_ = os.Mkdir(filepath.Join(home, "real"), 0o700)
	for name, y := range map[string]string{
		"same as notes":   "sinks: {markdown: {dir: ~/Kirok}}",
		"inside notes":    "readable: {enabled: true, dir: ~/Notes/K}\nsinks: {markdown: {dir: ~/Notes}}",
		"holds notes":     "readable: {enabled: true, dir: ~/Notes}\nsinks: {markdown: {dir: ~/Notes/K}}",
		"holds backup":    "readable: {enabled: true, dir: ~/.local}",
		"holds web":       "readable: {enabled: true, dir: ~/w}\nweb: {enabled: true, dir: ~/w/x}",
		"through a link":  "readable: {enabled: true, dir: ~/link/a}\nsinks: {markdown: {dir: ~/real}}",
		"relative":        "readable: {enabled: true, dir: notes}",
		"the draft notes": "readable: {enabled: true, dir: ~/d}\nafter_summary: {tool: claude, dir: ~/d}",
	} {
		if d, err := load(y).ReadableDir(); err == nil {
			t.Errorf("%s: accepted %s", name, d)
		}
	}
	if _, err := load("web: {enabled: true, dir: ~/Notes/w}\nsinks: {markdown: {dir: ~/Notes}}").WebDir(); err == nil {
		t.Error("web.dir inside the notes")
	}
}
