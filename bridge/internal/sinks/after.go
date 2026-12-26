package sinks

// after_summary (bridge 0.8.0): one tool, chosen in the config file on this
// PC, that gets each new summary. A request can only supply the data; it can
// neither choose the tool nor say what runs or where the data goes.

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

// Tools for after_summary.tool.
const (
	ToolOff     = "off"
	ToolClaude  = "claude"
	ToolCodex   = "codex"
	ToolAgy     = "agy"
	ToolOrca    = "orca"
	ToolWebhook = "webhook"
	ToolScript  = "script"
)

// Tools lists every tool, off first.
var Tools = []string{ToolOff, ToolClaude, ToolCodex, ToolAgy, ToolOrca, ToolWebhook, ToolScript}

// IsCLI reports whether tool is a subscription CLI that writes drafts.
func IsCLI(tool string) bool { return tool == ToolClaude || tool == ToolCodex || tool == ToolAgy }

// AfterConfig is the after_summary section.
type AfterConfig struct {
	Tool              string        `yaml:"tool"`
	TimeoutSec        int           `yaml:"timeout_sec,omitempty"` // 0 = the tool's default
	IncludeCall       bool          `yaml:"include_call,omitempty"`
	IncludeTranscript bool          `yaml:"include_transcript,omitempty"`
	IncludeResent     bool          `yaml:"include_resent,omitempty"`
	Dir               string        `yaml:"dir,omitempty"`   // CLI tools: where drafts go
	Model             string        `yaml:"model,omitempty"` // CLI tools: overrides providers.<tool>.model
	Webhook           WebhookConfig `yaml:"webhook,omitempty"`
	Script            ScriptConfig  `yaml:"script,omitempty"`
	Orca              OrcaConfig    `yaml:"orca,omitempty"`
}

type WebhookConfig struct {
	URL string `yaml:"url"`
}

type ScriptConfig struct {
	Argv []string `yaml:"argv"`
}

type OrcaConfig struct {
	Path string `yaml:"path"`
	To   string `yaml:"to"`
}

// ToolName is the normalized tool. An empty value and an unquoted off, which
// some YAML tools rewrite as false, mean off.
func (c AfterConfig) ToolName() string {
	t := strings.ToLower(strings.TrimSpace(c.Tool))
	if t == "" || t == "false" {
		return ToolOff
	}
	return t
}

// limits returns the default and the largest timeout in seconds.
func limits(tool string) (def, most int) {
	switch {
	case tool == ToolWebhook:
		return 10, 60
	case IsCLI(tool):
		return 180, 600
	}
	return 30, 300
}

func (c AfterConfig) timeout() time.Duration {
	sec, _ := limits(c.ToolName())
	if c.TimeoutSec > 0 {
		sec = c.TimeoutSec
	}
	return time.Duration(sec) * time.Second
}

// DraftFolder is the folder for drafts below the Markdown notes. It is a
// subfolder so that nothing that reads the notes takes a draft for one.
const DraftFolder = "후속 처리"

// DraftDir is the absolute folder the CLI tools write to.
func (c AfterConfig) DraftDir(markdownDir string) (string, error) {
	notes := ""
	if strings.TrimSpace(markdownDir) != "" {
		notes, _ = absDir(markdownDir)
	}
	if strings.TrimSpace(c.Dir) == "" {
		if notes == "" {
			return "", errors.New("after_summary.dir is needed because sinks.markdown.dir is not set (an absolute path or one that starts with ~/)")
		}
		return filepath.Join(notes, DraftFolder), nil
	}
	dir, err := absDir(c.Dir)
	if err != nil {
		return "", errors.New("after_summary.dir must be an absolute path or start with ~/")
	}
	if dir == notes {
		return "", errors.New("after_summary.dir must not be the notes folder itself; use a folder inside it or another one")
	}
	return dir, nil
}

// Validate checks what the chosen tool needs. Messages never repeat an
// address or an argument, which may hold secrets.
func (c AfterConfig) Validate(markdownDir string) error {
	tool := c.ToolName()
	if !slices.Contains(Tools, tool) {
		return fmt.Errorf("after_summary.tool %q is unknown; use one of %s", c.Tool, strings.Join(Tools, ", "))
	}
	if tool == ToolOff {
		return nil
	}
	if _, most := limits(tool); c.TimeoutSec < 0 || c.TimeoutSec > most {
		return fmt.Errorf("after_summary.timeout_sec must be 1-%d for %s (0 = default)", most, tool)
	}
	switch tool {
	case ToolWebhook:
		u, err := url.Parse(c.Webhook.URL)
		if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Hostname() == "" {
			return errors.New("after_summary.webhook.url must be a full http:// or https:// address")
		}
		if u.User != nil {
			return errors.New("after_summary.webhook.url must not contain a user name or password")
		}
	case ToolScript:
		if len(c.Script.Argv) == 0 || !filepath.IsAbs(c.Script.Argv[0]) {
			return errors.New("after_summary.script.argv must start with the absolute path of a program")
		}
		if strings.ContainsRune(strings.Join(c.Script.Argv, ""), 0) {
			return errors.New("after_summary.script.argv must not contain NUL characters")
		}
	case ToolOrca:
		if !filepath.IsAbs(c.Orca.Path) || strings.ContainsRune(c.Orca.Path, 0) {
			return errors.New("after_summary.orca.path must be the absolute path of the Orca program")
		}
		// A leading dash would be read as an option.
		if to := c.Orca.To; strings.TrimSpace(to) == "" || strings.HasPrefix(to, "-") || strings.ContainsAny(to, "\x00\r\n") {
			return errors.New("after_summary.orca.to must name the receiver, for example bot:<name>")
		}
	default:
		_, err := c.DraftDir(markdownDir)
		return err
	}
	return nil
}

// RunCLI asks the chosen subscription CLI, with every tool of it switched
// off, for JSON that follows schema. Its errors are CodeErrors.
type RunCLI func(ctx context.Context, prompt string, schema []byte) (json.RawMessage, error)

// NewAfter returns the chosen tool, or nil when it is off. c must be valid.
func NewAfter(c AfterConfig, markdownDir string, run RunCLI) Sink {
	switch tool := c.ToolName(); tool {
	case ToolOff:
		return nil
	case ToolWebhook:
		return webhook{c.Webhook.URL}
	case ToolScript:
		return program{name: ToolScript, argv: c.Script.Argv, body: hookBody}
	case ToolOrca:
		return newOrca(c.Orca.Path, c.Orca.To)
	default:
		dir, _ := c.DraftDir(markdownDir)
		return &drafts{tool: tool, dir: dir, run: run, now: time.Now}
	}
}

// AddAfter starts the after_summary tool. Only a webhook is retried.
func (d *Dispatcher) AddAfter(c AfterConfig, markdownDir string, run RunCLI) {
	s := NewAfter(c, markdownDir, run)
	if s == nil {
		return
	}
	tries := 1
	if c.ToolName() == ToolWebhook {
		tries = 4
	}
	d.start(&worker{Sink: s, calls: c.IncludeCall, transcript: c.IncludeTranscript, resent: c.IncludeResent, timeout: c.timeout(), tries: tries})
}

// TryAfter delivers r once, outside any queue (`after-summary test`).
func TryAfter(ctx context.Context, c AfterConfig, markdownDir string, run RunCLI, r Record) error {
	s := NewAfter(c, markdownDir, run)
	if s == nil {
		return errors.New("after_summary.tool is off")
	}
	ctx, cancel := context.WithTimeout(ctx, c.timeout())
	defer cancel()
	return s.Deliver(ctx, r)
}

// work is what a recording leaves to do, cut to a size a person would read.
type work struct {
	Title, Summary string
	Tasks          []hookTask
	Events         []obj
}

const (
	maxWorkItems = 20
	maxWorkText  = 500 // runes
)

func (w work) empty() bool { return len(w.Tasks) == 0 && len(w.Events) == 0 }

func workOf(r Record) (work, error) {
	p, err := payload(r)
	if err != nil {
		return work{}, err
	}
	w := work{Title: cut(p.Title, 200), Summary: cut(p.Summary, 4000), Tasks: []hookTask{}, Events: []obj{}}
	for _, t := range p.Tasks[:min(len(p.Tasks), maxWorkItems)] {
		w.Tasks = append(w.Tasks, hookTask{cut(t.Task, maxWorkText), cut(t.Owner, 100), cut(t.Due, 100), t.Source})
	}
	events, _ := summary.SanitizeEvents(p.Events)
	for _, e := range events {
		w.Events = append(w.Events, e.(obj))
	}
	return w, nil
}

func cut(s string, n int) string {
	if r := []rune(s); len(r) > n {
		return string(r[:n]) + "…"
	}
	return s
}

// dataJSON encodes v for a <data> block: no text in it can close the block.
func dataJSON(v any) string {
	var b strings.Builder
	enc := json.NewEncoder(&b)
	enc.SetEscapeHTML(false)
	_ = enc.Encode(v)
	return summary.EscapeData(strings.TrimSpace(b.String()))
}
