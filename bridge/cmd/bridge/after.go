package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/url"
	"os"
	"slices"
	"strings"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
	"github.com/Stopthinkingman/kirok/bridge/internal/server"
	"github.com/Stopthinkingman/kirok/bridge/internal/sinks"
	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

const afterUsage = `usage: kirok-bridge after-summary [command]

Choose the one tool that gets each new summary. Without a command it shows
the current setting.

  set off                       do nothing (default)
  set claude|codex|agy          write drafts for tasks and events to a file
      [--dir <folder>]          (default: a subfolder of sinks.markdown.dir)
  set webhook <url>             POST the summary as JSON
  set script <program> [args]   run a program with the summary JSON on stdin
  set orca <path> <receiver>    hand tasks and events to an agent through Orca
  test                          run the tool once now with a made-up summary

Flags such as --config <path> go before the tool name. Leave the values out
to use the ones already in the config file. Everything else (include_call,
include_transcript, include_resent, timeout_sec, model) is set in the file.
`

func cmdAfterSummary(args []string) error { return runAfterSummary(args, os.Stdout) }

func runAfterSummary(args []string, out io.Writer) error {
	sub := "show"
	if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		sub, args = args[0], args[1:]
	}
	fs := flag.NewFlagSet("after-summary "+sub, flag.ContinueOnError)
	fs.SetOutput(out)
	fs.Usage = func() { fmt.Fprint(out, afterUsage) }
	cfgPath := configFlag(fs)
	dir := fs.String("dir", "", "folder for drafts (claude, codex, agy)")
	if err := fs.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return nil
		}
		return err
	}
	rest := fs.Args()
	if sub != "set" && (len(rest) > 0 || *dir != "") {
		return fmt.Errorf("unexpected arguments for after-summary %s", sub)
	}
	switch sub {
	case "show", "set", "test":
	default:
		fmt.Fprint(out, afterUsage)
		return fmt.Errorf("unknown after-summary command %q", sub)
	}
	cfg, err := config.Load(*cfgPath)
	if err != nil {
		return err
	}
	switch sub {
	case "set":
		// Also accept --dir after the tool name, where the usage shows it.
		if len(rest) == 3 && sinks.IsCLI(rest[0]) && rest[1] == "--dir" {
			*dir, rest = rest[2], rest[:1]
		}
		if err := setAfter(cfg, rest, *dir, out); err != nil {
			return err
		}
		if err := config.Save(*cfgPath, cfg); err != nil {
			return err
		}
		showAfter(out, cfg)
		fmt.Fprintln(out, "\nSaved. Restart `kirok-bridge serve` to apply it. Try it now with `kirok-bridge after-summary test`.")
	case "test":
		return testAfter(cfg, out)
	default:
		showAfter(out, cfg)
	}
	return nil
}

func setAfter(cfg *config.Config, args []string, dir string, out io.Writer) error {
	if len(args) == 0 {
		return fmt.Errorf("name a tool: %s", strings.Join(sinks.Tools, ", "))
	}
	a := cfg.AfterSummary
	tool, values := args[0], args[1:]
	if !slices.Contains(sinks.Tools, tool) {
		return fmt.Errorf("unknown tool %q: use one of %s", tool, strings.Join(sinks.Tools, ", "))
	}
	if dir != "" && !sinks.IsCLI(tool) {
		return errors.New("--dir only applies to claude, codex and agy")
	}
	if tool != a.ToolName() {
		// What was allowed for one tool must not silently apply to another
		// that may send the data somewhere else.
		if a.IncludeCall || a.IncludeTranscript || a.IncludeResent {
			fmt.Fprintln(out, "note: include_call, include_transcript and include_resent were turned off because the tool changed")
		}
		a.IncludeCall, a.IncludeTranscript, a.IncludeResent, a.TimeoutSec, a.Model = false, false, false, 0, ""
	}
	a.Tool = tool
	switch {
	case len(values) == 0:
		if dir != "" {
			a.Dir = dir
		}
	case tool == sinks.ToolWebhook && len(values) == 1:
		a.Webhook.URL = values[0]
	case tool == sinks.ToolScript:
		a.Script.Argv = values
	case tool == sinks.ToolOrca && len(values) == 2:
		a.Orca.Path, a.Orca.To = values[0], values[1]
	default:
		return fmt.Errorf("wrong number of values for %s (see `kirok-bridge after-summary -h`)", tool)
	}
	// The same goes for another address, program or agent of the same tool.
	old := cfg.AfterSummary
	if tool == old.ToolName() && (a.Webhook.URL != old.Webhook.URL || !slices.Equal(a.Script.Argv, old.Script.Argv) || a.Orca != old.Orca) {
		if a.IncludeCall || a.IncludeTranscript || a.IncludeResent {
			fmt.Fprintln(out, "note: include_call, include_transcript and include_resent were turned off because the destination changed")
		}
		a.IncludeCall, a.IncludeTranscript, a.IncludeResent = false, false, false
	}
	cfg.AfterSummary = a
	return cfg.Validate()
}

func showAfter(out io.Writer, cfg *config.Config) {
	a := cfg.AfterSummary
	tool := a.ToolName()
	fmt.Fprintf(out, "tool: %s\n", tool)
	program := ""
	switch {
	case tool == sinks.ToolOff:
		return
	case tool == sinks.ToolWebhook:
		if u, err := url.Parse(a.Webhook.URL); err == nil {
			fmt.Fprintf(out, "sends to: %s://%s (rest of the address not shown)\n", u.Scheme, u.Host)
		}
	case tool == sinks.ToolScript:
		program = a.Script.Argv[0]
		fmt.Fprintf(out, "runs: %s (%d arguments)\n", program, len(a.Script.Argv)-1)
	case tool == sinks.ToolOrca:
		program = a.Orca.Path
		fmt.Fprintf(out, "runs: %s\nreceiver: %s\n", program, a.Orca.To)
	default:
		dir, _ := a.DraftDir(cfg.Sinks.Markdown.Dir)
		fmt.Fprintf(out, "drafts go to: %s\n", dir)
		if _, err := provider.ResolveBinary(cfg.Providers[tool].Binary); err != nil {
			fmt.Fprintf(out, "warning: %s was not found on this PC\n", tool)
		}
	}
	if program != "" {
		if st, err := os.Stat(program); err != nil || st.IsDir() {
			fmt.Fprintln(out, "warning: that program was not found")
		}
	}
	fmt.Fprintf(out, "include_call: %t\ninclude_transcript: %t\ninclude_resent: %t\n", a.IncludeCall, a.IncludeTranscript, a.IncludeResent)
}

// testRecord is made up; its id and title say so to whoever receives it.
func testRecord(now time.Time) sinks.Record {
	day := now.AddDate(0, 0, 7).Format(time.DateOnly)
	result, _ := json.Marshal(map[string]any{
		"title": "[시험] 새 포스터 회의", "type": "meeting", "summary": "Kirok 후처리 시험용으로 지어낸 요약이다. 포스터 문구를 정하기로 했다.", "keywords": []string{"시험"},
		"meeting_details": map[string]any{
			"agenda_items": []any{}, "decisions": []string{}, "open_issues": []string{},
			"action_items": []any{map[string]string{"task": "포스터 시안을 부탁하는 메일 쓰기", "owner": "", "due": "이번 주"}},
		},
		"events": []any{map[string]string{"title": "[시험] 포스터 점검 회의", "date": day, "start": "14:00", "end": "", "end_date": "", "when": "다음 주 오후 2시", "note": "시안 지참"}},
	})
	r := sinks.NewRecord("kirok-test", "", "meeting", "", summary.Meta{TitleHint: "시험", RecordedAt: now.Format(time.RFC3339), DurationSec: 60, FolderType: "meeting"}, nil)
	r.Provider, r.Result = "test", result
	return r
}

func testAfter(cfg *config.Config, out io.Writer) error {
	a := cfg.AfterSummary
	tool := a.ToolName()
	if tool == sinks.ToolOff {
		return errors.New("after_summary.tool is off: choose one with `kirok-bridge after-summary set <tool>`")
	}
	fmt.Fprintf(out, "running %s once with a made-up summary...\n", tool)
	if err := sinks.TryAfter(context.Background(), a, cfg.Sinks.Markdown.Dir, server.AfterCLI(cfg), testRecord(time.Now())); err != nil {
		return fmt.Errorf("%s failed: %s", tool, sinks.ErrorCode(err))
	}
	fmt.Fprintln(out, "ok")
	if sinks.IsCLI(tool) {
		dir, _ := a.DraftDir(cfg.Sinks.Markdown.Dir)
		fmt.Fprintf(out, "see the newest file in: %s\n", dir)
	}
	return nil
}
