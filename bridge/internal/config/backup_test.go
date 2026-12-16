package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// G-1: the backup section survives Save → Load and the pair flow (Load → Save → Load).
func TestBackupRoundTrip(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.yaml")
	cfg := Default()
	if cfg.Backup.Enabled || cfg.Backup.KeepSnapshots != 10 || cfg.Backup.KeepDaily != 14 || cfg.Backup.MaxTotalGB != 20 || !cfg.Backup.AllowAudio || cfg.Backup.MaxAudioMB != 500 {
		t.Fatalf("defaults: %+v", cfg.Backup)
	}
	cfg.Token = "tok"
	cfg.Backup = BackupConfig{Enabled: true, Dir: filepath.Join(t.TempDir(), "b"), KeepSnapshots: 3, KeepDaily: 2, ExpireStaleDays: 30, MaxTotalGB: 5, MinFreeGB: 1, AllowAudio: false, MaxObjectMB: 8, MaxAudioMB: 100}
	want := cfg.Backup
	if err := Save(path, cfg); err != nil {
		t.Fatal(err)
	}
	got, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if got.Backup != want {
		t.Fatalf("Save→Load lost backup: %+v", got.Backup)
	}
	// pair: Load → modify token → Save → Load.
	got.Token = "rotated"
	if err := Save(path, got); err != nil {
		t.Fatal(err)
	}
	again, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if again.Backup != want || again.Token != "rotated" {
		t.Fatalf("pair flow lost backup: %+v", again.Backup)
	}
}

func TestBackupPartialSectionKeepsDefaults(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "bk")
	path := filepath.Join(t.TempDir(), "c.yaml")
	os.WriteFile(path, []byte("token: abc\nbackup:\n  enabled: true\n  dir: "+dir+"\n"), 0o600)
	cfg, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	b := cfg.Backup
	if !b.Enabled || b.Dir != dir || b.KeepSnapshots != 10 || b.MaxObjectMB != 64 || b.MaxAudioMB != 500 || !b.AllowAudio || b.MinFreeGB != 2 {
		t.Fatalf("partial: %+v", b)
	}
	// A file without a backup section keeps the disabled default.
	os.WriteFile(path, []byte("token: abc\n"), 0o600)
	cfg, _ = Load(path)
	if cfg.Backup != DefaultBackup() {
		t.Fatalf("missing section: %+v", cfg.Backup)
	}
}

func TestBackupValidate(t *testing.T) {
	base := t.TempDir()
	ok := DefaultBackup()
	ok.Enabled = true
	ok.Dir = filepath.Join(base, "backups")
	if err := ok.Validate(""); err != nil {
		t.Fatal(err)
	}
	home := DefaultBackup()
	home.Enabled = true // ~/ default expands to an absolute path
	if err := home.Validate(""); err != nil {
		t.Fatal(err)
	}
	cases := map[string]func(*BackupConfig) string{
		"relative":       func(c *BackupConfig) string { c.Dir = "backups"; return "" },
		"same as md":     func(c *BackupConfig) string { return c.Dir },
		"inside md":      func(c *BackupConfig) string { return base },
		"contains md":    func(c *BackupConfig) string { return filepath.Join(c.Dir, "notes") },
		"keep 0":         func(c *BackupConfig) string { c.KeepSnapshots = 0; return "" },
		"keep 101":       func(c *BackupConfig) string { c.KeepSnapshots = 101; return "" },
		"total 0":        func(c *BackupConfig) string { c.MaxTotalGB = 0; return "" },
		"total 2001":     func(c *BackupConfig) string { c.MaxTotalGB = 2001; return "" },
		"object 257":     func(c *BackupConfig) string { c.MaxObjectMB = 257; return "" },
		"audio 2049":     func(c *BackupConfig) string { c.MaxAudioMB = 2049; return "" },
		"audio 0":        func(c *BackupConfig) string { c.MaxAudioMB = 0; return "" },
		"daily negative": func(c *BackupConfig) string { c.KeepDaily = -1; return "" },
		"stale negative": func(c *BackupConfig) string { c.ExpireStaleDays = -1; return "" },
	}
	for name, mut := range cases {
		c := ok
		md := mut(&c)
		if err := c.Validate(md); err == nil {
			t.Errorf("%s: expected error", name)
		}
	}
	// Sibling directories with a shared prefix are not nested.
	if err := ok.Validate(ok.Dir + "-notes"); err != nil {
		t.Errorf("sibling prefix rejected: %v", err)
	}
	// Disabled sections are not checked (the pair flow must still save).
	off := ok
	off.Enabled = false
	off.Dir = "relative"
	if err := off.Validate(""); err != nil {
		t.Error(err)
	}
	// Load rejects an enabled section that nests with the markdown sink.
	path := filepath.Join(t.TempDir(), "c.yaml")
	y := "backup:\n  enabled: true\n  dir: " + ok.Dir + "\nsinks:\n  markdown:\n    enabled: true\n    dir: " + ok.Dir + "/md\n"
	os.WriteFile(path, []byte(y), 0o600)
	if _, err := Load(path); err == nil || !strings.Contains(err.Error(), "sinks.markdown.dir") {
		t.Errorf("Load overlap: %v", err)
	}
}

func TestBackupSymlinkOverlap(t *testing.T) {
	real := t.TempDir()
	link := filepath.Join(t.TempDir(), "alias")
	if err := os.Symlink(real, link); err != nil {
		t.Skip(err)
	}
	c := DefaultBackup()
	c.Enabled = true
	for _, pair := range [][2]string{
		{link, real}, {real, link},
		{filepath.Join(link, "new", "child"), filepath.Join(real, "new")},
		{filepath.Join(real, "new"), filepath.Join(link, "new", "child")},
	} {
		c.Dir = pair[0]
		if err := c.Validate(pair[1]); err == nil {
			t.Errorf("accepted %v", pair)
		}
	}
	c.Dir = filepath.Join(real, "one")
	if err := c.Validate(filepath.Join(link, "two")); err != nil {
		t.Fatal(err)
	}
}
