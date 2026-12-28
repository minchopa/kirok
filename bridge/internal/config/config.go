// Package config loads and saves the bridge configuration file.
//
// The file holds the pairing token, so it is always written with 0600
// permissions inside a 0700 directory.
package config

import (
	"errors"
	"fmt"
	"io/fs"
	"net"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"go.yaml.in/yaml/v3"

	"github.com/Stopthinkingman/kirok/bridge/internal/sinks"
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
	Summary    SummaryConfig    `yaml:"summary"`
	Updates    UpdatesConfig    `yaml:"updates"`
	Transcribe TranscribeConfig `yaml:"transcribe"`
	Backup     BackupConfig     `yaml:"backup"`
	Web        WebConfig        `yaml:"web"`
	Readable   ReadableConfig   `yaml:"readable"`
	Sinks      sinks.Config     `yaml:"sinks,omitempty"`
	Automation AutomationConfig `yaml:"automation,omitempty"`
	// AfterSummary is the one tool that gets each new summary (default off).
	AfterSummary  sinks.AfterConfig `yaml:"after_summary,omitempty"`
	Listen        string            `yaml:"listen"`
	Token         string            `yaml:"token"`
	PublicURL     string            `yaml:"public_url,omitempty"`
	FallbackOrder []string          `yaml:"fallback_order"`
	TimeoutSec    int               `yaml:"timeout_sec"`
	// AskOverallSec includes body reads and queue time (default 75).
	AskOverallSec int `yaml:"ask_overall_sec"`
	// AskTimeoutSec bounds each CLI run for /v1/ask (default 45).
	AskTimeoutSec int                       `yaml:"ask_timeout_sec"`
	QueueSize     int                       `yaml:"queue_size"`
	Providers     map[string]ProviderConfig `yaml:"providers"`

	// live is the order saved by the app since the start (see Order); saveMu serializes SaveOrder.
	live   atomic.Pointer[[]string]
	saveMu sync.Mutex
}

// SummaryConfig bounds automatic subscription CLI usage.
type SummaryConfig struct {
	MaxJobsPerHour int `yaml:"max_jobs_per_hour"`
}

// DefaultMaxSummaryJobsPerHour is the default global hourly summary job cap.
const DefaultMaxSummaryJobsPerHour = 30

// Default returns a configuration with every default filled in and no token.
func Default() *Config {
	return &Config{
		Summary:       SummaryConfig{MaxJobsPerHour: DefaultMaxSummaryJobsPerHour},
		Updates:       UpdatesConfig{Repo: "minchopa/kirok", TimeoutSec: 120},
		Transcribe:    TranscribeConfig{URL: "http://127.0.0.1:8000/v1/audio/transcriptions", Model: "CohereLabs/cohere-transcribe-2.0-nano", TranscriptMode: "clean", MaxBodyMB: 50, TimeoutSec: 600},
		Backup:        DefaultBackup(),
		Web:           DefaultWeb(),
		Readable:      DefaultReadable(),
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
	onDisk.Summary = cfg.Summary
	onDisk.Updates = cfg.Updates
	onDisk.Transcribe = cfg.Transcribe
	onDisk.Backup = cfg.Backup
	onDisk.Web = cfg.Web
	onDisk.Readable = cfg.Readable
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
	dst.Summary = src.Summary
	dst.Updates = src.Updates
	dst.Transcribe = src.Transcribe
	dst.Transcribe.TranscriptMode = strings.ToLower(strings.TrimSpace(dst.Transcribe.TranscriptMode))
	dst.Backup = src.Backup
	dst.Web = src.Web
	dst.Readable = src.Readable
	dst.Automation = src.Automation
	dst.Sinks = src.Sinks
	dst.AfterSummary = src.AfterSummary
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
	if c.Summary.MaxJobsPerHour < 0 || c.Summary.MaxJobsPerHour > 10000 {
		return errors.New("summary.max_jobs_per_hour must be 0–10000")
	}
	if err := c.Updates.Validate(); err != nil {
		return err
	}
	if err := c.Transcribe.Validate(); err != nil {
		return err
	}
	if err := c.Backup.Validate(c.Sinks.Markdown.Dir); err != nil {
		return err
	}
	if err := c.Automation.Validate(); err != nil {
		return err
	}
	if err := c.validateAfterSummary(); err != nil {
		return err
	}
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

type TranscribeConfig struct {
	Enabled        bool   `yaml:"enabled"`
	URL            string `yaml:"url"`
	Model          string `yaml:"model"`
	TranscriptMode string `yaml:"transcript_mode,omitempty"`
	APIKey         string `yaml:"api_key,omitempty"`
	MaxBodyMB      int    `yaml:"max_body_mb"`
	TimeoutSec     int    `yaml:"timeout_sec"`
}

func (c TranscribeConfig) Validate() error {
	if !c.Enabled && c == (TranscribeConfig{}) {
		return nil
	}
	u, err := url.Parse(c.URL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || !net.ParseIP(u.Hostname()).IsLoopback() {
		return errors.New("transcribe.url requires HTTP(S) with a literal loopback IP")
	}
	if c.MaxBodyMB < 1 || c.MaxBodyMB > 200 {
		return errors.New("transcribe.max_body_mb must be 1–200")
	}
	if c.TimeoutSec < 1 || int64(c.TimeoutSec) > int64((1<<63-1)/time.Second)-30 || c.Model == "" {
		return errors.New("invalid transcribe.timeout_sec or model")
	}
	mode := strings.ToLower(strings.TrimSpace(c.TranscriptMode))
	if mode != "" && mode != "clean" && mode != "verbatim" {
		return errors.New("transcribe.transcript_mode must be clean or verbatim")
	}
	return nil
}

type UpdatesConfig struct {
	Enabled    bool   `yaml:"enabled"`
	Repo       string `yaml:"repo"`
	GHPath     string `yaml:"gh_path,omitempty"`
	TimeoutSec int    `yaml:"timeout_sec"`
}

var repoPattern = regexp.MustCompile(`^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?/[A-Za-z0-9_.-]+$`)

func (c UpdatesConfig) Validate() error {
	if c == (UpdatesConfig{}) {
		return nil
	}
	if !repoPattern.MatchString(c.Repo) || path.Base(c.Repo) == "." || path.Base(c.Repo) == ".." {
		return errors.New("updates.repo must be owner/name")
	}
	if c.TimeoutSec < 1 || int64(c.TimeoutSec) > int64((1<<63-1)/time.Second)-30 {
		return errors.New("invalid updates.timeout_sec")
	}
	return nil
}
