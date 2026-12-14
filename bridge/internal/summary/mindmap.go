package summary

import (
	"regexp"
	"strings"
	"unicode/utf8"
)

// Mindmap limits (V2_UX_PLAN.md 6.1). The schema is a fixed three-level
// structure rather than a recursive $ref, which not every CLI is known to
// accept: root -> branches -> sub nodes -> leaf strings.
const (
	MindmapMaxBranches = 6
	MindmapMaxSubs     = 5
	MindmapMaxLeaves   = 4
	MindmapMaxLabel    = 60 // runes
)

// mindmapSchema is the strict schema of a non-null mindmap.
func mindmapSchema() obj {
	sub := object(obj{
		"label":    str(),
		"t":        str(),
		"children": strArr(),
	}, "label", "t", "children")
	branch := object(obj{
		"label":    str(),
		"t":        str(),
		"children": arrOf(sub),
	}, "label", "t", "children")
	return object(obj{
		"label":    str(),
		"children": arrOf(branch),
	}, "label", "children")
}

var reTimestamp = regexp.MustCompile(`^\d{1,3}:\d{2}(:\d{2})?$`)

// truncRunes trims s and cuts it to at most n runes.
func truncRunes(s string, n int) string {
	s = strings.TrimSpace(s)
	if utf8.RuneCountInString(s) <= n {
		return s
	}
	r := []rune(s)
	return strings.TrimSpace(string(r[:n]))
}

func label(v any) string {
	s, _ := v.(string)
	return truncRunes(s, MindmapMaxLabel)
}

// cleanT accepts "mm:ss" (minutes up to 3 digits) or "h:mm:ss",
// optionally wrapped in [ ], and returns "" for anything else.
func cleanT(v any) string {
	s, _ := v.(string)
	s = strings.TrimSpace(s)
	s = strings.TrimSuffix(strings.TrimPrefix(s, "["), "]")
	if reTimestamp.MatchString(s) {
		return s
	}
	return ""
}

func list(v any) []any {
	l, _ := v.([]any)
	return l
}

// SanitizeMindmap normalizes a model-produced mindmap: excess branches,
// sub nodes and leaves are cut, labels are trimmed to 60 runes, nodes with
// empty labels are dropped, and malformed timestamps become "". It
// returns ok=false (omit the mindmap) when v is null, not an object, has
// no root label, or keeps no branch.
func SanitizeMindmap(v any) (map[string]any, bool) {
	root, ok := v.(map[string]any)
	if !ok {
		return nil, false
	}
	rootLabel := label(root["label"])
	if rootLabel == "" {
		return nil, false
	}
	branches := []any{}
	for _, bv := range list(root["children"]) {
		if len(branches) == MindmapMaxBranches {
			break
		}
		b, ok := bv.(map[string]any)
		if !ok {
			continue
		}
		bl := label(b["label"])
		if bl == "" {
			continue
		}
		subs := []any{}
		for _, sv := range list(b["children"]) {
			if len(subs) == MindmapMaxSubs {
				break
			}
			var sl, st string
			var leavesIn []any
			switch s := sv.(type) {
			case string: // tolerate a bare string as a leaf-less sub node
				sl = label(s)
			case map[string]any:
				sl, st, leavesIn = label(s["label"]), cleanT(s["t"]), list(s["children"])
			default:
				continue
			}
			if sl == "" {
				continue
			}
			leaves := []any{}
			for _, lv := range leavesIn {
				if len(leaves) == MindmapMaxLeaves {
					break
				}
				if o, ok := lv.(map[string]any); ok { // too deep: keep only its label
					lv = o["label"]
				}
				if l := label(lv); l != "" {
					leaves = append(leaves, l)
				}
			}
			subs = append(subs, map[string]any{"label": sl, "t": st, "children": leaves})
		}
		branches = append(branches, map[string]any{"label": bl, "t": cleanT(b["t"]), "children": subs})
	}
	if len(branches) == 0 {
		return nil, false
	}
	return map[string]any{"label": rootLabel, "children": branches}, true
}
