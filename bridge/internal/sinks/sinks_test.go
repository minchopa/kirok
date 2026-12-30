package sinks

import (
	"context"
	"encoding/json"
	"fmt"
	"go.yaml.in/yaml/v3"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

func sample() Record {
	r := NewRecord("", "abcdef:v3:123", "auto", "private transcript", summary.Meta{}, nil)
	r.Result = json.RawMessage(`{"type":"memo","title":"../../unsafe","summary":"overview","memo_details":{"next_actions":["task"]},"mindmap":{"label":"root","children":[{"label":"branch"}]}}`)
	return r
}

func TestMarkdown(t *testing.T) {
	dir := t.TempDir()
	var c Config
	c.Markdown.Enabled = true
	c.Markdown.Dir = dir
	d := New(c)
	r := sample()
	d.Dispatch(r)
	r.Result = json.RawMessage(strings.Replace(string(r.Result), "overview", "changed", 1))
	d.Dispatch(r)
	d.Close()
	entries, err := os.ReadDir(dir)
	if err != nil || len(entries) != 1 {
		t.Fatal(entries, err)
	}
	path := filepath.Join(dir, entries[0].Name())
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"---\n", "kirok_id: abcdef", "changed", "  - branch", "- [ ] task", "private transcript"} {
		if !strings.Contains(string(b), want) {
			t.Errorf("missing %s", want)
		}
	}
	if err := os.WriteFile(path, append(b, '!'), 0600); err != nil {
		t.Fatal(err)
	}
	if err := (markdown{dir}).Deliver(t.Context(), r); err != nil {
		t.Fatal(err)
	}
	files, _ := os.ReadDir(dir)
	if len(files) != 2 {
		t.Fatal("user edit overwritten")
	}
}

func TestHindsightRetryAndPrivacy(t *testing.T) {
	var attempts atomic.Int32
	ids := make(chan string, 4)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.URL.Path != "/v1/default/banks/shared/memories" {
			t.Error("route")
		}
		var req struct {
			Items     []obj
			Operation string `json:"operation_id"`
		}
		if json.NewDecoder(r.Body).Decode(&req) != nil || len(req.Items) != 1 {
			t.Error("payload")
			return
		}
		item := req.Items[0]
		if item["document_id"] != "kirok:abcdef:auto" || item["update_mode"] != "replace" || strings.Contains(fmt.Sprint(item), "private transcript") {
			t.Error("privacy or identity")
		}
		ids <- req.Operation
		if attempts.Add(1) == 1 {
			w.WriteHeader(503)
		}
	}))
	defer srv.Close()
	var c Config
	c.Hindsight.Enabled = true
	c.Hindsight.URL = srv.URL
	off := false
	c.Hindsight.IncludeCall = &off
	d := New(c)
	r := sample()
	r.Meta.FolderType = "Call"
	if d.Dispatch(r) != 0 {
		t.Fatal("call meta")
	}
	r = sample()
	r.Result = json.RawMessage(`{"type":"call"}`)
	if d.Dispatch(r) != 0 {
		t.Fatal("call result")
	}
	d.Dispatch(sample())
	d.Close()
	if attempts.Load() != 2 || len(ids) != 2 {
		t.Fatal(attempts.Load())
	}
	if id := <-ids; len(id) != 36 || id != <-ids {
		t.Fatal("retry identity")
	}
	if (hindsight{"https://example.com", ""}).Deliver(context.Background(), sample()) == nil {
		t.Fatal("remote accepted")
	}
}

func TestNotionReplacement(t *testing.T) {
	t.Setenv("KIROK_NOTION_TOKEN", "fixture")
	var step atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		if r.Header.Get("Notion-Version") == "" || r.Header.Get("Authorization") != "Bearer "+"fixture" {
			t.Error("headers")
		}
		switch step.Add(1) {
		case 1:
			if r.URL.Path != "/v1/data_sources/db/query" || !strings.Contains(string(b), "kirok:abcdef:auto") {
				t.Error("query")
			}
			fmt.Fprint(w, `{"results":[{"id":"old"}]}`)
		case 2:
			if r.URL.Path != "/v1/pages" || r.Method != "POST" || !strings.Contains(string(b), "to_do") || !strings.Contains(string(b), "Kirok ID") || strings.Contains(string(b), "private transcript") {
				t.Error("page")
			}
			fmt.Fprint(w, `{"id":"new"}`)
		case 3:
			if r.URL.Path != "/v1/pages/old" || r.Method != "PATCH" || !strings.Contains(string(b), "in_trash") {
				t.Error("replacement")
			}
		}
	}))
	defer srv.Close()
	d := New(Config{})
	d.add(notion{srv.URL + "/v1", "db"}, Options{Enabled: true}, false)
	d.Dispatch(sample())
	d.Close()
	if step.Load() != 3 {
		t.Fatal(step.Load())
	}
}

func TestCallFolderAutoPrivacy(t *testing.T) {
	var c Config
	c.Markdown.Enabled = true
	c.Markdown.Dir = t.TempDir()
	off := false
	c.Markdown.IncludeCall = &off
	d := New(c)
	defer d.Close()
	r := sample()
	r.Meta.FolderType = "call"
	for _, typ := range []string{"interview", "meeting"} {
		r.Result = json.RawMessage(fmt.Sprintf(`{"type":%q}`, typ))
		if d.Dispatch(r) != 0 {
			t.Fatal(typ)
		}
	}
}

// Review P1: call recordings must never reach a sink that did not opt in explicitly.
func TestCallsExcludedUnlessExplicitlyTrue(t *testing.T) {
	var hits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { hits.Add(1) }))
	defer srv.Close()
	var c Config
	c.Markdown.Enabled = true
	c.Markdown.Dir = t.TempDir()
	c.Hindsight.Enabled = true
	c.Hindsight.URL = srv.URL
	on := true
	c.Hindsight.IncludeCall = &on // only hindsight opted in; markdown is unspecified
	d := New(c)
	calls := []Record{sample(), sample(), sample()}
	calls[0].Meta.FolderType = "call"
	calls[1].Result = json.RawMessage(`{"type":"call"}`)
	calls[2].Variant = "call"
	for i, r := range calls {
		if n := d.Dispatch(r); n != 1 {
			t.Fatalf("call signal %d dispatched to %d sinks, want 1 (explicit true only)", i, n)
		}
	}
	d.Close()
	if entries, _ := os.ReadDir(c.Markdown.Dir); len(entries) != 0 {
		t.Fatalf("unspecified markdown sink wrote %d call files", len(entries))
	}
	if hits.Load() != 3 {
		t.Fatalf("explicit-true hindsight got %d calls, want 3", hits.Load())
	}
	// Calls alias behaves the same, and explicit false still excludes.
	yes, no := true, false
	if !(Options{Calls: &yes}).CallsEnabled() || (Options{Calls: &no}).CallsEnabled() || (Options{}).CallsEnabled() {
		t.Fatal("calls alias / default")
	}
}

func TestPublicNames(t *testing.T) {
	var c Config
	c.Markdown.Enabled, c.Hindsight.Enabled, c.Notion.Enabled = true, true, true
	d := New(c)
	defer d.Close()
	if got := d.PublicNames(); !slices.Equal(got, []string{"markdown", OtherName, "notion"}) {
		t.Fatal(got)
	}
	none := New(Config{})
	defer none.Close()
	if got := none.PublicNames(); got == nil || len(got) != 0 {
		t.Fatal(got)
	}
}

// Only the header was edited, as a tag is added in a notes app. The note stays
// as it is and the new summary goes beside it.
func TestMarkdownHeaderEdit(t *testing.T) {
	for _, legacy := range []bool{false, true} {
		dir := t.TempDir()
		r := sample()
		r.Provider, r.Meta.DurationSec, r.Meta.RecordedAt = "claude", 5400, "2026-12-30T10:00:00+09:00"
		deliver := func(word string) {
			t.Helper()
			r.Result = json.RawMessage(strings.Replace(string(sample().Result), "overview", word, 1))
			if err := (markdown{dir}).Deliver(t.Context(), r); err != nil {
				t.Fatal(err)
			}
		}
		read := func() (all []string) {
			files, _ := filepath.Glob(filepath.Join(dir, "*.md"))
			for _, f := range files {
				b, _ := os.ReadFile(f)
				all = append(all, string(b))
			}
			return all
		}
		// As written by a bridge before 0.10.1.
		old := func() {
			if !legacy {
				return
			}
			files, _ := filepath.Glob(filepath.Join(dir, "*.md"))
			b, _ := os.ReadFile(files[0])
			_ = os.WriteFile(files[0], []byte(regexp.MustCompile(`(?m)^kirok_head_sha: .*\n`).ReplaceAllString(string(b), "")), 0o600)
		}
		deliver("one")
		old()
		deliver("two")
		if all := read(); len(all) != 1 || !strings.Contains(all[0], "two") {
			t.Fatalf("legacy %v: untouched note not replaced: %d", legacy, len(all))
		}
		old()
		files, _ := filepath.Glob(filepath.Join(dir, "*.md"))
		note := files[0]
		b, _ := os.ReadFile(note)
		for _, edit := range [][2]string{{"tags:\n", "tags:\n    - mytag\n"}, {"---\n", "---\nmine: 1\n"}, {"---\n", "---\nstatus: done\n"}, {"---\n", "---\nstatus: failed\n"}, {"---\n", "---\nmine: null\n"}, {"title: ", "title: my "}, {"duration_min: 90", "duration_min: 91"}, {"provider: claude\n", ""}} {
			files, _ := filepath.Glob(filepath.Join(dir, "*.md"))
			for _, f := range files {
				_ = os.Remove(f)
			}
			edited := strings.Replace(string(b), edit[0], edit[1], 1)
			if edited == string(b) {
				t.Fatalf("%q is not in\n%s", edit[0], b)
			}
			_ = os.WriteFile(note, []byte(edited), 0o600)
			deliver("three")
			deliver("four")
			all := read()
			if len(all) != 2 || (all[0] != edited && all[1] != edited) || !strings.Contains(all[0]+all[1], "four") || strings.Contains(all[0]+all[1], "three") {
				t.Errorf("legacy %v, %q: %d notes", legacy, edit[1], len(all))
			}
		}
	}
}

// A note without the hash that another program only wrote down differently is
// not an edited one.
func TestMarkdownHeaderReformatted(t *testing.T) {
	r := sample()
	r.Provider, r.Meta.DurationSec, r.Meta.RecordedAt = "claude", 5400, "2026-12-30T10:00:00+09:00"
	next := noteHeader(r, render(r))
	b, _ := yaml.Marshal(next)
	same := string(b)
	for _, edit := range [][2]string{
		{"", ""},
		{"duration_min: 90", "duration_min: 90.0"},
		{`recorded_at: "2026-12-30T10:00:00+09:00"`, "recorded_at: 2026-12-30T01:00:00Z"},
		{"    - kirok\n    - memo\n", "    - memo\n    - kirok\n"},
		{"tags:\n    - kirok\n    - memo\n", "tags: [memo, kirok]\n"},
		{"provider: claude", `provider: "claude"`},
	} {
		if !strings.Contains(same, edit[0]) {
			t.Fatalf("%q is not in\n%s", edit[0], same)
		}
		raw := strings.Replace(same, edit[0], edit[1], 1)
		var meta obj
		if err := yaml.Unmarshal([]byte(raw), &meta); err != nil {
			t.Fatal(err)
		}
		if headerEdited(raw, meta, next) {
			t.Errorf("%q", edit[1])
		}
	}
}

// Follow-up files from before the hash: finishing a failed one still replaces it.
func TestDraftsHeaderEdit(t *testing.T) {
	head := func(status, tool string) obj {
		return obj{"kirok_followup_of": "a", "template": "memo", "status": status, "tool": tool, "recorded_at": ""}
	}
	if headerEdited("", head("failed", "claude"), head("done", "claude")) {
		t.Error("status")
	}
	if !headerEdited("", head("done", "claude"), head("done", "codex")) || !headerEdited("", head("mine", "claude"), head("done", "claude")) {
		t.Error("edited")
	}
}
