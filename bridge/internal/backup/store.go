// Package backup stores phone backups (format 1) on the bridge PC.
//
// Layout under the backup root (directories 0700, files 0600):
//
//	objects/ab/<sha256>                       gzip JSON units/globals or JPEG photos
//	audio/ab/<sha256>                         original audio
//	sets/<device_id>/set.json                 index: device name, snapshot summaries
//	sets/<device_id>/snapshots/<id>.json      snapshot manifests (the commit point)
//	tmp/                                      in-progress uploads (same filesystem)
//
// Every client-supplied identifier is matched against a strict pattern
// before it becomes part of a path, and all file operations go through an
// os.Root bound to the backup directory, so neither "..", separators nor
// symbolic links can reach outside it.
//
// Logging rule: counts, bytes and durations only. Never titles, file names
// or device names.
package backup

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"sync"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

// Format is the backup format this bridge reads and writes.
const Format = 1

// ManifestKind is the required "kind" of a snapshot manifest.
const ManifestKind = "kirok-backup"

// MaxSnapshotBytes caps a snapshot manifest.
const MaxSnapshotBytes = 16 << 20

// MaxCheckItems caps each list in one objects/check request.
const MaxCheckItems = 5000

// GCGrace protects unreferenced blobs that may belong to an upload that
// has not been committed yet.
const GCGrace = 24 * time.Hour

// tmpMaxAge is how old an abandoned upload in tmp/ must be before Open removes it.
const tmpMaxAge = time.Hour

// Shrink guard: a snapshot whose live recordings drop below half of the
// previous snapshot (when that had at least shrinkMinPrev) needs confirmation.
const shrinkMinPrev = 20

// Kind selects the blob namespace.
type Kind string

const (
	KindObject Kind = "objects"
	KindAudio  Kind = "audio"
)

var (
	hashRe     = regexp.MustCompile(`^[0-9a-f]{64}$`)
	deviceRe   = regexp.MustCompile(`^[0-9a-f]{32}$`)
	snapshotRe = regexp.MustCompile(`^[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}$`)
)

// ValidHash reports whether s is a lowercase hex SHA-256.
func ValidHash(s string) bool { return hashRe.MatchString(s) }

// ValidDevice reports whether s is a 32-hex device id.
func ValidDevice(s string) bool { return deviceRe.MatchString(s) }

// ValidSnapshot reports whether s is a snapshot id (YYYYMMDDTHHMMSSZ-xxxxxxxx).
func ValidSnapshot(s string) bool { return snapshotRe.MatchString(s) }

// Errors returned by Store methods.
var (
	ErrBadID             = errors.New("invalid identifier")
	ErrNotFound          = errors.New("not found")
	ErrHashMismatch      = errors.New("content does not match its sha256")
	ErrIncomplete        = errors.New("body shorter than Content-Length")
	ErrTooLarge          = errors.New("body too large")
	ErrQuota             = errors.New("backup storage limit reached")
	ErrAudioDisabled     = errors.New("audio backup is disabled")
	ErrUnsupportedFormat = errors.New("unsupported backup format")
)

// MissingError lists blobs a snapshot references that are not stored.
type MissingError struct {
	Objects []string
	Audio   []string
}

func (e *MissingError) Error() string {
	return fmt.Sprintf("snapshot references %d missing objects and %d missing audio", len(e.Objects), len(e.Audio))
}

// ShrinkError reports a suspicious drop in live recordings.
type ShrinkError struct{ Previous, Current int }

func (e *ShrinkError) Error() string {
	return fmt.Sprintf("live recordings dropped from %d to %d; resend with confirm_shrink=1", e.Previous, e.Current)
}

// ManifestError reports an invalid manifest body.
type ManifestError struct{ Reason string }

func (e *ManifestError) Error() string { return "invalid manifest: " + e.Reason }

// Options configures a Store. Sizes are in bytes so tests can use small values.
type Options struct {
	MarkdownDir     string
	Dir             string
	KeepSnapshots   int
	KeepDaily       int
	ExpireStaleDays int
	MaxTotalBytes   int64
	MinFreeBytes    int64
	MaxObjectBytes  int64
	MaxAudioBytes   int64
	AllowAudio      bool

	// Now defaults to time.Now.
	Now func() time.Time
	// FreeBytes returns the free space of the filesystem holding dir, or
	// -1 when unknown (the check is then skipped). Defaults to the platform call.
	FreeBytes func(dir string) int64
	// Logf defaults to log.Printf.
	Logf func(format string, args ...any)
}

// OptionsFrom converts the config section. It does not check Enabled.
func OptionsFrom(c config.BackupConfig) (Options, error) {
	dir, err := c.ResolvedDir()
	if err != nil {
		return Options{}, err
	}
	return Options{
		Dir:             dir,
		KeepSnapshots:   c.KeepSnapshots,
		KeepDaily:       c.KeepDaily,
		ExpireStaleDays: c.ExpireStaleDays,
		MaxTotalBytes:   int64(c.MaxTotalGB) << 30,
		MinFreeBytes:    int64(c.MinFreeGB) << 30,
		MaxObjectBytes:  int64(c.MaxObjectMB) << 20,
		MaxAudioBytes:   int64(c.MaxAudioMB) << 20,
		AllowAudio:      c.AllowAudio,
	}, nil
}

// Store is a backup root. Safe for concurrent use within one process.
type Store struct {
	opt  Options
	root *os.Root

	// mu: Lock for commit, delete, retention, GC and set index access;
	// RLock for blob exists+touch and blob finalize, so GC never removes a
	// blob between "it exists" and the caller relying on it.
	mu sync.RWMutex

	qmu      sync.Mutex
	usage    int64 // blobs + manifests + set indexes on disk
	reserved int64 // bytes of uploads in progress

	hmu   sync.Mutex
	locks map[string]*hashLock
}

type hashLock struct {
	mu   sync.Mutex
	refs int
}

// Open creates (or opens) the backup root, tightens its permissions,
// runs a write test, removes stale temporary files and measures usage.
func Open(opt Options) (*Store, error) {
	if opt.Now == nil {
		opt.Now = time.Now
	}
	if opt.FreeBytes == nil {
		opt.FreeBytes = freeBytes
	}
	if opt.Logf == nil {
		opt.Logf = log.Printf
	}
	if opt.KeepSnapshots < 1 {
		opt.KeepSnapshots = 1
	}
	if opt.Dir == "" || !isAbs(opt.Dir) {
		return nil, errors.New("backup dir must be absolute")
	}
	opt.Dir = filepath.Clean(opt.Dir)
	if err := config.CheckBackupDirs(opt.Dir, opt.MarkdownDir); err != nil {
		return nil, err
	}
	for p := opt.Dir; ; p = filepath.Dir(p) {
		info, err := os.Lstat(p)
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			return nil, err
		}
		if err == nil && info.Mode()&os.ModeSymlink != 0 {
			return nil, fmt.Errorf("backup dir includes symlink %q", p)
		}
		if filepath.Dir(p) == p {
			break
		}
	}
	if err := os.MkdirAll(opt.Dir, 0o700); err != nil {
		return nil, err
	}
	st, err := os.Lstat(opt.Dir)
	if err != nil {
		return nil, err
	}
	if !st.IsDir() {
		return nil, errors.New("backup dir is not a directory")
	}
	// MkdirAll does not tighten an existing directory.
	if runtime.GOOS != "windows" && st.Mode().Perm() != 0o700 {
		if err := os.Chmod(opt.Dir, 0o700); err != nil {
			return nil, err
		}
		opt.Logf("backup: tightened backup directory permissions from %o to 700", st.Mode().Perm())
	}
	root, err := os.OpenRoot(opt.Dir)
	if err != nil {
		return nil, err
	}
	s := &Store{opt: opt, root: root, locks: map[string]*hashLock{}}
	for _, d := range []string{"objects", "audio", "sets", "tmp"} {
		if err := s.mkdir(d); err != nil {
			root.Close()
			return nil, err
		}
	}
	if err := s.writeTest(); err != nil {
		root.Close()
		return nil, fmt.Errorf("backup dir is not writable: %w", err)
	}
	s.cleanTmp()
	s.usage = s.measureLocked()
	return s, nil
}

// Close releases the root handle.
func (s *Store) Close() error { return s.root.Close() }

// Dir returns the backup root path.
func (s *Store) Dir() string { return s.opt.Dir }

// AllowAudio reports whether audio blobs are accepted.
func (s *Store) AllowAudio() bool { return s.opt.AllowAudio }

// Limit returns the size cap for a blob kind.
func (s *Store) Limit(k Kind) int64 {
	if k == KindAudio {
		return s.opt.MaxAudioBytes
	}
	return s.opt.MaxObjectBytes
}

// Usage returns the bytes in use and the configured total limit.
func (s *Store) Usage() (used, limit int64) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	return s.usage, s.opt.MaxTotalBytes
}

func isAbs(p string) bool { return filepath.IsAbs(p) }

// mkdir creates a directory chain inside the root with 0700 and tightens
// an existing one.
func (s *Store) mkdir(rel string) error {
	if err := s.root.MkdirAll(rel, 0o700); err != nil {
		return err
	}
	if runtime.GOOS == "windows" {
		return nil
	}
	fi, err := s.root.Lstat(rel)
	if err != nil {
		return err
	}
	if !fi.IsDir() {
		return fmt.Errorf("%s is not a directory", rel)
	}
	if fi.Mode().Perm() != 0o700 {
		return s.root.Chmod(rel, 0o700)
	}
	return nil
}

func randName(prefix string) string {
	var b [12]byte
	_, _ = rand.Read(b[:])
	return prefix + hex.EncodeToString(b[:])
}

func (s *Store) writeTest() error {
	name := path.Join("tmp", randName(".write-test-"))
	f, err := s.root.OpenFile(name, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	_, werr := f.Write([]byte("ok"))
	serr := f.Sync()
	cerr := f.Close()
	rerr := s.root.Remove(name)
	return errors.Join(werr, serr, cerr, rerr)
}

// cleanTmp removes temporary files older than an hour.
func (s *Store) cleanTmp() {
	entries, err := fs.ReadDir(s.root.FS(), "tmp")
	if err != nil {
		return
	}
	cutoff := s.opt.Now().Add(-tmpMaxAge)
	n := 0
	for _, e := range entries {
		info, err := e.Info()
		if err != nil || !info.Mode().IsRegular() || info.ModTime().After(cutoff) {
			continue
		}
		if s.root.Remove(path.Join("tmp", e.Name())) == nil {
			n++
		}
	}
	if n > 0 {
		s.opt.Logf("backup: removed %d stale temporary files", n)
	}
}

// measureLocked walks the root and sums regular file sizes outside tmp/.
func (s *Store) measureLocked() int64 {
	var total int64
	for _, top := range []string{"objects", "audio", "sets"} {
		_ = fs.WalkDir(s.root.FS(), top, func(p string, d fs.DirEntry, err error) error {
			if err != nil {
				return nil
			}
			if d.Type().IsRegular() {
				if info, err := d.Info(); err == nil {
					total += info.Size()
				}
			}
			return nil
		})
	}
	return total
}

func (s *Store) addUsage(n int64) {
	s.qmu.Lock()
	s.usage += n
	if s.usage < 0 {
		s.usage = 0
	}
	s.qmu.Unlock()
}

// reserve checks the total and free-space limits for n more bytes and
// holds them until release is called.
func (s *Store) reserve(n int64) (release func(), err error) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	if s.opt.MaxTotalBytes > 0 && s.usage+s.reserved+n > s.opt.MaxTotalBytes {
		return nil, ErrQuota
	}
	if free := s.opt.FreeBytes(s.opt.Dir); free >= 0 && free-s.reserved-n < s.opt.MinFreeBytes {
		return nil, ErrQuota
	}
	s.reserved += n
	var once sync.Once
	return func() {
		once.Do(func() {
			s.qmu.Lock()
			s.reserved -= n
			s.qmu.Unlock()
		})
	}, nil
}

func blobPath(k Kind, sha string) string { return path.Join(string(k), sha[:2], sha) }

func checkKind(k Kind) error {
	if k != KindObject && k != KindAudio {
		return ErrBadID
	}
	return nil
}

// touchLocked reports whether a regular blob exists and sets its mtime to
// now so the GC grace period restarts. Caller holds mu (read or write).
func (s *Store) touchLocked(k Kind, sha string) (bool, error) {
	p := blobPath(k, sha)
	fi, err := s.root.Lstat(p)
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if !fi.Mode().IsRegular() {
		return false, nil
	}
	now := s.opt.Now()
	if err := s.root.Chtimes(p, now, now); err != nil {
		return false, err
	}
	return true, nil
}

// Touch reports whether the blob exists and, if so, refreshes its mtime.
func (s *Store) Touch(k Kind, sha string) (bool, error) {
	if checkKind(k) != nil || !ValidHash(sha) {
		return false, ErrBadID
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.touchLocked(k, sha)
}

// Check returns the hashes that are not stored and touches the ones that are.
func (s *Store) Check(objects, audio []string) (missingObjects, missingAudio []string, err error) {
	for _, h := range slices.Concat(objects, audio) {
		if !ValidHash(h) {
			return nil, nil, ErrBadID
		}
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	run := func(k Kind, list []string) ([]string, error) {
		out := []string{}
		seen := map[string]bool{}
		for _, h := range list {
			if seen[h] {
				continue
			}
			seen[h] = true
			ok, err := s.touchLocked(k, h)
			if err != nil {
				return nil, err
			}
			if !ok {
				out = append(out, h)
			}
		}
		return out, nil
	}
	if missingObjects, err = run(KindObject, objects); err != nil {
		return nil, nil, err
	}
	if missingAudio, err = run(KindAudio, audio); err != nil {
		return nil, nil, err
	}
	return missingObjects, missingAudio, nil
}

func (s *Store) lockHash(key string) func() {
	s.hmu.Lock()
	l := s.locks[key]
	if l == nil {
		l = &hashLock{}
		s.locks[key] = l
	}
	l.refs++
	s.hmu.Unlock()
	l.mu.Lock()
	return func() {
		l.mu.Unlock()
		s.hmu.Lock()
		l.refs--
		if l.refs == 0 {
			delete(s.locks, key)
		}
		s.hmu.Unlock()
	}
}

// PutBlob stores exactly size bytes from body under sha. It returns
// created=false (without reading body) when the blob already exists, in
// which case its mtime is refreshed. Uploads of the same hash are serialized.
func (s *Store) PutBlob(k Kind, sha string, size int64, body io.Reader) (created bool, err error) {
	if checkKind(k) != nil || !ValidHash(sha) {
		return false, ErrBadID
	}
	if k == KindAudio && !s.opt.AllowAudio {
		return false, ErrAudioDisabled
	}
	if size < 0 || size > s.Limit(k) {
		return false, ErrTooLarge
	}
	unlock := s.lockHash(string(k) + "/" + sha)
	defer unlock()
	if ok, err := s.Touch(k, sha); err != nil || ok {
		return false, err
	}
	release, err := s.reserve(size)
	if err != nil {
		return false, err
	}
	defer release()

	tmpName := path.Join("tmp", randName("up-"))
	f, err := s.root.OpenFile(tmpName, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return false, err
	}
	keep := false
	defer func() {
		if !keep {
			f.Close()
			_ = s.root.Remove(tmpName)
		}
	}()
	h := sha256.New()
	// Read one byte past size so an over-long body is detected.
	src := &readErr{r: io.LimitReader(body, size+1)}
	n, err := io.Copy(io.MultiWriter(f, h), src)
	if err != nil {
		if src.err == nil {
			return false, err // write side (e.g. disk full): a server error, not the client's
		}
		var mbe *http.MaxBytesError
		if errors.As(src.err, &mbe) {
			return false, ErrTooLarge
		}
		return false, ErrIncomplete
	}
	switch {
	case n < size:
		return false, ErrIncomplete
	case n > size:
		return false, ErrTooLarge
	case hex.EncodeToString(h.Sum(nil)) != sha:
		return false, ErrHashMismatch
	}
	if err := f.Sync(); err != nil {
		return false, err
	}
	if err := f.Close(); err != nil {
		return false, err
	}
	keep = true // closed; the deferred cleanup only removes on failure below
	s.mu.RLock()
	defer s.mu.RUnlock()
	final := blobPath(k, sha)
	if err := s.mkdir(path.Dir(final)); err != nil {
		_ = s.root.Remove(tmpName)
		return false, err
	}
	if err := s.root.Rename(tmpName, final); err != nil {
		_ = s.root.Remove(tmpName)
		return false, err
	}
	now := s.opt.Now()
	_ = s.root.Chtimes(final, now, now) // grace period runs on the store clock
	s.syncDir(path.Dir(final))
	s.addUsage(size)
	return true, nil
}

// readErr remembers the reader's own error so it can be told apart from a
// write error inside io.Copy.
type readErr struct {
	r   io.Reader
	err error
}

func (r *readErr) Read(p []byte) (int, error) {
	n, err := r.r.Read(p)
	if err != nil && err != io.EOF {
		r.err = err
	}
	return n, err
}

// OpenBlob opens a stored blob for reading. The caller closes it.
func (s *Store) OpenBlob(k Kind, sha string) (*os.File, fs.FileInfo, error) {
	if checkKind(k) != nil || !ValidHash(sha) {
		return nil, nil, ErrBadID
	}
	p := blobPath(k, sha)
	fi, err := s.root.Lstat(p)
	if errors.Is(err, fs.ErrNotExist) || (err == nil && !fi.Mode().IsRegular()) {
		return nil, nil, ErrNotFound
	}
	if err != nil {
		return nil, nil, err
	}
	f, err := s.root.Open(p)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil, ErrNotFound
	}
	if err != nil {
		return nil, nil, err
	}
	return f, fi, nil
}

// syncDir fsyncs a directory so a rename is durable. Windows cannot open
// directories for sync; NTFS journals the rename itself.
func (s *Store) syncDir(rel string) {
	if runtime.GOOS == "windows" {
		return
	}
	if d, err := s.root.Open(rel); err == nil {
		_ = d.Sync()
		d.Close()
	}
}

// writeFileAtomic writes data to rel via tmp/ + fsync + rename + dir fsync.
func (s *Store) writeFileAtomic(rel string, data []byte) error {
	tmpName := path.Join("tmp", randName("w-"))
	f, err := s.root.OpenFile(tmpName, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	_, werr := f.Write(data)
	serr := f.Sync()
	cerr := f.Close()
	if err := errors.Join(werr, serr, cerr); err != nil {
		_ = s.root.Remove(tmpName)
		return err
	}
	if err := s.mkdir(path.Dir(rel)); err != nil {
		_ = s.root.Remove(tmpName)
		return err
	}
	if err := s.root.Rename(tmpName, rel); err != nil {
		_ = s.root.Remove(tmpName)
		return err
	}
	s.syncDir(path.Dir(rel))
	return nil
}

func (s *Store) fileSize(rel string) int64 {
	if fi, err := s.root.Lstat(rel); err == nil && fi.Mode().IsRegular() {
		return fi.Size()
	}
	return 0
}
