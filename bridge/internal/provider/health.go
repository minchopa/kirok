package provider

import (
	"bytes"
	"context"
	"encoding/json"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

// Status is the health of one provider CLI.
type Status struct {
	Name       string `json:"name"`
	Installed  bool   `json:"installed"`
	Enabled    bool   `json:"enabled"`
	BinaryPath string `json:"binary_path,omitempty"`
	Version    string `json:"version,omitempty"`
	Model      string `json:"model,omitempty"`
	Error      string `json:"error,omitempty"`
	// v0.6.0: login self-check and runtime outcome (shown in /v1/health).
	LoggedIn  *bool  `json:"logged_in,omitempty"`
	LastOKAt  string `json:"last_ok_at,omitempty"`
	LastError string `json:"last_error,omitempty"`
	// Unconfirmed marks a check that did not finish. Jobs still try such a CLI.
	Unconfirmed bool `json:"-"`
}

// Per-command limits (variables so tests can shorten them).
var (
	versionTimeout = 15 * time.Second
	loginTimeout   = 10 * time.Second
)

// MsgUnconfirmed is shown for a CLI whose check was cancelled or ran out of time.
const MsgUnconfirmed = "status not confirmed yet"

// Check inspects every known provider in parallel: resolves its binary and
// runs `--version` plus its login status command (sanitized env, short
// timeouts). A check cut short by cancellation or a timeout proves nothing
// about the CLI, so it is returned as Unconfirmed rather than as a failure.
func Check(ctx context.Context, cfg *config.Config) []Status {
	out := Unchecked(cfg)
	var wg sync.WaitGroup
	for i := range out {
		if !out[i].Installed {
			continue
		}
		wg.Add(1)
		go func(st *Status) {
			defer wg.Done()
			*st = checkOne(ctx, *st)
		}(&out[i])
	}
	wg.Wait()
	return out
}

// Unchecked reports what is known without running any CLI: installed ones are
// Unconfirmed, missing ones carry their error. Used until a first check ends.
func Unchecked(cfg *config.Config) []Status {
	out := make([]Status, 0, len(config.DefaultFallbackOrder))
	for _, name := range config.DefaultFallbackOrder {
		pc := cfg.Providers[name]
		st := Status{Name: name, Enabled: !pc.Disabled, Model: pc.Model}
		if path, err := ResolveBinary(pc.Binary); err != nil {
			st.Error = err.Error()
		} else {
			st.Installed, st.BinaryPath = true, path
			st.Unconfirmed, st.Error = true, MsgUnconfirmed
		}
		out = append(out, st)
	}
	return out
}

func checkOne(ctx context.Context, st Status) Status {
	v, err, cut := statusCmd(ctx, versionTimeout, st.BinaryPath, "--version")
	if cut {
		return st // still Unconfirmed
	}
	line, _, _ := strings.Cut(strings.TrimSpace(v), "\n")
	st.Version = strings.TrimSpace(line)
	if err != nil {
		st.Unconfirmed, st.Error = false, "version check failed: "+err.Error()
		return st
	}
	login, msg, cut := loginCheck(ctx, st.Name, st.BinaryPath)
	if cut {
		return st
	}
	st.Unconfirmed, st.LoggedIn, st.Error = false, login, msg
	return st
}

func boolPtr(v bool) *bool { return &v }

// loginCheck runs the CLI's own status command (never reads auth files) and returns
// whether it is logged in; cut means the command did not finish. Unknown/unsupported commands leave LoggedIn nil.
func loginCheck(ctx context.Context, name, path string) (loggedIn *bool, msg string, cut bool) {
	switch name {
	case config.ProviderClaude:
		out, err, cut := statusCmd(ctx, loginTimeout, path, "auth", "status")
		if cut {
			return nil, "", true
		}
		if i := strings.Index(out, "{"); i >= 0 {
			var env struct {
				LoggedIn *bool `json:"loggedIn"`
			}
			if json.Unmarshal([]byte(strings.TrimSpace(out[i:])), &env) == nil && env.LoggedIn != nil {
				if *env.LoggedIn {
					return boolPtr(true), "", false
				}
				return boolPtr(false), "not logged in", false
			}
		}
		if isNotLoggedInText(out) || (err != nil && !strings.Contains(strings.ToLower(out), "loggedin")) {
			return boolPtr(false), "not logged in", false
		}
		return nil, "", false
	case config.ProviderCodex:
		out, err, cut := statusCmd(ctx, loginTimeout, path, "login", "status")
		if cut {
			return nil, "", true
		}
		t := strings.ToLower(out)
		if isNotLoggedInText(out) {
			return boolPtr(false), "not logged in", false
		}
		if strings.Contains(t, "logged in") {
			return boolPtr(true), "", false
		}
		if err != nil {
			return boolPtr(false), "not logged in", false
		}
		return nil, "", false
	}
	return nil, "", false
}

// statusCmd executes one status command. cut is true when it was stopped by
// cancellation or its time limit instead of ending on its own.
func statusCmd(ctx context.Context, limit time.Duration, path string, args ...string) (out string, err error, cut bool) {
	ctx, cancel := context.WithTimeout(ctx, limit)
	defer cancel()
	cmd := exec.CommandContext(ctx, path, args...)
	cmd.Dir = os.TempDir()
	cmd.Env = childEnv(path)
	configureProcess(cmd)
	cmd.WaitDelay = 2 * time.Second
	var buf bytes.Buffer
	cmd.Stdout = &buf
	cmd.Stderr = &buf
	err = cmd.Run()
	return buf.String(), err, err != nil && ctx.Err() != nil
}
