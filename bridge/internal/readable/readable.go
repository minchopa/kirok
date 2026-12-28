// Package readable keeps the .md and .html copies the phone makes in a folder
// the user reads directly. The first phone writes to the folder itself, any
// other one to a subfolder.
//
// The user may change or add files. A manifest records the hash of everything
// the bridge wrote; whatever does not match it belongs to the user and is
// moved to "name (고친 사본).ext" instead of being replaced or deleted.
package readable

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"regexp"
	"slices"
	"strings"
	"sync"
	"unicode"
	"unicode/utf8"

	"github.com/Stopthinkingman/kirok/bridge/internal/safefs"
)

const (
	// MaxFileBytes caps one file.
	MaxFileBytes = 32 << 20
	maxNameBytes = 200
	manifestName = ".kirok-readable.json"
)

// Errors returned by Store methods.
var (
	ErrBadName = errors.New("invalid file name")
	ErrHash    = errors.New("content does not match its sha256")
)

// record is what the bridge knows about one file it wrote. Before a file is
// replaced both hashes are listed, so that a crash in between leaves a file
// that is still recognized. The last one is the newest.
type record []string

type deviceFiles struct {
	Sub   string            `json:"sub"`
	Files map[string]record `json:"files"`
}

type manifest struct {
	V       int                     `json:"v"`
	Devices map[string]*deviceFiles `json:"devices"`
}

// Store is safe for concurrent use within one process.
type Store struct {
	dir     string
	mu      sync.Mutex
	cleaned bool
}

// New checks dir without creating it.
func New(dir string) (*Store, error) {
	if err := safefs.CheckDir(dir); err != nil {
		return nil, err
	}
	return &Store{dir: dir}, nil
}

var reserved = regexp.MustCompile(`(?i)^(con|prn|aux|nul|conin\$|conout\$|com[0-9¹²³]|lpt[0-9¹²³])$`)

// ValidName accepts one plain .md or .html name that every system can store.
func ValidName(name string) bool {
	stem, ok := strings.CutSuffix(name, ".md")
	if !ok {
		stem, ok = strings.CutSuffix(name, ".html")
	}
	if !ok || stem == "" || len(name) > maxNameBytes || !utf8.ValidString(name) {
		return false
	}
	if strings.HasPrefix(stem, ".") || strings.TrimSpace(stem) != stem || strings.HasSuffix(stem, ".") {
		return false
	}
	for _, r := range name {
		if unicode.IsControl(r) || unicode.Is(unicode.Bidi_Control, r) || strings.ContainsRune(`/\:*?"<>|`, r) {
			return false
		}
	}
	first, _, _ := strings.Cut(stem, ".")
	return !reserved.MatchString(strings.TrimSpace(first))
}

func hashOf(b []byte) string { h := sha256.Sum256(b); return hex.EncodeToString(h[:]) }

func loadManifest(root *os.Root) (*manifest, error) {
	m := &manifest{}
	data, _, err := safefs.ReadFile(root, manifestName)
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return nil, err
	}
	// Without a usable manifest every file counts as the user's: nothing is
	// lost, and files that are still the same are taken over again.
	if err != nil || json.Unmarshal(data, m) != nil || m.V != 1 {
		m = &manifest{}
	}
	m.V = 1
	if m.Devices == nil {
		m.Devices = map[string]*deviceFiles{}
	}
	for id, d := range m.Devices {
		if d == nil || (d.Sub != "" && d.Sub != subName(id, 8) && d.Sub != subName(id, 32)) {
			delete(m.Devices, id)
		} else if d.Files == nil {
			d.Files = map[string]record{}
		}
	}
	return m, nil
}

func (m *manifest) save(root *os.Root) error {
	b, err := json.Marshal(m)
	if err != nil {
		return err
	}
	return safefs.WriteFile(root, manifestName, b)
}

func subName(dev string, n int) string { return "device-" + dev[:min(n, len(dev))] }

// device returns the entry of dev, adding one if needed.
func (m *manifest) device(dev string) *deviceFiles {
	if d := m.Devices[dev]; d != nil {
		return d
	}
	used := map[string]bool{}
	for _, d := range m.Devices {
		used[d.Sub] = true
	}
	d := &deviceFiles{Files: map[string]record{}}
	for _, sub := range []string{"", subName(dev, 8), subName(dev, 32)} {
		if !used[sub] {
			d.Sub = sub
			break
		}
	}
	m.Devices[dev] = d
	return d
}

// onDisk returns the hash of a file; "" for a link or a folder of that name.
func onDisk(root *os.Root, rel string) (hash string, exists bool, err error) {
	if _, err := root.Lstat(rel); errors.Is(err, fs.ErrNotExist) {
		return "", false, nil
	} else if err != nil {
		return "", false, err
	}
	data, _, err := safefs.ReadFile(root, rel)
	if errors.Is(err, fs.ErrNotExist) {
		return "", true, nil
	}
	return hashOf(data), true, err
}

// setAside renames what the user made of rel.
func setAside(root *os.Root, rel string) error {
	ext := path.Ext(rel)
	stem := strings.TrimSuffix(rel, ext)
	for i := 1; i < 1000; i++ {
		to := stem + " (고친 사본)" + ext
		if i > 1 {
			to = fmt.Sprintf("%s (고친 사본 %d)%s", stem, i, ext)
		}
		if _, err := root.Lstat(to); errors.Is(err, fs.ErrNotExist) {
			return root.Rename(rel, to)
		} else if err != nil {
			return err
		}
	}
	return errors.New("too many changed copies")
}

// Files returns the hash of each file the bridge wrote and still finds. A
// file the user changed keeps its old hash, so that it is left alone until
// the phone has something new.
func (s *Store) Files(dev string) (map[string]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := map[string]string{}
	root, err := safefs.Open(s.dir, false)
	if errors.Is(err, fs.ErrNotExist) {
		return out, nil
	}
	if err != nil {
		return nil, err
	}
	defer root.Close()
	m, err := loadManifest(root)
	if err != nil {
		return nil, err
	}
	d := m.Devices[dev]
	if d == nil {
		return out, nil
	}
	for name, rec := range d.Files {
		h, exists, err := onDisk(root, path.Join(d.Sub, name))
		if err != nil {
			return nil, err
		}
		if !exists || len(rec) == 0 {
			continue
		}
		if !slices.Contains(rec, h) {
			h = rec[len(rec)-1]
		}
		out[name] = h
	}
	return out, nil
}

// Put writes one file.
func (s *Store) Put(dev, name, sha string, body []byte) error {
	if !ValidName(name) {
		return ErrBadName
	}
	if hashOf(body) != sha {
		return ErrHash
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	root, err := safefs.Open(s.dir, true)
	if err != nil {
		return err
	}
	defer root.Close()
	m, err := loadManifest(root)
	if err != nil {
		return err
	}
	d := m.device(dev)
	if d.Sub != "" {
		if err := safefs.Mkdir(root, d.Sub); err != nil {
			return err
		}
	}
	if !s.cleaned {
		s.cleaned = true
		safefs.CleanTmp(root, ".")
		for _, o := range m.Devices {
			if o.Sub != "" {
				safefs.CleanTmp(root, o.Sub)
			}
		}
	}
	// The same name in other letters is the same file on many systems.
	for old, rec := range d.Files {
		if old != name && strings.EqualFold(old, name) {
			if err := drop(root, path.Join(d.Sub, old), rec); err != nil {
				return err
			}
			delete(d.Files, old)
		}
	}
	rel := path.Join(d.Sub, name)
	h, exists, err := onDisk(root, rel)
	if err != nil {
		return err
	}
	if exists && h == sha {
		d.Files[name] = record{sha}
		return m.save(root)
	}
	rec := record{sha}
	if exists && slices.Contains(d.Files[name], h) {
		rec = record{h, sha}
	} else if exists {
		if err := setAside(root, rel); err != nil {
			return err
		}
	}
	d.Files[name] = rec
	if err := m.save(root); err != nil {
		return err
	}
	return safefs.WriteFile(root, rel, body)
}

// drop deletes a file the bridge wrote, or sets it aside if it was changed.
func drop(root *os.Root, rel string, rec record) error {
	h, exists, err := onDisk(root, rel)
	if err != nil || !exists {
		return err
	}
	if slices.Contains(rec, h) {
		return safefs.Remove(root, rel)
	}
	return setAside(root, rel)
}

// Delete removes one file. A name the bridge did not write is left alone.
func (s *Store) Delete(dev, name string) error {
	if !ValidName(name) {
		return ErrBadName
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	root, err := safefs.Open(s.dir, false)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	defer root.Close()
	m, err := loadManifest(root)
	if err != nil {
		return err
	}
	d := m.Devices[dev]
	if d == nil || d.Files[name] == nil {
		return nil
	}
	if err := drop(root, path.Join(d.Sub, name), d.Files[name]); err != nil {
		return err
	}
	delete(d.Files, name)
	if len(d.Files) == 0 {
		delete(m.Devices, dev)
		if d.Sub != "" {
			_ = root.Remove(d.Sub) // stays if the user keeps something there
		}
	}
	if len(m.Devices) == 0 {
		return safefs.Remove(root, manifestName)
	}
	return m.save(root)
}
