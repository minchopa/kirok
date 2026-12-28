package config

import (
	"errors"
	"fmt"
	"path/filepath"
	"strings"

	"github.com/Stopthinkingman/kirok/bridge/internal/sinks"
)

// WebConfig is the web library: /web and /v1/library (v0.9.0, on by default;
// nothing is stored until the phone sends something).
type WebConfig struct {
	Enabled bool   `yaml:"enabled"`
	Dir     string `yaml:"dir"`
}

// ReadableConfig is the folder for the .md and .html copies the phone makes.
type ReadableConfig struct {
	Enabled bool   `yaml:"enabled"`
	Dir     string `yaml:"dir"`
}

const (
	DefaultWebDir      = "~/.local/share/kirok-bridge/library"
	DefaultReadableDir = "~/Kirok"
)

// DefaultWeb returns the web defaults.
func DefaultWeb() WebConfig { return WebConfig{Enabled: true, Dir: DefaultWebDir} }

// DefaultReadable returns the readable defaults.
func DefaultReadable() ReadableConfig {
	return ReadableConfig{Enabled: true, Dir: DefaultReadableDir}
}

// WebDir returns the absolute web.dir, or why the web library cannot run.
// It is not part of Validate: a clash with a folder of an older config must
// not keep the bridge from starting.
func (c *Config) WebDir() (string, error) {
	others := c.otherDirs()
	if c.Readable.Enabled {
		others["readable.dir"] = orDefault(c.Readable.Dir, DefaultReadableDir)
	}
	return separateDir("web.dir", orDefault(c.Web.Dir, DefaultWebDir), others)
}

// ReadableDir is WebDir for readable.dir.
func (c *Config) ReadableDir() (string, error) {
	others := c.otherDirs()
	if c.Web.Enabled {
		others["web.dir"] = orDefault(c.Web.Dir, DefaultWebDir)
	}
	return separateDir("readable.dir", orDefault(c.Readable.Dir, DefaultReadableDir), others)
}

func (c *Config) otherDirs() map[string]string {
	m := map[string]string{"sinks.markdown.dir": c.Sinks.Markdown.Dir, "backup.dir": c.Backup.Dir}
	if sinks.IsCLI(c.AfterSummary.ToolName()) {
		if d, err := c.AfterSummary.DraftDir(c.Sinks.Markdown.Dir); err == nil {
			m["after_summary.dir"] = d
		}
	}
	return m
}

func orDefault(s, def string) string {
	if strings.TrimSpace(s) == "" {
		return def
	}
	return s
}

// separateDir resolves dir and refuses it if it is, holds or is inside one
// of the others, by name or through a symbolic link.
func separateDir(name, dir string, others map[string]string) (string, error) {
	dir, err := ExpandHome(dir)
	if err != nil {
		return "", fmt.Errorf("%s: %w", name, err)
	}
	if !filepath.IsAbs(dir) {
		return "", errors.New(name + " must be an absolute path or start with ~/")
	}
	real, err := resolveExisting(dir)
	if err != nil {
		return "", fmt.Errorf("%s: %w", name, err)
	}
	for otherName, other := range others {
		if strings.TrimSpace(other) == "" {
			continue
		}
		other, err := ExpandHome(other)
		if err == nil {
			other, err = filepath.Abs(other)
		}
		if err != nil {
			return "", fmt.Errorf("%s: %w", otherName, err)
		}
		realOther, err := resolveExisting(other)
		if err != nil {
			return "", fmt.Errorf("%s: %w", otherName, err)
		}
		if overlaps(dir, other) || overlaps(real, realOther) {
			return "", fmt.Errorf("%s must not be the same as, inside, or contain %s", name, otherName)
		}
	}
	return dir, nil
}
