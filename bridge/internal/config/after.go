package config

import (
	"errors"

	"github.com/Stopthinkingman/kirok/bridge/internal/sinks"
)

func (c *Config) validateAfterSummary() error {
	a := c.AfterSummary
	if err := a.Validate(c.Sinks.Markdown.Dir); err != nil {
		return err
	}
	if !sinks.IsCLI(a.ToolName()) || !c.Backup.Enabled {
		return nil
	}
	dir, err := a.DraftDir(c.Sinks.Markdown.Dir)
	if err != nil {
		return err
	}
	backupDir, err := c.Backup.ResolvedDir()
	if err != nil {
		return err
	}
	if CheckBackupDirs(backupDir, dir) != nil {
		return errors.New("after_summary.dir must not be the same as, inside, or contain backup.dir")
	}
	return nil
}
