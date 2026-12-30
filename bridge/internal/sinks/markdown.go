package sinks

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"

	"go.yaml.in/yaml/v3"
)

type document struct{ Title, Type, Summary, Body string }

func render(r Record) document {
	var doc document
	json.Unmarshal(r.Result, &doc)
	var data obj
	json.Unmarshal(r.Result, &data)
	var b strings.Builder
	b.WriteString("## 요약\n" + doc.Summary + "\n")
	details, _ := data[doc.Type+"_details"].(obj)
	for _, field := range []string{"decisions", "commitments", "action_items", "next_actions", "my_todos", "their_todos", "follow_ups", "sections"} {
		list, _ := details[field].([]any)
		for _, v := range list {
			if field == "sections" {
				section, _ := v.(obj)
				fmt.Fprintf(&b, "\n## %v\n", section["heading"])
				items, _ := section["items"].([]any)
				for _, item := range items {
					fmt.Fprintf(&b, "- %v\n", item)
				}
				continue
			}
			if task, ok := v.(obj); ok {
				v = fmt.Sprintf("%v (%v / %v)", task["task"], task["owner"], task["due"])
			}
			prefix := "- [ ] "
			switch field {
			case "decisions", "commitments":
				prefix = "- 결정·약속: "
			case "their_todos":
				prefix += "상대방: "
			}
			fmt.Fprintln(&b, prefix+fmt.Sprint(v))
		}
	}
	if root, ok := data["mindmap"].(obj); ok {
		b.WriteString("\n## 마인드맵\n")
		var node func(any, string)
		node = func(v any, indent string) {
			if m, ok := v.(obj); ok {
				fmt.Fprintf(&b, "%s- %v\n", indent, m["label"])
				children, _ := m["children"].([]any)
				for _, child := range children {
					node(child, indent+"  ")
				}
			} else {
				fmt.Fprintf(&b, "%s- %v\n", indent, v)
			}
		}
		node(root, "")
	}
	if r.Transcript != "" {
		b.WriteString("\n## 전사 전문\n" + r.Transcript + "\n")
	}
	doc.Body = b.String()
	return doc
}

type markdown struct{ dir string }

func (markdown) Name() string { return "markdown" }
func clean(s string) string {
	var b strings.Builder
	for _, c := range s {
		if unicode.IsControl(c) || strings.ContainsRune("/\\:*?\"<>|", c) {
			continue
		}
		if b.Len()+len(string(c)) > 150 {
			break
		}
		b.WriteRune(c)
	}
	return strings.Trim(b.String(), " .")
}

// openDir returns the absolute form of dir (which may start with ~/) and creates it.
func openDir(dir string) (string, error) {
	dir, err := absDir(dir)
	if err != nil {
		return "", err
	}
	return dir, os.MkdirAll(dir, 0700)
}

func absDir(dir string) (string, error) {
	if strings.HasPrefix(dir, "~/") {
		home, err := os.UserHomeDir()
		if err != nil {
			return "", err
		}
		dir = filepath.Join(home, dir[2:])
	}
	if !filepath.IsAbs(dir) {
		return "", errors.New("absolute directory required")
	}
	return filepath.Clean(dir), nil
}

// noteName is the "<date> <title>" part of a file name.
func noteName(r Record, title string) string {
	date := "Kirok"
	if t, err := time.Parse(time.RFC3339, r.Meta.RecordedAt); err == nil {
		date = t.Format("2006-01-02 1504")
	}
	return date + " " + clean(title)
}

// findNote returns the file in dir to write: the existing one that ends in
// suffix (whatever its title), is ours and was not edited, with its header,
// or else a name no file ends in yet. next is the header to be written.
func findNote(dir, prefix, suffix string, next obj, ours func(header obj) bool) (string, obj, error) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return "", nil, err
	}
	for i := 1; ; i++ {
		ending := suffix
		if i > 1 {
			ending = strings.TrimSuffix(suffix, ".md") + fmt.Sprintf("-r%d.md", i)
		}
		found := false
		for _, e := range entries {
			if !strings.HasSuffix(e.Name(), ending) {
				continue
			}
			found = true
			if !e.Type().IsRegular() {
				continue
			}
			old, err := os.ReadFile(filepath.Join(dir, e.Name()))
			if err != nil {
				return "", nil, err
			}
			header, body, ok := strings.Cut(string(old), "\n---\n")
			var meta obj
			if ok && yaml.Unmarshal([]byte(header), &meta) == nil && meta["kirok_body_sha"] == hash(body) && !headerEdited(header, meta, next) && ours(meta) {
				return e.Name(), meta, nil
			}
		}
		if !found {
			return prefix + ending, nil, nil
		}
	}
}

const headSHA = "kirok_head_sha"

// headerEdited tells whether the user changed the YAML header of a note.
func headerEdited(raw string, meta, next obj) bool {
	if sum, ok := meta[headSHA].(string); ok {
		head, ok := strings.CutSuffix(strings.TrimPrefix(raw, "---\n")+"\n", headSHA+": "+sum+"\n")
		return !ok || hash(head) != sum
	}
	// Written before 0.10.1, without the hash: any other value counts as the
	// user's. A new title or AI then makes one more note, which loses nothing.
	keys := slices.Collect(maps.Keys(meta))
	for k := range next {
		keys = append(keys, k)
	}
	return slices.ContainsFunc(keys, func(k string) bool {
		if k == "kirok_body_sha" {
			return false
		}
		was, had := meta[k]
		is, has := next[k]
		if had != has {
			return true
		}
		// Of a follow-up file: this changes by itself.
		if k == "status" && (was == "done" || was == "failed") {
			return false
		}
		return !sameValue(was, is)
	})
}

// sameValue compares two values of a header; how they are written down, and the
// order of a list, make no difference.
func sameValue(a, b any) bool {
	if x, ok := a.(string); ok {
		if y, ok := b.(string); ok {
			return x == y
		}
	}
	return valueText(a) == valueText(b)
}

func valueText(v any) string {
	switch v := v.(type) {
	case nil:
		return ""
	case time.Time:
		return v.UTC().Format(time.RFC3339Nano)
	case []any:
		var all []string
		for _, x := range v {
			all = append(all, valueText(x))
		}
		slices.Sort(all)
		return strings.Join(all, "\n")
	case []string:
		all := slices.Sorted(slices.Values(v))
		return strings.Join(all, "\n")
	}
	s := fmt.Sprint(v)
	if t, err := time.Parse(time.RFC3339, s); err == nil {
		return valueText(t)
	}
	if f, err := strconv.ParseFloat(s, 64); err == nil {
		return strconv.FormatFloat(f, 'g', -1, 64)
	}
	return s
}

// writeNote atomically writes dir/name (0600) with a YAML header.
func writeNote(ctx context.Context, dir, name string, header obj, body string) error {
	path := filepath.Join(dir, name)
	if filepath.Dir(path) != dir {
		return errors.New("unsafe path")
	}
	header["kirok_body_sha"] = hash(body)
	head, err := yaml.Marshal(header)
	if err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, ".kirok-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	_, err = fmt.Fprintf(f, "---\n%s%s: %s\n---\n%s", head, headSHA, hash(string(head)), body)
	closeErr := f.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	return os.Rename(f.Name(), path)
}

func noteHeader(r Record, doc document) obj {
	return obj{"kirok_id": r.ID, "template": r.Variant, "title": doc.Title, "type": doc.Type, "provider": r.Provider, "recorded_at": r.Meta.RecordedAt, "duration_min": r.Meta.DurationSec / 60, "speakers": r.Meta.Speakers, "tags": []string{"kirok", doc.Type}}
}

func (m markdown) Deliver(ctx context.Context, r Record) error {
	dir, err := openDir(m.dir)
	if err != nil {
		return err
	}
	doc := render(r)
	header := noteHeader(r, doc)
	name, _, err := findNote(dir, noteName(r, doc.Title), " "+clean(r.ID)+"-"+clean(r.Variant)+".md", header, func(h obj) bool {
		return h["kirok_id"] == r.ID && h["template"] == r.Variant
	})
	if err != nil {
		return err
	}
	return writeNote(ctx, dir, name, header, "# "+doc.Title+"\n\n"+doc.Body)
}
