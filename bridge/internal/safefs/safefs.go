// Package safefs holds the few file operations shared by the stores that
// write what the phone sends: everything goes through an os.Root, files are
// replaced atomically, and a symbolic link is never followed.
package safefs

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io/fs"
	"os"
	"path"
	"runtime"
	"strings"
	"time"
)

// TmpPrefix starts the name of every file that is still being written.
const TmpPrefix = ".kirok-tmp-"

// ErrNotDir: the store folder is a symbolic link or not a folder.
var ErrNotDir = errors.New("the folder is a symbolic link or not a folder")

// CheckDir accepts a real folder or one that does not exist yet.
func CheckDir(dir string) error {
	fi, err := os.Lstat(dir)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if !fi.IsDir() {
		return ErrNotDir
	}
	return nil
}

// Open opens dir. A missing one is created (0700) if create is set and is
// fs.ErrNotExist otherwise.
func Open(dir string, create bool) (*os.Root, error) {
	if err := CheckDir(dir); err != nil {
		return nil, err
	}
	if create {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return nil, err
		}
	}
	before, err := os.Lstat(dir)
	if err != nil {
		return nil, err
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return nil, err
	}
	// The folder could have been swapped for a link in between.
	if now, err := root.Stat("."); err != nil || !os.SameFile(before, now) {
		root.Close()
		return nil, ErrNotDir
	}
	return root, nil
}

// Mkdir makes sure rel is a real folder inside root.
func Mkdir(root *os.Root, rel string) error {
	if rel == "." {
		return nil
	}
	if err := root.Mkdir(rel, 0o700); err != nil && !errors.Is(err, fs.ErrExist) {
		return err
	}
	fi, err := root.Lstat(rel)
	if err != nil {
		return err
	}
	if !fi.IsDir() {
		return ErrNotDir
	}
	return nil
}

// RandName returns prefix and 24 random hex digits.
func RandName(prefix string) string {
	var b [12]byte
	_, _ = rand.Read(b[:])
	return prefix + hex.EncodeToString(b[:])
}

// WriteFile replaces rel with parts (0600): temporary file in the same
// folder, fsync, rename, fsync of the folder. After a crash rel holds either
// the old or the new content.
func WriteFile(root *os.Root, rel string, parts ...[]byte) error {
	dir := path.Dir(rel)
	tmp := path.Join(dir, RandName(TmpPrefix))
	f, err := root.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	for _, p := range parts {
		if err == nil {
			_, err = f.Write(p)
		}
	}
	if err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err == nil {
		err = root.Rename(tmp, rel)
	}
	if err != nil {
		_ = root.Remove(tmp)
		return err
	}
	SyncDir(root, dir)
	return nil
}

// Remove deletes rel; a missing file is fine.
func Remove(root *os.Root, rel string) error {
	err := root.Remove(rel)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err == nil {
		SyncDir(root, path.Dir(rel))
	}
	return err
}

// ReadFile reads a regular file. A link or a folder counts as missing.
func ReadFile(root *os.Root, rel string) ([]byte, fs.FileInfo, error) {
	fi, err := root.Lstat(rel)
	if err != nil {
		return nil, nil, err
	}
	if !fi.Mode().IsRegular() {
		return nil, nil, fs.ErrNotExist
	}
	data, err := root.ReadFile(rel)
	return data, fi, err
}

// SyncDir makes a rename or removal durable. Windows cannot sync folders.
func SyncDir(root *os.Root, rel string) {
	if runtime.GOOS == "windows" {
		return
	}
	if d, err := root.Open(rel); err == nil {
		_ = d.Sync()
		d.Close()
	}
}

// CleanTmp removes what an interrupted write left in rel over an hour ago.
func CleanTmp(root *os.Root, rel string) {
	entries, err := fs.ReadDir(root.FS(), rel)
	if err != nil {
		return
	}
	for _, e := range entries {
		if !strings.HasPrefix(e.Name(), TmpPrefix) {
			continue
		}
		if fi, err := e.Info(); err == nil && time.Since(fi.ModTime()) > time.Hour {
			_ = root.RemoveAll(path.Join(rel, e.Name()))
		}
	}
}

// Reason describes err for a log without the path or name it carries.
func Reason(err error) string {
	var pe *fs.PathError
	var le *os.LinkError
	switch {
	case errors.As(err, &pe):
		return pe.Op + ": " + pe.Err.Error()
	case errors.As(err, &le):
		return le.Op + ": " + le.Err.Error()
	}
	return err.Error()
}
