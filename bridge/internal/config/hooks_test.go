package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestAfterSummaryConfig(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.yaml")
	load := func(text string) (*Config, error) {
		if err := os.WriteFile(path, []byte(text), 0o600); err != nil {
			t.Fatal(err)
		}
		return Load(path)
	}
	for _, text := range []string{"token: x\n", "after_summary:\n  tool: off\n", "after_summary: {tool: false}", "after_summary: {tool: \"\"}", "after_summary: {tool: null}"} {
		if c, err := load(text); err != nil || c.AfterSummary.ToolName() != "off" {
			t.Errorf("%q must mean off: %v", text, err)
		}
	}
	abs, _ := os.Executable()
	c, err := load("after_summary:\n  tool: script\n  timeout_sec: 5\n  include_call: true\n  include_resent: true\n  script: {argv: ['" + abs + "', '--from-kirok']}\n")
	if err != nil {
		t.Fatal(err)
	}
	if err := Save(path, c); err != nil { // `pair` rewrites the file
		t.Fatal(err)
	}
	if c, err = Load(path); err != nil {
		t.Fatal(err)
	}
	if a := c.AfterSummary; a.ToolName() != "script" || len(a.Script.Argv) != 2 || a.TimeoutSec != 5 || !a.IncludeCall || !a.IncludeResent || a.IncludeTranscript {
		t.Fatalf("%+v", a)
	}
	for _, c := range []struct{ want, text string }{
		{"after_summary.tool", "after_summary: {tool: gemini}"},
		{"after_summary.webhook.url", "after_summary: {tool: webhook, webhook: {url: 'ftp://example.com'}}"},
		{"after_summary.script.argv", "after_summary: {tool: script, script: {argv: [on-summary]}}"},
		{"after_summary.orca.path", "after_summary: {tool: orca}"},
		{"after_summary.dir", "after_summary: {tool: claude}"},
		{"backup.dir", "after_summary: {tool: claude, dir: '" + dir + "/b/drafts'}\nbackup: {enabled: true, dir: '" + dir + "/b'}"},
	} {
		if _, err := load(c.text); err == nil || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%s: %v", c.want, err)
		}
	}
	if _, err := load("after_summary: {tool: claude}\nsinks: {markdown: {dir: '" + dir + "/notes'}}"); err != nil {
		t.Error("the notes folder is enough:", err)
	}
}
