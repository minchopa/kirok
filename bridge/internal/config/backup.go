package config

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// BackupConfig configures the phone backup store (v0.5.0, off by default).
//
// Every field must stay listed in Default/Load/merge/Validate; a field that
// is missing there is silently dropped by `kirok-bridge pair` (Load → Save).
type BackupConfig struct {
	Enabled bool `yaml:"enabled"`
	// Dir is absolute or starts with ~/ (expanded to the user's home).
	Dir             string `yaml:"dir"`
	KeepSnapshots   int    `yaml:"keep_snapshots"`
	KeepDaily       int    `yaml:"keep_daily"`
	ExpireStaleDays int    `yaml:"expire_stale_days"`
	MaxTotalGB      int    `yaml:"max_total_gb"`
	MinFreeGB       int    `yaml:"min_free_gb"`
	AllowAudio      bool   `yaml:"allow_audio"`
	MaxObjectMB     int    `yaml:"max_object_mb"`
	MaxAudioMB      int    `yaml:"max_audio_mb"`
}

// DefaultBackupDir is used when backup.dir is not set.
const DefaultBackupDir = "~/.local/share/kirok-bridge/backups"

// DefaultBackup returns the backup defaults (disabled).
func DefaultBackup() BackupConfig {
	return BackupConfig{
		Dir:           DefaultBackupDir,
		KeepSnapshots: 10,
		KeepDaily:     14,
		MaxTotalGB:    20,
		MinFreeGB:     2,
		AllowAudio:    true,
		MaxObjectMB:   64,
		MaxAudioMB:    500,
	}
}

// ExpandHome expands a leading ~/ (or a bare ~) and cleans the result.
func ExpandHome(p string) (string, error) {
	p = strings.TrimSpace(p)
	if p == "~" || strings.HasPrefix(p, "~/") || strings.HasPrefix(p, `~\`) {
		home, err := os.UserHomeDir()
		if err != nil {
			return "", err
		}
		p = filepath.Join(home, p[1:])
	}
	if p == "" {
		return "", errors.New("empty path")
	}
	return filepath.Clean(p), nil
}

// ResolvedDir returns the absolute backup directory.
func (c BackupConfig) ResolvedDir() (string, error) {
	d, err := ExpandHome(c.Dir)
	if err != nil {
		return "", fmt.Errorf("backup.dir: %w", err)
	}
	if !filepath.IsAbs(d) {
		return "", errors.New("backup.dir must be an absolute path or start with ~/")
	}
	return d, nil
}

// Validate checks the section when it is enabled. markdownDir is the
// sinks.markdown.dir value; the two directories may not overlap.
func (c BackupConfig) Validate(markdownDir string) error {
	if !c.Enabled {
		return nil
	}
	dir, err := c.ResolvedDir()
	if err != nil {
		return err
	}
	if err := CheckBackupDirs(dir, markdownDir); err != nil {
		return err
	}
	switch {
	case c.KeepSnapshots < 1 || c.KeepSnapshots > 100:
		return errors.New("backup.keep_snapshots must be 1–100")
	case c.KeepDaily < 0 || c.KeepDaily > 365:
		return errors.New("backup.keep_daily must be 0–365")
	case c.ExpireStaleDays < 0 || c.ExpireStaleDays > 3650:
		return errors.New("backup.expire_stale_days must be 0–3650")
	case c.MaxTotalGB < 1 || c.MaxTotalGB > 2000:
		return errors.New("backup.max_total_gb must be 1–2000")
	case c.MinFreeGB < 0 || c.MinFreeGB > 1000:
		return errors.New("backup.min_free_gb must be 0–1000")
	case c.MaxObjectMB < 1 || c.MaxObjectMB > 256:
		return errors.New("backup.max_object_mb must be 1–256")
	case c.MaxAudioMB < 1 || c.MaxAudioMB > 2048:
		return errors.New("backup.max_audio_mb must be 1–2048")
	}
	return nil
}

// overlaps reports whether a and b are the same directory or one contains the other.
func overlaps(a, b string) bool {
	inside := func(parent, child string) bool {
		rel, err := filepath.Rel(parent, child)
		if err != nil {
			return false
		}
		return rel == "." || (rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)))
	}
	if !filepath.IsAbs(b) {
		return false
	}
	ca, cb := filepath.Clean(a), filepath.Clean(b)
	if filepathCaseInsensitive {
		ca, cb = strings.ToLower(ca), strings.ToLower(cb)
	}
	return inside(ca, cb) || inside(cb, ca)
}

// CheckBackupDirs checks an absolute backup path against the configured sink.
func CheckBackupDirs(dir, markdownDir string) error {
	if strings.TrimSpace(markdownDir) == "" {
		return nil
	}
	md, err := ExpandHome(markdownDir)
	if err != nil {
		return err
	}
	md, err = filepath.Abs(md)
	if err != nil {
		return err
	}
	real, err := resolveExisting(dir)
	if err != nil {
		return fmt.Errorf("backup.dir: %w", err)
	}
	sink, err := resolveExisting(md)
	if err != nil {
		return fmt.Errorf("sinks.markdown.dir: %w", err)
	}
	if overlaps(dir, md) || overlaps(real, sink) {
		return errors.New("backup.dir must not be the same as, inside, or contain sinks.markdown.dir")
	}
	return nil
}

// Resolve the deepest existing ancestor. Lstat keeps dangling links from
// being mistaken for missing directories.
func resolveExisting(path string) (string, error) {
	suffix := ""
	for {
		_, err := os.Lstat(path)
		if err == nil {
			real, err := filepath.EvalSymlinks(path)
			if err != nil {
				return "", err
			}
			return filepath.Join(real, suffix), nil
		}
		parent := filepath.Dir(path)
		if !errors.Is(err, os.ErrNotExist) || parent == path {
			return "", err
		}
		suffix = filepath.Join(filepath.Base(path), suffix)
		path = parent
	}
}
