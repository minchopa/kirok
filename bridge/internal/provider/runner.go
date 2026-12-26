package provider

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

// StrippedEnv lists environment variables removed from every child
// process so the CLIs can only use the subscription login, never a
// metered API key (or an alternate billed backend).
var StrippedEnv = []string{
	"KIROK_NOTION_TOKEN",
	"KIROK_WEBHOOK_SECRET",
	"GEMINI_API_KEY",
	"GOOGLE_API_KEY",
	"ANTHROPIC_API_KEY",
	"OPENAI_API_KEY",
	// Additional billed-credential / backend switches honoured by the CLIs.
	"ANTHROPIC_AUTH_TOKEN",
	"ANTHROPIC_BASE_URL",
	"CODEX_API_KEY",
	"OPENAI_BASE_URL",
	"GOOGLE_APPLICATION_CREDENTIALS",
	"GOOGLE_GENAI_USE_VERTEXAI",
	"CLAUDE_CODE_USE_BEDROCK",
	"CLAUDE_CODE_USE_VERTEX",
	// Makes claude think it is nested inside another Claude Code session.
	"CLAUDECODE",
}

// StrippedEnvPrefixes removes whole variable families. ORCA_* variables
// would activate the user's Orca agent hooks (configured for agy, codex)
// which forward prompts to the Orca IDE.
var StrippedEnvPrefixes = []string{"ORCA_"}

// SanitizedEnv returns env without StrippedEnv entries or prefixes.
func SanitizedEnv(env []string) []string {
	out := make([]string, 0, len(env))
outer:
	for _, kv := range env {
		name, _, _ := strings.Cut(kv, "=")
		if runtime.GOOS == "windows" {
			name = strings.ToUpper(name)
		}
		for _, s := range StrippedEnv {
			if name == s {
				continue outer
			}
		}
		for _, pre := range StrippedEnvPrefixes {
			if strings.HasPrefix(name, pre) {
				continue outer
			}
		}
		out = append(out, kv)
	}
	return out
}

// childEnv is the sanitized environment for a CLI at bin. The binary's
// own directory is appended to PATH so script CLIs (`#!/usr/bin/env
// node`) find interpreters installed next to them (e.g. ~/.local/bin)
// even under a minimal systemd PATH.
func childEnv(bin string) []string {
	env := SanitizedEnv(os.Environ())
	dir := filepath.Dir(bin)
	for i, kv := range env {
		if key, v, ok := strings.Cut(kv, "="); ok && (key == "PATH" || runtime.GOOS == "windows" && strings.EqualFold(key, "PATH")) {
			for _, d := range filepath.SplitList(v) {
				if d == dir {
					return env
				}
			}
			env[i] = kv + string(os.PathListSeparator) + dir
			return env
		}
	}
	return append(env, "PATH="+dir)
}

// tempBase prefers $XDG_RUNTIME_DIR (a per-user tmpfs) so that anything a
// CLI writes into its work dir never reaches persistent disk.
func tempBase() string {
	if d := os.Getenv("XDG_RUNTIME_DIR"); d != "" {
		if st, err := os.Stat(d); err == nil && st.IsDir() {
			return d
		}
	}
	return ""
}

// ResolveBinary finds a provider binary. Names without a slash are looked
// up on PATH, then in ~/.local/bin and ~/bin (systemd --user services
// usually lack ~/.local/bin on PATH).
func ResolveBinary(name string) (string, error) {
	if name == "" {
		return "", errors.New("empty binary name")
	}
	if p, err := exec.LookPath(name); err == nil {
		return filepath.Abs(p)
	} else if filepath.Base(name) != name {
		return "", err
	}
	if home, err := os.UserHomeDir(); err == nil {
		for _, dir := range []string{filepath.Join(home, ".local", "bin"), filepath.Join(home, "bin")} {
			p := filepath.Join(dir, name)
			if p, err := exec.LookPath(p); err == nil {
				return p, nil
			}
		}
	}
	return "", fmt.Errorf("%s: not found on PATH or in ~/.local/bin", name)
}

// maxOutput caps captured stdout/stderr per run.
const maxOutput = 16 << 20

type limitedBuffer struct {
	buf bytes.Buffer
	max int
}

func (l *limitedBuffer) Write(p []byte) (int, error) {
	if room := l.max - l.buf.Len(); room > 0 {
		if len(p) > room {
			l.buf.Write(p[:room])
		} else {
			l.buf.Write(p)
		}
	}
	return len(p), nil // keep draining so the child never blocks
}

// runSpec describes one isolated CLI invocation.
type runSpec struct {
	Binary string
	Args   []string
	Stdin  []byte
}

type runResult struct {
	Stdout  []byte
	Stderr  []byte
	ExitErr error
}

// run executes spec in a fresh empty temp dir with a sanitized env, in its
// own process group (group-wide cancellation on Unix), and removes the dir
// afterwards. A ctx deadline yields a CodeTimeout *Error.
func run(ctx context.Context, spec runSpec) (*runResult, error) {
	dir, err := os.MkdirTemp(tempBase(), "kirok-bridge-run-*")
	if err != nil {
		return nil, Errorf(CodeProviderUnavailable, "create work dir: %v", err)
	}
	defer os.RemoveAll(dir)

	cmd := exec.CommandContext(ctx, spec.Binary, spec.Args...)
	cmd.Dir = dir
	cmd.Env = childEnv(spec.Binary)
	cmd.Stdin = bytes.NewReader(spec.Stdin)
	stdout := &limitedBuffer{max: maxOutput}
	stderr := &limitedBuffer{max: maxOutput}
	cmd.Stdout, cmd.Stderr = stdout, stderr
	configureProcess(cmd)
	cmd.WaitDelay = 5 * time.Second

	runErr := cmd.Run()
	cleanupProcess(cmd)
	// res is returned even alongside an error so callers can inspect
	// partial output (agy needs its conversation id for cleanup).
	res := &runResult{Stdout: stdout.buf.Bytes(), Stderr: stderr.buf.Bytes(), ExitErr: runErr}
	if ctxErr := ctx.Err(); ctxErr != nil {
		if errors.Is(ctxErr, context.DeadlineExceeded) {
			return res, Errorf(CodeTimeout, "%s did not finish in time", filepath.Base(spec.Binary))
		}
		return res, Errorf(CodeProviderUnavailable, "cancelled: %v", ctxErr)
	}
	var execErr *exec.Error
	if errors.As(runErr, &execErr) {
		return res, Errorf(CodeProviderUnavailable, "start %s failed", filepath.Base(spec.Binary))
	}
	return res, nil
}

// failure turns a non-zero exit into a classified *Error. Only the CLI's
// own error text (stderr + extra) is classified, never stdout, which may
// echo transcript content. The text itself is used for classification
// only: neither Message nor the client message carries any of it.
func failure(name string, r *runResult, extra string) *Error {
	code := Classify(extra + "\n" + string(r.Stderr))
	e := &Error{Code: code, Message: fmt.Sprintf("%s failed (%s)", name, exitSummary(r.ExitErr))}
	if code == CodeProviderUnavailable {
		e.Public = MsgExecFailed
	}
	return e
}

// exitSummary describes how a process ended without any of its output.
func exitSummary(err error) string {
	var ee *exec.ExitError
	if errors.As(err, &ee) {
		return fmt.Sprintf("exit code %d", ee.ExitCode())
	}
	if err == nil {
		return "exit code 0"
	}
	return "did not exit cleanly"
}
