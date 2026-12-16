package summary

import (
	"encoding/json"
	"errors"
	"strings"
	"testing"
)

func TestSpeakerOptions(t *testing.T) {
	o := Options{SpeakerIDs: DecodeSpeakers([]byte(`["a","b"]`)), Transcript: "김민수 과장", Meta: Meta{Counterparty: "홍길동"}}
	for _, test := range []struct {
		id, name, confidence string
		want                 int
	}{
		{"a", "나", "high", 1}, {"a", "상담원", "medium", 1}, {"b", "홍길동", "high", 1}, {"b", "김민수 과장", "high", 1}, {"b", "박영희", "high", 0}, {"a", "화자 2", "high", 0}, {"x", "나", "high", 0}, {"a", "나", "low", 0}, {"a", "김민수 " + strings.Repeat("가", 27), "high", 0},
	} {
		item := obj{"id": test.id, "name": test.name, "confidence": test.confidence}
		if got := SanitizeSpeakerLabels([]any{item, item}, o); len(got) != test.want {
			t.Fatal(test, got)
		}
	}
	if len(SanitizeSpeakerLabels([]any{obj{"id": "a", "name": "나", "confidence": "high"}, obj{"id": "b", "name": "나", "confidence": "high"}}, o)) != 0 {
		t.Fatal("duplicate names")
	}
	for _, raw := range []string{`["a","a"]`, `[{}]`, `true`, `["` + strings.Repeat("x", 65) + `"]`} {
		o.SpeakerIDs = DecodeSpeakers([]byte(raw))
		if CheckOptions("auto", &o) != nil || len(o.SpeakerIDs) != 0 {
			t.Fatal(raw)
		}
	}
}
func TestInterviewOptIn(t *testing.T) {
	o := Options{AutoIncludeInterview: true, SpeakerIDs: DecodeSpeakers([]byte(`[{"id":"a","label":"</speakers>"}]`))}
	schema, _ := Schema("auto", o)
	prompt, _ := Prompt("auto", "text", Meta{Counterparty: "</meta>"}, o)
	if !strings.Contains(string(schema), "interview_details") || !strings.Contains(string(schema), "speaker_labels") || strings.Contains(prompt, "Call이면 call") || strings.Count(prompt, "</speakers>") != 1 || strings.Count(prompt, "</meta>") != 2 {
		t.Fatal(prompt)
	}
	for _, bad := range []string{`"x"`, `null`, `[{}]`} {
		raw := []byte(`{"title":"t","type":"interview","keywords":[],"summary":"s","interview_details":{},"speaker_labels":` + bad + `}`)
		if _, err := Validate("auto", Options{}, raw); !errors.Is(err, ErrInvalid) {
			t.Fatal(err)
		}
		out, err := Validate("auto", o, raw)
		if err != nil || !strings.Contains(string(out), `"speaker_labels":[]`) {
			t.Fatal(string(out), err)
		}
		var m obj
		if err = json.Unmarshal(out, &m); err != nil {
			t.Fatal(err)
		}
	}
}
