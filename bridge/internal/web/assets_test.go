package web

import (
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
)

func readAsset(t *testing.T, name string) string {
	t.Helper()
	b, err := os.ReadFile(filepath.Join("assets", name))
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

// The page runs under a CSP without inline code, and the app puts the js and css inline into the readable HTML.
func TestViewerAssetsAreSafeToInline(t *testing.T) {
	js, css, html := readAsset(t, "viewer.js"), readAsset(t, "viewer.css"), readAsset(t, "index.html")
	if n := len(js) + len(css); n > 120*1024 {
		t.Errorf("viewer.js + viewer.css = %d bytes, want at most %d", n, 120*1024)
	}
	banned := regexp.MustCompile(`innerHTML|outerHTML|insertAdjacentHTML|createContextualFragment|DOMParser|srcdoc\s*=|document\.write|\beval\b|new Function|setTimeout\(\s*["'` + "`" + `]|cssText|setAttribute\(\s*["'](?:style|on)|\.on(?:click|load|error|input|change|submit|key\w+|message)\s*=|dangerously|localStorage|sessionStorage|\bimport\s*\(`)
	if m := banned.FindString(js); m != "" {
		t.Errorf("viewer.js uses %q", m)
	}
	for name, s := range map[string]string{"viewer.js": js, "viewer.css": css} {
		low := strings.ToLower(s)
		for _, bad := range []string{"</script", "<script", "</style", "<!--", "-->", "\u2028", "\u2029", "\r"} {
			if strings.Contains(low, bad) {
				t.Errorf("%s contains %q", name, bad)
			}
		}
		for _, u := range regexp.MustCompile(`https?://[^"'\s)]+`).FindAllString(s, -1) {
			if u != "http://www.w3.org/2000/svg" {
				t.Errorf("%s has the outside address %s", name, u)
			}
		}
	}
	if m := regexp.MustCompile(`@import|url\(|expression\(`).FindString(css); m != "" {
		t.Errorf("viewer.css uses %q", m)
	}
	if m := regexp.MustCompile(`(?i)<style|\sstyle=|\son[a-z]+=|<script>|javascript:|kirok-data`).FindString(html); m != "" {
		t.Errorf("index.html has %q", m)
	}
	for _, want := range []string{`<link rel="stylesheet" href="viewer.css">`, `<script src="viewer.js"></script>`, `<div id="app"></div>`} {
		if strings.Count(html, want) != 1 {
			t.Errorf("index.html must have %s once", want)
		}
	}
}
