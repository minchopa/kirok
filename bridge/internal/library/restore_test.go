package library

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func putTrashed(t *testing.T, s *Store, trashed bool, note string) {
	t.Helper()
	b, _ := json.Marshal(map[string]any{"v": 1, "uid": uid, "title": "t", "note": note, "tags": []string{},
		"base": map[string]string{"title": "h", "note": "n:" + note, "tags": "g"}, "trashed": trashed})
	if err := s.PutDoc(dev, uid, hashOf(b), b); err != nil {
		t.Fatal(err)
	}
}

func act(t *testing.T, s *Store, action string) *View {
	t.Helper()
	v, err := s.Get(dev, uid)
	if err == nil {
		v, err = s.Act(dev, uid, v.Rev, action)
	}
	if err != nil {
		t.Fatal(action, err)
	}
	return v
}

// The phone asked for the edits, the web purged, and then the phone sends the
// recording that was brought back on it: the purge was not meant for that.
func TestRestoredOnPhoneIsNotPurged(t *testing.T) {
	for _, damaged := range []bool{false, true} {
		s := newStore(t)
		putTrashed(t, s, true, "")
		asked := act(t, s, ActionPurge).Edit
		if damaged {
			_ = os.WriteFile(filepath.Join(s.dir, dev, "docs", uid+".json"), []byte("{"), 0o600)
		}
		putTrashed(t, s, false, "")
		re, _ := New(s.dir)
		for _, st := range []*Store{s, re} {
			if _, edits, err := st.Sync(dev); err != nil || len(edits) != 0 {
				t.Fatalf("damaged %v: still pending: %+v %v", damaged, edits, err)
			}
			v, err := st.Get(dev, uid)
			if err != nil || v.Conflict == nil || v.Conflict.Action != ActionPurge || v.Conflict.Reason != restoredOnPhone || string(v.Doc["trashed"]) != "false" {
				t.Fatalf("damaged %v: %+v %v", damaged, v, err)
			}
		}
		// The answer of a phone that had seen the purge comes later.
		if err := s.Finish(dev, asked.ID, Result{Rev: asked.Rev, Outcome: "rejected", Reason: restoredOnPhone}); err != nil {
			t.Fatal(err)
		}
		// Asked again, now that the web shows it as restored.
		act(t, s, ActionTrash)
		if v := act(t, s, ActionPurge); v.Edit == nil || v.Edit.Action != ActionPurge || v.Conflict != nil {
			t.Fatalf("asked again: %+v", v)
		}
	}
}

// What was typed stays pending, with a new rev, when only the action goes.
func TestRestoredOnPhoneKeepsTheText(t *testing.T) {
	s := newStore(t)
	putTrashed(t, s, true, "")
	patch(t, s, `{"note":"웹 메모"}`)
	rev := act(t, s, ActionPurge).Edit.Rev
	putTrashed(t, s, false, "")
	_, edits, _ := s.Sync(dev)
	if len(edits) != 1 || edits[0].Action != "" || *edits[0].Set.Note != "웹 메모" || edits[0].Rev <= rev {
		t.Fatalf("%+v", edits)
	}
}

// Trash and purge of a recording that never was in the trash of the phone, and
// a purge while the phone sends it as deleted: both stay.
func TestPurgeStaysPending(t *testing.T) {
	s := newStore(t)
	putTrashed(t, s, false, "")
	act(t, s, ActionTrash)
	act(t, s, ActionPurge)
	for _, step := range []struct {
		trashed bool
		note    string
	}{{false, "폰에서 고침"}, {true, "폰에서 고침"}, {true, "또"}} {
		putTrashed(t, s, step.trashed, step.note)
		if _, edits, _ := s.Sync(dev); len(edits) != 1 || edits[0].Action != ActionPurge {
			t.Fatalf("%+v: %+v", step, edits)
		}
	}
}

// The phone's own check looks like an earlier value of the web. The mark must
// stay the one the web saw, or the phone's check would be undone unseen.
func TestOwnCheckOfThePhoneKeepsTheMark(t *testing.T) {
	s := newStore(t)
	putTodos(t, s, map[string]bool{todoA: false})
	patch(t, s, `{"todos":{"`+todoA+`":true}}`)
	patch(t, s, `{"todos":{"`+todoA+`":false}}`)
	putTodos(t, s, map[string]bool{todoA: true})
	if _, edits, _ := s.Sync(dev); len(edits) != 1 || edits[0].Base["todo:"+todoA] != "0" {
		t.Fatalf("%+v", edits)
	}
}

// 30 days in the trash, also when the phone never comes back.
func TestTrashEndsWithoutThePhone(t *testing.T) {
	s := newStore(t)
	other := strings.Repeat("e", 32)
	put(t, s, other, "남음", "")
	putTrashed(t, s, true, "")
	docs := func() int { d, _, _ := s.Sync(dev); return len(d) }
	start := time.Now()
	s.now = func() time.Time { return start.Add(trashFor - time.Minute) }
	if s.Expire(); docs() != 2 {
		t.Fatal("too early")
	}
	// What the phone has not seen yet stays, and so does what it refused.
	s.now = func() time.Time { return start.Add(trashFor + time.Minute) }
	for name, change := range map[string]func(){
		"restore": func() { act(t, s, ActionRestore) },
		"note":    func() { patch(t, s, `{"note":"웹 메모"}`) },
		"purge":   func() { act(t, s, ActionPurge) },
		"conflict": func() {
			v := patch(t, s, `{"note":"다른 메모"}`)
			if err := s.Finish(dev, v.Edit.ID, Result{Rev: v.Edit.Rev, Outcome: "conflict", Fields: map[string]string{"note": "conflict"}}); err != nil {
				t.Fatal(err)
			}
			if v, _ := s.Get(dev, uid); v.Edit != nil || v.Conflict == nil {
				t.Fatalf("%+v", v)
			}
		},
	} {
		if err := s.DeleteDoc(dev, uid); err != nil {
			t.Fatal(err)
		}
		putTrashed(t, s, true, "")
		change()
		if s.Expire(); docs() != 2 {
			t.Fatal(name)
		}
	}
	if err := s.DeleteDoc(dev, uid); err != nil {
		t.Fatal(err)
	}
	putTrashed(t, s, true, "")
	s.Expire()
	if d, edits, _ := s.Sync(dev); len(d) != 1 || d[other] == "" || len(edits) != 0 {
		t.Fatalf("%v %v", d, edits)
	}
	if left, _ := filepath.Glob(filepath.Join(s.dir, dev, "*", uid+"*")); len(left) != 0 {
		t.Fatal(left)
	}
}
