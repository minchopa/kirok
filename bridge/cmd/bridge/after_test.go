package main

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

func TestAfterSummaryCLI(t *testing.T) {
	cfgPath := filepath.Join(t.TempDir(), "config.yaml")
	cfg := config.Default()
	cfg.Token = "keep-me"
	if err := config.Save(cfgPath, cfg); err != nil {
		t.Fatal(err)
	}
	run := func(sub string, args ...string) (string, error) {
		var out bytes.Buffer
		full := append([]string{"--config", cfgPath}, args...)
		if sub != "" {
			full = append([]string{sub}, full...)
		}
		err := runAfterSummary(full, &out)
		return out.String(), err
	}
	if out, err := run(""); err != nil || out != "tool: off\n" {
		t.Fatal(out, err)
	}
	if _, err := run("test"); err == nil {
		t.Fatal("test with off")
	}
	before, _ := os.ReadFile(cfgPath)
	for _, bad := range [][]string{{}, {"gemini"}, {"claude"}, {"webhook"}, {"webhook", "nope"}, {"webhook", "a", "b"}, {"script", "relative"}, {"orca", "/bin/true"}, {"off", "x"}} {
		if _, err := run("set", bad...); err == nil {
			t.Error("accepted", bad)
		}
	}
	if after, _ := os.ReadFile(cfgPath); !bytes.Equal(before, after) {
		t.Fatal("a refused setting changed the file")
	}
	hits := 0
	srv := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { hits++ }))
	defer srv.Close()
	out, err := run("set", "webhook", srv.URL+"/s3cret")
	if err != nil || !strings.Contains(out, "Restart") || strings.Contains(out, "s3cret") {
		t.Fatal(out, err)
	}
	if out, err := run("test"); err != nil || hits != 1 {
		t.Fatal(out, err, hits)
	}
	// Permissions given to one tool do not carry over to another.
	c, _ := config.Load(cfgPath)
	c.AfterSummary.IncludeCall = true
	if err := config.Save(cfgPath, c); err != nil {
		t.Fatal(err)
	}
	// Nor to another address of the same tool; the same address keeps them.
	if out, err = run("set", "webhook", srv.URL+"/s3cret"); err != nil || strings.Contains(out, "turned off") {
		t.Fatal(out, err)
	}
	if out, err = run("set", "webhook", srv.URL+"/other"); err != nil || !strings.Contains(out, "turned off") {
		t.Fatal(out, err)
	}
	if c, _ = config.Load(cfgPath); c.AfterSummary.IncludeCall {
		t.Fatal("calls still allowed for the new address")
	}
	c.AfterSummary.IncludeCall = true
	if err := config.Save(cfgPath, c); err != nil {
		t.Fatal(err)
	}
	abs, _ := os.Executable()
	if out, err = run("set", "script", abs, "--from-kirok", "-x"); err != nil || !strings.Contains(out, "turned off") {
		t.Fatal(out, err)
	}
	c, err = config.Load(cfgPath)
	if err != nil || c.Token != "keep-me" || c.AfterSummary.IncludeCall || strings.Join(c.AfterSummary.Script.Argv, " ") != abs+" --from-kirok -x" {
		t.Fatalf("%v %+v", err, c.AfterSummary)
	}
	drafts := filepath.Join(t.TempDir(), "drafts")
	if out, err = run("set", "claude", "--dir", drafts); err != nil || !strings.Contains(out, drafts) {
		t.Fatal(out, err)
	}
	if _, err = run("set", "webhook"); err != nil { // the saved address is used again
		t.Fatal(err)
	}
	if _, err = run("set", "off"); err != nil {
		t.Fatal(err)
	}
	if out, _ := run(""); out != "tool: off\n" {
		t.Fatal(out)
	}
}
