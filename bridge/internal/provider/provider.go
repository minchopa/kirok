// Package provider runs subscription AI CLIs (agy, claude, codex) in an
// isolated, key-stripped child process and returns their structured output.
package provider

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"log"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

// Request is one CLI call (a summary or an Ask question).
type Request struct {
	Prompt string
	Schema []byte // JSON schema document
	// Cleanup schedules conversation deletion. Summary jobs clean inline.
	Cleanup func(func())
}

// Provider runs one CLI and returns the raw JSON object it produced.
type Provider interface {
	Name() string
	Run(ctx context.Context, req Request) (json.RawMessage, error)
}

// New builds the provider called name from its config.
func New(name string, pc config.ProviderConfig) Provider {
	switch name {
	case config.ProviderAgy:
		return &Agy{Binary: pc.Binary, Model: pc.Model}
	case config.ProviderClaude:
		return &Claude{Binary: pc.Binary, Model: pc.Model}
	case config.ProviderCodex:
		return &Codex{Binary: pc.Binary, Model: pc.Model}
	}
	return nil
}

func resolve(name, binary string) (string, error) {
	p, err := ResolveBinary(binary)
	if err != nil {
		return "", Errorf(CodeProviderUnavailable, "%s not installed: %v", name, err)
	}
	return p, nil
}

func nonNull(raw json.RawMessage) bool {
	t := bytes.TrimSpace(raw)
	return len(t) > 0 && !bytes.Equal(t, []byte("null"))
}

// ---------------------------------------------------------------- agy

// Agy runs the Antigravity CLI. agy ignores plain stdin and `-p` consumes
// the next argument as the prompt, so the prompt is sent as a single
// stream-json user message on stdin (no argv size limit, not visible in
// ps) and `-p ""` goes last. agy always saves the conversation; it is
// deleted with `agy conversations clean -y <id>` after every run.
type Agy struct {
	Binary string
	Model  string
}

func (a *Agy) Name() string { return config.ProviderAgy }

// AgyDenySettings is passed via --settings so the model cannot use file,
// shell, web or MCP tools (the user's agy may have MCP servers, allow
// rules, auto mode or always-proceed configured). Uses agy's documented
// settings.json action names and forces strict/default mode so headless
// runs never inherit permissive user settings.
const AgyDenySettings = `{"agentMode":"","toolPermission":"strict","allowNonWorkspaceAccess":false,"permissions":{"allow":[],"deny":["read_file(*)","write_file(*)","command(*)","mcp(*)","read_url(*)","execute_url(*)","unsandboxed(*)"]}}`

func (a *Agy) Args(schema []byte) []string {
	args := []string{
		"--input-format", "stream-json",
		"--output-format", "stream-json",
		"--json-schema", string(schema),
		"--disable-slash-commands",
		"--sandbox",
		"--settings", AgyDenySettings,
	}
	if a.Model != "" {
		args = append(args, "--model", a.Model)
	}
	return append(args, "-p", "")
}

type agyResult struct {
	ConversationID   string          `json:"conversation_id"`
	Status           string          `json:"status"`
	Response         string          `json:"response"`
	Error            string          `json:"error"`
	StructuredOutput json.RawMessage `json:"structured_output"`
	DeniedActions    json.RawMessage `json:"denied_actions"`
}

func (a *Agy) Run(ctx context.Context, req Request) (json.RawMessage, error) {
	bin, err := resolve(a.Name(), a.Binary)
	if err != nil {
		return nil, err
	}
	msg, err := json.Marshal(map[string]any{
		"event":   "user",
		"message": map[string]string{"content": req.Prompt},
	})
	if err != nil {
		return nil, err
	}
	r, err := run(ctx, runSpec{Binary: bin, Args: a.Args(req.Schema), Stdin: append(msg, '\n')})
	var res *agyResult
	if r != nil {
		var convIDs []string
		res, convIDs = parseAgyStream(r.Stdout)
		// Never leave the transcript in agy's conversation store, even
		// after a timeout or cancellation (the init event already
		// carries the id). Cleanup uses its own background context.
		if len(convIDs) > 0 {
			clean := func() { a.cleanConversations(convIDs) }
			if req.Cleanup != nil {
				req.Cleanup(clean)
			} else {
				clean()
			}
		}
	}
	if err != nil {
		return nil, err
	}
	if res == nil {
		if r.ExitErr != nil {
			return nil, failure(a.Name(), r, "")
		}
		return nil, Errorf(CodeInvalidOutput, "agy produced no result event")
	}
	if res.Status != "SUCCESS" {
		return nil, failure(a.Name(), r, res.Error)
	}
	if nonNull(res.StructuredOutput) {
		return res.StructuredOutput, nil
	}
	if strings.TrimSpace(res.Response) != "" {
		return json.RawMessage(res.Response), nil
	}
	return nil, Errorf(CodeInvalidOutput, "agy returned an empty response (denied actions present: %t)", nonNull(res.DeniedActions))
}

// parseAgyStream finds the final result event and every conversation id.
func parseAgyStream(out []byte) (*agyResult, []string) {
	var res *agyResult
	seen := map[string]bool{}
	var ids []string
	add := func(id string) {
		if id != "" && !seen[id] {
			seen[id] = true
			ids = append(ids, id)
		}
	}
	sc := bufio.NewScanner(bytes.NewReader(out))
	sc.Buffer(make([]byte, 0, 1<<20), maxOutput)
	for sc.Scan() {
		var ev struct {
			Event          string     `json:"event"`
			ConversationID string     `json:"conversation_id"`
			Result         *agyResult `json:"result"`
		}
		if json.Unmarshal(sc.Bytes(), &ev) != nil {
			continue
		}
		add(ev.ConversationID)
		if ev.Event == "result" && ev.Result != nil {
			res = ev.Result
			add(res.ConversationID)
		}
	}
	return res, ids
}

// agyCleanTimeout bounds each `agy conversations clean` attempt;
// agyCleanAttempts is the number of tries (initial + one retry).
var (
	agyCleanTimeout  = 10 * time.Second
	agyCleanAttempts = 2
)

// cleanConversations deletes the saved agy conversations. It deliberately
// ignores the job's context: a cancelled or timed-out run must still be
// cleaned, so every attempt gets a fresh context.Background() deadline.
func (a *Agy) cleanConversations(ids []string) {
	if len(ids) == 0 {
		return
	}
	bin, err := ResolveBinary(a.Binary)
	if err != nil {
		log.Printf("WARNING: agy conversation cleanup skipped for %d conversation(s): binary not found", len(ids))
		return
	}
	args := append([]string{"conversations", "clean", "-y"}, ids...)
	for attempt := 1; attempt <= agyCleanAttempts; attempt++ {
		if err = a.cleanOnce(bin, args); err == nil {
			return
		}
	}
	log.Printf("WARNING: agy conversation cleanup failed for %v after %d attempts: %v (run `agy conversations clean -y <id>` manually)", ids, agyCleanAttempts, err)
}

func (a *Agy) cleanOnce(bin string, args []string) error {
	ctx, cancel := context.WithTimeout(context.Background(), agyCleanTimeout)
	defer cancel()
	r, err := run(ctx, runSpec{Binary: bin, Args: args})
	if err != nil {
		return err
	}
	if r.ExitErr != nil {
		return Errorf(CodeProviderUnavailable, "agy conversations clean failed (%s)", exitSummary(r.ExitErr))
	}
	return nil
}

// ---------------------------------------------------------------- claude

// Claude runs Claude Code in print mode with the prompt on stdin, no
// tools, no slash commands, no MCP servers, no settings files and no
// session persistence.
type Claude struct {
	Binary string
	Model  string
}

func (c *Claude) Name() string { return config.ProviderClaude }

func (c *Claude) Args(schema []byte) []string {
	args := []string{
		"-p",
		"--output-format", "json",
		"--json-schema", string(schema),
		"--no-session-persistence",
		"--tools", "",
		"--disable-slash-commands",
		"--strict-mcp-config",
		"--setting-sources", "",
	}
	if c.Model != "" {
		args = append(args, "--model", c.Model)
	}
	return args
}

func (c *Claude) Run(ctx context.Context, req Request) (json.RawMessage, error) {
	bin, err := resolve(c.Name(), c.Binary)
	if err != nil {
		return nil, err
	}
	r, err := run(ctx, runSpec{Binary: bin, Args: c.Args(req.Schema), Stdin: []byte(req.Prompt)})
	if err != nil {
		return nil, err
	}
	var env struct {
		IsError          bool            `json:"is_error"`
		Subtype          string          `json:"subtype"`
		Result           string          `json:"result"`
		APIErrorStatus   json.RawMessage `json:"api_error_status"`
		StructuredOutput json.RawMessage `json:"structured_output"`
	}
	if jerr := json.Unmarshal(bytes.TrimSpace(r.Stdout), &env); jerr != nil {
		if r.ExitErr != nil {
			return nil, failure(c.Name(), r, "")
		}
		return nil, Errorf(CodeInvalidOutput, "claude output is not JSON")
	}
	if env.IsError || r.ExitErr != nil {
		// On error, result carries claude's own error message; it is
		// used for classification only.
		detail := env.Subtype + " " + env.Result + " " + string(env.APIErrorStatus)
		return nil, failure(c.Name(), r, detail)
	}
	if nonNull(env.StructuredOutput) {
		return env.StructuredOutput, nil
	}
	if strings.TrimSpace(env.Result) != "" {
		return json.RawMessage(env.Result), nil
	}
	return nil, Errorf(CodeInvalidOutput, "claude returned an empty result")
}

// ---------------------------------------------------------------- codex

// codexDisabledFeatures turns off every Codex feature that exposes a
// model-callable tool: shell/code execution, file and image access, web
// search, apps, plugins, sub-agents, goals, prompts and hooks.
var codexDisabledFeatures = []string{
	"shell_tool", "unified_exec", "code_mode", "code_mode_host",
	"apps", "plugins", "multi_agent", "multi_agent_v2",
	"goals", "sleep_tool", "view_image", "image_generation",
	"browser_use", "computer_use", "skill_search", "tool_suggest", "hooks",
}

// Codex runs `codex exec` read-only, ephemeral and without model tools;
// the prompt goes on stdin. The schema and the last message go through
// absolute paths in a private per-run temp dir (separate from the CLI's
// empty work dir) that is removed on every return path: success, failure
// and timeout.
type Codex struct {
	Binary string
	Model  string
}

func (c *Codex) Name() string { return config.ProviderCodex }

const (
	codexSchemaFile = "schema.json"
	codexOutFile    = "last-message.json"
)

func (c *Codex) Args(schemaPath, outPath string) []string {
	args := []string{
		"exec",
		// Skip ~/.codex/config.toml: user hooks / MCP servers must not
		// see transcripts. Auth still comes from CODEX_HOME.
		"--ignore-user-config",
		"--ignore-rules",
		"--sandbox", "read-only",
		"--skip-git-repo-check",
		"--ephemeral",
		"--color", "never",
		"-c", `web_search="disabled"`,
		"-c", "project_doc_max_bytes=0",
	}
	for _, feature := range codexDisabledFeatures {
		args = append(args, "--disable", feature)
	}
	args = append(args,
		"--output-schema", schemaPath,
		"--output-last-message", outPath,
	)
	if c.Model != "" {
		args = append(args, "--model", c.Model)
	}
	return append(args, "-")
}

func (c *Codex) Run(ctx context.Context, req Request) (json.RawMessage, error) {
	bin, err := resolve(c.Name(), c.Binary)
	if err != nil {
		return nil, err
	}
	tmpDir, err := os.MkdirTemp(tempBase(), "kirok-bridge-codex-*") // 0700, fresh and empty
	if err != nil {
		return nil, Errorf(CodeProviderUnavailable, "create codex temp dir failed")
	}
	defer os.RemoveAll(tmpDir)
	schemaPath := filepath.Join(tmpDir, codexSchemaFile)
	outPath := filepath.Join(tmpDir, codexOutFile)
	if err := os.WriteFile(schemaPath, req.Schema, 0o600); err != nil {
		return nil, Errorf(CodeProviderUnavailable, "write codex schema failed")
	}

	r, err := run(ctx, runSpec{Binary: bin, Args: c.Args(schemaPath, outPath), Stdin: []byte(req.Prompt)})
	if err != nil {
		return nil, err
	}
	if r.ExitErr != nil {
		return nil, failure(c.Name(), r, "")
	}
	out, _ := os.ReadFile(outPath)
	if len(bytes.TrimSpace(out)) == 0 {
		return nil, Errorf(CodeInvalidOutput, "codex wrote no last message")
	}
	return json.RawMessage(out), nil
}
