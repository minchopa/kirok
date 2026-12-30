package library

import (
	"encoding/json"
	"errors"
	"maps"
	"regexp"
	"slices"
	"strings"
	"time"
	"unicode"
	"unicode/utf16"
	"unicode/utf8"
)

// The fields the web can change, in the order they are shown.
var fields = []string{"title", "note", "tags", "summary"}

// Limits for what the web can write, in UTF-16 units like the app counts.
const (
	maxTitle   = 200
	maxNote    = 20000
	maxTags    = 10
	maxTag     = 30
	maxSummary = 20000
	maxBase    = 64
	// maxTodos is how many checks one request may carry.
	maxTodos = 500
)

// A to-do is a field of its own, "todo:<id>". The phone makes the id from the
// to-do's text, so a check made before a new summary cannot land on another one.
const todoField = "todo:"

var todoIDRe = regexp.MustCompile(`^[0-9a-f]{64}$`)

// Actions on a recording.
const (
	ActionTrash   = "trash"
	ActionRestore = "restore"
	ActionPurge   = "purge"
)

// Set holds new values; nil means unchanged.
type Set struct {
	Title   *string   `json:"title,omitempty"`
	Note    *string   `json:"note,omitempty"`
	Tags    *[]string `json:"tags,omitempty"`
	Summary *string   `json:"summary,omitempty"`
	// Todos holds checks by to-do id. It is replaced, never written into:
	// copies of a Set share it.
	Todos map[string]bool `json:"todos,omitempty"`
}

func (s *Set) has(f string) bool {
	if id, ok := strings.CutPrefix(f, todoField); ok {
		_, has := s.Todos[id]
		return has
	}
	switch f {
	case "title":
		return s.Title != nil
	case "note":
		return s.Note != nil
	case "tags":
		return s.Tags != nil
	case "summary":
		return s.Summary != nil
	}
	return false
}

// copyField takes f from src; a nil value there clears it.
func (s *Set) copyField(src *Set, f string) {
	if id, ok := strings.CutPrefix(f, todoField); ok {
		todos := maps.Clone(s.Todos)
		if done, has := src.Todos[id]; has {
			if todos == nil {
				todos = map[string]bool{}
			}
			todos[id] = done
		} else {
			delete(todos, id)
		}
		if len(todos) == 0 {
			todos = nil
		}
		s.Todos = todos
		return
	}
	switch f {
	case "title":
		s.Title = src.Title
	case "note":
		s.Note = src.Note
	case "tags":
		s.Tags = src.Tags
	case "summary":
		s.Summary = src.Summary
	}
}

func (s *Set) clear(f string) { s.copyField(&Set{}, f) }

func (s *Set) names() []string {
	out := []string{}
	for _, f := range fields {
		if s.has(f) {
			out = append(out, f)
		}
	}
	for _, id := range slices.Sorted(maps.Keys(s.Todos)) {
		out = append(out, todoField+id)
	}
	return out
}

// pending names what waits for the phone, all to-do checks as one.
func (s *Set) pending() []string {
	out := slices.DeleteFunc(s.names(), func(f string) bool { return strings.HasPrefix(f, todoField) })
	if len(s.Todos) > 0 {
		out = append(out, "todos")
	}
	return out
}

func (s *Set) sameField(o *Set, f string) bool {
	if !s.has(f) || !o.has(f) {
		return false
	}
	if id, ok := strings.CutPrefix(f, todoField); ok {
		return s.Todos[id] == o.Todos[id]
	}
	switch f {
	case "title":
		return *s.Title == *o.Title
	case "note":
		return *s.Note == *o.Note
	case "tags":
		return slices.Equal(*s.Tags, *o.Tags)
	}
	return *s.Summary == *o.Summary
}

// InputError is a rejected value; its text is safe to show.
type InputError struct{ Reason string }

func (e *InputError) Error() string { return e.Reason }

func badInput(reason string) error { return &InputError{reason} }

// ParseSet reads and checks the "set" object of a web request.
func ParseSet(raw json.RawMessage) (*Set, error) {
	var m map[string]json.RawMessage
	if err := json.Unmarshal(raw, &m); err != nil || len(m) == 0 {
		return nil, badInput("set must be an object with at least one field")
	}
	set := &Set{}
	text := func(name string, v json.RawMessage, max int, lines bool) (*string, error) {
		var s *string
		if json.Unmarshal(v, &s) != nil || s == nil {
			return nil, badInput(name + " must be text")
		}
		return s, checkText(name, *s, max, lines)
	}
	for k, v := range m {
		var err error
		switch k {
		case "title":
			if set.Title, err = text(k, v, maxTitle, false); err == nil {
				t := strings.TrimSpace(*set.Title)
				set.Title = &t
				if t == "" {
					err = badInput("title must not be empty")
				}
			}
		case "note":
			set.Note, err = text(k, v, maxNote, true)
		case "summary":
			set.Summary, err = text(k, v, maxSummary, true)
		case "tags":
			var in []string
			if json.Unmarshal(v, &in) != nil || in == nil {
				return nil, badInput("tags must be a list of text")
			}
			tags := []string{}
			for _, t := range in {
				if err := checkText("tag", t, maxTag, false); err != nil {
					return nil, err
				}
				if t = strings.TrimSpace(t); t != "" && !slices.Contains(tags, t) {
					tags = append(tags, t)
				}
			}
			if len(tags) > maxTags {
				return nil, badInput("at most 10 tags")
			}
			set.Tags = &tags
		case "todos":
			var in map[string]*bool
			if json.Unmarshal(v, &in) != nil || len(in) == 0 || len(in) > maxTodos {
				return nil, badInput("todos must be an object of to-do checks")
			}
			set.Todos = map[string]bool{}
			for id, done := range in {
				if !todoIDRe.MatchString(id) || done == nil {
					return nil, badInput("todos must be an object of to-do checks")
				}
				set.Todos[id] = *done
			}
		default:
			err = badInput("set holds an unknown field")
		}
		if err != nil {
			return nil, err
		}
	}
	return set, nil
}

func checkText(name, s string, max int, lines bool) error {
	if len(utf16.Encode([]rune(s))) > max {
		return badInput(name + " is too long")
	}
	for _, r := range s {
		if unicode.IsControl(r) && !(lines && (r == '\n' || r == '\t')) {
			return badInput(name + " must not contain control characters")
		}
	}
	return nil
}

// rawDoc keeps every field of a document, known or not.
type rawDoc map[string]json.RawMessage

// parsed is the part of a document the bridge looks at.
type parsed struct {
	raw       rawDoc
	summaries []rawDoc
	primary   int // index into summaries, -1 = none
	at        time.Time
	vals      Set // current values; Summary is nil without a primary summary
	base      map[string]string
	trashed   bool
}

type summaryView struct {
	Summary  string `json:"summary"`
	OneLiner string `json:"one_liner"`
	Sections []struct {
		Heading string   `json:"heading"`
		Items   []string `json:"items"`
	} `json:"sections"`
	Todos []struct {
		ID   string `json:"id"`
		Text string `json:"text"`
		Done bool   `json:"done"`
	} `json:"todos"`
	Events []struct {
		Title string `json:"title"`
		Place string `json:"place"`
	} `json:"events"`
}

var errBadDoc = errors.New("not a version 1 document")

// parseDoc checks what the web viewer relies on and leaves the rest alone.
func parseDoc(body []byte, uid string) (*parsed, error) {
	if !utf8.Valid(body) {
		return nil, errBadDoc
	}
	p := &parsed{primary: -1, base: map[string]string{}}
	if json.Unmarshal(body, &p.raw) != nil || p.raw == nil {
		return nil, errBadDoc
	}
	ok := true
	get := func(m rawDoc, k string, v any) {
		if raw := m[k]; raw != nil && json.Unmarshal(raw, v) != nil {
			ok = false
		}
	}
	var v int
	var id, title, note, at string
	tags := []string{}
	get(p.raw, "v", &v)
	get(p.raw, "uid", &id)
	get(p.raw, "title", &title)
	get(p.raw, "note", &note)
	get(p.raw, "tags", &tags)
	get(p.raw, "recorded_at", &at)
	get(p.raw, "trashed", &p.trashed)
	get(p.raw, "base", &p.base)
	get(p.raw, "summaries", &p.summaries)
	var lines []struct {
		Text string `json:"text"`
	}
	get(p.raw, "transcript", &lines)
	if !ok || v != 1 || id != uid {
		return nil, errBadDoc
	}
	for f, b := range p.base {
		if len(utf16.Encode([]rune(b))) > maxBase {
			return nil, errBadDoc
		}
		if b == "" {
			delete(p.base, f)
		}
	}
	p.vals = Set{Title: &title, Note: &note, Tags: &tags}
	for i, s := range p.summaries {
		var primary bool
		var sv summaryView
		get(s, "primary", &primary)
		if b, err := json.Marshal(s); err != nil || json.Unmarshal(b, &sv) != nil {
			ok = false
		}
		if primary && p.primary < 0 {
			p.primary = i
			p.vals.Summary = &sv.Summary
		}
		for _, t := range sv.Todos {
			if todoIDRe.MatchString(t.ID) {
				if p.vals.Todos == nil {
					p.vals.Todos = map[string]bool{}
				}
				p.vals.Todos[t.ID] = t.Done
			}
		}
	}
	if !ok {
		return nil, errBadDoc
	}
	p.at, _ = time.Parse(time.RFC3339, at)
	return p, nil
}

func mustJSON(v any) json.RawMessage {
	b, err := json.Marshal(v)
	if err != nil {
		panic(err) // only plain values get here
	}
	return b
}

// markOf is what an edit of f is made from; "" means f cannot be edited. A
// check has no mark from the phone: the value the web saw is the mark.
func (p *parsed) markOf(f string) string {
	id, ok := strings.CutPrefix(f, todoField)
	if !ok {
		return p.base[f]
	}
	done, has := p.vals.Todos[id]
	switch {
	case !has:
		return ""
	case done:
		return "1"
	}
	return "0"
}

// check shows the pending checks. One whose to-do is gone shows nowhere.
func (p *parsed) check(checks map[string]bool) {
	if len(checks) == 0 {
		return
	}
	changed := false
	for _, s := range p.summaries {
		var todos []rawDoc
		if json.Unmarshal(s["todos"], &todos) != nil {
			continue
		}
		hit := false
		for _, t := range todos {
			var id string
			_ = json.Unmarshal(t["id"], &id)
			if done, has := checks[id]; has && p.vals.has(todoField+id) {
				t["done"], hit = mustJSON(done), true
				p.vals.copyField(&Set{Todos: checks}, todoField+id)
			}
		}
		if hit {
			s["todos"], changed = mustJSON(todos), true
		}
	}
	if changed {
		p.raw["summaries"] = mustJSON(p.summaries)
	}
}

// overlay shows the pending edit e on top of what the phone sent.
func (p *parsed) overlay(e *Edit) {
	if e == nil {
		return
	}
	if e.Set.Title != nil {
		p.raw["title"], p.vals.Title = mustJSON(e.Set.Title), e.Set.Title
		p.raw["title_auto"] = json.RawMessage("false")
	}
	if e.Set.Note != nil {
		p.raw["note"], p.vals.Note = mustJSON(e.Set.Note), e.Set.Note
	}
	if e.Set.Tags != nil {
		p.raw["tags"], p.vals.Tags = mustJSON(e.Set.Tags), e.Set.Tags
	}
	if e.Set.Summary != nil && p.primary >= 0 {
		p.summaries[p.primary]["summary"], p.vals.Summary = mustJSON(e.Set.Summary), e.Set.Summary
		p.raw["summaries"] = mustJSON(p.summaries)
	}
	p.check(e.Set.Todos)
	if e.Action != "" {
		p.trashed = e.Action != ActionRestore
		p.raw["trashed"] = mustJSON(p.trashed)
	}
}

// main returns the primary summary, or the first one.
func (p *parsed) main() (v summaryView) {
	i := max(p.primary, 0)
	if i < len(p.summaries) {
		b, _ := json.Marshal(p.summaries[i])
		_ = json.Unmarshal(b, &v)
	}
	return v
}

const snippetRunes = 160

// item is the list entry of the document, before any pending edit.
func (p *parsed) item() rawDoc {
	it := rawDoc{}
	for k, v := range p.raw {
		switch k {
		case "summaries", "transcript", "note", "base":
		default:
			it[k] = v
		}
	}
	m := p.main()
	done := 0
	for _, t := range m.Todos {
		if t.Done {
			done++
		}
	}
	it["snippet"] = mustJSON(snippet(m.Summary))
	it["todo_count"] = mustJSON(len(m.Todos))
	it["todo_done"] = mustJSON(done)
	it["event_count"] = mustJSON(len(m.Events))
	return it
}

func snippet(s string) string {
	r := []rune(strings.Join(strings.Fields(s), " "))
	return string(r[:min(len(r), snippetRunes)])
}

const matchRunes = 80

// search reports whether every word of terms (lower case) occurs somewhere,
// and the text around the first one.
func (p *parsed) search(terms []string) (match string, ok bool) {
	texts := []string{*p.vals.Title, strings.Join(*p.vals.Tags, " ")}
	for _, s := range p.summaries {
		var v summaryView
		b, _ := json.Marshal(s)
		_ = json.Unmarshal(b, &v)
		parts := []string{v.Summary, v.OneLiner}
		for _, sec := range v.Sections {
			parts = append(append(parts, sec.Heading), sec.Items...)
		}
		for _, t := range v.Todos {
			parts = append(parts, t.Text)
		}
		for _, e := range v.Events {
			parts = append(parts, e.Title, e.Place)
		}
		texts = append(texts, strings.Join(parts, "\n"))
	}
	texts = append(texts, *p.vals.Note)
	var lines []struct {
		Text string `json:"text"`
	}
	_ = json.Unmarshal(p.raw["transcript"], &lines)
	var b strings.Builder
	for _, l := range lines {
		b.WriteString(l.Text)
		b.WriteByte('\n')
	}
	texts = append(texts, b.String())

	left := slices.Clone(terms)
	for _, t := range texts {
		low := lower(t)
		left = slices.DeleteFunc(left, func(term string) bool {
			i := strings.Index(low, term)
			if i >= 0 && match == "" {
				match = around(t, utf8.RuneCountInString(low[:i]), utf8.RuneCountInString(term))
			}
			return i >= 0
		})
		if len(left) == 0 {
			return match, true
		}
	}
	return "", false
}

// lower maps rune by rune, so positions in the result fit the original.
func lower(s string) string { return strings.Map(unicode.ToLower, s) }

func around(s string, at, n int) string {
	r := []rune(s)
	from, to := max(at-matchRunes, 0), min(at+n+matchRunes, len(r))
	return strings.Join(strings.Fields(string(r[from:to])), " ")
}
