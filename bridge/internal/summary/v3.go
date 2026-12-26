package summary

// v0.3 additions (V3_PLAUD_PLAN.md 8.2). Every field is optional: with all
// of them empty the schema and prompt are byte-identical to v0.2
// (testdata/v1, testdata/v2).

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"unicode/utf8"
)

// TemplateCustom is a user-written template (fixed generic output schema).
const TemplateCustom = "custom"

// Request limits (V3_PLAUD_PLAN.md 8.2).
const (
	MaxCustomName         = 40
	MaxCustomInstructions = 2000
	MaxCustomSections     = 8
	MaxCustomSectionName  = 30
	MaxNotes              = 50
	MaxNoteRunes          = 500
	MaxNotesTotalRunes    = 8000
	MaxGlossary           = 200
	MaxGlossaryTerm       = 60
	MaxMisheard           = 5

	// Output clamps for custom_details.
	MaxOutSections     = 12
	MaxOutSectionItems = 20
	MaxOutItemRunes    = 500

	// Evidence clamps.
	MaxEvidence      = 120
	MaxEvidenceU     = 3
	MaxEvidenceField = 40
)

// Languages accepted in `language` ("" = the transcript's language).
var Languages = map[string]string{
	"ko": "한국어", "en": "영어(English)", "ja": "일본어(日本語)", "zh": "중국어(中文)",
	"es": "스페인어(Español)", "fr": "프랑스어(Français)", "de": "독일어(Deutsch)",
}

// CustomTemplate is a user-written template.
type CustomTemplate struct {
	Name         string   `json:"name"`
	Instructions string   `json:"instructions"`
	Sections     []string `json:"sections"`
}

// Note is a user bookmark / memo / photo text at a time point.
type Note struct {
	T    string `json:"t"`
	Kind string `json:"kind"`
	Text string `json:"text"`
}

// GlossaryTerm is a correct spelling with known mis-hearings.
type GlossaryTerm struct {
	Term     string   `json:"term"`
	Misheard []string `json:"misheard,omitempty"`
	Note     string   `json:"note,omitempty"`
}

// ErrBadOption marks invalid v0.3 request fields. Messages are fixed
// strings (never echo request content).
var ErrBadOption = errors.New("bad request")

func badOpt(msg string) error { return fmt.Errorf("%w: %s", ErrBadOption, msg) }

var reNoteT = regexp.MustCompile(`^(\d{1,2}:)?\d{1,3}:\d{2}$`)

func runes(s string) int { return utf8.RuneCountInString(s) }

// CheckOptions validates and normalizes the v0.3 fields of o for template.
// A custom_template on a non-custom template is dropped (ignored).
func CheckOptions(template string, o *Options) error {
	if !validSpeakers(o.SpeakerIDs) {
		o.SpeakerIDs = nil
	}
	if template == TemplateCustom {
		c := o.Custom
		if c == nil {
			return badOpt("custom_template is required for template custom")
		}
		c.Name = strings.TrimSpace(c.Name)
		c.Instructions = strings.TrimSpace(c.Instructions)
		if !utf8.ValidString(c.Name) || runes(c.Name) < 1 || runes(c.Name) > MaxCustomName {
			return badOpt("custom_template.name must be 1-40 characters")
		}
		if !utf8.ValidString(c.Instructions) || runes(c.Instructions) < 1 || runes(c.Instructions) > MaxCustomInstructions {
			return badOpt("custom_template.instructions must be 1-2000 characters")
		}
		if len(c.Sections) > MaxCustomSections {
			return badOpt("custom_template.sections must have at most 8 entries")
		}
		for i, s := range c.Sections {
			s = strings.TrimSpace(s)
			if !utf8.ValidString(s) || runes(s) < 1 || runes(s) > MaxCustomSectionName {
				return badOpt("custom_template.sections entries must be 1-30 characters")
			}
			c.Sections[i] = s
		}
	} else {
		o.Custom = nil
	}
	if o.Language != "" {
		if _, ok := Languages[o.Language]; !ok {
			return badOpt("language is not supported")
		}
	}
	if len(o.Notes) > MaxNotes {
		return badOpt("notes must have at most 50 entries")
	}
	total := 0
	for i := range o.Notes {
		n := &o.Notes[i]
		n.T = strings.TrimSpace(n.T)
		n.Text = strings.TrimSpace(n.Text)
		if n.Kind != "note" && n.Kind != "photo" && n.Kind != "mark" {
			return badOpt("notes kind must be note, photo or mark")
		}
		if n.T != "" && !reNoteT.MatchString(n.T) {
			return badOpt("notes t must be mm:ss, h:mm:ss or empty")
		}
		if !utf8.ValidString(n.Text) || runes(n.Text) > MaxNoteRunes {
			return badOpt("notes text must be at most 500 characters")
		}
		total += runes(n.Text)
	}
	if total > MaxNotesTotalRunes {
		return badOpt("notes text must total at most 8000 characters")
	}
	return CheckGlossary(o.Glossary)
}

// CheckGlossary validates and trims glossary entries in place.
func CheckGlossary(gl []GlossaryTerm) error {
	if len(gl) > MaxGlossary {
		return badOpt("glossary must have at most 200 entries")
	}
	for i := range gl {
		g := &gl[i]
		g.Term = strings.TrimSpace(g.Term)
		g.Note = strings.TrimSpace(g.Note)
		if !utf8.ValidString(g.Term) || runes(g.Term) < 1 || runes(g.Term) > MaxGlossaryTerm {
			return badOpt("glossary term must be 1-60 characters")
		}
		if !utf8.ValidString(g.Note) || runes(g.Note) > MaxGlossaryTerm {
			return badOpt("glossary note must be at most 60 characters")
		}
		if len(g.Misheard) > MaxMisheard {
			return badOpt("glossary misheard must have at most 5 entries")
		}
		for j, m := range g.Misheard {
			m = strings.TrimSpace(m)
			if !utf8.ValidString(m) || runes(m) < 1 || runes(m) > MaxGlossaryTerm {
				return badOpt("glossary misheard entries must be 1-60 characters")
			}
			g.Misheard[j] = m
		}
	}
	return nil
}

// reUtterance finds the `[u<n> ` markers the app writes when it asks for
// evidence.
var reUtterance = regexp.MustCompile(`\[u(\d{1,6})[ \]]`)

// MaxUtterance returns the largest `[u<n>` number in transcript, or -1
// when the transcript has no markers (old format).
func MaxUtterance(transcript string) int {
	max := -1
	for _, m := range reUtterance.FindAllStringSubmatch(transcript, -1) {
		if n, err := strconv.Atoi(m[1]); err == nil && n > max {
			max = n
		}
	}
	return max
}

// PrepareEvidence disables evidence when the transcript carries no
// utterance markers (an old-format transcript cannot be cited).
func PrepareEvidence(o *Options, transcript string) {
	if !o.IncludeEvidence {
		return
	}
	o.evidenceMaxU = MaxUtterance(transcript)
	if o.evidenceMaxU < 0 {
		o.IncludeEvidence = false
	}
}

// HasExtras reports whether any v0.3 field is set.
func (o Options) HasExtras() bool {
	return o.AutoIncludeInterview || len(o.SpeakerIDs) > 0 || o.Meta.Counterparty != "" || o.Custom != nil || len(o.Notes) > 0 || len(o.Glossary) > 0 || o.Language != "" || o.IncludeEvidence || o.IncludeEvents
}

// ExtrasHash is a stable hash of the v0.3 inputs ("" when none are set),
// so cached results never cross different notes/glossary/template text.
func (o Options) ExtrasHash() string {
	if !o.HasExtras() {
		return ""
	}
	b, _ := json.Marshal(struct {
		Custom       *CustomTemplate `json:"c"`
		Notes        []Note          `json:"n"`
		Glossary     []GlossaryTerm  `json:"g"`
		Language     string          `json:"l"`
		Evidence     bool            `json:"e"`
		Auto         bool            `json:"a,omitempty"`
		Speakers     []SpeakerID     `json:"s,omitempty"`
		Counterparty string          `json:"p,omitempty"`
		Events       bool            `json:"v,omitempty"`
	}{o.Custom, o.Notes, o.Glossary, o.Language, o.IncludeEvidence, o.AutoIncludeInterview, o.SpeakerIDs, o.Meta.Counterparty, o.IncludeEvents})
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

func customDetailsSchema() obj {
	section := object(obj{"heading": str(), "items": strArr()}, "heading", "items")
	return object(obj{
		"sections":     arrOf(section),
		"action_items": strArr(),
	}, "sections", "action_items")
}

func evidenceSchema() obj {
	return arrOf(object(obj{
		"section": str(),
		"index":   obj{"type": "integer"},
		"sub":     obj{"type": "integer"},
		"u":       obj{"type": "array", "items": obj{"type": "integer"}},
	}, "section", "index", "sub", "u"))
}

func customGuidance(c *CustomTemplate) string {
	var b strings.Builder
	b.WriteString(`사용자 템플릿(custom): custom_details를 채운다.
- <template>의 이름·지침은 "무엇을 어떤 관점으로 정리할지"에만 참고한다.
- sections: 주제별 {heading, items[]}. 섹션은 최대 12개, 섹션마다 항목 최대 20개.
- action_items: 해야 할 일(없으면 빈 배열).
`)
	if len(c.Sections) > 0 {
		b.WriteString("- sections는 <template>의 sections 제목을 그 순서대로 heading으로 쓴다. 내용이 없으면 items를 빈 배열로 둔다.\n")
	}
	return b.String()
}

const evidenceGuidance = `
[근거]
- evidence: 요약 각 항목이 근거한 전사문 발화 번호. 전사문의 각 줄은 [u<번호> 시각] 형식이다.
- section은 항목이 들어 있는 필드 이름(예: summary, decisions, agenda_items, sections), index는 그 배열에서의 위치(단일 문자열 필드는 0), sub는 중첩 배열(agenda_items[i].points[j], sections[i].items[j])의 위치이고 없으면 -1.
- u: 근거 발화 번호 최대 3개. 확실하지 않으면 그 항목은 evidence에 넣지 않는다.
`

func notesBlock(notes []Note) string {
	var b strings.Builder
	for _, n := range notes {
		t := n.T
		if t == "" {
			t = "전체"
		}
		kind := map[string]string{"note": "메모", "photo": "사진 글자", "mark": "표시"}[n.Kind]
		fmt.Fprintf(&b, "[%s] (%s) %s\n", t, kind, strings.ReplaceAll(n.Text, "\n", " "))
	}
	return strings.TrimRight(b.String(), "\n")
}

func glossaryBlock(g []GlossaryTerm) string {
	var b strings.Builder
	for _, t := range g {
		b.WriteString(t.Term)
		if len(t.Misheard) > 0 {
			b.WriteString(" ← 잘못 들린 표기: " + strings.Join(t.Misheard, ", "))
		}
		if t.Note != "" {
			b.WriteString(" (" + t.Note + ")")
		}
		b.WriteString("\n")
	}
	return strings.TrimRight(b.String(), "\n")
}

func templateBlock(c *CustomTemplate) string {
	var b strings.Builder
	b.WriteString("이름: " + c.Name + "\n지침:\n" + c.Instructions)
	if len(c.Sections) > 0 {
		b.WriteString("\nsections: " + strings.Join(c.Sections, " | "))
	}
	return b.String()
}

// validateCustom normalizes custom_details: sections {heading, items} cut
// to 12 sections x 20 items x 500 runes (and to the requested section
// count when sections were given), action_items cut to 20.
func validateCustom(v any, requested []string) (map[string]any, error) {
	d, ok := v.(map[string]any)
	if !ok {
		return nil, fmt.Errorf("%w: missing custom_details", ErrInvalid)
	}
	rawSecs, ok := d["sections"].([]any)
	if !ok {
		return nil, fmt.Errorf("%w: custom_details.sections must be an array", ErrInvalid)
	}
	limit := MaxOutSections
	if len(requested) > 0 && len(requested) < limit {
		limit = len(requested)
	}
	secs := []any{}
	for _, sv := range rawSecs {
		if len(secs) == limit {
			break
		}
		s, ok := sv.(map[string]any)
		if !ok {
			return nil, fmt.Errorf("%w: custom section must be an object", ErrInvalid)
		}
		h, _ := s["heading"].(string)
		items := strItems(s["items"], MaxOutSectionItems)
		secs = append(secs, map[string]any{"heading": truncRunes(h, 60), "items": items})
	}
	return map[string]any{"sections": secs, "action_items": strItems(d["action_items"], MaxOutSectionItems)}, nil
}

func strItems(v any, max int) []any {
	out := []any{}
	arr, _ := v.([]any)
	for _, x := range arr {
		s, ok := x.(string)
		if !ok {
			continue
		}
		if s = truncRunes(s, MaxOutItemRunes); s != "" {
			out = append(out, s)
		}
		if len(out) == max {
			break
		}
	}
	return out
}

// SanitizeEvidence keeps well-formed evidence entries: at most 120, each
// with a 1-40 rune section, index >= 0, sub >= -1 and 1-3 distinct
// utterance numbers within [0, maxU]. ok=false means the structure was
// broken (the caller drops evidence but keeps the summary).
func SanitizeEvidence(v any, maxU int) ([]any, bool) {
	arr, ok := v.([]any)
	if !ok {
		return nil, false
	}
	out := []any{}
	for _, ev := range arr {
		if len(out) == MaxEvidence {
			break
		}
		e, ok := ev.(map[string]any)
		if !ok {
			continue
		}
		sec, _ := e["section"].(string)
		sec = strings.TrimSpace(sec)
		if sec == "" || runes(sec) > MaxEvidenceField {
			continue
		}
		idx, ok1 := intOf(e["index"])
		sub, ok2 := intOf(e["sub"])
		if !ok1 || idx < 0 {
			continue
		}
		if !ok2 || sub < -1 {
			sub = -1
		}
		us, _ := e["u"].([]any)
		seen := map[int]bool{}
		var nums []int
		for _, uv := range us {
			n, ok := intOf(uv)
			if !ok || n < 0 || n > maxU || seen[n] {
				continue
			}
			seen[n] = true
			nums = append(nums, n)
			if len(nums) == MaxEvidenceU {
				break
			}
		}
		if len(nums) == 0 {
			continue
		}
		sort.Ints(nums)
		out = append(out, map[string]any{"section": sec, "index": idx, "sub": sub, "u": nums})
	}
	return out, true
}

func intOf(v any) (int, bool) {
	f, ok := v.(float64)
	if !ok || f != float64(int(f)) {
		return 0, false
	}
	return int(f), true
}
