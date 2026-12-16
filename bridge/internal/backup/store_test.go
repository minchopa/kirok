package backup

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

type clock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *clock) Now() time.Time      { c.mu.Lock(); defer c.mu.Unlock(); return c.t }
func (c *clock) Add(d time.Duration) { c.mu.Lock(); c.t = c.t.Add(d); c.mu.Unlock() }
func newClock() *clock               { return &clock{t: time.Date(2026, 12, 16, 12, 0, 0, 0, time.Local)} }
func sum(b []byte) string            { h := sha256.Sum256(b); return hex.EncodeToString(h[:]) }
func dev(n int) string               { return fmt.Sprintf("%032x", n) }
func snap(c *clock, n int) string {
	return c.Now().UTC().Format("20060102T150405Z") + fmt.Sprintf("-%08x", n)
}
func testOpts(t *testing.T, c *clock) Options {
	return Options{
		Dir: filepath.Join(t.TempDir(), "backups"), KeepSnapshots: 10, KeepDaily: 0,
		MaxTotalBytes: 1 << 30, MinFreeBytes: 0, MaxObjectBytes: 1 << 20, MaxAudioBytes: 4 << 20, AllowAudio: true,
		Now: c.Now, FreeBytes: func(string) int64 { return 1 << 40 }, Logf: func(string, ...any) {},
	}
}

func open(t *testing.T, o Options) *Store {
	t.Helper()
	s, err := Open(o)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s
}

func put(t *testing.T, s *Store, k Kind, data []byte) string {
	t.Helper()
	h := sum(data)
	if _, err := s.PutBlob(k, h, int64(len(data)), bytes.NewReader(data)); err != nil {
		t.Fatal(err)
	}
	return h
}

type unitSpec struct {
	obj, audio string
	tomb       bool
}

func manifestJSON(device, id string, units []unitSpec, globals map[string]any) []byte {
	us := []map[string]any{}
	for i, u := range units {
		m := map[string]any{"key": fmt.Sprintf("k%d", i), "object": u.obj, "bytes": 10, "tombstone": u.tomb, "photos": []string{}}
		if u.audio != "" {
			m["audio"] = map[string]any{"sha256": u.audio, "bytes": 5, "mime": "audio/mp4"}
		}
		us = append(us, m)
	}
	if globals == nil {
		globals = map[string]any{}
	}
	b, _ := json.Marshal(map[string]any{
		"kind": "kirok-backup", "format": 1, "min_reader_format": 1, "snapshot_id": id,
		"created_at":  "2026-12-16T09:15:30Z",
		"device":      map[string]any{"id": device, "name": "Secret Phone Name", "app_version": "0.4.0", "app_version_code": 8},
		"room_schema": 4, "includes_audio": false, "units": us, "globals": globals,
	})
	return b
}

// liveUnits makes n distinct stored objects and returns them as live units.
func liveUnits(t *testing.T, s *Store, tag string, n int) []unitSpec {
	out := make([]unitSpec, n)
	for i := range out {
		out[i] = unitSpec{obj: put(t, s, KindObject, []byte(fmt.Sprintf("%s-%d", tag, i)))}
	}
	return out
}

func exists(s *Store, k Kind, h string) bool { return s.isRegular(blobPath(k, h)) }

func TestValidators(t *testing.T) {
	good := strings.Repeat("a", 64)
	for _, bad := range []string{"", "..", "../" + good[3:], strings.ToUpper(good), good[:63], good + "0", strings.Repeat("g", 64), good[:60] + "%2f.", good[:62] + "/a"} {
		if ValidHash(bad) {
			t.Errorf("hash %q accepted", bad)
		}
	}
	for _, bad := range []string{"", strings.Repeat("A", 32), strings.Repeat("a", 31), "../" + strings.Repeat("a", 29)} {
		if ValidDevice(bad) {
			t.Errorf("device %q accepted", bad)
		}
	}
	if !ValidSnapshot("20261216T091530Z-3f9a12cd") {
		t.Error("valid snapshot id rejected")
	}
	for _, bad := range []string{"latest", "20261216T091530Z-3F9A12CD", "20261216T091530Z-3f9a12c", "../20261216T091530Z-3f9a12cd", "20261216T091530Z-3f9a12cd.json"} {
		if ValidSnapshot(bad) {
			t.Errorf("snapshot %q accepted", bad)
		}
	}
}

// G-2 (store level): invalid identifiers never reach the filesystem.
func TestStoreRejectsBadIDs(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	parent := filepath.Dir(s.Dir())
	bad := []string{"../../config.yaml", "..", strings.ToUpper(sum([]byte("x"))), "/etc/passwd", sum([]byte("x"))[:10]}
	for _, b := range bad {
		if _, err := s.PutBlob(KindObject, b, 1, strings.NewReader("x")); !errors.Is(err, ErrBadID) {
			t.Errorf("PutBlob(%q) = %v", b, err)
		}
		if _, _, err := s.OpenBlob(KindAudio, b); !errors.Is(err, ErrBadID) {
			t.Errorf("OpenBlob(%q) = %v", b, err)
		}
		if _, err := s.Commit(b, "20261216T091530Z-3f9a12cd", []byte("{}"), false); !errors.Is(err, ErrBadID) {
			t.Errorf("Commit(%q) = %v", b, err)
		}
		if _, err := s.DeleteSet(b); !errors.Is(err, ErrBadID) {
			t.Errorf("DeleteSet(%q) = %v", b, err)
		}
	}
	entries, _ := os.ReadDir(parent)
	if len(entries) != 1 {
		t.Errorf("files outside the root: %v", entries)
	}
	// A symlink planted inside the root cannot be followed outside it.
	outside := filepath.Join(parent, "outside")
	os.WriteFile(outside, []byte("secret"), 0o600)
	h := sum([]byte("secret"))
	os.MkdirAll(filepath.Join(s.Dir(), "objects", h[:2]), 0o700)
	if err := os.Symlink(outside, filepath.Join(s.Dir(), "objects", h[:2], h)); err != nil {
		t.Skip("symlinks unsupported:", err)
	}
	if _, _, err := s.OpenBlob(KindObject, h); !errors.Is(err, ErrNotFound) {
		t.Errorf("symlinked blob served: %v", err)
	}
	if ok, _ := s.Touch(KindObject, h); ok {
		t.Error("symlinked blob reported as present")
	}
}

// G-3: hash mismatch and truncated bodies leave nothing behind.
func TestPutBlobMismatchAndShort(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	data := []byte("hello backup")
	h := sum(data)
	if _, err := s.PutBlob(KindObject, h, int64(len(data)), strings.NewReader("hello BACKUP")); !errors.Is(err, ErrHashMismatch) {
		t.Fatalf("mismatch: %v", err)
	}
	if _, err := s.PutBlob(KindObject, h, int64(len(data)), bytes.NewReader(data[:5])); !errors.Is(err, ErrIncomplete) {
		t.Fatalf("short: %v", err)
	}
	if _, err := s.PutBlob(KindObject, h, int64(len(data))-1, bytes.NewReader(data)); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("long: %v", err)
	}
	assertEmpty(t, filepath.Join(s.Dir(), "tmp"))
	assertEmpty(t, filepath.Join(s.Dir(), "objects"))
	if u, _ := s.Usage(); u != 0 {
		t.Errorf("usage = %d", u)
	}
}

func assertEmpty(t *testing.T, dir string) {
	t.Helper()
	n := 0
	filepath.WalkDir(dir, func(p string, d fs.DirEntry, err error) error {
		if err == nil && !d.IsDir() {
			n++
			t.Errorf("left behind: %s", p)
		}
		return nil
	})
}

// G-4 (store level): limits are per kind and independent of the 2MB JSON cap.
func TestPutBlobLimits(t *testing.T) {
	c := newClock()
	o := testOpts(t, c)
	o.MaxObjectBytes = 3 << 20
	s := open(t, o)
	big := bytes.Repeat([]byte{7}, 3<<20)
	if _, err := s.PutBlob(KindObject, sum(big), int64(len(big)), bytes.NewReader(big)); err != nil {
		t.Fatalf("3MB object: %v", err)
	}
	over := append(big, 1)
	if _, err := s.PutBlob(KindObject, sum(over), int64(len(over)), bytes.NewReader(over)); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("over limit: %v", err)
	}
	o2 := testOpts(t, c)
	o2.AllowAudio = false
	s2 := open(t, o2)
	if _, err := s2.PutBlob(KindAudio, sum([]byte("a")), 1, strings.NewReader("a")); !errors.Is(err, ErrAudioDisabled) {
		t.Fatalf("audio disabled: %v", err)
	}
}

// G-5: an existing blob is not rewritten, its mtime is refreshed (also by
// Check), and so it survives another device's commit + GC.
func TestExistingBlobTouched(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	data := []byte("shared object")
	h := put(t, s, KindObject, data)
	p := filepath.Join(s.Dir(), "objects", h[:2], h)

	c.Add(48 * time.Hour)
	r := &countingReader{}
	created, err := s.PutBlob(KindObject, h, int64(len(data)), r)
	if err != nil || created || r.n != 0 {
		t.Fatalf("re-put created=%v err=%v read=%d", created, err, r.n)
	}
	fi, _ := os.Stat(p)
	if !fi.ModTime().Equal(c.Now()) {
		t.Errorf("mtime not refreshed by PUT: %v", fi.ModTime())
	}
	got, _ := os.ReadFile(p)
	if !bytes.Equal(got, data) {
		t.Error("content changed")
	}

	// Check refreshes too, and the touched object survives B's commit/GC.
	c.Add(48 * time.Hour)
	missO, missA, err := s.Check([]string{h, sum([]byte("nope"))}, []string{sum([]byte("audio"))})
	if err != nil || len(missO) != 1 || len(missA) != 1 {
		t.Fatalf("check: %v %v %v", missO, missA, err)
	}
	c.Add(time.Hour)
	b := dev(2)
	if _, err := s.Commit(b, snap(c, 1), manifestJSON(b, snap(c, 1), liveUnits(t, s, "b", 1), nil), false); err != nil {
		t.Fatal(err)
	}
	if !exists(s, KindObject, h) {
		t.Fatal("checked object was collected before its owner committed")
	}
	// Without a touch, an unreferenced object older than 24h is collected.
	c.Add(25 * time.Hour)
	if _, err := s.Prune(); err != nil {
		t.Fatal(err)
	}
	if exists(s, KindObject, h) {
		t.Error("stale unreferenced object survived GC")
	}
}

type countingReader struct{ n int }

func (r *countingReader) Read(p []byte) (int, error) {
	r.n += len(p)
	return 0, errors.New("must not read")
}

// G-6: a snapshot that references missing blobs is rejected and not stored.
func TestCommitMissingObjects(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	d := dev(1)
	have := put(t, s, KindObject, []byte("have"))
	missObj, missAudio := sum([]byte("missing")), sum([]byte("missing audio"))
	photo := sum([]byte("photo"))
	id := snap(c, 1)
	m := manifestJSON(d, id, []unitSpec{{obj: have}, {obj: missObj, audio: missAudio}}, map[string]any{"settings": photo, "ask_threads": []string{}})
	_, err := s.Commit(d, id, m, false)
	var me *MissingError
	if !errors.As(err, &me) || len(me.Objects) != 2 || len(me.Audio) != 1 || me.Audio[0] != missAudio {
		t.Fatalf("err = %v (%+v)", err, me)
	}
	if _, err := os.Stat(filepath.Join(s.Dir(), "sets", d)); !os.IsNotExist(err) {
		t.Error("manifest stored despite missing objects")
	}
	// Unknown global slots still count as references.
	m2 := manifestJSON(d, id, []unitSpec{{obj: have}}, map[string]any{"future": map[string]any{"x": []any{photo}}})
	if _, err := s.Commit(d, id, m2, false); !errors.As(err, &me) || len(me.Objects) != 1 {
		t.Fatalf("future global: %v", err)
	}
}

func TestCommitValidatesManifest(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	d := dev(1)
	id := snap(c, 1)
	h := put(t, s, KindObject, []byte("x"))
	cases := map[string][]byte{
		"not json":         []byte("nope"),
		"wrong kind":       bytes.Replace(manifestJSON(d, id, nil, nil), []byte(`"kirok-backup"`), []byte(`"other"`), 1),
		"id mismatch":      manifestJSON(d, snap(c, 2), nil, nil),
		"device mismatch":  manifestJSON(dev(9), id, nil, nil),
		"bad unit hash":    manifestJSON(d, id, []unitSpec{{obj: "../../x"}}, nil),
		"bad audio hash":   manifestJSON(d, id, []unitSpec{{obj: h, audio: strings.ToUpper(h)}}, nil),
		"bad global":       manifestJSON(d, id, nil, map[string]any{"templates": "../x"}),
		"bad ask_threads":  manifestJSON(d, id, nil, map[string]any{"ask_threads": []string{"x"}}),
		"global not str":   manifestJSON(d, id, nil, map[string]any{"ledger": 5}),
		"trailing garbage": append(manifestJSON(d, id, nil, nil), []byte(" {}")...),
	}
	for name, body := range cases {
		var me *ManifestError
		if _, err := s.Commit(d, id, body, false); !errors.As(err, &me) {
			t.Errorf("%s: %v", name, err)
		}
	}
	future := bytes.Replace(manifestJSON(d, id, nil, nil), []byte(`"min_reader_format":1`), []byte(`"min_reader_format":2`), 1)
	if _, err := s.Commit(d, id, future, false); !errors.Is(err, ErrUnsupportedFormat) {
		t.Errorf("future format: %v", err)
	}
}

// G-7: retention drops the oldest manifest; blobs still referenced (by this
// or another device) stay.
func TestRetention(t *testing.T) {
	c := newClock()
	o := testOpts(t, c)
	o.KeepSnapshots = 3
	s := open(t, o)
	a, b := dev(1), dev(2)
	shared := put(t, s, KindObject, []byte("shared"))
	audio := put(t, s, KindAudio, []byte("audio bytes"))
	if _, err := s.Commit(b, snap(c, 99), manifestJSON(b, snap(c, 99), []unitSpec{{obj: shared}}, nil), false); err != nil {
		t.Fatal(err)
	}
	var first, firstOnly string
	var ids []string
	for i := 0; i < 4; i++ {
		c.Add(time.Hour)
		own := put(t, s, KindObject, []byte(fmt.Sprintf("own-%d", i)))
		if i == 0 {
			firstOnly = own
		}
		id := snap(c, i)
		ids = append(ids, id)
		if i == 0 {
			first = id
		}
		res, err := s.Commit(a, id, manifestJSON(a, id, []unitSpec{{obj: shared}, {obj: own, audio: audio}}, nil), false)
		if err != nil {
			t.Fatal(err)
		}
		if i == 3 && res.Pruned != 1 {
			t.Errorf("pruned = %d", res.Pruned)
		}
	}
	if _, err := os.Stat(filepath.Join(s.Dir(), "sets", a, "snapshots", first+".json")); !os.IsNotExist(err) {
		t.Error("oldest manifest kept")
	}
	sets, _ := s.List()
	if len(sets) != 2 || len(sets[0].Snapshots) != 3 || sets[0].Snapshots[0].ID != ids[3] {
		t.Fatalf("list: %+v", sets)
	}
	if !exists(s, KindObject, shared) || !exists(s, KindAudio, audio) {
		t.Error("referenced blob collected")
	}
	// The first snapshot's own object is unreferenced now but inside the grace period.
	if !exists(s, KindObject, firstOnly) {
		t.Error("grace period ignored")
	}
	c.Add(25 * time.Hour)
	s.Prune()
	if exists(s, KindObject, firstOnly) {
		t.Error("unreferenced object not collected after grace")
	}
	if !exists(s, KindObject, shared) {
		t.Error("shared object collected")
	}
}

func TestRetentionKeepDaily(t *testing.T) {
	c := newClock()
	o := testOpts(t, c)
	o.KeepSnapshots = 2
	o.KeepDaily = 3
	s := open(t, o)
	d := dev(1)
	obj := put(t, s, KindObject, []byte("o"))
	for i := 0; i < 5; i++ { // one per day, then two more today
		id := snap(c, i)
		if _, err := s.Commit(d, id, manifestJSON(d, id, []unitSpec{{obj: obj}}, nil), false); err != nil {
			t.Fatal(err)
		}
		c.Add(24 * time.Hour)
	}
	for i := 5; i < 7; i++ {
		c.Add(time.Minute)
		id := snap(c, i)
		if _, err := s.Commit(d, id, manifestJSON(d, id, []unitSpec{{obj: obj}}, nil), false); err != nil {
			t.Fatal(err)
		}
	}
	sets, _ := s.List()
	// Newest 2 (both today) + newest of each of the last 3 days (today, -1, -2).
	if n := len(sets[0].Snapshots); n != 4 {
		t.Fatalf("kept %d: %+v", n, sets[0].Snapshots)
	}
}

// G-8: GC keeps blobs younger than 24h; DELETE removes its blobs at once
// but keeps other devices' uncommitted uploads.
func TestDeleteImmediate(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	a := dev(1)
	own := put(t, s, KindObject, []byte("mine"))
	aud := put(t, s, KindAudio, []byte("my audio"))
	pending := put(t, s, KindObject, []byte("someone else's upload"))
	id := snap(c, 1)
	if _, err := s.Commit(a, id, manifestJSON(a, id, []unitSpec{{obj: own, audio: aud}}, nil), false); err != nil {
		t.Fatal(err)
	}
	res, err := s.DeleteSnapshot(a, id)
	if err != nil || res.Snapshots != 1 || res.Blobs != 2 {
		t.Fatalf("delete: %+v %v", res, err)
	}
	if exists(s, KindObject, own) || exists(s, KindAudio, aud) {
		t.Error("deleted snapshot's blobs remain")
	}
	if !exists(s, KindObject, pending) {
		t.Error("unrelated fresh upload removed")
	}
	if _, err := os.Stat(filepath.Join(s.Dir(), "sets", a)); !os.IsNotExist(err) {
		t.Error("empty set dir remains")
	}
	if _, err := s.DeleteSnapshot(a, id); !errors.Is(err, ErrNotFound) {
		t.Errorf("second delete: %v", err)
	}
	// DeleteSet / PurgeAll.
	b := dev(2)
	shared := put(t, s, KindObject, []byte("shared"))
	for i, d := range []string{a, b} {
		id := snap(c, 10+i)
		if _, err := s.Commit(d, id, manifestJSON(d, id, []unitSpec{{obj: shared}}, nil), false); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := s.DeleteSet(a); err != nil {
		t.Fatal(err)
	}
	if !exists(s, KindObject, shared) {
		t.Error("object still referenced by b removed")
	}
	os.WriteFile(filepath.Join(s.Dir(), "tmp", "up-inflight"), []byte("x"), 0o600)
	if _, err := s.PurgeAll(); err != nil {
		t.Fatal(err)
	}
	if exists(s, KindObject, shared) {
		t.Error("purge --all left referenced object")
	}
	// --all also sweeps uncommitted uploads and tmp/.
	assertEmpty(t, s.Dir())
	if u, _ := s.Usage(); u != 0 {
		t.Errorf("usage after purge = %d", u)
	}
	if _, err := s.PutBlob(KindObject, sum([]byte("again")), 5, strings.NewReader("again")); err != nil {
		t.Errorf("store unusable after purge: %v", err)
	}
	if sets, _ := s.List(); len(sets) != 0 {
		t.Errorf("sets after purge: %+v", sets)
	}
}

// G-9: suspicious shrink needs confirmation.
func TestShrinkGuard(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	d := dev(1)
	units := liveUnits(t, s, "u", 20)
	id1 := snap(c, 1)
	if _, err := s.Commit(d, id1, manifestJSON(d, id1, units, nil), false); err != nil {
		t.Fatal(err)
	}
	c.Add(time.Minute)
	id2 := snap(c, 2)
	small := append([]unitSpec{}, units[:9]...)
	for _, u := range units[9:] { // tombstones do not count as live
		small = append(small, unitSpec{obj: u.obj, tomb: true})
	}
	var se *ShrinkError
	if _, err := s.Commit(d, id2, manifestJSON(d, id2, small, nil), false); !errors.As(err, &se) || se.Previous != 20 || se.Current != 9 {
		t.Fatalf("shrink: %v", err)
	}
	if _, err := s.Commit(d, id2, manifestJSON(d, id2, small, nil), true); err != nil {
		t.Fatalf("confirmed: %v", err)
	}
	// Exactly half is not suspicious.
	c.Add(time.Minute)
	id3 := snap(c, 3)
	if _, err := s.Commit(d, id3, manifestJSON(d, id3, units[:5], nil), false); err != nil {
		t.Fatalf("prev<20: %v", err)
	}
}

// G-10: limits return ErrQuota and keep existing data.
func TestQuota(t *testing.T) {
	c := newClock()
	o := testOpts(t, c)
	o.MaxTotalBytes = 100
	s := open(t, o)
	first := put(t, s, KindObject, bytes.Repeat([]byte{1}, 60))
	big := bytes.Repeat([]byte{2}, 50)
	if _, err := s.PutBlob(KindObject, sum(big), 50, bytes.NewReader(big)); !errors.Is(err, ErrQuota) {
		t.Fatalf("total: %v", err)
	}
	var free int64 = 1000
	o2 := testOpts(t, c)
	o2.MinFreeBytes = 990
	o2.FreeBytes = func(string) int64 { return free }
	s2 := open(t, o2)
	if _, err := s2.PutBlob(KindObject, sum(big), 50, bytes.NewReader(big)); !errors.Is(err, ErrQuota) {
		t.Fatalf("min free: %v", err)
	}
	d := dev(1)
	id := snap(c, 1)
	if _, err := s.Commit(d, id, manifestJSON(d, id, []unitSpec{{obj: first}}, nil), false); !errors.Is(err, ErrQuota) {
		t.Fatalf("manifest over quota: %v", err)
	}
	if !exists(s, KindObject, first) {
		t.Error("existing data changed")
	}
	assertEmpty(t, filepath.Join(s.Dir(), "tmp"))
}

// G-16: re-PUT of the same snapshot id replaces it.
func TestCommitReplace(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	d := dev(1)
	obj := put(t, s, KindObject, []byte("text"))
	id := snap(c, 1)
	if _, err := s.Commit(d, id, manifestJSON(d, id, []unitSpec{{obj: obj}}, nil), false); err != nil {
		t.Fatal(err)
	}
	aud := put(t, s, KindAudio, []byte("audio later"))
	c.Add(time.Minute)
	res, err := s.Commit(d, id, manifestJSON(d, id, []unitSpec{{obj: obj, audio: aud}}, nil), false)
	if err != nil || !res.Replaced {
		t.Fatalf("replace: %+v %v", res, err)
	}
	sets, _ := s.List()
	if len(sets) != 1 || len(sets[0].Snapshots) != 1 || sets[0].Snapshots[0].Audio != 1 {
		t.Fatalf("after replace: %+v", sets)
	}
	data, _, err := s.ReadSnapshot(d, "latest")
	if err != nil || !bytes.Contains(data, []byte(aud)) {
		t.Fatalf("latest: %v", err)
	}
}

// G-17: stale sets expire only when configured, and shared objects survive.
func TestExpireStale(t *testing.T) {
	for _, days := range []int{0, 30} {
		c := newClock()
		o := testOpts(t, c)
		o.ExpireStaleDays = days
		s := open(t, o)
		old, fresh := dev(1), dev(2)
		shared := put(t, s, KindObject, []byte("shared"))
		oldOnly := put(t, s, KindObject, []byte("old only"))
		id := snap(c, 1)
		if _, err := s.Commit(old, id, manifestJSON(old, id, []unitSpec{{obj: shared}, {obj: oldOnly}}, nil), false); err != nil {
			t.Fatal(err)
		}
		c.Add(31 * 24 * time.Hour)
		id2 := snap(c, 2)
		res, err := s.Commit(fresh, id2, manifestJSON(fresh, id2, []unitSpec{{obj: shared}}, nil), false)
		if err != nil {
			t.Fatal(err)
		}
		sets, _ := s.List()
		if days == 0 {
			if len(sets) != 2 || res.Expired != 0 || !exists(s, KindObject, oldOnly) {
				t.Errorf("expire disabled but sets=%d expired=%d", len(sets), res.Expired)
			}
			continue
		}
		if len(sets) != 1 || sets[0].DeviceID != fresh || res.Expired != 1 {
			t.Fatalf("expire: sets=%+v res=%+v", sets, res)
		}
		if !exists(s, KindObject, shared) {
			t.Error("object shared with the live set collected")
		}
		if exists(s, KindObject, oldOnly) {
			t.Error("stale set's own old object kept")
		}
	}
}

// G-11: directories 0700, files 0600, an existing 0755 root is tightened.
func TestPermissions(t *testing.T) {
	if os.Getenv("GOOS") == "windows" || filepath.Separator == '\\' {
		t.Skip("POSIX permissions")
	}
	c := newClock()
	o := testOpts(t, c)
	if err := os.MkdirAll(o.Dir, 0o755); err != nil {
		t.Fatal(err)
	}
	os.Chmod(o.Dir, 0o755)
	var logs []string
	o.Logf = func(f string, a ...any) { logs = append(logs, fmt.Sprintf(f, a...)) }
	s := open(t, o)
	d := dev(1)
	obj := put(t, s, KindObject, []byte("p"))
	aud := put(t, s, KindAudio, []byte("a"))
	id := snap(c, 1)
	if _, err := s.Commit(d, id, manifestJSON(d, id, []unitSpec{{obj: obj, audio: aud}}, nil), false); err != nil {
		t.Fatal(err)
	}
	if len(logs) != 1 || !strings.Contains(logs[0], "tightened") {
		t.Errorf("logs = %v", logs)
	}
	filepath.WalkDir(o.Dir, func(p string, de fs.DirEntry, err error) error {
		fi, _ := os.Lstat(p)
		want := os.FileMode(0o600)
		if de.IsDir() {
			want = 0o700
		}
		if fi.Mode().Perm() != want {
			t.Errorf("%s mode %o, want %o", p, fi.Mode().Perm(), want)
		}
		return nil
	})
}

func TestOpenCleansTmpAndMeasures(t *testing.T) {
	c := newClock()
	o := testOpts(t, c)
	s := open(t, o)
	put(t, s, KindObject, bytes.Repeat([]byte{1}, 100))
	s.Close()
	oldTmp := filepath.Join(o.Dir, "tmp", "up-old")
	newTmp := filepath.Join(o.Dir, "tmp", "up-new")
	os.WriteFile(oldTmp, []byte("x"), 0o600)
	os.WriteFile(newTmp, []byte("x"), 0o600)
	past := c.Now().Add(-2 * time.Hour)
	os.Chtimes(oldTmp, past, past)
	os.Chtimes(newTmp, c.Now(), c.Now())
	s2 := open(t, o)
	if _, err := os.Stat(oldTmp); !os.IsNotExist(err) {
		t.Error("stale tmp kept")
	}
	if _, err := os.Stat(newTmp); err != nil {
		t.Error("recent tmp removed")
	}
	if u, _ := s2.Usage(); u != 100 {
		t.Errorf("usage = %d", u)
	}
}

// Open refuses a root whose tmp/ escapes through a symbolic link, and a
// root that is not writable (the write test runs before backup is advertised).
func TestOpenRefusesUnusableRoot(t *testing.T) {
	if filepath.Separator == '\\' {
		t.Skip("symlinks need privileges on windows")
	}
	c := newClock()
	o := testOpts(t, c)
	os.MkdirAll(o.Dir, 0o700)
	outside := t.TempDir()
	if err := os.Symlink(outside, filepath.Join(o.Dir, "tmp")); err != nil {
		t.Skip(err)
	}
	if _, err := Open(o); err == nil {
		t.Fatal("expected failure for escaping tmp symlink")
	}
	if entries, _ := os.ReadDir(outside); len(entries) != 0 {
		t.Errorf("wrote outside the root: %v", entries)
	}
	o2 := testOpts(t, c)
	os.WriteFile(o2.Dir, []byte("not a dir"), 0o600)
	if _, err := Open(o2); err == nil {
		t.Fatal("expected failure for a file root")
	}
}

func TestConcurrentSameHash(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	data := bytes.Repeat([]byte("abc"), 10000)
	h := sum(data)
	var wg sync.WaitGroup
	var mu sync.Mutex
	created := 0
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			ok, err := s.PutBlob(KindObject, h, int64(len(data)), bytes.NewReader(data))
			if err != nil {
				t.Error(err)
			}
			if ok {
				mu.Lock()
				created++
				mu.Unlock()
			}
		}()
	}
	wg.Wait()
	if created != 1 {
		t.Errorf("created %d times", created)
	}
	if u, _ := s.Usage(); u != int64(len(data)) {
		t.Errorf("usage %d", u)
	}
}

// Re-PUT of an accepted (confirmed) snapshot compares with itself, not with
// the older, larger snapshot, so the two-phase commit needs no new confirm.
func TestShrinkReplaceComparesWithItself(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	d := dev(1)
	units := liveUnits(t, s, "u", 30)
	id1 := snap(c, 1)
	if _, err := s.Commit(d, id1, manifestJSON(d, id1, units, nil), false); err != nil {
		t.Fatal(err)
	}
	c.Add(time.Minute)
	id2 := snap(c, 2)
	if _, err := s.Commit(d, id2, manifestJSON(d, id2, units[:3], nil), true); err != nil {
		t.Fatal(err)
	}
	c.Add(time.Minute)
	aud := put(t, s, KindAudio, []byte("phase two"))
	withAudio := append([]unitSpec{}, units[:3]...)
	withAudio[0].audio = aud
	if _, err := s.Commit(d, id2, manifestJSON(d, id2, withAudio, nil), false); err != nil {
		t.Fatalf("phase two re-PUT: %v", err)
	}
}

// GC fails closed: when the sets directory cannot be listed, referenced
// blobs older than the grace period are kept.
func TestGCFailsClosed(t *testing.T) {
	if os.Geteuid() == 0 || filepath.Separator == '\\' {
		t.Skip("needs POSIX permissions as non-root")
	}
	c := newClock()
	s := open(t, testOpts(t, c))
	d := dev(1)
	obj := put(t, s, KindObject, []byte("keep me"))
	id := snap(c, 1)
	if _, err := s.Commit(d, id, manifestJSON(d, id, []unitSpec{{obj: obj}}, nil), false); err != nil {
		t.Fatal(err)
	}
	c.Add(48 * time.Hour)
	sets := filepath.Join(s.Dir(), "sets")
	os.Chmod(sets, 0o000)
	t.Cleanup(func() { os.Chmod(sets, 0o700) })
	if _, err := s.Prune(); err == nil {
		t.Error("prune should report the unreadable sets dir")
	}
	s.mu.Lock()
	_, _, err := s.gcLocked(nil)
	s.mu.Unlock()
	if err == nil {
		t.Error("gc should abort")
	}
	os.Chmod(sets, 0o700)
	if !exists(s, KindObject, obj) {
		t.Fatal("referenced blob deleted while sets/ was unreadable")
	}
}

// A two-phase re-PUT keeps its place: a newer snapshot stays "latest".
func TestReplaceKeepsCommitOrder(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	d := dev(1)
	obj := put(t, s, KindObject, []byte("o"))
	old, newer := snap(c, 1), snap(c, 2)
	s.Commit(d, old, manifestJSON(d, old, []unitSpec{{obj: obj}}, nil), false)
	c.Add(time.Minute)
	s.Commit(d, newer, manifestJSON(d, newer, []unitSpec{{obj: obj}}, nil), false)
	c.Add(time.Minute)
	if _, err := s.Commit(d, old, manifestJSON(d, old, []unitSpec{{obj: obj}}, nil), false); err != nil {
		t.Fatal(err)
	}
	if _, si, _ := s.ReadSnapshot(d, "latest"); si.ID != newer {
		t.Fatalf("latest = %s, want %s", si.ID, newer)
	}
	sets, _ := s.List()
	if !sets[0].LastCommitAt.Equal(c.Now().UTC()) {
		t.Errorf("last_commit_at not bumped: %v", sets[0].LastCommitAt)
	}
}

// A client read error maps to ErrIncomplete (a disk write error does not).
func TestPutBlobReadErrorIsIncomplete(t *testing.T) {
	c := newClock()
	s := open(t, testOpts(t, c))
	data := []byte("0123456789")
	_, err := s.PutBlob(KindObject, sum(data), 10, io.MultiReader(bytes.NewReader(data[:4]), errReader{}))
	if !errors.Is(err, ErrIncomplete) {
		t.Fatalf("read error: %v", err)
	}
}

type errReader struct{}

func (errReader) Read([]byte) (int, error) { return 0, errors.New("connection reset") }

func TestOpenSymlinkPreservesSink(t *testing.T) {
	real := t.TempDir()
	if err := os.Chmod(real, 0755); err != nil {
		t.Fatal(err)
	}
	before, err := os.Stat(real)
	if err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(t.TempDir(), "alias")
	if err := os.Symlink(real, link); err != nil {
		t.Skip(err)
	}
	for _, opt := range []Options{{Dir: link}, {Dir: filepath.Join(link, "new")}, {Dir: real, MarkdownDir: link}} {
		if s, err := Open(opt); err == nil {
			s.Close()
			t.Errorf("accepted %s", opt.Dir)
		}
	}
	after, err := os.Stat(real)
	if err != nil {
		t.Fatal(err)
	}
	if before.Mode() != after.Mode() {
		t.Errorf("mode changed to %v", after.Mode())
	}
	if entries, err := os.ReadDir(real); err != nil || len(entries) != 0 {
		t.Fatalf("sink contents %v, %v", entries, err)
	}
}
