// Package library stores what the web viewer shows: the documents the phone
// sends, and the edits made on the web until the phone has applied them.
//
// Layout below the library folder (folders 0700, files 0600):
//
//	<device>/info.json          phone name, time of the last sync
//	<device>/docs/<uid>.json    header line, then the document as the phone sent it
//	<device>/edits/<uid>.json   header line, then the pending edit and conflict
//	tmp/                        folders being deleted
//
// The header holds the SHA-256 of the rest. A document that does not match
// is left out, so that the phone sends it again. The bridge never changes a
// document; edits are laid over it when it is shown.
//
// Logging rule: counts, sizes and short ids only.
package library

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"log"
	"os"
	"path"
	"regexp"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode"

	"github.com/Stopthinkingman/kirok/bridge/internal/safefs"
)

// MaxDocBytes caps one document.
const MaxDocBytes = 8 << 20

// Errors returned by Store methods.
var (
	ErrBadID       = errors.New("invalid identifier")
	ErrNotFound    = errors.New("not found")
	ErrHash        = errors.New("content does not match its sha256")
	ErrRev         = errors.New("the recording has changed")
	ErrNotEditable = errors.New("this field cannot be edited")
	ErrNotTrashed  = errors.New("the recording is not in the trash")
)

var idRe = regexp.MustCompile(`^[0-9a-f]{32}$`)

// ValidID reports whether s is a device, recording or edit id.
func ValidID(s string) bool { return idRe.MatchString(s) }

// Edit is a change made on the web that the phone has not answered yet.
type Edit struct {
	ID        string            `json:"id"`
	UID       string            `json:"uid"`
	Rev       int64             `json:"rev"`
	CreatedAt string            `json:"created_at"`
	Set       Set               `json:"set"`
	Base      map[string]string `json:"base"`
	Action    string            `json:"action"`
}

// Conflict keeps what the phone did not take: text, or an action it refused.
type Conflict struct {
	Set    Set    `json:"set"`
	Action string `json:"action,omitempty"`
	Reason string `json:"reason,omitempty"`
}

// state is the file in edits/. It stays when nothing is pending, for its rev.
type state struct {
	Edit     *Edit     `json:"edit"`
	Conflict *Conflict `json:"conflict"`
}

// restoredOnPhone is shown on the web. The app gives the same reason.
const restoredOnPhone = "폰에서 되돌린 녹음입니다"

type stamp struct {
	size int64
	mod  time.Time
}

func stampOf(fi fs.FileInfo) stamp { return stamp{fi.Size(), fi.ModTime()} }

type docEntry struct {
	stamp
	bad     bool
	hash    string
	rev     int64
	at      time.Time
	trashed bool
	item    rawDoc
	// todos are the checks the list counts: those of the main summary.
	todos []todo
}

type todo struct {
	ID   string
	Done bool
}

type stateEntry struct {
	stamp
	rev int64
	state
}

// device mirrors one device folder; refresh keeps it in step with the disk.
type device struct {
	docs   map[string]*docEntry
	states map[string]*stateEntry
}

// Store is safe for concurrent use within one process. The folder is only
// created when the first thing is stored.
type Store struct {
	dir string
	now func() time.Time

	mu      sync.Mutex
	devs    map[string]*device
	cleaned bool
}

// New checks dir without creating it.
func New(dir string) (*Store, error) {
	if err := safefs.CheckDir(dir); err != nil {
		return nil, err
	}
	return &Store{dir: dir, now: time.Now, devs: map[string]*device{}}, nil
}

// open opens the folder. Caller holds mu and closes the root.
func (s *Store) open(create bool) (*os.Root, error) {
	root, err := safefs.Open(s.dir, create)
	if err != nil || s.cleaned {
		return root, err
	}
	s.cleaned = true
	if runtime.GOOS != "windows" {
		_ = os.Chmod(s.dir, 0o700)
	}
	_ = root.RemoveAll("tmp") // half-deleted device folders
	entries, _ := fs.ReadDir(root.FS(), ".")
	for _, e := range entries {
		if e.IsDir() && ValidID(e.Name()) {
			for _, d := range []string{".", "docs", "edits"} {
				safefs.CleanTmp(root, path.Join(e.Name(), d))
			}
		}
	}
	return root, nil
}

type header struct {
	Rev    int64  `json:"rev"`
	SHA256 string `json:"sha256"`
}

func hashOf(b []byte) string { h := sha256.Sum256(b); return hex.EncodeToString(h[:]) }

func writeStamped(root *os.Root, rel string, rev int64, body []byte) (stamp, error) {
	head := append(mustJSON(header{rev, hashOf(body)}), '\n')
	if err := safefs.WriteFile(root, rel, head, body); err != nil {
		return stamp{}, err
	}
	fi, err := root.Lstat(rel)
	if err != nil {
		return stamp{}, err
	}
	return stampOf(fi), nil
}

var errDamaged = errors.New("damaged file")

func readStamped(root *os.Root, rel string) (header, []byte, stamp, error) {
	var h header
	data, fi, err := safefs.ReadFile(root, rel)
	if err != nil {
		return h, nil, stamp{}, err
	}
	head, body, ok := bytes.Cut(data, []byte("\n"))
	if !ok || json.Unmarshal(head, &h) != nil || h.SHA256 != hashOf(body) {
		return h, nil, stampOf(fi), errDamaged
	}
	return h, body, stampOf(fi), nil
}

func docPath(dev, uid string) string  { return path.Join(dev, "docs", uid+".json") }
func editPath(dev, uid string) string { return path.Join(dev, "edits", uid+".json") }

// list returns the stamped files of a folder by id.
func list(root *os.Root, rel string) (map[string]fs.FileInfo, error) {
	entries, err := fs.ReadDir(root.FS(), rel)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	out := map[string]fs.FileInfo{}
	for _, e := range entries {
		id, ok := strings.CutSuffix(e.Name(), ".json")
		if !ok || !ValidID(id) || !e.Type().IsRegular() {
			continue
		}
		if fi, err := e.Info(); err == nil {
			out[id] = fi
		}
	}
	return out, err
}

func newDocEntry(p *parsed, st stamp, h header) *docEntry {
	var todos []todo
	for _, t := range p.main().Todos {
		todos = append(todos, todo{t.ID, t.Done})
	}
	return &docEntry{stamp: st, hash: h.SHA256, rev: h.Rev, at: p.at, trashed: p.trashed, item: p.item(), todos: todos}
}

// refresh reads the files that changed since the last call.
func (s *Store) refresh(root *os.Root, dev string) (*device, error) {
	d := s.devs[dev]
	if d == nil {
		d = &device{docs: map[string]*docEntry{}, states: map[string]*stateEntry{}}
		s.devs[dev] = d
	}
	docs, err := list(root, path.Join(dev, "docs"))
	if err != nil {
		return nil, err
	}
	edits, err := list(root, path.Join(dev, "edits"))
	if err != nil {
		return nil, err
	}
	for uid := range d.docs {
		if docs[uid] == nil {
			delete(d.docs, uid)
		}
	}
	for uid := range d.states {
		if edits[uid] == nil {
			delete(d.states, uid)
		}
	}
	for uid, fi := range docs {
		if e := d.docs[uid]; e != nil && e.stamp == stampOf(fi) {
			continue
		}
		h, body, st, err := readStamped(root, docPath(dev, uid))
		var p *parsed
		if err == nil {
			p, err = parseDoc(body, uid)
		}
		if err != nil {
			d.markBad(uid, stampOf(fi), err)
			continue
		}
		d.docs[uid] = newDocEntry(p, st, h)
	}
	for uid, fi := range edits {
		if e := d.states[uid]; e != nil && e.stamp == stampOf(fi) {
			continue
		}
		h, body, st, err := readStamped(root, editPath(dev, uid))
		e := &stateEntry{stamp: st, rev: h.Rev}
		if err == nil {
			err = json.Unmarshal(body, &e.state)
		}
		if err != nil {
			log.Printf("library: edit %s skipped: %s", uid[:8], safefs.Reason(err))
			delete(d.states, uid)
			if errors.Is(err, errDamaged) { // kept aside, never overwritten
				_ = root.Rename(editPath(dev, uid), path.Join(dev, "edits", uid+".damaged"))
			}
			continue
		}
		d.states[uid] = e
	}
	return d, nil
}

func (d *device) markBad(uid string, st stamp, err error) {
	log.Printf("library: doc %s skipped: %s", uid[:8], safefs.Reason(err))
	d.docs[uid] = &docEntry{stamp: st, bad: true}
}

func (d *device) doc(uid string) *docEntry {
	if e := d.docs[uid]; e != nil && !e.bad {
		return e
	}
	return nil
}

func (d *device) state(uid string) state {
	if e := d.states[uid]; e != nil {
		return e.state
	}
	return state{}
}

// rev is the number the web sees; it grows with every change of the
// document or the edit.
func (d *device) rev(uid string) int64 {
	var r int64
	if e := d.docs[uid]; e != nil {
		r = e.rev
	}
	if e := d.states[uid]; e != nil {
		r = max(r, e.rev)
	}
	return r
}

// nextRev starts at the clock, so a recording that was deleted and sent
// again does not repeat numbers.
func (s *Store) nextRev(d *device, uid string) int64 { return max(d.rev(uid)+1, s.now().Unix()) }

func (s *Store) saveState(root *os.Root, dev, uid string, d *device, st state) error {
	if err := errors.Join(safefs.Mkdir(root, dev), safefs.Mkdir(root, path.Join(dev, "edits"))); err != nil {
		return err
	}
	rev := s.nextRev(d, uid)
	sp, err := writeStamped(root, editPath(dev, uid), rev, mustJSON(st))
	if err != nil {
		return err
	}
	d.states[uid] = &stateEntry{stamp: sp, rev: rev, state: st}
	return nil
}

// session opens the folder and brings dev up to date. A missing folder is
// an empty device unless create is set.
func (s *Store) session(dev string, create bool, fn func(*os.Root, *device) error) error {
	if !ValidID(dev) {
		return ErrBadID
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	root, err := s.open(create)
	if errors.Is(err, fs.ErrNotExist) {
		delete(s.devs, dev)
		return ErrNotFound
	}
	if err != nil {
		return err
	}
	defer root.Close()
	d, err := s.refresh(root, dev)
	if err != nil {
		return err
	}
	return fn(root, d)
}

// Sync returns the hash of every document and the pending edits.
func (s *Store) Sync(dev string) (map[string]string, []*Edit, error) {
	docs, edits := map[string]string{}, []*Edit{}
	err := s.session(dev, false, func(_ *os.Root, d *device) error {
		for uid, e := range d.docs {
			if !e.bad {
				docs[uid] = e.hash
			}
		}
		for _, e := range d.states {
			if e.Edit != nil {
				edits = append(edits, e.Edit)
			}
		}
		return nil
	})
	if errors.Is(err, ErrNotFound) {
		err = nil
	}
	slices.SortFunc(edits, func(a, b *Edit) int {
		return strings.Compare(a.CreatedAt+a.ID, b.CreatedAt+b.ID)
	})
	return docs, edits, err
}

// PutDoc stores body, which must hash to sha.
func (s *Store) PutDoc(dev, uid, sha string, body []byte) error {
	if !ValidID(uid) {
		return ErrBadID
	}
	if hashOf(body) != sha {
		return ErrHash
	}
	p, err := parseDoc(body, uid)
	if err != nil {
		return badInput("the body is not a version 1 document with the uid of the address")
	}
	return s.session(dev, true, func(root *os.Root, d *device) error {
		if e := d.doc(uid); e != nil && e.hash == sha {
			return nil
		}
		if err := errors.Join(safefs.Mkdir(root, dev), safefs.Mkdir(root, path.Join(dev, "docs"))); err != nil {
			return err
		}
		// Before the document: if only this is written, nothing is purged.
		if st := d.state(uid); !p.trashed && st.restored(d.doc(uid)) {
			if err := s.saveState(root, dev, uid, d, st); err != nil {
				return err
			}
		}
		h := header{s.nextRev(d, uid), sha}
		sp, err := writeStamped(root, docPath(dev, uid), h.Rev, body)
		if err != nil {
			return err
		}
		d.docs[uid] = newDocEntry(p, sp, h)
		return nil
	})
}

// restored refuses a pending trash or purge when the phone sends as live what
// was in the trash here (old; nil when that cannot be read). The web asked for
// it before it could see that the recording was brought back.
func (st *state) restored(old *docEntry) bool {
	if st.Edit == nil || (st.Edit.Action != ActionTrash && st.Edit.Action != ActionPurge) || (old != nil && !old.trashed) {
		return false
	}
	c := Conflict{}
	if st.Conflict != nil {
		c = *st.Conflict
	}
	c.Action, c.Reason = st.Edit.Action, restoredOnPhone
	st.Conflict = &c
	if len(st.Edit.Set.names()) == 0 {
		st.Edit = nil
		return true
	}
	e := *st.Edit
	e.Action = ""
	e.Rev++ // an answer to the refused action does not count for the rest
	st.Edit = &e
	return true
}

// DeleteDoc removes a document with its edits. The edits go first: if that is
// all that happens, the phone still sees the document and asks again.
func (s *Store) DeleteDoc(dev, uid string) error {
	if !ValidID(uid) {
		return ErrBadID
	}
	err := s.session(dev, false, func(root *os.Root, d *device) error { return d.remove(root, dev, uid) })
	if errors.Is(err, ErrNotFound) {
		return nil
	}
	return err
}

func (d *device) remove(root *os.Root, dev, uid string) error {
	for _, p := range []string{editPath(dev, uid), path.Join(dev, "edits", uid+".damaged"), docPath(dev, uid)} {
		if err := safefs.Remove(root, p); err != nil {
			return err
		}
	}
	delete(d.states, uid)
	delete(d.docs, uid)
	return nil
}

// trashFor is how long the phone keeps a deleted recording.
const trashFor = 30 * 24 * time.Hour

// Expire removes the copies of recordings that have been in the phone's trash
// for trashFor, in case that phone never comes by to do it. The time counts from
// when the copy arrived here, so never earlier than on the phone; a phone that
// still has the recording sends it again. What was typed on the web and has not
// reached the phone, or was refused by it, exists only here: that one stays.
func (s *Store) Expire() {
	devs, err := s.Devices()
	if err != nil {
		log.Printf("library: trash not tidied: %s", safefs.Reason(err))
		return
	}
	for _, di := range devs {
		err := s.session(di.ID, false, func(root *os.Root, d *device) error {
			for uid, doc := range d.docs {
				if st := d.state(uid); doc.bad || !doc.trashed || s.now().Sub(doc.mod) < trashFor || st.Edit != nil || st.Conflict != nil {
					continue
				}
				if err := d.remove(root, di.ID, uid); err != nil {
					return err
				}
			}
			return nil
		})
		if err != nil {
			log.Printf("library: trash not tidied: %s", safefs.Reason(err))
		}
	}
}

// DeleteDevice removes everything of one phone.
func (s *Store) DeleteDevice(dev string) error {
	err := s.session(dev, false, func(root *os.Root, _ *device) error {
		delete(s.devs, dev)
		if _, err := root.Lstat(dev); errors.Is(err, fs.ErrNotExist) {
			return nil
		}
		if err := safefs.Mkdir(root, "tmp"); err != nil {
			return err
		}
		// Gone at once, even if removing the files is interrupted.
		if err := root.Rename(dev, path.Join("tmp", safefs.RandName("del-"))); err != nil {
			return err
		}
		safefs.SyncDir(root, ".")
		return root.RemoveAll("tmp")
	})
	if errors.Is(err, ErrNotFound) {
		return nil
	}
	return err
}

type info struct {
	Name     string `json:"name"`
	SyncedAt string `json:"synced_at"`
}

// SetInfo stores the phone's name and the time of its last sync.
func (s *Store) SetInfo(dev, name, syncedAt string) error {
	if _, err := time.Parse(time.RFC3339, syncedAt); err != nil {
		return badInput("synced_at must be an RFC 3339 time")
	}
	name = strings.TrimSpace(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) {
			return -1
		}
		return r
	}, name))
	if r := []rune(name); len(r) > 100 {
		name = string(r[:100])
	}
	return s.session(dev, true, func(root *os.Root, _ *device) error {
		if err := safefs.Mkdir(root, dev); err != nil {
			return err
		}
		return safefs.WriteFile(root, path.Join(dev, "info.json"), mustJSON(info{name, syncedAt}))
	})
}

// Result is the phone's answer to an edit.
type Result struct {
	Rev     int64             `json:"rev"`
	Outcome string            `json:"outcome"`
	Fields  map[string]string `json:"fields"`
	Reason  string            `json:"reason"`
}

// Finish applies the phone's answer. What it did not take is kept as a
// conflict. An edit that is already gone is fine: the answer was sent twice.
func (s *Store) Finish(dev, id string, r Result) error {
	valid := func(o string) bool { return o == "applied" || o == "conflict" || o == "rejected" }
	if !ValidID(id) {
		return ErrBadID
	}
	if !valid(r.Outcome) {
		return badInput("outcome must be applied, conflict or rejected")
	}
	for _, o := range r.Fields {
		if !valid(o) {
			return badInput("fields must be applied, conflict or rejected")
		}
	}
	err := s.session(dev, false, func(root *os.Root, d *device) error {
		for uid, e := range d.states {
			if e.Edit == nil || e.Edit.ID != id {
				continue
			}
			if e.Edit.Rev != r.Rev {
				return ErrRev
			}
			st := state{Conflict: e.Conflict}
			for _, f := range e.Edit.Set.names() {
				o := r.Fields[f]
				if o == "" {
					o = r.Outcome
				}
				if o != "applied" {
					st.Conflict = st.Conflict.with(&e.Edit.Set, f)
					st.Conflict.Reason = snippet(r.Reason)
				} else {
					st.Conflict = st.Conflict.without(f)
				}
			}
			// An action has no text to keep, but the page has to say that it
			// did not happen.
			if a := e.Edit.Action; a != "" {
				if r.Outcome != "applied" {
					n := Conflict{}
					if st.Conflict != nil {
						n = *st.Conflict
					}
					n.Action, n.Reason = a, snippet(r.Reason)
					st.Conflict = &n
				} else {
					st.Conflict = st.Conflict.withoutAction()
				}
			}
			return s.saveState(root, dev, uid, d, st)
		}
		return nil
	})
	if errors.Is(err, ErrNotFound) {
		return nil
	}
	return err
}

func (c *Conflict) with(src *Set, f string) *Conflict {
	n := Conflict{}
	if c != nil {
		n = *c
	}
	n.Set.copyField(src, f)
	return &n
}

func (c *Conflict) without(f string) *Conflict {
	if c == nil {
		return nil
	}
	n := *c
	n.Set.clear(f)
	return n.orNil()
}

func (c *Conflict) withoutAction() *Conflict {
	if c == nil {
		return nil
	}
	n := *c
	n.Action = ""
	return n.orNil()
}

func (c *Conflict) orNil() *Conflict {
	if len(c.Set.names()) == 0 && c.Action == "" {
		return nil
	}
	return c
}

// DeviceInfo is one phone in the device list.
type DeviceInfo struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	SyncedAt string `json:"synced_at"`
	Count    int    `json:"count"`
	Pending  int    `json:"pending"`
}

// Devices lists the phones, last synced first.
func (s *Store) Devices() ([]DeviceInfo, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []DeviceInfo{}
	root, err := s.open(false)
	if errors.Is(err, fs.ErrNotExist) {
		return out, nil
	}
	if err != nil {
		return nil, err
	}
	defer root.Close()
	entries, err := fs.ReadDir(root.FS(), ".")
	if err != nil {
		return nil, err
	}
	for _, e := range entries {
		if !e.IsDir() || !ValidID(e.Name()) {
			continue
		}
		d, err := s.refresh(root, e.Name())
		if err != nil {
			return nil, err
		}
		di := DeviceInfo{ID: e.Name()}
		var in info
		if b, _, err := safefs.ReadFile(root, path.Join(e.Name(), "info.json")); err == nil && json.Unmarshal(b, &in) == nil {
			di.Name, di.SyncedAt = in.Name, in.SyncedAt
		}
		for uid, doc := range d.docs {
			if doc.bad {
				continue
			}
			edit := d.state(uid).Edit
			if edit != nil {
				di.Pending++
			}
			if !trashedWith(doc.trashed, edit) {
				di.Count++
			}
		}
		out = append(out, di)
	}
	slices.SortStableFunc(out, func(a, b DeviceInfo) int {
		ta, _ := time.Parse(time.RFC3339, a.SyncedAt)
		tb, _ := time.Parse(time.RFC3339, b.SyncedAt)
		return tb.Compare(ta)
	})
	return out, nil
}

func trashedWith(trashed bool, e *Edit) bool {
	if e != nil && e.Action != "" {
		return e.Action != ActionRestore
	}
	return trashed
}

type listed struct {
	uid  string
	at   time.Time
	item rawDoc
	edit *Edit
}

// Items lists the recordings, newest first. With q only those that hold
// every word of it.
func (s *Store) Items(ctx context.Context, dev, q string) ([]map[string]json.RawMessage, error) {
	var rows []listed
	err := s.session(dev, false, func(root *os.Root, d *device) error {
		if _, err := root.Lstat(dev); err != nil {
			return ErrNotFound
		}
		for uid, e := range d.docs {
			if e.bad {
				continue
			}
			st := d.state(uid)
			it := rawDoc{}
			for k, v := range e.item {
				it[k] = v
			}
			pending := []string{}
			if st.Edit != nil {
				pending = st.Edit.Set.pending()
				if len(st.Edit.Set.Todos) > 0 {
					done := 0
					for _, t := range e.todos {
						if checked, has := st.Edit.Set.Todos[t.ID]; (has && checked) || (!has && t.Done) {
							done++
						}
					}
					it["todo_done"] = mustJSON(done)
				}
				if st.Edit.Set.Title != nil {
					it["title"] = mustJSON(st.Edit.Set.Title)
					it["title_auto"] = json.RawMessage("false")
				}
				if st.Edit.Set.Tags != nil {
					it["tags"] = mustJSON(st.Edit.Set.Tags)
				}
				if st.Edit.Set.Summary != nil {
					it["snippet"] = mustJSON(snippet(*st.Edit.Set.Summary))
				}
				if st.Edit.Action != "" {
					pending = append(pending, st.Edit.Action)
				}
			}
			it["trashed"] = mustJSON(trashedWith(e.trashed, st.Edit))
			it["pending"] = mustJSON(pending)
			it["conflict"] = mustJSON(st.Conflict != nil)
			rows = append(rows, listed{uid, e.at, it, st.Edit})
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	slices.SortFunc(rows, func(a, b listed) int {
		if c := b.at.Compare(a.at); c != 0 {
			return c
		}
		return strings.Compare(a.uid, b.uid)
	})
	if terms := strings.Fields(lower(q)); len(terms) > 0 {
		if rows, err = s.filter(ctx, dev, rows, terms); err != nil {
			return nil, err
		}
	}
	out := make([]map[string]json.RawMessage, len(rows))
	for i, r := range rows {
		out[i] = r.item
	}
	return out, nil
}

// filter reads the documents without the lock, so that a search does not
// hold up the phone. Files are replaced whole, so each read is consistent.
func (s *Store) filter(ctx context.Context, dev string, rows []listed, terms []string) ([]listed, error) {
	root, err := safefs.Open(s.dir, false)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	hits := make([]bool, len(rows))
	var next atomic.Int64
	var wg sync.WaitGroup
	for range min(4, runtime.NumCPU()) {
		wg.Go(func() {
			for i := int(next.Add(1)) - 1; i < len(rows) && ctx.Err() == nil; i = int(next.Add(1)) - 1 {
				r := rows[i]
				_, body, _, err := readStamped(root, docPath(dev, r.uid))
				if err != nil {
					continue
				}
				p, err := parseDoc(body, r.uid)
				if err != nil {
					continue
				}
				p.overlay(r.edit)
				if m, ok := p.search(terms); ok {
					r.item["match"] = mustJSON(m)
					hits[i] = true
				}
			}
		})
	}
	wg.Wait()
	var out []listed
	for i, r := range rows {
		if hits[i] {
			out = append(out, r)
		}
	}
	return out, ctx.Err()
}

// View is one recording as the web shows it.
type View struct {
	Doc      map[string]json.RawMessage `json:"doc"`
	Rev      int64                      `json:"rev"`
	Edit     *Edit                      `json:"edit"`
	Conflict *Conflict                  `json:"conflict"`
}

// load reads the document from disk; a damaged one is dropped from the list.
func (s *Store) load(root *os.Root, d *device, dev, uid string) (*parsed, error) {
	if d.doc(uid) == nil {
		return nil, ErrNotFound
	}
	_, body, sp, err := readStamped(root, docPath(dev, uid))
	var p *parsed
	if err == nil {
		p, err = parseDoc(body, uid)
	}
	if errors.Is(err, errDamaged) || errors.Is(err, errBadDoc) {
		d.markBad(uid, sp, err)
		return nil, ErrNotFound
	}
	return p, err
}

func (d *device) view(p *parsed, uid string) *View {
	st := d.state(uid)
	p.overlay(st.Edit)
	return &View{Doc: p.raw, Rev: d.rev(uid), Edit: st.Edit, Conflict: st.Conflict}
}

// Get returns one recording with its pending edit applied.
func (s *Store) Get(dev, uid string) (*View, error) {
	return s.change(dev, uid, -1, nil)
}

// change runs fn on the state of a recording and saves what it returns. With
// ErrRev the current view is returned too. rev -1 skips the check.
func (s *Store) change(dev, uid string, rev int64, fn func(*parsed, state) (state, bool, error)) (v *View, err error) {
	if !ValidID(uid) {
		return nil, ErrBadID
	}
	err = s.session(dev, false, func(root *os.Root, d *device) error {
		p, err := s.load(root, d, dev, uid)
		if err != nil {
			return err
		}
		if rev != -1 && rev != d.rev(uid) {
			v = d.view(p, uid)
			return ErrRev
		}
		if fn != nil {
			st, changed, err := fn(p, d.state(uid))
			if err != nil {
				return err
			}
			if changed {
				if err := s.saveState(root, dev, uid, d, st); err != nil {
					return err
				}
			}
		}
		v = d.view(p, uid)
		return nil
	})
	return v, err
}

// next returns a copy of the pending edit with a higher rev, or a new one.
func (s *Store) next(st state, uid string) *Edit {
	e := Edit{ID: safefs.RandName("")[:24] + safefs.RandName("")[:8], UID: uid, CreatedAt: s.now().UTC().Format(time.RFC3339)}
	base := map[string]string{}
	if st.Edit != nil {
		e = *st.Edit
		for f, b := range e.Base {
			base[f] = b
		}
	}
	e.Base = base
	e.Rev++
	return &e
}

// Patch adds set to the pending edit. The first base of a field stays, also when
// the phone applied an earlier value meanwhile: it knows what this edit has set,
// and here that looks the same as a change of its own.
func (s *Store) Patch(dev, uid string, rev int64, set *Set) (*View, error) {
	return s.change(dev, uid, rev, func(p *parsed, st state) (state, bool, error) {
		e := s.next(st, uid)
		changed := false
		for _, f := range set.names() {
			if p.markOf(f) == "" {
				return st, false, ErrNotEditable
			}
			// Typing it again answers the conflict.
			if st.Conflict != nil && st.Conflict.Set.has(f) {
				st.Conflict, changed = st.Conflict.without(f), true
			}
			pending := e.Set.has(f)
			// A pending field stays even if it is back at the phone's value:
			// the phone may be applying the earlier one right now.
			if (pending && set.sameField(&e.Set, f)) || (!pending && set.sameField(&p.vals, f)) {
				continue
			}
			if !pending {
				e.Base[f] = p.markOf(f)
			}
			e.Set.copyField(set, f)
			changed = true
		}
		if !changed {
			return st, false, nil
		}
		if len(e.Set.names()) == 0 && e.Action == "" {
			st.Edit = nil // only the conflict went away
			return st, true, nil
		}
		st.Edit = e
		return st, true, nil
	})
}

// Act adds trash, restore or purge to the pending edit.
func (s *Store) Act(dev, uid string, rev int64, action string) (*View, error) {
	return s.change(dev, uid, rev, func(p *parsed, st state) (state, bool, error) {
		trashed := trashedWith(p.trashed, st.Edit)
		switch action {
		case ActionTrash:
			if trashed && (st.Edit == nil || st.Edit.Action != ActionPurge) {
				return st, false, nil
			}
		case ActionRestore:
			if !trashed {
				return st, false, nil
			}
		case ActionPurge:
			if !trashed {
				return st, false, ErrNotTrashed
			}
			if st.Edit != nil && st.Edit.Action == ActionPurge {
				return st, false, nil
			}
		default:
			return st, false, badInput("unknown action")
		}
		// Asking again answers what was refused before.
		st.Conflict = st.Conflict.withoutAction()
		e := s.next(st, uid)
		e.Action = action
		st.Edit = e
		return st, true, nil
	})
}

// Dismiss drops the kept text of a conflict.
func (s *Store) Dismiss(dev, uid string, rev int64) (*View, error) {
	return s.change(dev, uid, rev, func(_ *parsed, st state) (state, bool, error) {
		if st.Conflict == nil {
			return st, false, nil
		}
		st.Conflict = nil
		return st, true, nil
	})
}
