package main

import (
	"errors"
	"flag"
	"fmt"
	"io"
	iofs "io/fs"
	"os"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/backup"
	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

const backupUsage = `usage: kirok-bridge backup <status|prune|purge> [flags]

  status                  list device sets, snapshots and disk usage
  prune                   apply retention (keep_snapshots, keep_daily,
                          expire_stale_days) and remove unreferenced data
                          older than 24h
  purge --device <id>     delete one device's backups now
  purge --all             delete every backup now

Flags: --config <path>. Prefer running prune/purge while ` + "`kirok-bridge serve`" + `
is stopped; a running server recounts its usage at the next commit.
`

func cmdBackup(args []string) error {
	return runBackup(args, os.Stdout)
}

func runBackup(args []string, out io.Writer) error {
	if len(args) == 0 || args[0] == "-h" || args[0] == "--help" {
		fmt.Fprint(out, backupUsage)
		if len(args) == 0 {
			return errors.New("missing backup subcommand")
		}
		return nil
	}
	sub := args[0]
	fs := flag.NewFlagSet("backup "+sub, flag.ContinueOnError)
	fs.SetOutput(out)
	cfgPath := configFlag(fs)
	device := fs.String("device", "", "device id (32 hex) for purge")
	all := fs.Bool("all", false, "purge every device")
	if err := fs.Parse(args[1:]); err != nil {
		return err
	}
	if fs.NArg() > 0 {
		return fmt.Errorf("unexpected arguments: %v", fs.Args())
	}
	switch sub {
	case "status", "prune":
		if *device != "" || *all {
			return fmt.Errorf("--device/--all only apply to purge")
		}
	case "purge":
		if (*device == "") == !*all {
			return errors.New("purge needs exactly one of --device <id> or --all")
		}
		if *device != "" && !backup.ValidDevice(*device) {
			return errors.New("--device must be a 32-character lowercase hex device id (see `kirok-bridge backup status`)")
		}
	default:
		fmt.Fprint(out, backupUsage)
		return fmt.Errorf("unknown backup subcommand %q", sub)
	}

	cfg, err := config.Load(*cfgPath)
	if err != nil {
		return err
	}
	opt, err := backup.OptionsFrom(cfg.Backup)
	if err != nil {
		return err
	}
	if _, err := os.Stat(opt.Dir); errors.Is(err, errNotExist) {
		fmt.Fprintf(out, "backup dir: %s (does not exist; nothing stored)\nenabled: %t\n", opt.Dir, cfg.Backup.Enabled)
		return nil
	}
	opt.Logf = func(f string, a ...any) { fmt.Fprintf(out, f+"\n", a...) }
	opt.MarkdownDir = cfg.Sinks.Markdown.Dir
	st, err := backup.Open(opt)
	if err != nil {
		return err
	}
	defer st.Close()

	switch sub {
	case "status":
		return backupStatus(out, st, cfg.Backup)
	case "prune":
		res, err := st.Prune()
		if err != nil {
			return err
		}
		fmt.Fprintf(out, "pruned: %d snapshots, %d stale sets, %d blobs (%s freed)\n", res.Snapshots, res.Sets, res.Blobs, humanBytes(res.Freed))
	case "purge":
		var res *backup.DeleteResult
		if *all {
			res, err = st.PurgeAll()
		} else {
			res, err = st.DeleteSet(*device)
			if errors.Is(err, backup.ErrNotFound) {
				return fmt.Errorf("no backup set for device %s", *device)
			}
		}
		if res == nil && err != nil {
			return err
		}
		fmt.Fprintf(out, "purged: %d sets, %d snapshots, %d blobs (%s freed)\n", res.Sets, res.Snapshots, res.Blobs, humanBytes(res.Freed))
		return err
	}
	return nil
}

var errNotExist = iofs.ErrNotExist

func backupStatus(out io.Writer, st *backup.Store, c config.BackupConfig) error {
	sets, err := st.List()
	if err != nil {
		return err
	}
	used, limit := st.Usage()
	fmt.Fprintf(out, "backup dir: %s\nenabled:    %t (audio %t)\nusage:      %s of %s\n", st.Dir(), c.Enabled, c.AllowAudio, humanBytes(used), humanBytes(limit))
	fmt.Fprintf(out, "retention:  newest %d + daily %d days, expire stale sets after %s\n\n", c.KeepSnapshots, c.KeepDaily, staleText(c.ExpireStaleDays))
	if len(sets) == 0 {
		fmt.Fprintln(out, "no backup sets")
		return nil
	}
	now := time.Now()
	for _, set := range sets {
		age := now.Sub(set.LastCommitAt)
		mark := ""
		if (c.ExpireStaleDays > 0 && age > time.Duration(c.ExpireStaleDays)*24*time.Hour) || (c.ExpireStaleDays == 0 && age > 30*24*time.Hour) {
			mark = "  [STALE — no commit for " + fmt.Sprint(int(age.Hours()/24)) + " days; `backup purge --device` removes it]"
		}
		fmt.Fprintf(out, "device %s  %q  snapshots=%d  last=%s (%s ago)%s\n", set.DeviceID, set.DeviceName, len(set.Snapshots), set.LastCommitAt.Local().Format("2006-01-02 15:04"), age.Round(time.Minute), mark)
		for _, si := range set.Snapshots {
			fmt.Fprintf(out, "  %s  recordings=%d tombstones=%d audio=%d size=%s app=%s\n", si.ID, si.Recordings, si.Tombstones, si.Audio, humanBytes(si.Bytes), si.AppVersion)
		}
	}
	return nil
}

func staleText(days int) string {
	if days <= 0 {
		return "never"
	}
	return fmt.Sprintf("%d days", days)
}

func humanBytes(n int64) string {
	const unit = 1024
	if n < unit {
		return fmt.Sprintf("%d B", n)
	}
	div, exp := int64(unit), 0
	for m := n / unit; m >= unit; m /= unit {
		div *= unit
		exp++
	}
	return fmt.Sprintf("%.1f %ciB", float64(n)/float64(div), "KMGTPE"[exp])
}
