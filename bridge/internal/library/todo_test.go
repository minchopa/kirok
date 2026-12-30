package library

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"testing"
)

var (
	todoA = strings.Repeat("a", 64)
	todoB = strings.Repeat("b", 64)
	todoC = strings.Repeat("c", 64)
	// A to-do of a summary that is not the main one.
	todoD = strings.Repeat("d", 64)
)

// putTodos sends a document with the given to-dos, "id" to done.
func putTodos(t *testing.T, s *Store, main map[string]bool) {
	t.Helper()
	list := func(m map[string]bool) []map[string]any {
		out := []map[string]any{}
		for _, id := range []string{todoA, todoB, todoC, todoD} {
			if done, ok := m[id]; ok {
				out = append(out, map[string]any{"id": id, "text": id[:1], "done": done, "owner": "가"})
			}
		}
		return out
	}
	b, _ := json.Marshal(map[string]any{"v": 1, "uid": uid, "title": "t", "note": "", "tags": []string{}, "base": map[string]string{"title": "t"},
		"summaries": []any{
			map[string]any{"key": "m", "primary": true, "summary": "s", "todos": list(main), "kept": 1},
			map[string]any{"key": "o", "primary": false, "summary": "s", "todos": list(map[string]bool{todoD: false})},
		}})
	if err := s.PutDoc(dev, uid, hashOf(b), b); err != nil {
		t.Fatal(err)
	}
}

// done reads the checks of the shown document.
func done(t *testing.T, v *View) map[string]bool {
	t.Helper()
	var sums []struct {
		Kept  int `json:"kept"`
		Todos []struct {
			ID    string `json:"id"`
			Done  bool   `json:"done"`
			Owner string `json:"owner"`
		} `json:"todos"`
	}
	if err := json.Unmarshal(v.Doc["summaries"], &sums); err != nil {
		t.Fatal(err)
	}
	if sums[0].Kept != 1 {
		t.Error("an unknown field of the summary is lost")
	}
	out := map[string]bool{}
	for _, s := range sums {
		for _, td := range s.Todos {
			if td.Owner != "가" {
				t.Errorf("the to-do lost a field: %+v", td)
			}
			out[td.ID] = td.Done
		}
	}
	return out
}

func listItem(t *testing.T, s *Store) (todoDone, pending string) {
	t.Helper()
	items, err := s.Items(context.Background(), dev, "")
	if err != nil || len(items) != 1 {
		t.Fatal(items, err)
	}
	return string(items[0]["todo_done"]), string(items[0]["pending"])
}

func TestTodoCheck(t *testing.T) {
	s := newStore(t)
	putTodos(t, s, map[string]bool{todoA: false, todoB: true})
	v := patch(t, s, `{"todos":{"`+todoA+`":true}}`)
	first := v.Edit
	if got := done(t, v); !got[todoA] || !got[todoB] || got[todoD] {
		t.Fatalf("%v", got)
	}
	if first.Base["todo:"+todoA] != "0" || len(first.Set.Todos) != 1 {
		t.Fatalf("%+v", first)
	}
	if n, p := listItem(t, s); n != "2" || p != `["todos"]` {
		t.Errorf("list: %s %s", n, p)
	}
	// A second check, of a to-do of another summary, joins the first. The list counts only the main one.
	v = patch(t, s, `{"todos":{"`+todoD+`":true,"`+todoB+`":false}}`)
	if got := done(t, v); !got[todoA] || got[todoB] || !got[todoD] {
		t.Fatalf("%v", got)
	}
	e := v.Edit
	if e.Base["todo:"+todoB] != "1" || e.Base["todo:"+todoD] != "0" || e.ID != first.ID {
		t.Fatalf("%+v", e)
	}
	// The same value again changes nothing.
	if again := patch(t, s, `{"todos":{"`+todoB+`":false}}`); again.Rev != v.Rev {
		t.Error("an unchanged check counted as a change")
	}
	// The edit the phone gets holds the checks.
	_, edits, err := s.Sync(dev)
	if err != nil || len(edits) != 1 || len(edits[0].Set.Todos) != 3 {
		t.Fatalf("%v %v", edits, err)
	}
	if err := s.Finish(dev, e.ID, Result{Rev: e.Rev, Outcome: "applied"}); err != nil {
		t.Fatal(err)
	}
	v, _ = s.Get(dev, uid)
	if v.Edit != nil || v.Conflict != nil {
		t.Fatalf("%+v %+v", v.Edit, v.Conflict)
	}
	// What is not on the recording cannot be checked, and a later click needs the rev of now.
	for _, set := range []string{`{"todos":{"` + todoC + `":true}}`} {
		p, err := ParseSet([]byte(set))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := s.Patch(dev, uid, v.Rev, p); !errors.Is(err, ErrNotEditable) {
			t.Errorf("unknown to-do: %v", err)
		}
		p.Todos = map[string]bool{todoA: true}
		if _, err := s.Patch(dev, uid, v.Rev-1, p); !errors.Is(err, ErrRev) {
			t.Errorf("old rev: %v", err)
		}
	}
}

// The recording was summarised again while the check waited: the phone refuses
// it, and it lands on no other to-do.
func TestTodoAfterNewSummary(t *testing.T) {
	s := newStore(t)
	putTodos(t, s, map[string]bool{todoA: false, todoB: false})
	e := patch(t, s, `{"title":"새 제목","todos":{"`+todoA+`":true,"`+todoB+`":true}}`).Edit
	putTodos(t, s, map[string]bool{todoB: false, todoC: false})
	v, err := s.Get(dev, uid)
	if err != nil {
		t.Fatal(err)
	}
	if got := done(t, v); !got[todoB] || got[todoC] {
		t.Fatalf("a check moved: %v", got)
	}
	if _, ok := done(t, v)[todoA]; ok {
		t.Fatal("the gone to-do came back")
	}
	if n, _ := listItem(t, s); n != "1" {
		t.Errorf("list counts %s", n)
	}
	if err := s.Finish(dev, e.ID, Result{Rev: e.Rev, Outcome: "rejected", Reason: "할 일 목록이 바뀌었습니다",
		Fields: map[string]string{"title": "applied", "todo:" + todoB: "applied", "todo:" + todoA: "rejected"}}); err != nil {
		t.Fatal(err)
	}
	v, _ = s.Get(dev, uid)
	c := v.Conflict
	if v.Edit != nil || c == nil || c.Set.Title != nil || len(c.Set.Todos) != 1 || !c.Set.Todos[todoA] || c.Reason != "할 일 목록이 바뀌었습니다" {
		t.Fatalf("%+v %+v", v.Edit, c)
	}
	// What was refused is not shown as done.
	if got := done(t, v); got[todoB] {
		t.Errorf("%v", got)
	}
	if v, err = s.Dismiss(dev, uid, v.Rev); err != nil || v.Conflict != nil {
		t.Fatal(v.Conflict, err)
	}
}

// Checking it again answers the conflict.
func TestTodoConflictCheckedAgain(t *testing.T) {
	s := newStore(t)
	putTodos(t, s, map[string]bool{todoA: false, todoB: false})
	e := patch(t, s, `{"todos":{"`+todoA+`":true,"`+todoB+`":true}}`).Edit
	if err := s.Finish(dev, e.ID, Result{Rev: e.Rev, Outcome: "conflict"}); err != nil {
		t.Fatal(err)
	}
	v := patch(t, s, `{"todos":{"`+todoA+`":true}}`)
	if v.Conflict == nil || len(v.Conflict.Set.Todos) != 1 || !v.Conflict.Set.Todos[todoB] {
		t.Fatalf("%+v", v.Conflict)
	}
	// What was kept for one to-do is not changed by the other.
	if len(v.Edit.Set.Todos) != 1 {
		t.Fatalf("%+v", v.Edit)
	}
}

// Unchecked again while the phone applied the check: the phone's value is the
// new base, and the edit on disk is what the phone gets.
func TestTodoDuringSync(t *testing.T) {
	for _, order := range []string{"uncheck before put", "uncheck after put"} {
		s := newStore(t)
		putTodos(t, s, map[string]bool{todoA: false})
		first := patch(t, s, `{"todos":{"`+todoA+`":true}}`).Edit
		if order == "uncheck after put" {
			putTodos(t, s, map[string]bool{todoA: true})
		}
		v := patch(t, s, `{"todos":{"`+todoA+`":false}}`)
		if order == "uncheck before put" {
			putTodos(t, s, map[string]bool{todoA: true})
		}
		if err := s.Finish(dev, first.ID, Result{Rev: first.Rev, Outcome: "applied"}); !errors.Is(err, ErrRev) {
			t.Fatal(order, err)
		}
		_, edits, _ := s.Sync(dev)
		if len(edits) != 1 || edits[0].Base["todo:"+todoA] != "1" || edits[0].Set.Todos[todoA] || v.Edit.Set.Todos[todoA] {
			t.Errorf("%s: %+v", order, edits[0])
		}
		// The first edit, whose checks the history holds, was not written into.
		if !first.Set.Todos[todoA] {
			t.Errorf("%s: the earlier edit changed", order)
		}
		re, _ := New(s.dir)
		if _, again, _ := re.Sync(dev); len(again) != 1 || again[0].Set.Todos[todoA] {
			t.Errorf("%s: after a restart %+v", order, again)
		}
	}
}

func TestParseTodos(t *testing.T) {
	for _, bad := range []string{`{}`, `null`, `[]`, `{"` + todoA + `":null}`, `{"` + todoA + `":1}`, `{"x":true}`, `{"` + strings.Repeat("A", 64) + `":true}`, `{"` + todoA[:32] + `":true}`} {
		if _, err := ParseSet([]byte(`{"todos":` + bad + `}`)); err == nil {
			t.Errorf("%s accepted", bad)
		}
	}
	set, err := ParseSet([]byte(`{"todos":{"` + todoB + `":false,"` + todoA + `":true},"note":"n"}`))
	if err != nil {
		t.Fatal(err)
	}
	if want := []string{"note", "todo:" + todoA, "todo:" + todoB}; !slices.Equal(set.names(), want) {
		t.Errorf("%v", set.names())
	}
	// Copies share the map; writing a field must not change the other.
	other := *set
	other.copyField(&Set{}, "todo:"+todoA)
	other.copyField(&Set{Todos: map[string]bool{todoB: true}}, "todo:"+todoB)
	if !set.Todos[todoA] || set.Todos[todoB] || other.has("todo:"+todoA) || !other.Todos[todoB] {
		t.Errorf("%v %v", set.Todos, other.Todos)
	}
}
