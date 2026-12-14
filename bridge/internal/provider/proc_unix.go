//go:build !windows

package provider

import (
	"os/exec"
	"syscall"
)

func configureProcess(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error { return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL) }
}

func cleanupProcess(cmd *exec.Cmd) {
	// Kill helpers that outlived their leader even on success.
	if cmd.Process != nil {
		_ = cmd.Cancel()
	}
}
