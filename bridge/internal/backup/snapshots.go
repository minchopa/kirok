package backup

import (
	"bytes"
	"encoding/json"
	"errors"
	"io/fs"
	"path"
	"sort"
	"strconv"
	"strings"
	"time"
)

// SnapshotInfo summarizes one committed snapshot (kept in set.json).
type SnapshotInfo struct {
	ID          string    `json:"id"`
	CreatedAt   string    `json:"created_at"`
	Recordings  int       `json:"recordings"`
	Tombstones  int       `json:"tombstones"`
	Audio       int       `json:"audio"`
	Bytes       int64     `json:"bytes"`
	AppVersion  string    `json:"app_version"`
	Format      int       `json:"format"`
	CommittedAt time.Time `json:"committed_at"`
}

// SetInfo is one device's snapshot set, newest snapshot first.
type SetInfo struct {
	DeviceID     string         `json:"device_id"`
	DeviceName   string         `json:"device_name"`
	LastSnapshot string         `json:"last_snapshot"`
	LastCommitAt time.Time      `json:"last_commit_at"`
	Snapshots    []SnapshotInfo `json:"snapshots"`
}

// CommitResult reports what a snapshot PUT did.
type CommitResult struct {
	Snapshot   SnapshotInfo
	Replaced   bool
	Pruned     int
	Expired    int
	GCRemoved  int
	GCFreed    int64
	UsageBytes int64
}

// DeleteResult reports what a delete or prune did.
type DeleteResult struct {
	Snapshots int   `json:"deleted_snapshots"`
	Sets      int   `json:"deleted_sets"`
	Blobs     int   `json:"removed_blobs"`
	Freed     int64 `json:"freed_bytes"`
}

type manifest struct {
	Kind            string `json:"kind"`
	Format          int    `json:"format"`
	MinReaderFormat int    `json:"min_reader_format"`
	SnapshotID      string `json:"snapshot_id"`
	CreatedAt       string `json:"created_at"`
	Device          struct {
		ID         string `json:"id"`
		Name       string `json:"name"`
		AppVersion string `json:"app_version"`
	} `json:"device"`
	Units []struct {
		Object    string `json:"object"`
		Tombstone bool   `json:"tombstone"`
		Audio     *struct {
			SHA256 string `json:"sha256"`
		} `json:"audio"`
		Photos []string `json:"photos"`
	} `json:"units"`
	Globals map[string]json.RawMessage `json:"globals"`
}

type refSet struct{ objects, audio map[string]struct{} }

func newRefSet() *refSet {
	return &refSet{objects: map[string]struct{}{}, audio: map[string]struct{}{}}
}

func (r *refSet) merge(o *refSet) {
	if o == nil {
		return
	}
	for h := range o.objects {
		r.objects[h] = struct{}{}
	}
	for h := range o.audio {
		r.audio[h] = struct{}{}
	}
}

func (r *refSet) has(k Kind, h string) bool {
	if r == nil {
		return false
	}
	m := r.objects
	if k == KindAudio {
		m = r.audio
	}
	_, ok := m[h]
	return ok
}

// Known global slots that hold one object hash; ask_threads holds a list.
var globalSingles = map[string]bool{"templates": true, "glossary": true, "collections": true, "sources": true, "ledger": true, "settings": true}

func badManifest(reason string) error { return &ManifestError{Reason: reason} }

// parseManifest validates a manifest and returns every blob it references.
// Every hash inside the body is a client identifier and is pattern-checked
// before anything touches the disk.
func parseManifest(data []byte) (*manifest, *refSet, error) {
	var m manifest
	dec := json.NewDecoder(bytes.NewReader(data))
	if err := dec.Decode(&m); err != nil {
		return nil, nil, badManifest("not a JSON object")
	}
	if dec.More() {
		return nil, nil, badManifest("trailing data")
	}
	if m.Kind != ManifestKind {
		return nil, nil, badManifest("kind must be " + ManifestKind)
	}
	if m.Format < 1 {
		return nil, nil, badManifest("format must be >= 1")
	}
	// The bridge must understand every reference, or GC could delete data.
	if m.MinReaderFormat > Format {
		return nil, nil, ErrUnsupportedFormat
	}
	refs := newRefSet()
	for i, u := range m.Units {
		if !ValidHash(u.Object) {
			return nil, nil, badManifest("units[" + itoa(i) + "].object is not a sha256")
		}
		refs.objects[u.Object] = struct{}{}
		for _, p := range u.Photos {
			if !ValidHash(p) {
				return nil, nil, badManifest("units[" + itoa(i) + "].photos has a non-sha256 entry")
			}
			refs.objects[p] = struct{}{}
		}
		if u.Audio != nil {
			if !ValidHash(u.Audio.SHA256) {
				return nil, nil, badManifest("units[" + itoa(i) + "].audio.sha256 is not a sha256")
			}
			refs.audio[u.Audio.SHA256] = struct{}{}
		}
	}
	for k, raw := range m.Globals {
		switch {
		case globalSingles[k]:
			var v *string
			if err := json.Unmarshal(raw, &v); err != nil {
				return nil, nil, badManifest("globals." + k + " must be a sha256 string")
			}
			if v == nil || *v == "" {
				continue
			}
			if !ValidHash(*v) {
				return nil, nil, badManifest("globals." + k + " is not a sha256")
			}
			refs.objects[*v] = struct{}{}
		case k == "ask_threads":
			var v []string
			if err := json.Unmarshal(raw, &v); err != nil {
				return nil, nil, badManifest("globals.ask_threads must be a list of sha256")
			}
			for _, h := range v {
				if !ValidHash(h) {
					return nil, nil, badManifest("globals.ask_threads has a non-sha256 entry")
				}
				refs.objects[h] = struct{}{}
			}
		default:
			// A newer app may add global slots. Treat any hash-shaped string
			// inside them as a reference so GC never drops it.
			var v any
			if err := json.Unmarshal(raw, &v); err != nil {
				return nil, nil, badManifest("globals." + k + " is not JSON")
			}
			collectHashes(v, refs.objects)
		}
	}
	return &m, refs, nil
}

func collectHashes(v any, into map[string]struct{}) {
	switch t := v.(type) {
	case string:
		if ValidHash(t) {
			into[t] = struct{}{}
		}
	case []any:
		for _, e := range t {
			collectHashes(e, into)
		}
	case map[string]any:
		for _, e := range t {
			collectHashes(e, into)
		}
	}
}

func itoa(i int) string { return strconv.Itoa(i) }

func setDir(dev string) string           { return path.Join("sets", dev) }
func setIndexPath(dev string) string     { return path.Join("sets", dev, "set.json") }
func snapshotsDir(dev string) string     { return path.Join("sets", dev, "snapshots") }
func snapshotPath(dev, id string) string { return path.Join("sets", dev, "snapshots", id+".json") }
func infoFrom(m *manifest, refsBytes int64) SnapshotInfo {
	si := SnapshotInfo{ID: m.SnapshotID, CreatedAt: m.CreatedAt, AppVersion: m.Device.AppVersion, Format: m.Format, Bytes: refsBytes}
	for _, u := range m.Units {
		if u.Tombstone {
			si.Tombstones++
		} else {
			si.Recordings++
		}
		if u.Audio != nil {
			si.Audio++
		}
	}
	return si
}

func sortSnapshots(list []SnapshotInfo) {
	sort.Slice(list, func(i, j int) bool {
		if !list[i].CommittedAt.Equal(list[j].CommittedAt) {
			return list[i].CommittedAt.After(list[j].CommittedAt)
		}
		return list[i].ID > list[j].ID
	})
}

// devicesLocked lists device ids that have a set directory.
// An error must abort GC: a partial view would make referenced blobs look orphaned.
func (s *Store) devicesLocked() ([]string, error) {
	entries, err := fs.ReadDir(s.root.FS(), "sets")
	if err != nil {
		return nil, err
	}
	var out []string
	for _, e := range entries {
		if e.IsDir() && ValidDevice(e.Name()) {
			out = append(out, e.Name())
		}
	}
	return out, nil
}

// snapshotFilesLocked lists snapshot ids on disk for a device.
func (s *Store) snapshotFilesLocked(dev string) (map[string]fs.FileInfo, error) {
	entries, err := fs.ReadDir(s.root.FS(), snapshotsDir(dev))
	if err != nil {
		return nil, err
	}
	out := map[string]fs.FileInfo{}
	for _, e := range entries {
		id, ok := strings.CutSuffix(e.Name(), ".json")
		if !ok || !ValidSnapshot(id) || !e.Type().IsRegular() {
			continue
		}
		info, err := e.Info()
		if err != nil {
			return nil, err
		}
		out[id] = info
	}
	return out, nil
}

func (s *Store) blobsBytes(refs *refSet) int64 {
	var n int64
	for h := range refs.objects {
		n += s.fileSize(blobPath(KindObject, h))
	}
	for h := range refs.audio {
		n += s.fileSize(blobPath(KindAudio, h))
	}
	return n
}

// loadSetLocked reads set.json and rebuilds it from the manifests when it is
// missing, corrupt or out of step with the snapshot files.
func (s *Store) loadSetLocked(dev string) (*SetInfo, error) {
	files, err := s.snapshotFilesLocked(dev)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	if len(files) == 0 {
		return nil, ErrNotFound
	}
	var set SetInfo
	if data, err := s.root.ReadFile(setIndexPath(dev)); err == nil && json.Unmarshal(data, &set) == nil && set.DeviceID == dev && len(set.Snapshots) == len(files) {
		consistent := true
		for _, si := range set.Snapshots {
			if _, ok := files[si.ID]; !ok {
				consistent = false
				break
			}
		}
		if consistent {
			sortSnapshots(set.Snapshots)
			return &set, nil
		}
	}
	// Rebuild: commit time falls back to the manifest's mtime.
	old := set
	set = SetInfo{DeviceID: dev, DeviceName: old.DeviceName}
	prev := map[string]SnapshotInfo{}
	for _, si := range old.Snapshots {
		prev[si.ID] = si
	}
	for id, fi := range files {
		if si, ok := prev[id]; ok {
			set.Snapshots = append(set.Snapshots, si)
			continue
		}
		si := SnapshotInfo{ID: id, CommittedAt: fi.ModTime().UTC()}
		if data, err := s.root.ReadFile(snapshotPath(dev, id)); err == nil {
			if m, refs, err := parseManifest(data); err == nil {
				si = infoFrom(m, s.blobsBytes(refs))
				si.CommittedAt = fi.ModTime().UTC()
				if set.DeviceName == "" {
					set.DeviceName = m.Device.Name
				}
			}
		}
		set.Snapshots = append(set.Snapshots, si)
	}
	sortSnapshots(set.Snapshots)
	set.LastSnapshot = set.Snapshots[0].ID
	set.LastCommitAt = set.Snapshots[0].CommittedAt
	_ = s.writeSetLocked(&set)
	return &set, nil
}

func (s *Store) writeSetLocked(set *SetInfo) error {
	sortSnapshots(set.Snapshots)
	if len(set.Snapshots) > 0 {
		set.LastSnapshot = set.Snapshots[0].ID
		if set.Snapshots[0].CommittedAt.After(set.LastCommitAt) {
			set.LastCommitAt = set.Snapshots[0].CommittedAt
		}
	}
	data, err := json.MarshalIndent(set, "", "  ")
	if err != nil {
		return err
	}
	return s.writeFileAtomic(setIndexPath(set.DeviceID), data)
}

// readRefsLocked returns the references of one stored manifest.
func (s *Store) readRefsLocked(dev, id string) (*refSet, error) {
	data, err := s.root.ReadFile(snapshotPath(dev, id))
	if err != nil {
		return nil, err
	}
	_, refs, err := parseManifest(data)
	return refs, err
}

// Commit stores a snapshot manifest: the commit point of a backup. Every
// referenced blob must already be stored. Retention, stale-set expiry and
// GC run afterwards under the same lock.
func (s *Store) Commit(dev, id string, data []byte, confirmShrink bool) (*CommitResult, error) {
	if !ValidDevice(dev) || !ValidSnapshot(id) {
		return nil, ErrBadID
	}
	if len(data) > MaxSnapshotBytes {
		return nil, ErrTooLarge
	}
	m, refs, err := parseManifest(data)
	if err != nil {
		return nil, err
	}
	if m.SnapshotID != id {
		return nil, badManifest("snapshot_id does not match the URL")
	}
	if m.Device.ID != dev {
		return nil, badManifest("device.id does not match the URL")
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	miss := &MissingError{Objects: []string{}, Audio: []string{}}
	for h := range refs.objects {
		if !s.isRegular(blobPath(KindObject, h)) {
			miss.Objects = append(miss.Objects, h)
		}
	}
	for h := range refs.audio {
		if !s.isRegular(blobPath(KindAudio, h)) {
			miss.Audio = append(miss.Audio, h)
		}
	}
	if len(miss.Objects)+len(miss.Audio) > 0 {
		sort.Strings(miss.Objects)
		sort.Strings(miss.Audio)
		return nil, miss
	}

	set, err := s.loadSetLocked(dev)
	if errors.Is(err, ErrNotFound) {
		set, err = &SetInfo{DeviceID: dev}, nil
	}
	if err != nil {
		return nil, err
	}
	info := infoFrom(m, s.blobsBytes(refs))
	// The shrink guard compares with the snapshot being replaced (it was
	// already accepted, e.g. the text-only first phase of a two-phase
	// commit) or else with the newest other snapshot.
	replaced := false
	var prev *SnapshotInfo
	for i := range set.Snapshots {
		if set.Snapshots[i].ID == id {
			replaced = true
			prev = &set.Snapshots[i]
			break
		}
	}
	if !replaced && len(set.Snapshots) > 0 {
		prev = &set.Snapshots[0] // list is sorted newest first
	}
	if prev != nil && !confirmShrink && prev.Recordings >= shrinkMinPrev && info.Recordings*2 < prev.Recordings {
		return nil, &ShrinkError{Previous: prev.Recordings, Current: info.Recordings}
	}

	release, err := s.reserve(int64(len(data)))
	if err != nil {
		return nil, err
	}
	defer release()
	if err := s.writeFileAtomic(snapshotPath(dev, id), data); err != nil {
		return nil, err
	}
	// Ordering (latest, retention, shrink baseline) follows the first
	// commit of an id; a re-PUT (two-phase audio fill) keeps its place.
	now := s.opt.Now().UTC()
	info.CommittedAt = now
	if replaced {
		info.CommittedAt = prev.CommittedAt
	}
	kept := set.Snapshots[:0]
	for _, si := range set.Snapshots {
		if si.ID != id {
			kept = append(kept, si)
		}
	}
	set.Snapshots = append(kept, info)
	set.DeviceName = m.Device.Name
	set.LastCommitAt = now
	if err := s.writeSetLocked(set); err != nil {
		return nil, err
	}
	res := &CommitResult{Snapshot: info, Replaced: replaced}
	res.Pruned = s.retainLocked(set, id)
	res.Expired = s.expireStaleLocked(dev)
	if n, freed, err := s.gcLocked(nil); err == nil {
		res.GCRemoved, res.GCFreed = n, freed
	} else {
		s.opt.Logf("backup: gc skipped: %v", err)
	}
	res.UsageBytes, _ = s.usageLocked()
	return res, nil
}

func (s *Store) usageLocked() (int64, int64) {
	s.qmu.Lock()
	defer s.qmu.Unlock()
	return s.usage, s.opt.MaxTotalBytes
}

func (s *Store) isRegular(rel string) bool {
	fi, err := s.root.Lstat(rel)
	return err == nil && fi.Mode().IsRegular()
}

// retainLocked keeps the newest KeepSnapshots, the newest snapshot of each
// of the last KeepDaily days, the newest snapshot overall and protect.
// It returns how many manifests it removed.
func (s *Store) retainLocked(set *SetInfo, protect string) int {
	sortSnapshots(set.Snapshots)
	if len(set.Snapshots) <= 1 {
		return 0
	}
	keep := map[string]bool{set.Snapshots[0].ID: true}
	if protect != "" {
		keep[protect] = true
	}
	for i, si := range set.Snapshots {
		if i < s.opt.KeepSnapshots {
			keep[si.ID] = true
		}
	}
	if s.opt.KeepDaily > 0 {
		now := s.opt.Now().Local()
		today := time.Date(now.Year(), now.Month(), now.Day(), 0, 0, 0, 0, time.Local)
		cutoff := today.AddDate(0, 0, -(s.opt.KeepDaily - 1))
		seen := map[time.Time]bool{}
		for _, si := range set.Snapshots {
			t := si.CommittedAt.Local()
			day := time.Date(t.Year(), t.Month(), t.Day(), 0, 0, 0, 0, time.Local)
			if !day.Before(cutoff) && !seen[day] {
				seen[day] = true
				keep[si.ID] = true
			}
		}
	}
	var kept []SnapshotInfo
	removed := 0
	for _, si := range set.Snapshots {
		if keep[si.ID] {
			kept = append(kept, si)
			continue
		}
		if err := s.root.Remove(snapshotPath(set.DeviceID, si.ID)); err == nil || errors.Is(err, fs.ErrNotExist) {
			removed++
			continue
		}
		kept = append(kept, si)
	}
	if removed > 0 {
		set.Snapshots = kept
		_ = s.writeSetLocked(set)
	}
	return removed
}

// expireStaleLocked removes whole sets that have not committed for
// ExpireStaleDays (0 = never). except is the set being committed.
func (s *Store) expireStaleLocked(except string) int {
	if s.opt.ExpireStaleDays <= 0 {
		return 0
	}
	cutoff := s.opt.Now().Add(-time.Duration(s.opt.ExpireStaleDays) * 24 * time.Hour)
	devs, err := s.devicesLocked()
	if err != nil {
		return 0
	}
	n := 0
	for _, dev := range devs {
		if dev == except {
			continue
		}
		set, err := s.loadSetLocked(dev)
		if err != nil {
			continue
		}
		if set.LastCommitAt.IsZero() || !set.LastCommitAt.Before(cutoff) {
			continue
		}
		if s.root.RemoveAll(setDir(dev)) == nil {
			n++
		}
	}
	return n
}

// gcLocked removes blobs no remaining snapshot references. Blobs modified
// within GCGrace survive unless they are listed in immediate (blobs of
// snapshots the user just deleted). It recomputes usage as it walks. A
// manifest that cannot be read aborts GC so nothing referenced is lost.
func (s *Store) gcLocked(immediate *refSet) (removed int, freed int64, err error) {
	live := newRefSet()
	var setsBytes int64
	devs, err := s.devicesLocked()
	if err != nil {
		return 0, 0, errors.New("cannot list backup sets; GC skipped")
	}
	for _, dev := range devs {
		files, err := s.snapshotFilesLocked(dev)
		if errors.Is(err, fs.ErrNotExist) {
			continue // a set dir without snapshots/ references nothing
		}
		if err != nil {
			return 0, 0, errors.New("cannot list a backup set; GC skipped")
		}
		for id := range files {
			refs, err := s.readRefsLocked(dev, id)
			if err != nil {
				return 0, 0, errors.New("a stored manifest is unreadable; remove it with `kirok-bridge backup purge`")
			}
			live.merge(refs)
		}
	}
	_ = fs.WalkDir(s.root.FS(), "sets", func(p string, d fs.DirEntry, err error) error {
		if err == nil && d.Type().IsRegular() {
			if info, err := d.Info(); err == nil {
				setsBytes += info.Size()
			}
		}
		return nil
	})
	cutoff := s.opt.Now().Add(-GCGrace)
	var kept int64
	for _, k := range []Kind{KindObject, KindAudio} {
		_ = fs.WalkDir(s.root.FS(), string(k), func(p string, d fs.DirEntry, err error) error {
			if err != nil || !d.Type().IsRegular() {
				return nil
			}
			name := d.Name()
			if !ValidHash(name) || path.Base(path.Dir(p)) != name[:2] {
				return nil
			}
			info, err := d.Info()
			if err != nil {
				return nil
			}
			if live.has(k, name) || (!immediate.has(k, name) && info.ModTime().After(cutoff)) {
				kept += info.Size()
				return nil
			}
			if s.root.Remove(p) == nil {
				removed++
				freed += info.Size()
			} else {
				kept += info.Size()
			}
			return nil
		})
	}
	s.qmu.Lock()
	s.usage = kept + setsBytes
	s.qmu.Unlock()
	return removed, freed, nil
}

// List returns every device set, most recently committed first.
func (s *Store) List() ([]SetInfo, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []SetInfo{}
	devs, err := s.devicesLocked()
	if err != nil {
		return nil, err
	}
	for _, dev := range devs {
		set, err := s.loadSetLocked(dev)
		if errors.Is(err, ErrNotFound) {
			continue
		}
		if err != nil {
			return nil, err
		}
		out = append(out, *set)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].LastCommitAt.After(out[j].LastCommitAt) })
	return out, nil
}

// ReadSnapshot returns a stored manifest. id may be "latest" (most recently committed).
func (s *Store) ReadSnapshot(dev, id string) ([]byte, SnapshotInfo, error) {
	if !ValidDevice(dev) || (id != "latest" && !ValidSnapshot(id)) {
		return nil, SnapshotInfo{}, ErrBadID
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	set, err := s.loadSetLocked(dev)
	if err != nil {
		return nil, SnapshotInfo{}, err
	}
	if id == "latest" {
		id = set.Snapshots[0].ID
	}
	for _, si := range set.Snapshots {
		if si.ID == id {
			data, err := s.root.ReadFile(snapshotPath(dev, id))
			if errors.Is(err, fs.ErrNotExist) {
				return nil, SnapshotInfo{}, ErrNotFound
			}
			return data, si, err
		}
	}
	return nil, SnapshotInfo{}, ErrNotFound
}

// DeleteSnapshot removes one snapshot at the user's request and immediately
// removes the blobs only it referenced.
func (s *Store) DeleteSnapshot(dev, id string) (*DeleteResult, error) {
	if !ValidDevice(dev) || !ValidSnapshot(id) {
		return nil, ErrBadID
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	set, err := s.loadSetLocked(dev)
	if err != nil {
		return nil, err
	}
	idx := -1
	for i, si := range set.Snapshots {
		if si.ID == id {
			idx = i
		}
	}
	if idx < 0 {
		return nil, ErrNotFound
	}
	gone, _ := s.readRefsLocked(dev, id)
	if err := s.root.Remove(snapshotPath(dev, id)); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return nil, err
	}
	res := &DeleteResult{Snapshots: 1}
	set.Snapshots = append(set.Snapshots[:idx], set.Snapshots[idx+1:]...)
	if len(set.Snapshots) == 0 {
		if err := s.root.RemoveAll(setDir(dev)); err != nil {
			return nil, err
		}
		res.Sets = 1
	} else if err := s.writeSetLocked(set); err != nil {
		return nil, err
	}
	res.Blobs, res.Freed, err = s.gcLocked(gone)
	return res, err
}

// DeleteSet removes a device's whole set (user request; no grace period
// for the blobs it alone referenced).
func (s *Store) DeleteSet(dev string) (*DeleteResult, error) {
	if !ValidDevice(dev) {
		return nil, ErrBadID
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, err := s.root.Lstat(setDir(dev)); errors.Is(err, fs.ErrNotExist) {
		return nil, ErrNotFound
	}
	return s.deleteSetsLocked([]string{dev})
}

// PurgeAll removes every set and the blobs they referenced.
// Unlike a per-device delete it also sweeps uncommitted uploads and tmp/,
// so nothing recorded by any phone is left on disk.
func (s *Store) PurgeAll() (*DeleteResult, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	res := &DeleteResult{}
	devs, _ := s.devicesLocked()
	for _, dev := range devs {
		files, _ := s.snapshotFilesLocked(dev)
		res.Snapshots += len(files)
		res.Sets++
	}
	for _, k := range []Kind{KindObject, KindAudio} {
		_ = fs.WalkDir(s.root.FS(), string(k), func(p string, d fs.DirEntry, err error) error {
			if err == nil && d.Type().IsRegular() {
				res.Blobs++
				if info, err := d.Info(); err == nil {
					res.Freed += info.Size()
				}
			}
			return nil
		})
	}
	var errs []error
	for _, d := range []string{"sets", "objects", "audio", "tmp"} {
		if err := s.root.RemoveAll(d); err != nil {
			errs = append(errs, err)
		}
		if err := s.mkdir(d); err != nil {
			errs = append(errs, err)
		}
	}
	used := s.measureLocked()
	s.qmu.Lock()
	s.usage = used
	s.qmu.Unlock()
	return res, errors.Join(errs...)
}

func (s *Store) deleteSetsLocked(devs []string) (*DeleteResult, error) {
	gone := newRefSet()
	res := &DeleteResult{}
	for _, dev := range devs {
		files, _ := s.snapshotFilesLocked(dev)
		for id := range files {
			refs, _ := s.readRefsLocked(dev, id)
			gone.merge(refs)
			res.Snapshots++
		}
		if err := s.root.RemoveAll(setDir(dev)); err != nil {
			return nil, err
		}
		res.Sets++
	}
	var err error
	res.Blobs, res.Freed, err = s.gcLocked(gone)
	return res, err
}

// Prune applies retention and stale-set expiry to every set, then GC with
// the normal grace period.
func (s *Store) Prune() (*DeleteResult, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	res := &DeleteResult{}
	devs, err := s.devicesLocked()
	if err != nil {
		return nil, err
	}
	for _, dev := range devs {
		set, err := s.loadSetLocked(dev)
		if err != nil {
			continue
		}
		res.Snapshots += s.retainLocked(set, "")
	}
	res.Sets = s.expireStaleLocked("")
	res.Blobs, res.Freed, err = s.gcLocked(nil)
	return res, err
}
