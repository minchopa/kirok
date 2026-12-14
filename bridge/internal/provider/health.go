package provider

import (
	"bytes"
	"context"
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
