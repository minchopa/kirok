package provider

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"time"
)

// fakeCLI writes an executable shell script that records its environment,
// cwd, cwd listing, args and stdin into $FAKE_REC, then runs body.
func fakeCLI(t *testing.T, dir, name, body string) string {
	t.Helper()
	p := filepath.Join(dir, name)
	script := `#!/bin/sh
rec="$FAKE_REC"
if [ "$1" = "conversations" ]; then echo "$@" >> "$rec/clean"; exit 0; fi
env > "$rec/env"
pwd > "$rec/cwd"
ls -A > "$rec/ls"
printf '%s\n' "$@" > "$rec/args"
cat > "$rec/stdin"
` + body + "\n"
	if err := os.WriteFile(p, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	return p
}

func setup(t *testing.T) (bin, rec string) {
	t.Helper()
	bin, rec = t.TempDir(), t.TempDir()
	t.Setenv("FAKE_REC", rec)
	t.Setenv("XDG_RUNTIME_DIR", t.TempDir())
	for _, k := range StrippedEnv {
		t.Setenv(k, "SECRET-"+k)
	}
	return bin, rec
}

func read(t *testing.T, p string) string {
	t.Helper()
	b, err := os.ReadFile(p)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

// assertIsolation checks key stripping, empty temp work dir and its removal.
func assertIsolation(t *testing.T, rec string, allowedFiles ...string) {
	t.Helper()
	env := read(t, filepath.Join(rec, "env"))
	for _, k := range StrippedEnv {
		if strings.Contains(env, k+"=") {
			t.Errorf("child env still has %s", k)
		}
	}
	if !strings.Contains(env, "FAKE_REC=") || !strings.Contains(env, "HOME=") {
		t.Error("non-secret env (HOME, FAKE_REC) must be preserved")
	}
	cwd := strings.TrimSpace(read(t, filepath.Join(rec, "cwd")))
	if !strings.HasPrefix(filepath.Base(cwd), "kirok-bridge-run-") || !strings.HasPrefix(cwd, os.Getenv("XDG_RUNTIME_DIR")) {
		t.Errorf("cwd %q is not a fresh temp dir under XDG_RUNTIME_DIR", cwd)
	}
	ls := strings.Fields(read(t, filepath.Join(rec, "ls")))
	if strings.Join(ls, ",") != strings.Join(allowedFiles, ",") {
		t.Errorf("work dir contents = %v, want %v", ls, allowedFiles)
	}
	if _, err := os.Stat(cwd); !os.IsNotExist(err) {
		t.Errorf("work dir %s not removed after run", cwd)
	}
}

const okJSON = `{"title":"t","type":"memo","summary":"s","keywords":[],"memo_details":{"cleaned_body":"b","ideas":[],"next_actions":[]}}`

func TestAgySuccessIsolationAndCleanup(t *testing.T) {
	bin, rec := setup(t)
	body := `echo '{"event":"init","conversation_id":"conv-123"}'
echo '{"event":"result","result":{"conversation_id":"conv-123","status":"SUCCESS","response":"","structured_output":` + okJSON + `}}'`
	a := &Agy{Binary: fakeCLI(t, bin, "agy", body), Model: "gemini-4-hydrogen-medium"}
	out, err := a.Run(context.Background(), Request{Prompt: "PROMPT <transcript>x</transcript>", Schema: []byte(`{"type":"object"}`)})
	if err != nil {
		t.Fatal(err)
	}
	if string(out) != okJSON {
		t.Errorf("out = %s", out)
	}
	assertIsolation(t, rec)
	var msg struct {
		Event   string
		Message struct{ Content string }
	}
	if err := json.Unmarshal([]byte(read(t, filepath.Join(rec, "stdin"))), &msg); err != nil || msg.Event != "user" || !strings.Contains(msg.Message.Content, "PROMPT") {
		t.Errorf("agy stdin must be a stream-json user message, got err=%v %+v", err, msg)
	}
	args := read(t, filepath.Join(rec, "args"))
	for _, want := range []string{"--json-schema", "--sandbox", "--disable-slash-commands", "gemini-4-hydrogen-medium", "stream-json", "--settings", `"mcp(*)"`, `"read_file(*)"`} {
		if !strings.Contains(args, want) {
			t.Errorf("agy args missing %s:\n%s", want, args)
		}
	}
	if strings.Contains(args, "PROMPT") {
		t.Error("prompt must not be passed via argv")
	}
	if !strings.Contains(read(t, filepath.Join(rec, "clean")), "conversations clean -y conv-123") {
		t.Error("agy conversation was not cleaned")
	}
}

func TestAgyDenySettings(t *testing.T) {
	// Antigravity CLI settings.json permissionRule grammar (unrecognized rules are ignored by agy).
	validRule := regexp.MustCompile(`^(command|read_file|write_file|read_url|execute_url|mcp|unsandboxed)\(.*\)$`)

	var cfg struct {
		AgentMode               *string `json:"agentMode"`
		ToolPermission          string  `json:"toolPermission"`
		AllowNonWorkspaceAccess *bool   `json:"allowNonWorkspaceAccess"`
		Permissions             struct {
			Allow []string `json:"allow"`
			Deny  []string `json:"deny"`
		} `json:"permissions"`
	}
	if err := json.Unmarshal([]byte(AgyDenySettings), &cfg); err != nil {
		t.Fatalf("invalid AgyDenySettings JSON: %v", err)
	}
	if cfg.AgentMode == nil || *cfg.AgentMode != "" {
		t.Errorf("agentMode = %v, want explicit empty string (default mode)", cfg.AgentMode)
	}
	if cfg.ToolPermission != "strict" {
		t.Errorf("toolPermission = %q, want %q", cfg.ToolPermission, "strict")
	}
	if cfg.AllowNonWorkspaceAccess == nil || *cfg.AllowNonWorkspaceAccess {
		t.Errorf("allowNonWorkspaceAccess = %v, want explicit false", cfg.AllowNonWorkspaceAccess)
	}
	if cfg.Permissions.Allow == nil || len(cfg.Permissions.Allow) != 0 {
		t.Errorf("permissions.allow = %#v, want explicit empty slice", cfg.Permissions.Allow)
	}

	got := map[string]bool{}
	for _, rule := range cfg.Permissions.Deny {
		if !validRule.MatchString(rule) {
			t.Errorf("unrecognized agy permission rule %q (ignored by agy CLI)", rule)
		}
		got[rule] = true
	}
	for _, want := range []string{
		"read_file(*)",
		"write_file(*)",
		"command(*)",
		"mcp(*)",
		"read_url(*)",
		"execute_url(*)",
		"unsandboxed(*)",
	} {
		if !got[want] {
			t.Errorf("permissions.deny missing %q; got %v", want, cfg.Permissions.Deny)
		}
	}

	args := (&Agy{}).Args([]byte(`{}`))
	found := false
	for i := 0; i+1 < len(args); i++ {
		if args[i] == "--settings" && args[i+1] == AgyDenySettings {
			found = true
			break
		}
	}
	if !found {
		t.Errorf("Agy.Args must pass --settings AgyDenySettings; got %v", args)
	}
}

func TestAgyErrors(t *testing.T) {
	cases := map[string]struct{ body, code string }{
		"auth":   {`echo '{"event":"result","result":{"conversation_id":"c","status":"ERROR","error":"not logged in: run agy login"}}'; exit 1`, CodeAuthExpired},
		"quota":  {`echo '{"event":"result","result":{"conversation_id":"c","status":"ERROR","error":"RESOURCE_EXHAUSTED: quota"}}'; exit 1`, CodeRateLimited},
		"denied": {`echo '{"event":"result","result":{"conversation_id":"c","status":"SUCCESS","response":"","denied_actions":[{"action":"read_file"}]}}'`, CodeInvalidOutput},
		"crash":  {`echo boom >&2; exit 3`, CodeProviderUnavailable},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			bin, _ := setup(t)
			a := &Agy{Binary: fakeCLI(t, bin, "agy", c.body)}
			_, err := a.Run(context.Background(), Request{Prompt: "p", Schema: []byte("{}")})
			if CodeOf(err) != c.code {
				t.Errorf("code = %s (%v), want %s", CodeOf(err), err, c.code)
			}
		})
	}
}

func TestClaudeSuccessAndArgs(t *testing.T) {
	bin, rec := setup(t)
	env, _ := json.Marshal(map[string]any{"type": "result", "is_error": false, "result": okJSON, "structured_output": json.RawMessage(okJSON)})
	c := &Claude{Binary: fakeCLI(t, bin, "claude", "echo '"+string(env)+"'")}
	out, err := c.Run(context.Background(), Request{Prompt: "PROMPT", Schema: []byte(`{}`)})
	if err != nil || string(out) != okJSON {
		t.Fatalf("out=%s err=%v", out, err)
	}
	assertIsolation(t, rec)
	if read(t, filepath.Join(rec, "stdin")) != "PROMPT" {
		t.Error("claude prompt must go via stdin")
	}
	args := read(t, filepath.Join(rec, "args"))
	for _, want := range []string{"-p", "--no-session-persistence", "--tools", "--json-schema", "--strict-mcp-config"} {
		if !strings.Contains(args, want+"\n") {
			t.Errorf("claude args missing %s", want)
		}
	}
}

func TestStdoutNotClassified(t *testing.T) {
	bin, _ := setup(t)
	// Transcript echoed on stdout mentions "login" and 429; stderr is a plain crash.
	c := &Codex{Binary: fakeCLI(t, bin, "codex", `echo "user: 로그인 login 429 quota"; echo "panic: boom" >&2; exit 2`)}
	_, err := c.Run(context.Background(), Request{Prompt: "p", Schema: []byte("{}")})
	if CodeOf(err) != CodeProviderUnavailable {
		t.Errorf("stdout must not drive classification: %v", err)
	}
}

func TestClaudeAuthError(t *testing.T) {
	bin, _ := setup(t)
	c := &Claude{Binary: fakeCLI(t, bin, "claude", `echo '{"type":"result","is_error":true,"result":"Invalid API key · Please run /login"}'; exit 1`)}
	_, err := c.Run(context.Background(), Request{Prompt: "p", Schema: []byte("{}")})
	if CodeOf(err) != CodeAuthExpired {
		t.Errorf("got %v", err)
	}
}

// codexPaths is a shell prelude that sets $schema and $out from the
// --output-schema / --output-last-message arguments and records them.
const codexPaths = `schema=""; out=""; prev=""
for a in "$@"; do
  [ "$prev" = "--output-schema" ] && schema="$a"
  [ "$prev" = "--output-last-message" ] && out="$a"
  prev="$a"
done
echo "$out" > "$FAKE_REC/outpath"
`

func TestCodexSuccessUsesFiles(t *testing.T) {
	bin, rec := setup(t)
	body := codexPaths + `cp "$schema" "$FAKE_REC/schema"; echo '` + okJSON + `' > "$out"; echo done`
	c := &Codex{Binary: fakeCLI(t, bin, "codex", body)}
	out, err := c.Run(context.Background(), Request{Prompt: "PROMPT", Schema: []byte(`{"s":1}`)})
	if err != nil || strings.TrimSpace(string(out)) != okJSON {
		t.Fatalf("out=%s err=%v", out, err)
	}
	// The CLI's cwd stays empty: schema/output live in a separate private dir.
	assertIsolation(t, rec)
	if read(t, filepath.Join(rec, "schema")) != `{"s":1}` {
		t.Error("schema file not written")
	}
	args := read(t, filepath.Join(rec, "args"))
	for _, want := range []string{"exec", "--ignore-user-config", "read-only", "--ephemeral", "--skip-git-repo-check", "--output-schema", "--output-last-message", "-"} {
		if !strings.Contains(args, want+"\n") {
			t.Errorf("codex args missing %s", want)
		}
	}
	assertCodexTmpRemoved(t, rec)
}

func TestCodexDisablesTools(t *testing.T) {
	bin, rec := setup(t)
	body := codexPaths + `echo '` + okJSON + `' > "$out"`
	c := &Codex{Binary: fakeCLI(t, bin, "codex", body)}
	if _, err := c.Run(context.Background(), Request{Prompt: "untrusted transcript", Schema: []byte(`{}`)}); err != nil {
		t.Fatal(err)
	}
	args := strings.Split(strings.TrimRight(read(t, filepath.Join(rec, "args")), "\n"), "\n")
	has := func(flag, value string) bool {
		for i := 0; i+1 < len(args); i++ {
			if args[i] == flag && args[i+1] == value {
				return true
			}
		}
		return false
	}
	for _, feature := range []string{
		"shell_tool", "unified_exec", "code_mode", "code_mode_host",
		"apps", "plugins", "multi_agent", "multi_agent_v2",
		"goals", "sleep_tool", "view_image", "image_generation",
		"browser_use", "computer_use", "skill_search", "tool_suggest", "hooks",
	} {
		if !has("--disable", feature) {
			t.Errorf("codex must disable feature %s; args=%v", feature, args)
		}
	}
	if !has("-c", `web_search="disabled"`) {
		t.Errorf("codex must disable web search; args=%v", args)
	}
	if !has("-c", "project_doc_max_bytes=0") {
		t.Errorf("codex must skip project instructions; args=%v", args)
	}
	hasFlag := func(flag string) bool {
		for _, a := range args {
			if a == flag {
				return true
			}
		}
		return false
	}
	if !has("--sandbox", "read-only") || !hasFlag("--ignore-user-config") || !hasFlag("--ignore-rules") {
		t.Errorf("codex must keep config/rules isolation; args=%v", args)
	}
}

// assertCodexTmpRemoved checks the --output-last-message path was absolute,
// inside a fresh kirok-bridge-codex-* dir under XDG_RUNTIME_DIR, and that the
// whole dir is gone.
func assertCodexTmpRemoved(t *testing.T, rec string) {
	t.Helper()
	outPath := strings.TrimSpace(read(t, filepath.Join(rec, "outpath")))
	dir := filepath.Dir(outPath)
	if !filepath.IsAbs(outPath) || !strings.HasPrefix(filepath.Base(dir), "kirok-bridge-codex-") || !strings.HasPrefix(dir, os.Getenv("XDG_RUNTIME_DIR")) {
		t.Errorf("output path %q is not inside a fresh kirok-bridge-codex-* temp dir", outPath)
	}
	if _, err := os.Stat(dir); !os.IsNotExist(err) {
		t.Errorf("codex temp dir %s not removed", dir)
	}
}

func TestCodexTempDirRemovedOnFailure(t *testing.T) {
	bin, rec := setup(t)
	body := codexPaths + `echo '{"partial":"TRANSCRIPT-SECRET"}' > "$out"; echo "boom TRANSCRIPT-SECRET" >&2; exit 4`
	c := &Codex{Binary: fakeCLI(t, bin, "codex", body)}
	_, err := c.Run(context.Background(), Request{Prompt: "p", Schema: []byte("{}")})
	if err == nil {
		t.Fatal("want error")
	}
	assertCodexTmpRemoved(t, rec)
}

func TestCodexTempDirRemovedOnTimeout(t *testing.T) {
	bin, rec := setup(t)
	body := codexPaths + `echo '{"partial":1}' > "$out"; sleep 30`
	c := &Codex{Binary: fakeCLI(t, bin, "codex", body)}
	ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancel()
	_, err := c.Run(ctx, Request{Prompt: "p", Schema: []byte("{}")})
	if CodeOf(err) != CodeTimeout {
		t.Fatalf("want timeout, got %v", err)
	}
	assertCodexTmpRemoved(t, rec)
}

// TestErrorsNeverCarryCLIOutput: neither the error text nor the public
// message may contain any CLI stderr/stdout (transcript echoes, account
// details), whatever the provider and failure class.
func TestErrorsNeverCarryCLIOutput(t *testing.T) {
	const secret = "TRANSCRIPT-SECRET"
	cases := []struct {
		name string
		p    func(bin string) Provider
		want string
	}{
		{"codex-crash", func(b string) Provider {
			return &Codex{Binary: fakeCLI(t, b, "codex", `echo "`+secret+`"; echo "panic `+secret+`" >&2; exit 2`)}
		}, MsgExecFailed},
		{"codex-quota", func(b string) Provider {
			return &Codex{Binary: fakeCLI(t, b, "codex", `echo "usage limit for `+secret+`" >&2; exit 1`)}
		}, MsgRateLimited},
		{"codex-empty", func(b string) Provider {
			return &Codex{Binary: fakeCLI(t, b, "codex", `echo "`+secret+`" >&2`)}
		}, MsgInvalidOutput},
		{"claude-auth", func(b string) Provider {
			return &Claude{Binary: fakeCLI(t, b, "claude", `echo '{"is_error":true,"result":"not logged in `+secret+`"}'; echo "`+secret+`" >&2; exit 1`)}
		}, MsgAuthExpired},
		{"claude-notjson", func(b string) Provider {
			return &Claude{Binary: fakeCLI(t, b, "claude", `echo "`+secret+`"`)}
		}, MsgInvalidOutput},
		{"agy-error", func(b string) Provider {
			return &Agy{Binary: fakeCLI(t, b, "agy", `echo '{"event":"result","result":{"conversation_id":"c","status":"ERROR","error":"`+secret+`"}}'; echo "`+secret+`" >&2; exit 1`)}
		}, MsgExecFailed},
		{"agy-noresult", func(b string) Provider {
			return &Agy{Binary: fakeCLI(t, b, "agy", `echo "`+secret+`" >&2`)}
		}, MsgInvalidOutput},
		{"agy-denied", func(b string) Provider {
			return &Agy{Binary: fakeCLI(t, b, "agy", `echo '{"event":"result","result":{"conversation_id":"c","status":"SUCCESS","response":"","denied_actions":[{"action":"`+secret+`"}]}}'`)}
		}, MsgInvalidOutput},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			bin, _ := setup(t)
			_, err := c.p(bin).Run(context.Background(), Request{Prompt: "p " + secret, Schema: []byte("{}")})
			if err == nil {
				t.Fatal("want error")
			}
			if strings.Contains(err.Error(), secret) {
				t.Errorf("error leaks CLI output: %v", err)
			}
			if got := PublicMessage(err); got != c.want {
				t.Errorf("PublicMessage = %q, want %q", got, c.want)
			}
		})
	}
}

func TestPublicMessage(t *testing.T) {
	cases := map[string]string{
		CodeAuthExpired:         MsgAuthExpired,
		CodeRateLimited:         MsgRateLimited,
		CodeProviderUnavailable: MsgUnavailable,
		CodeInvalidOutput:       MsgInvalidOutput,
		CodeTimeout:             MsgTimeout,
		"weird":                 MsgExecFailed,
	}
	for code, want := range cases {
		if got := PublicMessage(&Error{Code: code, Message: "raw stderr"}); got != want {
			t.Errorf("%s: %q, want %q", code, got, want)
		}
	}
	if got := PublicMessage(&Error{Code: CodeTimeout, Public: "raw stderr"}); got != MsgTimeout {
		t.Errorf("non-constant Public must be ignored, got %q", got)
	}
	if got := PublicMessage(errors.New("raw stderr")); got != MsgExecFailed {
		t.Errorf("plain error: %q", got)
	}
}

// fakeAgyCleaner is an agy whose `conversations clean` fails the first
// failFirst calls (recording each call), and whose run body is body.
func fakeAgyCleaner(t *testing.T, dir string, failFirst int, body string) string {
	t.Helper()
	p := filepath.Join(dir, "agy")
	script := `#!/bin/sh
rec="$FAKE_REC"
if [ "$1" = "conversations" ]; then
  echo "$@" >> "$rec/clean"
  n=$(wc -l < "$rec/clean")
  [ "$n" -le ` + strconv.Itoa(failFirst) + ` ] && exit 1
  exit 0
fi
cat > /dev/null
` + body + "\n"
	if err := os.WriteFile(p, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	return p
}

func TestAgyCleanupRetriesOnce(t *testing.T) {
	bin, rec := setup(t)
	body := `echo '{"event":"result","result":{"conversation_id":"conv-r","status":"SUCCESS","structured_output":` + okJSON + `}}'`
	a := &Agy{Binary: fakeAgyCleaner(t, bin, 1, body)}
	if _, err := a.Run(context.Background(), Request{Prompt: "p", Schema: []byte("{}")}); err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSpace(read(t, filepath.Join(rec, "clean"))), "\n")
	if len(lines) != 2 || lines[1] != "conversations clean -y conv-r" {
		t.Errorf("want one failed clean + one retry, got %q", lines)
	}
}

func TestAgyCleanupGivesUpAfterRetry(t *testing.T) {
	bin, rec := setup(t)
	body := `echo '{"event":"result","result":{"conversation_id":"conv-x","status":"SUCCESS","structured_output":` + okJSON + `}}'`
	a := &Agy{Binary: fakeAgyCleaner(t, bin, 99, body)}
	if _, err := a.Run(context.Background(), Request{Prompt: "p", Schema: []byte("{}")}); err != nil {
		t.Fatal(err)
	}
	if n := len(strings.Split(strings.TrimSpace(read(t, filepath.Join(rec, "clean"))), "\n")); n != agyCleanAttempts {
		t.Errorf("clean attempts = %d, want %d", n, agyCleanAttempts)
	}
}

func TestAgyCleanupAfterParentTimeout(t *testing.T) {
	bin, rec := setup(t)
	// init event carries the id, then the run hangs past the deadline.
	body := `echo '{"event":"init","conversation_id":"conv-t"}'; sleep 30`
	a := &Agy{Binary: fakeAgyCleaner(t, bin, 0, body)}
	ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancel()
	_, err := a.Run(ctx, Request{Prompt: "p", Schema: []byte("{}")})
	if CodeOf(err) != CodeTimeout {
		t.Fatalf("want timeout, got %v", err)
	}
	if !strings.Contains(read(t, filepath.Join(rec, "clean")), "conversations clean -y conv-t") {
		t.Error("conversation must be cleaned even after the parent context expired")
	}
}

func TestAgyCleanupAfterParentCancel(t *testing.T) {
	bin, rec := setup(t)
	body := `echo '{"event":"init","conversation_id":"conv-c"}'; sleep 30`
	a := &Agy{Binary: fakeAgyCleaner(t, bin, 0, body)}
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(500*time.Millisecond, cancel)
	if _, err := a.Run(ctx, Request{Prompt: "p", Schema: []byte("{}")}); err == nil {
		t.Fatal("want error")
	}
	if !strings.Contains(read(t, filepath.Join(rec, "clean")), "conversations clean -y conv-c") {
		t.Error("conversation must be cleaned even after the parent context was cancelled")
	}
}

func TestCodexRateLimited(t *testing.T) {
	bin, _ := setup(t)
	c := &Codex{Binary: fakeCLI(t, bin, "codex", `echo "ERROR: You've hit your usage limit." >&2; exit 1`)}
	_, err := c.Run(context.Background(), Request{Prompt: "p", Schema: []byte("{}")})
	if CodeOf(err) != CodeRateLimited {
		t.Errorf("got %v", err)
	}
}

func TestTimeoutKillsProcessGroup(t *testing.T) {
	bin, rec := setup(t)
	// The child spawns a grandchild that would outlive a plain kill.
	body := `(sleep 30; echo leaked > "$FAKE_REC/leak") & sleep 30`
	c := &Claude{Binary: fakeCLI(t, bin, "claude", body)}
	ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancel()
	start := time.Now()
	_, err := c.Run(ctx, Request{Prompt: "p", Schema: []byte("{}")})
	if CodeOf(err) != CodeTimeout {
		t.Fatalf("want timeout, got %v", err)
	}
	if time.Since(start) > 4*time.Second {
		t.Errorf("timeout took %s", time.Since(start))
	}
	cwd := strings.TrimSpace(read(t, filepath.Join(rec, "cwd")))
	if _, err := os.Stat(cwd); !os.IsNotExist(err) {
		t.Error("work dir not removed after timeout")
	}
}

func TestMissingBinary(t *testing.T) {
	setup(t)
	_, err := (&Codex{Binary: "/nonexistent/codex"}).Run(context.Background(), Request{})
	if CodeOf(err) != CodeProviderUnavailable {
		t.Errorf("got %v", err)
	}
}

func TestClassify(t *testing.T) {
	cases := map[string]string{
		"Error: 429 Too Many Requests":                  CodeRateLimited,
		"You've hit your usage limit. Try again at 3pm": CodeRateLimited,
		"Invalid API key · Please run /login":           CodeAuthExpired,
		"401 Unauthorized: token expired":               CodeAuthExpired,
		"Your session expired. Please sign in again":    CodeAuthExpired,
		"HTTP 403 Forbidden":                            CodeAuthExpired,
		"request id 84291a7e-4290 tokens 14290":         CodeProviderUnavailable,
		"segmentation fault":                            CodeProviderUnavailable,
		"":                                              CodeProviderUnavailable,
	}
	for in, want := range cases {
		if got := Classify(in); got != want {
			t.Errorf("Classify(%q) = %s, want %s", in, got, want)
		}
	}
}

func TestSanitizedEnv(t *testing.T) {
	in := []string{"PATH=/bin", "OPENAI_API_KEY=x", "GEMINI_API_KEY=y", "HOME=/h", "ORCA_PANE_KEY=p", "ORCA_AGENT_HOOK_PORT=1", "ANTHROPIC_API_KEY_EXTRA=keep"}
	out := strings.Join(SanitizedEnv(in), " ")
	if out != "PATH=/bin HOME=/h ANTHROPIC_API_KEY_EXTRA=keep" {
		t.Errorf("got %s", out)
	}
}

func TestChildEnvAddsBinaryDirToPath(t *testing.T) {
	t.Setenv("PATH", "/usr/bin:/bin")
	t.Setenv("OPENAI_API_KEY", "x")
	env := strings.Join(childEnv("/home/u/.local/bin/codex"), "\n")
	if !strings.Contains(env, "PATH=/usr/bin:/bin:/home/u/.local/bin") || strings.Contains(env, "OPENAI_API_KEY") {
		t.Errorf("env = %s", env)
	}
	t.Setenv("PATH", "/home/u/.local/bin:/bin")
	env = strings.Join(childEnv("/home/u/.local/bin/codex"), "\n")
	if strings.Count(env, "/home/u/.local/bin") != 1 {
		t.Errorf("dir duplicated: %s", env)
	}
}
