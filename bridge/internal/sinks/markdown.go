package sinks

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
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

func (m markdown) Deliver(ctx context.Context, r Record) error {
	dir := m.dir
	if strings.HasPrefix(dir, "~/") {
		home, err := os.UserHomeDir()
		if err != nil {
			return err
		}
		dir = filepath.Join(home, dir[2:])
	}
	if !filepath.IsAbs(dir) {
		return errors.New("absolute directory required")
	}
	dir = filepath.Clean(dir)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	doc := render(r)
	date := "Kirok"
	if t, err := time.Parse(time.RFC3339, r.Meta.RecordedAt); err == nil {
		date = t.Format("2006-01-02 1504")
	}
	suffix := " " + clean(r.ID) + "-" + clean(r.Variant) + ".md"
	var name string
	entries, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	for i := 1; ; i++ {
		ending := suffix
		if i > 1 {
			ending = strings.TrimSuffix(suffix, ".md") + fmt.Sprintf("-r%d.md", i)
		}
		name = date + " " + clean(doc.Title) + ending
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
				return err
			}
			header, body, ok := strings.Cut(string(old), "\n---\n")
			var meta map[string]any
			if ok && yaml.Unmarshal([]byte(header), &meta) == nil && meta["kirok_body_sha"] == hash(body) && meta["kirok_id"] == r.ID && meta["template"] == r.Variant {
				name = e.Name()
				found = false
				break
			}
		}
		if !found {
			break
		}
	}
	path := filepath.Join(dir, name)
	if filepath.Dir(path) != dir {
		return errors.New("unsafe path")
	}
	body := "# " + doc.Title + "\n\n" + doc.Body
	header, err := yaml.Marshal(obj{"kirok_id": r.ID, "template": r.Variant, "title": doc.Title, "type": doc.Type, "provider": r.Provider, "recorded_at": r.Meta.RecordedAt, "duration_min": r.Meta.DurationSec / 60, "speakers": r.Meta.Speakers, "tags": []string{"kirok", doc.Type}, "kirok_body_sha": hash(body)})
	if err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, ".kirok-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	_, err = fmt.Fprintf(f, "---\n%s---\n%s", header, body)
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
