package library

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

var (
	dev = strings.Repeat("a1", 16)
	uid = strings.Repeat("1a", 16)
)

func newStore(t *testing.T) *Store {
	t.Helper()
	s, err := New(filepath.Join(t.TempDir(), "library"))
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func put(t *testing.T, s *Store, uid, title, note string) {
	t.Helper()
	b, _ := json.Marshal(map[string]any{"v": 1, "uid": uid, "title": title, "note": note, "tags": []string{},
		"base": map[string]string{"title": "t:" + title, "note": "n:" + note, "tags": "g"}})
	if err := s.PutDoc(dev, uid, hashOf(b), b); err != nil {
		t.Fatal(err)
	}
}

func patch(t *testing.T, s *Store, set string) *View {
	t.Helper()
	v, err := s.Get(dev, uid)
	if err != nil {
		t.Fatal(err)
	}
	p, err := ParseSet([]byte(set))
	if err != nil {
		t.Fatal(err)
	}
	if v, err = s.Patch(dev, uid, v.Rev, p); err != nil {
		t.Fatal(err)
	}
	return v
}

// A damaged document is reported as missing; its edit and the others stay.
// This also covers what a crash can leave behind.
func TestDamageAndRestart(t *testing.T) {
	s := newStore(t)
	other := strings.Repeat("2b", 16)
	put(t, s, uid, "하나", "")
	put(t, s, other, "둘", "")
	patch(t, s, `{"title":"고침"}`)
	file := filepath.Join(s.dir, dev, "docs", uid+".json")
	good, _ := os.ReadFile(file)
	_ = os.WriteFile(filepath.Join(s.dir, dev, "docs", ".kirok-tmp-dead"), good[:20], 0o600)

	for name, bad := range map[string][]byte{"cut": good[:len(good)-5], "empty": {}, "changed": []byte(strings.Replace(string(good), "하나", "하니", 1))} {
		_ = os.WriteFile(file, bad, 0o600)
		re, _ := New(s.dir)
		for _, st := range []*Store{s, re} { // running, and after a restart
			docs, edits, err := st.Sync(dev)
			if err != nil || len(docs) != 1 || docs[other] == "" || len(edits) != 1 || *edits[0].Set.Title != "고침" {
				t.Fatalf("%s: %v %v %v", name, docs, edits, err)
			}
			if _, err := st.Get(dev, uid); !errors.Is(err, ErrNotFound) {
				t.Fatalf("%s: get %v", name, err)
			}
		}
	}
	put(t, s, uid, "하나", "")
	re, _ := New(s.dir)
	if v, err := re.Get(dev, uid); err != nil || string(v.Doc["title"]) != `"고침"` {
		t.Fatalf("after sending again: %v %v", v, err)
	}

	// A damaged edit is set aside, not overwritten and not fatal.
	_ = os.WriteFile(filepath.Join(s.dir, dev, "edits", uid+".json"), []byte("{"), 0o600)
	if _, edits, err := re.Sync(dev); err != nil || len(edits) != 0 {
		t.Fatalf("damaged edit: %v %v", edits, err)
	}
	if _, err := os.Stat(filepath.Join(s.dir, dev, "edits", uid+".damaged")); err != nil {
		t.Error(err)
	}
}

// The user edits again while the phone applies the first edit. The mark stays the
// first one; the phone knows what this edit has set.
func TestEditDuringSync(t *testing.T) {
	for _, order := range []string{"edit before put", "edit after put"} {
		s := newStore(t)
		put(t, s, uid, "처음", "메모")
		first := patch(t, s, `{"title":"가"}`).Edit
		if order == "edit after put" {
			put(t, s, uid, "가", "메모")
		}
		v := patch(t, s, `{"title":"가나","note":"새 메모"}`)
		if order == "edit before put" {
			if v.Edit.Base["title"] != "t:처음" {
				t.Fatalf("the first base must stay: %v", v.Edit)
			}
			put(t, s, uid, "가", "메모")
		}
		if err := s.Finish(dev, first.ID, Result{Rev: first.Rev, Outcome: "applied"}); !errors.Is(err, ErrRev) {
			t.Fatal(err)
		}
		_, edits, _ := s.Sync(dev)
		if len(edits) != 1 || *edits[0].Set.Title != "가나" || edits[0].Base["title"] != "t:처음" || edits[0].Base["note"] != "n:메모" {
			t.Errorf("%s: %+v", order, edits[0])
		}
	}
	// A change made on the phone itself keeps the old base: a real conflict.
	s := newStore(t)
	put(t, s, uid, "처음", "")
	patch(t, s, `{"title":"가"}`)
	patch(t, s, `{"title":"처음"}`)
	put(t, s, uid, "폰에서 고침", "")
	if _, edits, _ := s.Sync(dev); len(edits) != 1 || edits[0].Base["title"] != "t:처음" || edits[0].Rev != 2 {
		t.Errorf("%+v", edits)
	}
}

func TestConflictText(t *testing.T) {
	s := newStore(t)
	put(t, s, uid, "처음", "")
	e := patch(t, s, `{"title":"내 제목","note":"내 메모"}`).Edit
	if err := s.Finish(dev, e.ID, Result{Rev: e.Rev, Outcome: "rejected", Reason: "x"}); err != nil {
		t.Fatal(err)
	}
	v := patch(t, s, `{"title":"내 제목"}`) // apply again
	if v.Conflict == nil || v.Conflict.Set.Title != nil || *v.Conflict.Set.Note != "내 메모" || v.Edit.ID == e.ID {
		t.Errorf("%+v %+v", v.Conflict, v.Edit)
	}
	if v = patch(t, s, `{"note":""}`); v.Conflict != nil {
		t.Errorf("%+v", v.Conflict)
	}
}

// A refused trash, restore or purge has no text to keep, yet the page must hear
// of it.
func TestRefusedAction(t *testing.T) {
	s := newStore(t)
	put(t, s, uid, "처음", "")
	act := func(action string) *View {
		t.Helper()
		v, err := s.Get(dev, uid)
		if err != nil {
			t.Fatal(err)
		}
		v, err = s.Act(dev, uid, v.Rev, action)
		if err != nil {
			t.Fatal(err)
		}
		return v
	}
	answer := func(e *Edit, outcome, reason string) *View {
		t.Helper()
		if err := s.Finish(dev, e.ID, Result{Rev: e.Rev, Outcome: outcome, Reason: reason}); err != nil {
			t.Fatal(err)
		}
		v, err := s.Get(dev, uid)
		if err != nil {
			t.Fatal(err)
		}
		return v
	}
	v := answer(act(ActionTrash).Edit, "rejected", "폰에 없는 녹음입니다")
	if v.Edit != nil || v.Conflict == nil || v.Conflict.Action != ActionTrash || v.Conflict.Reason != "폰에 없는 녹음입니다" || len(v.Conflict.Set.names()) != 0 {
		t.Fatalf("%+v %+v", v.Edit, v.Conflict)
	}
	if string(v.Doc["trashed"]) == "true" {
		t.Error("shown as deleted")
	}
	items, err := s.Items(context.Background(), dev, "")
	if err != nil || string(items[0]["conflict"]) != "true" {
		t.Errorf("list: %v %s", err, items[0]["conflict"])
	}
	// Asked again: the old notice goes; applied: nothing is left.
	again := act(ActionTrash)
	if again.Conflict != nil {
		t.Errorf("while asked again: %+v", again.Conflict)
	}
	if v = answer(again.Edit, "applied", ""); v.Conflict != nil {
		t.Errorf("applied: %+v", v.Conflict)
	}
	// Text kept from before stays when an action is refused and dismissed goes all.
	e := patch(t, s, `{"note":"내 메모"}`).Edit
	answer(e, "rejected", "x")
	v = answer(act(ActionTrash).Edit, "conflict", "y")
	if v.Conflict == nil || v.Conflict.Action != ActionTrash || v.Conflict.Set.Note == nil {
		t.Fatalf("%+v", v.Conflict)
	}
	// Typing the note again answers the text, not the action.
	v = patch(t, s, `{"note":"내 메모"}`)
	if v.Conflict == nil || v.Conflict.Action != ActionTrash || v.Conflict.Set.Note != nil {
		t.Fatalf("after retyping: %+v", v.Conflict)
	}
	if v, err = s.Dismiss(dev, uid, v.Rev); err != nil || v.Conflict != nil {
		t.Errorf("dismiss: %v %+v", err, v.Conflict)
	}
}

// Of many writers with the same rev exactly one wins.
func TestConcurrentPatch(t *testing.T) {
	s := newStore(t)
	put(t, s, uid, "처음", "")
	v, _ := s.Get(dev, uid)
	var wg sync.WaitGroup
	won := make(chan int, 20)
	for i := range 20 {
		wg.Go(func() {
			set, _ := ParseSet([]byte(fmt.Sprintf(`{"title":"제목 %d"}`, i)))
			got, err := s.Patch(dev, uid, v.Rev, set)
			if err == nil {
				won <- i
			} else if !errors.Is(err, ErrRev) || got == nil {
				t.Error(err)
			}
		})
	}
	wg.Wait()
	if len(won) != 1 {
		t.Errorf("%d winners", len(won))
	}
}

func TestSymlinkedDir(t *testing.T) {
	real := t.TempDir()
	link := filepath.Join(t.TempDir(), "l")
	if err := os.Symlink(real, link); err != nil {
		t.Skip(err)
	}
	if _, err := New(link); err == nil {
		t.Error("accepted a symbolic link")
	}
}
