// Package config loads and saves the bridge configuration file.
//
// The file holds the pairing token, so it is always written with 0600
// permissions inside a 0700 directory.
package config

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"time"

	"go.yaml.in/yaml/v3"
)

// Known provider names, in the default fallback order.
const (
	ProviderAgy    = "agy"
	ProviderClaude = "claude"
	ProviderCodex  = "codex"
)

// DefaultFallbackOrder is used when neither the request nor the config names one.
var DefaultFallbackOrder = []string{ProviderAgy, ProviderClaude, ProviderCodex}

// KnownProvider reports whether name is a supported provider.
func KnownProvider(name string) bool {
	switch name {
	case ProviderAgy, ProviderClaude, ProviderCodex:
		return true
	}
	return false
}

// ProviderConfig configures one CLI provider.
type ProviderConfig struct {
	// Binary is a command name (looked up on PATH and ~/.local/bin) or an absolute path.
	Binary string `yaml:"binary"`
	// Model is passed to the CLI's --model flag when non-empty.
	Model string `yaml:"model,omitempty"`
	// Disabled removes the provider from every fallback order.
	Disabled bool `yaml:"disabled,omitempty"`
}

// Config is the on-disk bridge configuration.
type Config struct {
	Listen        string   `yaml:"listen"`
	Token         string   `yaml:"token"`
	PublicURL     string   `yaml:"public_url,omitempty"`
	FallbackOrder []string `yaml:"fallback_order"`
	TimeoutSec    int      `yaml:"timeout_sec"`
	// AskOverallSec includes body reads and queue time (default 75).
	AskOverallSec int `yaml:"ask_overall_sec"`
	// AskTimeoutSec bounds each CLI run for /v1/ask (default 45).
	AskTimeoutSec int                       `yaml:"ask_timeout_sec"`
	QueueSize     int                       `yaml:"queue_size"`
	Providers     map[string]ProviderConfig `yaml:"providers"`
}

// Default returns a configuration with every default filled in and no token.
func Default() *Config {
	return &Config{
		Listen:        "127.0.0.1:8787",
		FallbackOrder: append([]string(nil), DefaultFallbackOrder...),
		TimeoutSec:    180,
		AskTimeoutSec: DefaultAskTimeoutSec,
		QueueSize:     32,
		Providers: map[string]ProviderConfig{
			ProviderAgy:    {Binary: "agy", Model: "gemini-4-hydrogen-medium"},
			ProviderClaude: {Binary: "claude"},
			ProviderCodex:  {Binary: "codex"},
		},
	}
}

// Timeout returns the per-CLI-run timeout.
func (c *Config) Timeout() time.Duration {
	if c.TimeoutSec <= 0 {
		return 180 * time.Second
	}
	return time.Duration(c.TimeoutSec) * time.Second
}

// DefaultAskTimeoutSec is the default per-provider timeout for /v1/ask.
const DefaultAskTimeoutSec = 45

// AskTimeout returns the per-CLI-run timeout for /v1/ask.
func (c *Config) AskTimeout() time.Duration {
	if c.AskTimeoutSec <= 0 {
		return DefaultAskTimeoutSec * time.Second
	}
	return time.Duration(c.AskTimeoutSec) * time.Second
}

// DefaultPath returns $XDG_CONFIG_HOME/kirok-bridge/config.yaml
// (or ~/.config/... when XDG_CONFIG_HOME is unset).
func DefaultPath() (string, error) {
	base := os.Getenv("XDG_CONFIG_HOME")
	if base == "" {
		home, err := os.UserHomeDir()
		if err != nil {
			return "", err
		}
		base = filepath.Join(home, ".config")
	}
	return filepath.Join(base, "kirok-bridge", "config.yaml"), nil
}

// Load reads path. A missing file yields Default() and no error, so that
// `kirok-bridge health` works before pairing. Unset fields fall back to defaults.
func Load(path string) (*Config, error) {
	cfg := Default()
	data, err := os.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return cfg, nil
	}
	if err != nil {
		return nil, err
	}
	var onDisk Config
	if err := yaml.Unmarshal(data, &onDisk); err != nil {
		return nil, fmt.Errorf("parse %s: %w", path, err)
	}
	merge(cfg, &onDisk)
	if err := cfg.Validate(); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	return cfg, nil
}

func merge(dst, src *Config) {
	if src.Listen != "" {
		dst.Listen = src.Listen
	}
	dst.Token = src.Token
	dst.PublicURL = src.PublicURL
	if len(src.FallbackOrder) > 0 {
		dst.FallbackOrder = src.FallbackOrder
	}
	if src.TimeoutSec > 0 {
		dst.TimeoutSec = src.TimeoutSec
	}
	if src.AskOverallSec > 0 {
		dst.AskOverallSec = src.AskOverallSec
	}
	if src.AskTimeoutSec > 0 {
		dst.AskTimeoutSec = src.AskTimeoutSec
	}
	if src.QueueSize > 0 {
		dst.QueueSize = src.QueueSize
	}
	for name, p := range src.Providers {
		d := dst.Providers[name]
		if p.Binary != "" {
			d.Binary = p.Binary
		}
		if p.Model != "" {
			d.Model = p.Model
		}
		d.Disabled = p.Disabled
		dst.Providers[name] = d
	}
}

// Validate checks provider names in the fallback order.
func (c *Config) Validate() error {
	for _, p := range c.FallbackOrder {
		if !KnownProvider(p) {
			return fmt.Errorf("unknown provider %q in fallback_order", p)
		}
	}
	for name := range c.Providers {
		if !KnownProvider(name) {
			return fmt.Errorf("unknown provider %q in providers", name)
		}
	}
	return nil
}

// Save writes the config atomically with 0600 permissions (directory 0700).
func Save(path string, cfg *Config) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	// MkdirAll does not tighten an existing directory.
	if err := os.Chmod(dir, 0o700); err != nil {
		return err
	}
	data, err := yaml.Marshal(cfg)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".config-*.yaml")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName) // no-op after a successful rename
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmpName, path)
}
