package summary

import (
	"encoding/json"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"
)

var AutoTypesWithInterview = append(append([]string{}, AutoTypes...), TemplateInterview)

func (o Options) autoTypes() []string {
	if o.AutoIncludeInterview {
		return AutoTypesWithInterview
	}
	return AutoTypes
}

type SpeakerID struct {
	ID    string `json:"id"`
	Label string `json:"label"`
}

// DecodeSpeakers also accepts bare IDs when the transcript uses raw labels.
func DecodeSpeakers(raw []byte) []SpeakerID {
	var ids []SpeakerID
	if json.Unmarshal(raw, &ids) == nil {
		return ids
	}
	var names []string
	if json.Unmarshal(raw, &names) != nil {
		return nil
	}
	ids = nil
	for _, name := range names {
		ids = append(ids, SpeakerID{name, name})
	}
	return ids
}

func validSpeakers(ids []SpeakerID) bool {
	if len(ids) > 12 {
		return false
	}
	seen, labels := map[string]bool{}, map[string]bool{}
	for _, s := range ids {
		if seen[s.ID] || labels[s.Label] {
			return false
		}
		for _, v := range []string{s.ID, s.Label} {
			if strings.TrimSpace(v) == "" || utf8.RuneCountInString(v) > 64 {
				return false
			}
		}
		seen[s.ID], labels[s.Label] = true, true
	}
	return true
}

var genericSpeaker = regexp.MustCompile(`(?i)^((화자|speaker|spk|참석자|s)[ _-]*([0-9]+|[a-z])|미상|알 *수 *없음)$`)

func grounded(name string, o Options) bool {
	switch name {
	case "나", "상대방", "면접관", "지원자", "상담원", "고객", "강사", "진행자", "질문자", "응답자", "인터뷰어", "인터뷰이":
		return true
	}
	for _, word := range strings.Fields(name) {
		if utf8.RuneCountInString(word) >= 2 && (strings.Contains(o.Transcript, word) || strings.Contains(o.Meta.TitleHint, word) || strings.Contains(o.Meta.Counterparty, word)) {
			return true
		}
	}
	return false
}

// SanitizeSpeakerLabels drops ambiguous suggestions without failing the summary.
func SanitizeSpeakerLabels(raw any, o Options) []obj {
	allowed := map[string]string{}
	for _, s := range o.SpeakerIDs {
		allowed[s.ID] = s.Label
	}
	seen := map[string]bool{}
	counts := map[string]int{}
	out := []obj{}
	items, _ := raw.([]any)
	for _, item := range items {
		m, _ := item.(obj)
		id, _ := m["id"].(string)
		confidence, _ := m["confidence"].(string)
		label, ok := allowed[id]
		if !ok || seen[id] || (confidence != "high" && confidence != "medium") {
			continue
		}
		name, _ := m["name"].(string)
		name = strings.TrimSpace(strings.Map(func(r rune) rune {
			if unicode.IsControl(r) || r == '\u2028' || r == '\u2029' {
				return -1
			}
			return r
		}, name))
		if name == "" || utf8.RuneCountInString(name) > 30 || name == label || name == id || genericSpeaker.MatchString(name) || !grounded(name, o) {
			continue
		}
		seen[id] = true
		counts[name]++
		out = append(out, obj{"name": name, "id": id, "confidence": confidence})
	}
	unique := out[:0]
	for _, item := range out {
		if counts[item["name"].(string)] == 1 {
			unique = append(unique, item)
		}
	}
	return unique
}
