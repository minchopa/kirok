package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/backup"
	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

func TestBackupCLI(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "backups")
	cfgPath := filepath.Join(t.TempDir(), "config.yaml")
	cfg := config.Default()
	cfg.Backup.Dir = dir // disabled: the CLI still manages existing data
	if err := config.Save(cfgPath, cfg); err != nil {
		t.Fatal(err)
	}
	run := func(args ...string) (string, error) {
		var out bytes.Buffer
		err := runBackup(append(args, "--config", cfgPath), &out)
		return out.String(), err
	}
	if out, err := run("status"); err != nil || !strings.Contains(out, "does not exist") {
		t.Fatalf("status (no dir): %v %s", err, out)
	}
	if _, err := os.Stat(dir); !os.IsNotExist(err) {
		t.Fatal("status created the backup dir")
	}

	opt, _ := backup.OptionsFrom(cfg.Backup)
	opt.MinFreeBytes = 0
	st, err := backup.Open(opt)
	if err != nil {
		t.Fatal(err)
	}
	obj := []byte("unit")
	h := sha256.Sum256(obj)
	sha := hex.EncodeToString(h[:])
	if _, err := st.PutBlob(backup.KindObject, sha, int64(len(obj)), bytes.NewReader(obj)); err != nil {
		t.Fatal(err)
	}
	devs := []string{strings.Repeat("1", 32), strings.Repeat("2", 32)}
	for i, d := range devs {
		id := time.Now().UTC().Format("20060102T150405Z") + "-0000000" + string(rune('0'+i))
		m, _ := json.Marshal(map[string]any{"kind": "kirok-backup", "format": 1, "min_reader_format": 1, "snapshot_id": id,
			"device": map[string]any{"id": d, "name": "Phone"}, "units": []any{map[string]any{"object": sha}}})
		if _, err := st.Commit(d, id, m, false); err != nil {
			t.Fatal(err)
		}
	}
	st.Close()

	out, err := run("status")
	if err != nil || !strings.Contains(out, devs[0]) || !strings.Contains(out, devs[1]) || !strings.Contains(out, "recordings=1") {
		t.Fatalf("status: %v\n%s", err, out)
	}
	if out, err = run("prune"); err != nil || !strings.Contains(out, "pruned: 0 snapshots") {
		t.Fatalf("prune: %v %s", err, out)
	}
	for _, bad := range [][]string{{"purge"}, {"purge", "--all", "--device", devs[0]}, {"purge", "--device", "../x"}, {"status", "--all"}, {"nope"}} {
		if _, err := run(bad...); err == nil {
			t.Errorf("%v: expected error", bad)
		}
	}
	if out, err = run("purge", "--device", devs[0]); err != nil || !strings.Contains(out, "purged: 1 sets") {
		t.Fatalf("purge device: %v %s", err, out)
	}
	if _, err := os.Stat(filepath.Join(dir, "objects", sha[:2], sha)); err != nil {
		t.Fatal("object shared with the other device removed")
	}
	if _, err = run("purge", "--device", devs[0]); err == nil {
		t.Fatal("purging a missing set should fail")
	}
	if out, err = run("purge", "--all"); err != nil || !strings.Contains(out, "1 blobs") {
		t.Fatalf("purge all: %v %s", err, out)
	}
	if out, _ = run("status"); !strings.Contains(out, "no backup sets") {
		t.Fatalf("status after purge: %s", out)
	}
}
