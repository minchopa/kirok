package config

import (
	"errors"
	"path/filepath"
	"strings"
)

// AutomationConfig connects a tool on this PC that acts on finished notes by
// itself. The phone may only read and change how much that tool may start
// without asking, as one of three levels.
type AutomationConfig struct {
	// LevelCommand is the tool and its first arguments, run without a shell.
	// Run as it is, it prints {"level": 1-3}; with a level added as the last
	// argument it saves that level first. Empty = off.
	LevelCommand []string `yaml:"level_command,omitempty,flow"`
}

func (c AutomationConfig) Validate() error {
	if len(c.LevelCommand) == 0 {
		return nil
	}
	if !filepath.IsAbs(c.LevelCommand[0]) {
		return errors.New("automation.level_command must start with an absolute path")
	}
	for _, a := range c.LevelCommand {
		if a == "" || strings.ContainsRune(a, 0) {
			return errors.New("automation.level_command has an empty argument")
		}
	}
	return nil
}
