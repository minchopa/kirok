package provider

import (
	"bytes"
	"context"
	"encoding/json"
	"os"
	"os/exec"
	"strings"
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
}

// Check inspects every known provider: resolves its binary and runs
// `--version` (sanitized env, short timeout).
func Check(ctx context.Context, cfg *config.Config) []Status {
	out := make([]Status, 0, len(config.DefaultFallbackOrder))
	for _, name := range config.DefaultFallbackOrder {
		pc := cfg.Providers[name]
		st := Status{Name: name, Enabled: !pc.Disabled, Model: pc.Model}
		path, err := ResolveBinary(pc.Binary)
		if err != nil {
			st.Error = err.Error()
			out = append(out, st)
			continue
		}
		st.Installed = true
		st.BinaryPath = path
		st.Version, err = version(ctx, path)
		if err != nil {
			st.Error = "version check failed: " + err.Error()
		} else {
			login, msg := loginCheck(ctx, name, path)
			st.LoggedIn = login
			if msg != "" {
				st.Error = msg
			}
		}
		out = append(out, st)
	}
	return out
}

func version(ctx context.Context, path string) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, path, "--version")
	cmd.Dir = os.TempDir()
	cmd.Env = childEnv(path)
	configureProcess(cmd)
	cmd.WaitDelay = 2 * time.Second
	var buf bytes.Buffer
	cmd.Stdout = &buf
	cmd.Stderr = &buf
	err := cmd.Run()
	line, _, _ := strings.Cut(strings.TrimSpace(buf.String()), "\n")
	return strings.TrimSpace(line), err
}

func boolPtr(v bool) *bool { return &v }

// loginCheck runs the CLI's own status command (never reads auth files) and returns
// whether it is logged in. Unknown/unsupported commands leave LoggedIn nil.
func loginCheck(ctx context.Context, name, path string) (*bool, string) {
	switch name {
	case config.ProviderClaude:
		out, err := authOutput(ctx, path, "auth", "status")
		if i := strings.Index(out, "{"); i >= 0 {
			var env struct {
				LoggedIn *bool `json:"loggedIn"`
			}
			if json.Unmarshal([]byte(strings.TrimSpace(out[i:])), &env) == nil && env.LoggedIn != nil {
				if *env.LoggedIn {
					return boolPtr(true), ""
				}
				return boolPtr(false), "not logged in"
			}
		}
		if isNotLoggedInText(out) || (err != nil && !strings.Contains(strings.ToLower(out), "loggedin")) {
			return boolPtr(false), "not logged in"
		}
		return nil, ""
	case config.ProviderCodex:
		out, err := authOutput(ctx, path, "login", "status")
		t := strings.ToLower(out)
		if isNotLoggedInText(out) {
			return boolPtr(false), "not logged in"
		}
		if strings.Contains(t, "logged in") {
			return boolPtr(true), ""
		}
		if err != nil {
			return boolPtr(false), "not logged in"
		}
		return nil, ""
	}
	return nil, ""
}

func authOutput(ctx context.Context, path string, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, path, args...)
	cmd.Dir = os.TempDir()
	cmd.Env = childEnv(path)
	configureProcess(cmd)
	cmd.WaitDelay = 2 * time.Second
	var buf bytes.Buffer
	cmd.Stdout = &buf
	cmd.Stderr = &buf
	err := cmd.Run()
	return buf.String(), err
}
