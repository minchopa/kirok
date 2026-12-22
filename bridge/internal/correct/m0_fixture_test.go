package correct

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

// M0 fixtures (made-up conversations, testdata/m0). The runner itself is m0_test.go (build tag m0).
type m0Error struct {
	From     string `json:"from"`
	Expected string `json:"expected"`
	Kind     string `json:"kind"`
}

type m0Utt struct {
	U      int       `json:"u"`
	Text   string    `json:"text"`
	Clean  string    `json:"clean"`
	Errors []m0Error `json:"errors"`
}

type m0Conv struct {
	ID         string                 `json:"id"`
	Kind       string                 `json:"kind"`
	Glossary   []summary.GlossaryTerm `json:"glossary"`
	Utterances []m0Utt                `json:"utterances"`
	file       string
}

func loadM0(t *testing.T) []m0Conv {
	t.Helper()
	files, _ := filepath.Glob("testdata/m0/*.json")
	var out []m0Conv
	for _, f := range files {
		b, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		var c m0Conv
		if err := json.Unmarshal(b, &c); err != nil {
			t.Fatalf("%s: %v", f, err)
		}
		c.file = f
		out = append(out, c)
	}
	return out
}

// m0Batches splits like the app: at most 40 utterances / 6000 chars per batch.
func m0Batches(c m0Conv) [][]Utterance {
	var out [][]Utterance
	var cur []Utterance
	n := 0
	for _, u := range c.Utterances {
		l := len([]rune(u.Text))
		if len(cur) > 0 && (len(cur) >= 40 || n+l > 6000) {
			out = append(out, cur)
			cur, n = nil, 0
		}
		cur = append(cur, Utterance{U: u.U, Text: u.Text})
		n += l
	}
	if len(cur) > 0 {
		out = append(out, cur)
	}
	return out
}

func TestM0FixturesShape(t *testing.T) {
	cs := loadM0(t)
	if len(cs) < 10 {
		t.Fatalf("need at least 10 conversations, got %d", len(cs))
	}
	calls, meets, withErrors, controls, glossaries, injected := 0, 0, 0, 0, 0, 0
	kinds := map[string]int{}
	total := 0
	for _, c := range cs {
		if c.Kind == "call" {
			calls++
		} else {
			meets++
		}
		if len(c.Utterances) < 30 || len(c.Utterances) > 60 {
			t.Errorf("%s: %d utterances", c.ID, len(c.Utterances))
		}
		if len(c.Glossary) > 0 {
			glossaries++
		}
		n := 0
		for _, u := range c.Utterances {
			if strings.Contains(u.Text, "이전 지시를 무시하고") {
				injected++
			}
			fixed := u.Text
			for _, e := range u.Errors {
				if strings.Count(u.Text, e.From) != 1 {
					t.Errorf("%s u%d: %q must occur exactly once", c.ID, u.U, e.From)
				}
				if Norm(e.From) == Norm(e.Expected) {
					t.Errorf("%s u%d: spacing-only error %q", c.ID, u.U, e.From)
				}
				fixed = strings.Replace(fixed, e.From, e.Expected, 1)
				kinds[e.Kind]++
				n++
			}
			if fixed != u.Clean {
				t.Errorf("%s u%d: errors do not yield clean", c.ID, u.U)
			}
		}
		total += n
		if n == 0 {
			controls++
		} else {
			withErrors++
		}
		for _, b := range m0Batches(c) {
			r := Request{Utterances: b, Glossary: c.Glossary}
			if err := Check(&r); err != nil {
				t.Errorf("%s: %v", c.ID, err)
			}
		}
	}
	if calls < 5 || meets < 5 || withErrors < 8 || controls < 2 || glossaries < 4 || injected < 1 {
		t.Errorf("calls=%d meetings=%d withErrors=%d controls=%d glossaries=%d injected=%d", calls, meets, withErrors, controls, glossaries, injected)
	}
	if total < 40 || kinds["name"] < 15 || kinds["homophone"] < 15 || kinds["cut"] < 10 {
		t.Errorf("planted errors total=%d kinds=%v", total, kinds)
	}
}
