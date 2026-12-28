package readable

import (
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
)

var (
	devA = strings.Repeat("a1", 16)
	devB = strings.Repeat("b2", 16)
)

func newStore(t *testing.T) *Store {
	t.Helper()
	s, err := New(filepath.Join(t.TempDir(), "Kirok"))
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func put(t *testing.T, s *Store, dev, name, body string) {
	t.Helper()
	if err := s.Put(dev, name, hashOf([]byte(body)), []byte(body)); err != nil {
		t.Fatal(err)
	}
}

func files(t *testing.T, dir string) string {
	t.Helper()
	var out []string
	_ = filepath.Walk(dir, func(p string, fi os.FileInfo, err error) error {
		if err == nil && fi.Mode().IsRegular() && fi.Name() != manifestName {
			b, _ := os.ReadFile(p)
			rel, _ := filepath.Rel(dir, p)
			out = append(out, filepath.ToSlash(rel)+"="+string(b))
		}
		return nil
	})
	sort.Strings(out)
	return strings.Join(out, " ")
}

func want(t *testing.T, s *Store, w string) {
	t.Helper()
	if g := files(t, s.dir); g != w {
		t.Errorf("got  %s\nwant %s", g, w)
	}
}

func TestKeepsWhatTheUserChanged(t *testing.T) {
	s := newStore(t)
	put(t, s, devA, "a.md", "1")
	put(t, s, devA, "a.md", "2")
	want(t, s, "a.md=2")
	_ = os.WriteFile(filepath.Join(s.dir, "a.md"), []byte("mine"), 0o600)
	if f, err := s.Files(devA); err != nil || f["a.md"] != hashOf([]byte("2")) {
		t.Fatalf("a changed file must not be asked for again: %v %v", f, err)
	}
	put(t, s, devA, "a.md", "3")
	want(t, s, "a (고친 사본).md=mine a.md=3")
	_ = os.WriteFile(filepath.Join(s.dir, "a.md"), []byte("mine2"), 0o600)
	if err := s.Delete(devA, "a.md"); err != nil {
		t.Fatal(err)
	}
	want(t, s, "a (고친 사본 2).md=mine2 a (고친 사본).md=mine")
	// Files the bridge never wrote.
	_ = os.WriteFile(filepath.Join(s.dir, "index.html"), []byte("own"), 0o600)
	_ = s.Delete(devA, "index.html")
	put(t, s, devA, "index.html", "x")
	want(t, s, "a (고친 사본 2).md=mine2 a (고친 사본).md=mine index (고친 사본).html=own index.html=x")
	// A file the user deleted is asked for again.
	_ = os.Remove(filepath.Join(s.dir, "index.html"))
	if f, _ := s.Files(devA); len(f) != 0 {
		t.Errorf("%v", f)
	}
}

func TestDevicesCaseAndCrash(t *testing.T) {
	s := newStore(t)
	put(t, s, devA, "Foo.md", "a")
	put(t, s, devB, "Foo.md", "b")
	want(t, s, "Foo.md=a device-b2b2b2b2/Foo.md=b")
	put(t, s, devA, "foo.md", "a2") // only the letter case of the title changed
	_ = s.Delete(devA, "Foo.md")
	want(t, s, "device-b2b2b2b2/Foo.md=b foo.md=a2")

	// Killed after the manifest, before the file: the old file is still ours.
	root, _ := os.OpenRoot(s.dir)
	defer root.Close()
	m, _ := loadManifest(root)
	m.Devices[devA].Files["foo.md"] = record{hashOf([]byte("a2")), hashOf([]byte("a3"))}
	_ = m.save(root)
	if f, _ := s.Files(devA); f["foo.md"] != hashOf([]byte("a2")) {
		t.Errorf("%v", f)
	}
	put(t, s, devA, "foo.md", "a4")
	want(t, s, "device-b2b2b2b2/Foo.md=b foo.md=a4")

	// A lost manifest loses no file.
	_ = os.WriteFile(filepath.Join(s.dir, manifestName), []byte("{"), 0o600)
	put(t, s, devA, "foo.md", "a4")
	put(t, s, devA, "foo.md", "a5")
	want(t, s, "device-b2b2b2b2/Foo.md=b foo.md=a5")
}

func TestSymlinks(t *testing.T) {
	s := newStore(t)
	outside := filepath.Join(t.TempDir(), "secret.md")
	_ = os.WriteFile(outside, []byte("secret"), 0o600)
	put(t, s, devA, "a.md", "1")
	_ = os.Remove(filepath.Join(s.dir, "a.md"))
	if err := os.Symlink(outside, filepath.Join(s.dir, "a.md")); err != nil {
		t.Skip(err)
	}
	put(t, s, devA, "a.md", "2")
	if b, _ := os.ReadFile(outside); string(b) != "secret" {
		t.Errorf("wrote through the link: %s", b)
	}
	if fi, _ := os.Lstat(filepath.Join(s.dir, "a (고친 사본).md")); fi == nil || fi.Mode()&os.ModeSymlink == 0 {
		t.Error("the user's link is gone")
	}
	// A linked subfolder is refused.
	dir := t.TempDir()
	_ = os.Symlink(dir, filepath.Join(s.dir, "device-b2b2b2b2"))
	if err := s.Put(devB, "b.md", hashOf(nil), nil); err == nil {
		t.Error("accepted a linked subfolder")
	}
	if e, _ := os.ReadDir(dir); len(e) != 0 {
		t.Error("wrote into the linked folder")
	}
	link := filepath.Join(t.TempDir(), "l")
	_ = os.Symlink(dir, link)
	if _, err := New(link); err == nil {
		t.Error("accepted a linked folder")
	}
}

func TestValidName(t *testing.T) {
	for _, n := range []string{"index.html", "2026-12-28 1430 제목 [1a2b3c4d].md", "a.b.md", "console.md"} {
		if !ValidName(n) {
			t.Errorf("rejected %q", n)
		}
	}
	for _, n := range []string{"", ".md", "a", "a.MD", "a.exe", "../a.md", "a/b.md", `a\b.md`, ".a.md", " a.md", "a .md", "a..md", "nul.md", "COM1.x.md", "con .md", "a:b.md", "a\nb.md", "a\u202eb.md", "a\xff.md", strings.Repeat("가", 70) + ".md"} {
		if ValidName(n) {
			t.Errorf("accepted %q", n)
		}
	}
}
