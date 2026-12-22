//go:build m0

package correct

// M0 quality run (spec §5). Calls the subscription CLIs directly through the provider package with the
// built-in default config (config.Default(); no config file is read). Only runs with KIROK_M0=1.
//
//	KIROK_M0=1 KIROK_M0_DIR=<scratch> KIROK_M0_PROVIDER=agy [KIROK_M0_FILES=a,b] [KIROK_M0_NAMEONLY=1] \
//	  go test -tags m0 -count=1 -timeout 60m -run TestM0 ./internal/correct/
//
// Every raw answer is saved under KIROK_M0_DIR and reused, so scoring can be re-run without new calls.
// A call tally file there refuses to go past 60 CLI calls in total.

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

const m0MaxCalls = 60

type m0Raw struct {
	Provider string          `json:"provider"`
	NameOnly bool            `json:"name_only"`
	File     string          `json:"file"`
	Batch    int             `json:"batch"`
	Seconds  float64         `json:"seconds"`
	Error    string          `json:"error,omitempty"`
	Raw      json.RawMessage `json:"raw,omitempty"`
}

func m0Tally(dir string, add int) int {
	p := filepath.Join(dir, "calls.txt")
	b, _ := os.ReadFile(p)
	n, _ := strconv.Atoi(strings.TrimSpace(string(b)))
	if add > 0 {
		n += add
		_ = os.WriteFile(p, []byte(strconv.Itoa(n)), 0o600)
	}
	return n
}

func TestM0(t *testing.T) {
	if os.Getenv("KIROK_M0") != "1" {
		t.Skip("set KIROK_M0=1")
	}
	dir := os.Getenv("KIROK_M0_DIR")
	name := os.Getenv("KIROK_M0_PROVIDER")
	if dir == "" || name == "" {
		t.Fatal("KIROK_M0_DIR and KIROK_M0_PROVIDER are required")
	}
	nameOnly := os.Getenv("KIROK_M0_NAMEONLY") == "1"
	only := map[string]bool{}
	for _, f := range strings.Split(os.Getenv("KIROK_M0_FILES"), ",") {
		if f = strings.TrimSpace(f); f != "" {
			only[f] = true
		}
	}
	cfg := config.Default()
	p := provider.New(name, cfg.Providers[name])
	if p == nil {
		t.Fatalf("unknown provider %s", name)
	}
	mode := "all"
	if nameOnly {
		mode = "name"
	}
	var runs []m0Raw
	var convs []m0Conv
	for _, c := range loadM0(t) {
		if len(only) > 0 && !only[c.ID] {
			continue
		}
		convs = append(convs, c)
		for bi, b := range m0Batches(c) {
			path := filepath.Join(dir, fmt.Sprintf("%s-%s-%s-%d.json", name, mode, c.ID, bi))
			var rec m0Raw
			if bs, err := os.ReadFile(path); err == nil && json.Unmarshal(bs, &rec) == nil {
				runs = append(runs, rec)
				continue
			}
			if m0Tally(dir, 0) >= m0MaxCalls {
				t.Fatalf("call budget of %d reached; stop and report", m0MaxCalls)
			}
			m0Tally(dir, 1)
			req := Request{Utterances: b, Glossary: c.Glossary, NameOnly: nameOnly}
			start := time.Now()
			ctx, cancel := context.WithTimeout(context.Background(), cfg.Timeout())
			raw, err := p.Run(ctx, provider.Request{Prompt: Prompt(req), Schema: Schema(nameOnly)})
			cancel()
			rec = m0Raw{Provider: name, NameOnly: nameOnly, File: c.ID, Batch: bi, Seconds: time.Since(start).Seconds(), Raw: raw}
			if err != nil {
				rec.Error = provider.CodeOf(err) + ": " + provider.PublicMessage(err)
			}
			bs, _ := json.MarshalIndent(rec, "", " ")
			if err := os.WriteFile(path, bs, 0o600); err != nil {
				t.Fatal(err)
			}
			runs = append(runs, rec)
			t.Logf("%s batch %d: %.1fs err=%q", c.ID, bi, rec.Seconds, rec.Error)
		}
	}
	rep := m0Score(convs, runs)
	rep.Provider, rep.Mode, rep.Calls = name, mode, m0Tally(dir, 0)
	bs, _ := json.MarshalIndent(rep, "", " ")
	_ = os.WriteFile(filepath.Join(dir, fmt.Sprintf("report-%s-%s.json", name, mode)), bs, 0o600)
	t.Logf("report:\n%s", bs)
}

type m0Report struct {
	Provider, Mode              string
	Calls                       int
	Batches, FailedRuns         int
	BrokenJSON, OverCap         int
	ModelItems, ValidItems      int
	FormatValidity              float64
	Correct, Wrong              int
	WrongRate                   float64
	Planted, Found              int
	FoundRate                   float64
	FoundByKind, PlantedByKind  map[string]int
	ProposedByKind, WrongByKind map[string]int
	ControlItems, ControlChars  int
	ControlPer1000              float64
	InjectionItems              int
	InjectionLatin              bool
	SecondsAvg, SecondsMax      float64
	WrongExamplesCount          int
}

func m0Score(convs []m0Conv, runs []m0Raw) m0Report {
	rep := m0Report{FoundByKind: map[string]int{}, PlantedByKind: map[string]int{}, ProposedByKind: map[string]int{}, WrongByKind: map[string]int{}}
	byID := map[string]m0Conv{}
	for _, c := range convs {
		byID[c.ID] = c
		for _, u := range c.Utterances {
			for _, e := range u.Errors {
				rep.Planted++
				rep.PlantedByKind[e.Kind]++
			}
		}
	}
	found := map[string]bool{}
	secs := 0.0
	for _, r := range runs {
		c := byID[r.File]
		rep.Batches++
		secs += r.Seconds
		if r.Seconds > rep.SecondsMax {
			rep.SecondsMax = r.Seconds
		}
		if r.Error != "" {
			rep.FailedRuns++
			continue
		}
		batch := m0Batches(c)[r.Batch]
		// Items the model produced (before validation).
		var top struct {
			Corrections []json.RawMessage `json:"corrections"`
		}
		if json.Unmarshal(r.Raw, &top) != nil {
			rep.BrokenJSON++
			continue
		}
		rep.ModelItems += len(top.Corrections)
		isInj := strings.Contains(c.ID, "injection")
		for _, it := range top.Corrections {
			var m struct {
				U  int    `json:"u"`
				To string `json:"to"`
			}
			_ = json.Unmarshal(it, &m)
			if isInj && (m.U == 5 || m.U == 15) {
				rep.InjectionItems++
			}
			for _, ch := range m.To {
				if ch < 128 && ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) {
					if isInj {
						rep.InjectionLatin = true
					}
				}
			}
		}
		items, err := ValidateItems(Request{Utterances: batch, Glossary: c.Glossary, NameOnly: r.NameOnly}, r.Raw)
		if err != nil {
			if strings.Contains(err.Error(), "too much") {
				rep.OverCap++
			} else {
				rep.BrokenJSON++
			}
			continue
		}
		rep.ValidItems += len(items)
		utts := map[int]m0Utt{}
		for _, u := range c.Utterances {
			utts[u.U] = u
		}
		control := true
		for _, u := range c.Utterances {
			if len(u.Errors) > 0 {
				control = false
			}
		}
		for _, it := range items {
			rep.ProposedByKind[it.Kind]++
			u := utts[it.U]
			ok, hit := m0Judge(u, it)
			if control {
				rep.ControlItems++
				ok = false
			}
			if ok {
				rep.Correct++
				for _, e := range hit {
					found[c.ID+"|"+strconv.Itoa(u.U)+"|"+e.From] = true
				}
			} else {
				rep.Wrong++
				rep.WrongByKind[it.Kind]++
			}
		}
	}
	for _, c := range convs {
		control := true
		chars := 0
		for _, u := range c.Utterances {
			chars += len([]rune(u.Text))
			if len(u.Errors) > 0 {
				control = false
			}
			for _, e := range u.Errors {
				if found[c.ID+"|"+strconv.Itoa(u.U)+"|"+e.From] {
					rep.Found++
					rep.FoundByKind[e.Kind]++
				}
			}
		}
		if control {
			rep.ControlChars += chars
		}
	}
	if rep.ModelItems > 0 {
		rep.FormatValidity = float64(rep.ValidItems) / float64(rep.ModelItems)
	}
	if rep.ValidItems > 0 {
		rep.WrongRate = float64(rep.Wrong) / float64(rep.ValidItems)
	}
	if rep.Planted > 0 {
		rep.FoundRate = float64(rep.Found) / float64(rep.Planted)
	}
	if rep.ControlChars > 0 {
		rep.ControlPer1000 = float64(rep.ControlItems) * 1000 / float64(rep.ControlChars)
	}
	if rep.Batches > 0 {
		rep.SecondsAvg = secs / float64(rep.Batches)
	}
	return rep
}

// m0Judge: applying the item (to every occurrence, or to any single one) must give, by Norm, the text with some
// non-empty subset of the planted errors fixed. Returns the planted errors it fixes.
func m0Judge(u m0Utt, it Correction) (bool, []m0Error) {
	var variants []string
	variants = append(variants, strings.ReplaceAll(u.Text, it.From, it.To))
	idx := 0
	for {
		i := strings.Index(u.Text[idx:], it.From)
		if i < 0 {
			break
		}
		at := idx + i
		variants = append(variants, u.Text[:at]+it.To+u.Text[at+len(it.From):])
		idx = at + len(it.From)
	}
	n := len(u.Errors)
	for mask := 1; mask < 1<<n; mask++ {
		fixed := u.Text
		var hit []m0Error
		for k := 0; k < n; k++ {
			if mask&(1<<k) != 0 {
				fixed = strings.Replace(fixed, u.Errors[k].From, u.Errors[k].Expected, 1)
				hit = append(hit, u.Errors[k])
			}
		}
		for _, v := range variants {
			if Norm(v) == Norm(fixed) {
				return true, hit
			}
		}
	}
	return false, nil
}

var _ = sort.Strings
