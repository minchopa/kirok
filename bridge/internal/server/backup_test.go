package server

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/backup"
	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

const auth = "Bearer " + token

func hashOf(b []byte) string { h := sha256.Sum256(b); return hex.EncodeToString(h[:]) }

var (
	devA = strings.Repeat("a1", 16)
	devB = strings.Repeat("b2", 16)
)

func snapID(n int) string {
	return time.Now().UTC().Format("20060102T150405Z") + fmt.Sprintf("-%08x", n)
}

// newBackupServer returns the Server (for white-box tweaks) and an httptest server.
func newBackupServer(t *testing.T, mutate func(*config.Config)) (*Server, *httptest.Server, string) {
	t.Helper()
	cfg := config.Default()
	cfg.Token = token
	dir := filepath.Join(t.TempDir(), "backups")
	cfg.Backup.Enabled = true
	cfg.Backup.Dir = dir
	cfg.Backup.MinFreeGB = 0
	if mutate != nil {
		mutate(cfg)
	}
	health := func(context.Context) []provider.Status { return nil }
	s := New(cfg, nil, nil, health)
	t.Cleanup(s.Close)
	ts := httptest.NewServer(s.Handler())
	t.Cleanup(ts.Close)
	return s, ts, dir
}

func req(t *testing.T, method, url string, body []byte, hdr map[string]string) (*http.Response, []byte) {
	t.Helper()
	var r io.Reader
	if body != nil {
		r = bytes.NewReader(body)
	}
	rq, _ := http.NewRequest(method, url, r)
	rq.Header.Set("Authorization", auth)
	for k, v := range hdr {
		rq.Header.Set(k, v)
	}
	c := &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	resp, err := c.Do(rq)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp, b
}

func jsonOf(t *testing.T, b []byte) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatalf("json %q: %v", b, err)
	}
	return m
}

func manifest(device, id string, objs []string, audio map[string]string) []byte {
	units := []map[string]any{}
	for i, o := range objs {
		u := map[string]any{"key": fmt.Sprintf("Secret Title %d", i), "object": o, "bytes": 1, "tombstone": false, "photos": []string{}}
		if a, ok := audio[o]; ok {
			u["audio"] = map[string]any{"sha256": a, "bytes": 1, "mime": "audio/mp4"}
		}
		units = append(units, u)
	}
	b, _ := json.Marshal(map[string]any{
		"kind": "kirok-backup", "format": 1, "min_reader_format": 1, "snapshot_id": id, "created_at": "2026-12-16T09:15:30Z",
		"device": map[string]any{"id": device, "name": "Secret Phone Name", "app_version": "0.4.0", "app_version_code": 8},
		"units":  units, "globals": map[string]any{},
	})
	return b
}

func putBlob(t *testing.T, base, kind string, data []byte) *http.Response {
	t.Helper()
	resp, _ := req(t, "PUT", base+"/v1/backups/"+kind+"/"+hashOf(data), data, nil)
	return resp
}

// End-to-end: check → upload → commit → list → latest → delete.
func TestBackupFlow(t *testing.T) {
	_, ts, dir := newBackupServer(t, nil)
	unit := []byte("gzip unit json")
	audio := bytes.Repeat([]byte("audio"), 1000)
	resp, b := req(t, "POST", ts.URL+"/v1/backups/objects/check", []byte(`{"objects":["`+hashOf(unit)+`"],"audio":["`+hashOf(audio)+`"]}`), nil)
	if resp.StatusCode != 200 {
		t.Fatalf("check %d %s", resp.StatusCode, b)
	}
	m := jsonOf(t, b)
	if len(m["missing_objects"].([]any)) != 1 || len(m["missing_audio"].([]any)) != 1 {
		t.Fatalf("check: %s", b)
	}
	if r := putBlob(t, ts.URL, "objects", unit); r.StatusCode != 201 {
		t.Fatalf("put object %d", r.StatusCode)
	}
	if r := putBlob(t, ts.URL, "audio", audio); r.StatusCode != 201 {
		t.Fatalf("put audio %d", r.StatusCode)
	}
	id := snapID(1)
	resp, b = req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id, manifest(devA, id, []string{hashOf(unit)}, map[string]string{hashOf(unit): hashOf(audio)}), nil)
	if resp.StatusCode != 201 {
		t.Fatalf("commit %d %s", resp.StatusCode, b)
	}
	resp, b = req(t, "GET", ts.URL+"/v1/backups", nil, nil)
	m = jsonOf(t, b)
	sets := m["sets"].([]any)
	if resp.StatusCode != 200 || len(sets) != 1 || m["usage_bytes"].(float64) <= 0 || m["limit_bytes"].(float64) != 20<<30 {
		t.Fatalf("list %s", b)
	}
	set := sets[0].(map[string]any)
	snaps := set["snapshots"].([]any)
	s0 := snaps[0].(map[string]any)
	if set["device_id"] != devA || set["device_name"] != "Secret Phone Name" || s0["id"] != id || s0["recordings"] != float64(1) || s0["audio"] != float64(1) || s0["app_version"] != "0.4.0" || s0["format"] != float64(1) || s0["bytes"] != float64(len(unit)+len(audio)) {
		t.Fatalf("set %s", b)
	}
	resp, b = req(t, "GET", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/latest", nil, nil)
	if resp.StatusCode != 200 || resp.Header.Get("X-Kirok-Snapshot-Id") != id || !bytes.Contains(b, []byte(hashOf(audio))) {
		t.Fatalf("latest %d %s", resp.StatusCode, b)
	}
	resp, b = req(t, "GET", ts.URL+"/v1/backups/objects/"+hashOf(unit), nil, nil)
	if resp.StatusCode != 200 || !bytes.Equal(b, unit) {
		t.Fatalf("get object %d", resp.StatusCode)
	}
	resp, b = req(t, "DELETE", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id, nil, nil)
	if resp.StatusCode != 200 || jsonOf(t, b)["removed_blobs"] != float64(2) {
		t.Fatalf("delete %d %s", resp.StatusCode, b)
	}
	if resp, _ = req(t, "GET", ts.URL+"/v1/backups/objects/"+hashOf(unit), nil, nil); resp.StatusCode != 404 {
		t.Fatalf("deleted object still served: %d", resp.StatusCode)
	}
	if resp, _ = req(t, "DELETE", ts.URL+"/v1/backups/sets/"+devA, nil, nil); resp.StatusCode != 404 {
		t.Fatalf("delete missing set: %d", resp.StatusCode)
	}
	if _, err := os.Stat(filepath.Join(dir, "sets", devA)); !os.IsNotExist(err) {
		t.Error("set dir remains")
	}
}

// G-2: path traversal attempts are rejected (400/404; an unclean literal
// "../" path is redirected by ServeMux to its cleaned form, which is not a
// backup route) and nothing appears outside the root.
func TestBackupPathTraversal(t *testing.T) {
	_, ts, dir := newBackupServer(t, nil)
	parent := filepath.Dir(dir)
	good := hashOf([]byte("x"))
	paths := []string{
		"/v1/backups/objects/..%2f..%2fconfig.yaml",
		"/v1/backups/objects/%2e%2e",
		"/v1/backups/objects/" + strings.ToUpper(good),
		"/v1/backups/objects/" + good[:63],
		"/v1/backups/objects/" + good + "0",
		"/v1/backups/audio/..%2F..%2F..%2Fetc%2Fpasswd",
		"/v1/backups/audio/" + good[:62] + "%2f" + "a",
		"/v1/backups/sets/..%2f..%2f" + devA[6:] + "/snapshots/" + snapID(1),
		"/v1/backups/sets/" + strings.ToUpper(devA) + "/snapshots/" + snapID(1),
		"/v1/backups/sets/" + devA + "/snapshots/..%2f..%2fx",
		"/v1/backups/sets/" + devA + "/snapshots/" + snapID(1) + ".json",
		"/v1/backups/objects/../../../config.yaml",
	}
	for _, p := range paths {
		for _, method := range []string{"PUT", "GET", "DELETE"} {
			resp, _ := req(t, method, ts.URL+p, []byte("x"), nil)
			if resp.StatusCode < 300 {
				t.Errorf("%s %s = %d", method, p, resp.StatusCode)
			}
			if resp.StatusCode != 400 && resp.StatusCode != 404 && resp.StatusCode != 405 && resp.StatusCode != 307 {
				t.Errorf("%s %s = %d", method, p, resp.StatusCode)
			}
		}
	}
	entries, _ := os.ReadDir(parent)
	if len(entries) != 1 {
		t.Errorf("files outside the root: %v", entries)
	}
	filepath.WalkDir(dir, func(p string, d fs.DirEntry, err error) error {
		if err == nil && !d.IsDir() {
			t.Errorf("unexpected file %s", p)
		}
		return nil
	})
}

type countBody struct{ n int }

func (c *countBody) Read(p []byte) (int, error) {
	c.n += len(p)
	return copy(p, bytes.Repeat([]byte{1}, len(p))), nil
}
func (c *countBody) Close() error { return nil }

func directPut(s *Server, path string, size int64, body *countBody) *httptest.ResponseRecorder {
	r := httptest.NewRequest("PUT", path, nil)
	r.Body = body
	r.ContentLength = size
	r.Header.Set("Authorization", auth)
	w := httptest.NewRecorder()
	s.Handler().ServeHTTP(w, r)
	return w
}

// G-4: limit+1 → 413 without reading the body; a >2MB object is stored.
// G-5: re-upload → 200 without reading the body.
func TestBackupSizeLimitsAndIdempotency(t *testing.T) {
	s, ts, _ := newBackupServer(t, func(c *config.Config) { c.Backup.MaxObjectMB = 3; c.Backup.MaxAudioMB = 1 })
	cb := &countBody{}
	w := directPut(s, "/v1/backups/objects/"+hashOf([]byte("x")), 3<<20+1, cb)
	if w.Code != 413 || cb.n != 0 || jsonOf(t, w.Body.Bytes())["error_code"] != "body_too_large" {
		t.Fatalf("over limit: %d read=%d %s", w.Code, cb.n, w.Body)
	}
	cb = &countBody{}
	if w = directPut(s, "/v1/backups/audio/"+hashOf([]byte("x")), 1<<20+1, cb); w.Code != 413 || cb.n != 0 {
		t.Fatalf("audio over limit: %d read=%d", w.Code, cb.n)
	}
	big := bytes.Repeat([]byte("0123456789abcdef"), (2<<20+100)/16) // > MaxBodyBytes
	if r := putBlob(t, ts.URL, "objects", big); r.StatusCode != 201 {
		t.Fatalf("2MB+ object: %d", r.StatusCode)
	}
	cb = &countBody{}
	w = directPut(s, "/v1/backups/objects/"+hashOf(big), int64(len(big)), cb)
	if w.Code != 200 || cb.n != 0 || jsonOf(t, w.Body.Bytes())["status"] != "exists" {
		t.Fatalf("re-upload: %d read=%d %s", w.Code, cb.n, w.Body)
	}
	// Missing Content-Length.
	r := httptest.NewRequest("PUT", "/v1/backups/objects/"+hashOf([]byte("y")), strings.NewReader("y"))
	r.ContentLength = -1
	r.Header.Set("Authorization", auth)
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, r)
	if rec.Code != 411 {
		t.Fatalf("no length: %d", rec.Code)
	}
	// Hash mismatch → 422.
	resp, b := req(t, "PUT", ts.URL+"/v1/backups/objects/"+hashOf([]byte("a")), []byte("b"), nil)
	if resp.StatusCode != 422 || jsonOf(t, b)["error_code"] != "hash_mismatch" {
		t.Fatalf("mismatch: %d %s", resp.StatusCode, b)
	}
}

// G-3: a body cut short over a real connection leaves nothing behind.
func TestBackupTruncatedUpload(t *testing.T) {
	_, ts, dir := newBackupServer(t, nil)
	data := bytes.Repeat([]byte("z"), 4096)
	conn, err := net.Dial("tcp", ts.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	fmt.Fprintf(conn, "PUT /v1/backups/objects/%s HTTP/1.1\r\nHost: x\r\nAuthorization: %s\r\nContent-Length: %d\r\n\r\n", hashOf(data), auth, len(data))
	conn.Write(data[:1000])
	conn.(*net.TCPConn).CloseWrite()
	conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	resp, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err == nil {
		if resp.StatusCode < 400 {
			t.Errorf("truncated upload status %d", resp.StatusCode)
		}
		resp.Body.Close()
	}
	conn.Close()
	waitEmpty(t, dir)
}

func waitEmpty(t *testing.T, dir string) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		var files []string
		filepath.WalkDir(dir, func(p string, d fs.DirEntry, err error) error {
			if err == nil && !d.IsDir() {
				files = append(files, p)
			}
			return nil
		})
		if len(files) == 0 {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("left behind: %v", files)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// G-6 and G-9 over HTTP.
func TestBackupCommitConflicts(t *testing.T) {
	_, ts, _ := newBackupServer(t, nil)
	have := []byte("have")
	putBlob(t, ts.URL, "objects", have)
	missing := hashOf([]byte("missing"))
	id := snapID(1)
	resp, b := req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id, manifest(devA, id, []string{hashOf(have), missing}, map[string]string{missing: hashOf([]byte("a"))}), nil)
	m := jsonOf(t, b)
	if resp.StatusCode != 409 || m["error_code"] != "missing_objects" || len(m["missing_objects"].([]any)) != 1 || len(m["missing_audio"].([]any)) != 1 {
		t.Fatalf("missing: %d %s", resp.StatusCode, b)
	}
	if resp, _ = req(t, "GET", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/latest", nil, nil); resp.StatusCode != 404 {
		t.Fatalf("manifest stored: %d", resp.StatusCode)
	}
	var objs []string
	for i := 0; i < 20; i++ {
		d := []byte(fmt.Sprintf("u%d", i))
		putBlob(t, ts.URL, "objects", d)
		objs = append(objs, hashOf(d))
	}
	if resp, b = req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id, manifest(devA, id, objs, nil), nil); resp.StatusCode != 201 {
		t.Fatalf("commit: %d %s", resp.StatusCode, b)
	}
	id2 := snapID(2)
	resp, b = req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id2, manifest(devA, id2, nil, nil), nil)
	if resp.StatusCode != 409 || jsonOf(t, b)["error_code"] != "suspicious_shrink" {
		t.Fatalf("shrink: %d %s", resp.StatusCode, b)
	}
	if resp, b = req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id2+"?confirm_shrink=1", manifest(devA, id2, nil, nil), nil); resp.StatusCode != 201 {
		t.Fatalf("confirmed shrink: %d %s", resp.StatusCode, b)
	}
	// G-16 over HTTP: same id again replaces (200), count unchanged.
	if resp, b = req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id2, manifest(devA, id2, objs[:1], nil), nil); resp.StatusCode != 200 || jsonOf(t, b)["replaced"] != true {
		t.Fatalf("replace: %d %s", resp.StatusCode, b)
	}
	_, b = req(t, "GET", ts.URL+"/v1/backups", nil, nil)
	if n := len(jsonOf(t, b)["sets"].([]any)[0].(map[string]any)["snapshots"].([]any)); n != 2 {
		t.Fatalf("snapshots = %d", n)
	}
	// Malformed manifest and oversize.
	if resp, _ = req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id2, []byte("{"), nil); resp.StatusCode != 400 {
		t.Fatalf("bad manifest: %d", resp.StatusCode)
	}
	if resp, _ = req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/latest", manifest(devA, id2, nil, nil), nil); resp.StatusCode != 400 {
		t.Fatalf("PUT latest: %d", resp.StatusCode)
	}
}

// G-10: 507 on quota or low disk; existing data untouched.
func TestBackupQuotaHTTP(t *testing.T) {
	s, ts, dir := newBackupServer(t, nil)
	first := []byte("first")
	putBlob(t, ts.URL, "objects", first)
	s.backup.Close()
	opt, _ := backup.OptionsFrom(s.cfg.Backup)
	opt.MaxTotalBytes = 10
	st, err := backup.Open(opt)
	if err != nil {
		t.Fatal(err)
	}
	s.backup = st
	resp, b := req(t, "PUT", ts.URL+"/v1/backups/objects/"+hashOf([]byte("second!")), []byte("second!"), nil)
	if resp.StatusCode != 507 || jsonOf(t, b)["error_code"] != "backup_quota_exceeded" {
		t.Fatalf("quota: %d %s", resp.StatusCode, b)
	}
	st.Close()
	opt.MaxTotalBytes = 1 << 30
	opt.MinFreeBytes = 1 << 20
	opt.FreeBytes = func(string) int64 { return 1 << 20 }
	st, _ = backup.Open(opt)
	s.backup = st
	if resp, _ = req(t, "PUT", ts.URL+"/v1/backups/objects/"+hashOf([]byte("x")), []byte("x"), nil); resp.StatusCode != 507 {
		t.Fatalf("min free: %d", resp.StatusCode)
	}
	if got, _ := os.ReadFile(filepath.Join(dir, "objects", hashOf(first)[:2], hashOf(first))); !bytes.Equal(got, first) {
		t.Error("existing data changed")
	}
}

// 429 busy when two uploads are already running.
func TestBackupBusy(t *testing.T) {
	s, ts, _ := newBackupServer(t, nil)
	s.backupSem <- struct{}{}
	s.backupSem <- struct{}{}
	resp, b := req(t, "PUT", ts.URL+"/v1/backups/objects/"+hashOf([]byte("x")), []byte("x"), nil)
	if resp.StatusCode != 429 || resp.Header.Get("Retry-After") == "" || jsonOf(t, b)["error_code"] != "busy" {
		t.Fatalf("busy: %d %s", resp.StatusCode, b)
	}
	<-s.backupSem
	if resp, _ = req(t, "PUT", ts.URL+"/v1/backups/objects/"+hashOf([]byte("x")), []byte("x"), nil); resp.StatusCode != 201 {
		t.Fatalf("after release: %d", resp.StatusCode)
	}
}

// G-12: disabled → 503 everywhere and capabilities.backup=false; no token → 401.
func TestBackupDisabled(t *testing.T) {
	_, ts, dir := newBackupServer(t, func(c *config.Config) { c.Backup.Enabled = false })
	h := hashOf([]byte("x"))
	routes := [][2]string{
		{"GET", "/v1/backups"}, {"POST", "/v1/backups/objects/check"},
		{"PUT", "/v1/backups/objects/" + h}, {"GET", "/v1/backups/objects/" + h},
		{"PUT", "/v1/backups/audio/" + h}, {"GET", "/v1/backups/audio/" + h},
		{"PUT", "/v1/backups/sets/" + devA + "/snapshots/" + snapID(1)}, {"GET", "/v1/backups/sets/" + devA + "/snapshots/latest"},
		{"DELETE", "/v1/backups/sets/" + devA}, {"DELETE", "/v1/backups/sets/" + devA + "/snapshots/" + snapID(1)},
	}
	for _, rt := range routes {
		resp, b := req(t, rt[0], ts.URL+rt[1], []byte("{}"), nil)
		if resp.StatusCode != 503 || jsonOf(t, b)["error_code"] != "backup_disabled" {
			t.Errorf("%s %s = %d %s", rt[0], rt[1], resp.StatusCode, b)
		}
		rq, _ := http.NewRequest(rt[0], ts.URL+rt[1], nil)
		r2, err := http.DefaultClient.Do(rq)
		if err != nil {
			t.Fatal(err)
		}
		r2.Body.Close()
		if r2.StatusCode != 401 {
			t.Errorf("no token %s %s = %d", rt[0], rt[1], r2.StatusCode)
		}
	}
	_, b := req(t, "GET", ts.URL+"/v1/health", nil, nil)
	c := jsonOf(t, b)["capabilities"].(map[string]any)
	if c["backup"] != false || c["backup_audio"] != false || c["backup_format"] != float64(1) {
		t.Errorf("caps: %v", c)
	}
	if _, err := os.Stat(dir); !os.IsNotExist(err) {
		t.Error("disabled backup created its directory")
	}
}

func TestBackupHealthCapabilities(t *testing.T) {
	_, ts, _ := newBackupServer(t, nil)
	_, b := req(t, "GET", ts.URL+"/v1/health", nil, nil)
	m := jsonOf(t, b)
	c := m["capabilities"].(map[string]any)
	lim := c["limits"].(map[string]any)
	if m["version"] != "0.10.1" || c["backup"] != true || c["backup_audio"] != true || c["backup_format"] != float64(1) || lim["backup_object_mb"] != float64(64) || lim["backup_audio_mb"] != float64(500) {
		t.Fatalf("health: %s", b)
	}
	_, ts2, _ := newBackupServer(t, func(c *config.Config) { c.Backup.AllowAudio = false })
	_, b = req(t, "GET", ts2.URL+"/v1/health", nil, nil)
	if c := jsonOf(t, b)["capabilities"].(map[string]any); c["backup"] != true || c["backup_audio"] != false {
		t.Fatalf("no audio caps: %v", c)
	}
	resp, b := req(t, "PUT", ts2.URL+"/v1/backups/audio/"+hashOf([]byte("a")), []byte("a"), nil)
	if resp.StatusCode != 403 || jsonOf(t, b)["error_code"] != "audio_disabled" {
		t.Fatalf("audio disabled: %d %s", resp.StatusCode, b)
	}
	// A backup dir that cannot be used is not advertised (startup write test).
	blocker := filepath.Join(t.TempDir(), "file")
	os.WriteFile(blocker, []byte("x"), 0o600)
	_, ts3, _ := newBackupServer(t, func(c *config.Config) { c.Backup.Dir = blocker })
	_, b = req(t, "GET", ts3.URL+"/v1/health", nil, nil)
	if c := jsonOf(t, b)["capabilities"].(map[string]any); c["backup"] != false {
		t.Fatalf("unusable dir advertised: %v", c)
	}
	// Overlap with the markdown sink is refused too.
	_, ts4, _ := newBackupServer(t, func(c *config.Config) { c.Sinks.Markdown.Dir = c.Backup.Dir })
	_, b = req(t, "GET", ts4.URL+"/v1/health", nil, nil)
	if c := jsonOf(t, b)["capabilities"].(map[string]any); c["backup"] != false {
		t.Fatalf("overlapping dir advertised: %v", c)
	}
}

// slowBody yields piece bytes every gap.
type slowBody struct {
	data  []byte
	piece int
	gap   time.Duration
	sent  int
}

func (s *slowBody) Read(p []byte) (int, error) {
	if s.sent >= len(s.data) {
		return 0, io.EOF
	}
	if s.sent > 0 {
		time.Sleep(s.gap)
	}
	n := min(s.piece, len(p), len(s.data)-s.sent)
	copy(p, s.data[s.sent:s.sent+n])
	s.sent += n
	return n, nil
}

// G-13 (time-scaled: 60s/90s → 400ms/600ms, server timeouts 400ms):
// a slow upload that lasts far longer than the server's Read/WriteTimeout
// still gets its 201; a connection that stops sending is cut.
func TestBackupDeadlinesRealServer(t *testing.T) {
	s, _, dir := newBackupServer(t, nil)
	s.backupTiming = backupTiming{readIdle: 400 * time.Millisecond, writeIdle: 600 * time.Millisecond, chunk: 1024}
	srv := &http.Server{Handler: s.Handler(), ReadHeaderTimeout: time.Second, ReadTimeout: 400 * time.Millisecond, WriteTimeout: 400 * time.Millisecond}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go srv.Serve(ln)
	t.Cleanup(func() { srv.Close() })
	base := "http://" + ln.Addr().String()

	data := bytes.Repeat([]byte("slow"), 1000) // 4000 bytes in 200-byte pieces, 100ms apart ≈ 2s
	rq, _ := http.NewRequest("PUT", base+"/v1/backups/audio/"+hashOf(data), &slowBody{data: data, piece: 200, gap: 100 * time.Millisecond})
	rq.ContentLength = int64(len(data))
	rq.Header.Set("Authorization", auth)
	start := time.Now()
	resp, err := http.DefaultClient.Do(rq)
	if err != nil {
		t.Fatalf("slow upload: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != 201 || time.Since(start) < time.Second {
		t.Fatalf("slow upload: %d after %s", resp.StatusCode, time.Since(start))
	}

	// Stalled: headers and a few bytes, then nothing.
	conn, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	other := bytes.Repeat([]byte("q"), 5000)
	fmt.Fprintf(conn, "PUT /v1/backups/objects/%s HTTP/1.1\r\nHost: x\r\nAuthorization: %s\r\nContent-Length: %d\r\n\r\n", hashOf(other), auth, len(other))
	conn.Write(other[:100])
	conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	start = time.Now()
	_, err = io.ReadAll(conn) // server answers and/or closes once the idle window passes
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		t.Fatal("stalled connection was not cut")
	}
	if time.Since(start) > 3*time.Second {
		t.Fatalf("stall cut after %s", time.Since(start))
	}
	if _, err := os.Stat(filepath.Join(dir, "objects", hashOf(other)[:2], hashOf(other))); !os.IsNotExist(err) {
		t.Error("stalled upload stored")
	}
	waitNoTmp(t, dir)
}

func waitNoTmp(t *testing.T, dir string) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		entries, _ := os.ReadDir(filepath.Join(dir, "tmp"))
		if len(entries) == 0 {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("tmp not cleaned: %v", entries)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// G-14: logs never contain titles, file names or device names.
func TestBackupLogsHaveNoNames(t *testing.T) {
	var buf bytes.Buffer
	log.SetOutput(&buf)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	_, ts, _ := newBackupServer(t, nil)
	obj := []byte("Secret Title body")
	putBlob(t, ts.URL, "objects", obj)
	req(t, "PUT", ts.URL+"/v1/backups/objects/"+hashOf([]byte("a")), []byte("b"), nil)
	id := snapID(1)
	req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id, manifest(devA, id, []string{hashOf(obj), hashOf([]byte("nope"))}, nil), nil)
	req(t, "PUT", ts.URL+"/v1/backups/sets/"+devA+"/snapshots/"+id, manifest(devA, id, []string{hashOf(obj)}, nil), nil)
	req(t, "GET", ts.URL+"/v1/backups", nil, nil)
	req(t, "DELETE", ts.URL+"/v1/backups/sets/"+devA, nil, nil)
	out := buf.String()
	if !strings.Contains(out, "backup: commit") || !strings.Contains(out, "backup: delete") {
		t.Fatalf("expected backup logs, got %q", out)
	}
	for _, secret := range []string{"Secret", "Phone", "Title", devA, hashOf(obj)} {
		if strings.Contains(out, secret) {
			t.Errorf("log contains %q:\n%s", secret, out)
		}
	}
}

// G-15: resumable Range download with If-Range reassembles the exact bytes.
func TestBackupRangeResume(t *testing.T) {
	_, ts, _ := newBackupServer(t, nil)
	data := make([]byte, 300_000)
	for i := range data {
		data[i] = byte(i * 7)
	}
	h := hashOf(data)
	if r := putBlob(t, ts.URL, "audio", data); r.StatusCode != 201 {
		t.Fatalf("put %d", r.StatusCode)
	}
	url := ts.URL + "/v1/backups/audio/" + h
	resp, part1 := req(t, "GET", url, nil, map[string]string{"Range": "bytes=0-99999"})
	if resp.StatusCode != 206 || len(part1) != 100000 || resp.Header.Get("ETag") != `"`+h+`"` || resp.Header.Get("Accept-Ranges") != "bytes" {
		t.Fatalf("part1 %d len=%d etag=%s", resp.StatusCode, len(part1), resp.Header.Get("ETag"))
	}
	resp, part2 := req(t, "GET", url, nil, map[string]string{"Range": "bytes=100000-", "If-Range": `"` + h + `"`})
	if resp.StatusCode != 206 || resp.Header.Get("Content-Range") != fmt.Sprintf("bytes 100000-%d/%d", len(data)-1, len(data)) {
		t.Fatalf("part2 %d %s", resp.StatusCode, resp.Header.Get("Content-Range"))
	}
	if hashOf(append(part1, part2...)) != h {
		t.Fatal("reassembled hash mismatch")
	}
	resp, full := req(t, "GET", url, nil, map[string]string{"Range": "bytes=100000-", "If-Range": `"other"`})
	if resp.StatusCode != 200 || len(full) != len(data) {
		t.Fatalf("mismatched If-Range: %d", resp.StatusCode)
	}
	resp, _ = req(t, "GET", ts.URL+"/v1/backups/audio/"+hashOf([]byte("none")), nil, nil)
	if resp.StatusCode != 404 {
		t.Fatalf("missing: %d", resp.StatusCode)
	}
}

func TestBackupCheckLimits(t *testing.T) {
	_, ts, _ := newBackupServer(t, nil)
	many := make([]string, backup.MaxCheckItems+1)
	for i := range many {
		many[i] = hashOf([]byte(fmt.Sprint(i)))
	}
	body, _ := json.Marshal(map[string]any{"objects": many})
	if resp, _ := req(t, "POST", ts.URL+"/v1/backups/objects/check", body, nil); resp.StatusCode != 400 {
		t.Fatalf("too many: %d", resp.StatusCode)
	}
	body, _ = json.Marshal(map[string]any{"objects": many[:backup.MaxCheckItems], "audio": many[:backup.MaxCheckItems]})
	resp, b := req(t, "POST", ts.URL+"/v1/backups/objects/check", body, nil)
	if resp.StatusCode != 200 || len(jsonOf(t, b)["missing_objects"].([]any)) != backup.MaxCheckItems {
		t.Fatalf("5000+5000: %d", resp.StatusCode)
	}
	if resp, _ := req(t, "POST", ts.URL+"/v1/backups/objects/check", []byte(`{"objects":["../x"]}`), nil); resp.StatusCode != 400 {
		t.Fatalf("bad hash: %d", resp.StatusCode)
	}
	// Two devices share objects; B's delete does not touch A's data.
	shared := []byte("shared")
	putBlob(t, ts.URL, "objects", shared)
	for i, d := range []string{devA, devB} {
		id := snapID(i)
		if resp, b := req(t, "PUT", ts.URL+"/v1/backups/sets/"+d+"/snapshots/"+id, manifest(d, id, []string{hashOf(shared)}, nil), nil); resp.StatusCode != 201 {
			t.Fatalf("commit %d %s", resp.StatusCode, b)
		}
	}
	req(t, "DELETE", ts.URL+"/v1/backups/sets/"+devB, nil, nil)
	if resp, _ := req(t, "GET", ts.URL+"/v1/backups/objects/"+hashOf(shared), nil, nil); resp.StatusCode != 200 {
		t.Fatalf("shared object removed with B: %d", resp.StatusCode)
	}
}
