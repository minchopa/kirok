package sinks

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

func TestAfterPicksOneTool(t *testing.T) {
	c := AfterConfig{Dir: t.TempDir(), Webhook: WebhookConfig{"http://127.0.0.1:1"}, Script: ScriptConfig{[]string{"/bin/true"}}, Orca: OrcaConfig{"/bin/true", "bot:x"}}
	for _, tool := range Tools {
		c.Tool = tool
		s := NewAfter(c, "", nil)
		if tool == ToolOff {
			if s != nil {
				t.Fatal("off")
			}
			continue
		}
		if s.Name() != tool {
			t.Fatal(tool, s.Name())
		}
		if _, ok := s.(*drafts); ok != IsCLI(tool) {
			t.Fatal(tool, "wrong kind")
		}
	}
}

// Drafts and notes in one folder tree never take each other for their own,
// the transcript is passed only when allowed, and calls stay off.
func TestDraftsBesideNotes(t *testing.T) {
	notes := t.TempDir()
	var c Config
	c.Markdown.Enabled, c.Markdown.Dir = true, notes
	prompts := make(chan string, 9)
	run := func(_ context.Context, prompt string, _ []byte) (json.RawMessage, error) {
		prompts <- prompt
		return json.RawMessage(`{"items":[{"ref":"t1","kind":"정리","draft":"초안 글"}]}`), nil
	}
	for i, include := range []bool{false, true} {
		d := New(c)
		d.AddAfter(AfterConfig{Tool: "claude", IncludeTranscript: include}, notes, run)
		if n := d.Dispatch(sample()); n != 2 {
			t.Fatal(n)
		}
		resent := sample()
		resent.Resent = true
		call := sample()
		call.Meta.FolderType = "call"
		if d.Dispatch(resent) != 1 || d.Dispatch(call) != 0 {
			t.Fatal("resent or call reached the CLI")
		}
		d.Close()
		if len(prompts) != 1 || strings.Contains(<-prompts, "private transcript") != include {
			t.Fatal("transcript", include)
		}
		md, _ := filepath.Glob(filepath.Join(notes, "*.md"))
		drafts, _ := filepath.Glob(filepath.Join(notes, DraftFolder, "*"))
		if len(md) != 1 || len(drafts) != 1 {
			t.Fatal(i, md, drafts)
		}
		b, _ := os.ReadFile(drafts[0])
		if strings.Contains(string(b), "kirok_id:") || !strings.Contains(string(b), "초안 글") {
			t.Fatal(string(b))
		}
	}
	// Even in the same folder the names do not match each other.
	note, draft := " abcdef-auto.md", " abcdef-auto 후속.md"
	for i := 1; i < 4; i++ {
		if strings.HasSuffix(draft, note) || strings.HasSuffix(note, draft) {
			t.Fatal(note, draft)
		}
		draft = fmt.Sprintf(" abcdef-auto 후속-r%d.md", i+1)
	}
}

func TestDraftsHourlyLimit(t *testing.T) {
	now := time.Now()
	calls := 0
	d := &drafts{tool: "claude", dir: t.TempDir(), now: func() time.Time { return now }, run: func(context.Context, string, []byte) (json.RawMessage, error) {
		calls++
		return json.RawMessage(`{"items":[]}`), nil
	}}
	rec := func(i int) Record {
		r := sample()
		r.ID = fmt.Sprintf("rec%d", i)
		return r
	}
	for i := range maxDraftsPerHour {
		if err := d.Deliver(t.Context(), rec(i)); err != nil {
			t.Fatal(err)
		}
	}
	if err := d.Deliver(t.Context(), rec(99)); err != CodeError("hourly_limit") || calls != maxDraftsPerHour {
		t.Fatal(err, calls)
	}
	now = now.Add(time.Hour)
	if err := d.Deliver(t.Context(), rec(99)); err != nil {
		t.Fatal(err)
	}
}

func TestWorkIsCut(t *testing.T) {
	var todo []string
	for range 50 {
		todo = append(todo, strings.Repeat("가", 2000))
	}
	r := NewRecord("x", "", "memo", "", summary.Meta{}, nil)
	r.Result, _ = json.Marshal(obj{"title": "t", "type": "memo", "summary": strings.Repeat("나", 9000), "memo_details": obj{"next_actions": todo}})
	w, err := workOf(r)
	if err != nil || len(w.Tasks) != maxWorkItems || len([]rune(w.Tasks[0].Task)) != maxWorkText+1 || len([]rune(w.Summary)) != 4001 {
		t.Fatal(err, len(w.Tasks))
	}
}
