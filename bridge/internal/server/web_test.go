package server

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
	"github.com/Stopthinkingman/kirok/bridge/internal/sinks"
)

var (
	uid1 = strings.Repeat("1a", 16)
	uid2 = strings.Repeat("2b", 16)
)

const evil = `</script><script>alert(1)</script>`

func docJSON(uid, title string, extra map[string]any) []byte {
	d := map[string]any{
		"v": 1, "uid": uid, "title": title, "title_auto": true, "recorded_at": "2026-12-28T14:30:00+09:00",
		"duration_ms": 1000, "type": "meeting", "tags": []string{"예산"}, "note": "첫 메모", "trashed": false,
		"summaries": []any{map[string]any{"key": "builtin:meeting", "primary": true, "summary": "분기 예산을 정했다",
			"todos": []any{map[string]any{"text": "표 만들기", "done": true}, map[string]any{"text": "보내기"}}}},
		"transcript": []any{map[string]any{"t": 0, "text": "안녕하세요 Budget 이야기입니다"}},
		"base":       map[string]string{"title": "t:" + title, "note": "n1", "tags": "g1", "summary": "s1"},
		"future":     "kept",
	}
	for k, v := range extra {
		d[k] = v
	}
	b, _ := json.Marshal(d)
	return b
}

type webEnv struct {
	t      *testing.T
	s      *Server
	ts     *httptest.Server
	root   string
	cookie string
}

func newWeb(t *testing.T, mutate func(*config.Config, string)) *webEnv {
	t.Helper()
	root := t.TempDir()
	cfg := config.Default()
	cfg.Token = token
	cfg.Backup.Dir = filepath.Join(root, "backups")
	cfg.Web.Dir = filepath.Join(root, "library")
	cfg.Readable.Dir = filepath.Join(root, "Kirok")
	if mutate != nil {
		mutate(cfg, root)
	}
	s := New(cfg, nil, nil, func(context.Context) []provider.Status { return nil })
	t.Cleanup(s.Close)
	ts := httptest.NewServer(s.Handler())
	t.Cleanup(ts.Close)
	return &webEnv{t: t, s: s, ts: ts, root: root}
}

func (e *webEnv) phone(method, path string, body []byte, want int) map[string]any {
	e.t.Helper()
	resp, b := req(e.t, method, e.ts.URL+path, body, map[string]string{"X-Content-SHA256": hashOf(body)})
	if resp.StatusCode != want {
		e.t.Fatalf("%s %s: %d %s", method, path, resp.StatusCode, b)
	}
	if len(b) == 0 {
		return nil
	}
	return jsonOf(e.t, b)
}

func (e *webEnv) put(uid string, doc []byte) {
	e.t.Helper()
	e.phone("PUT", "/v1/library/"+devA+"/docs/"+uid, doc, 204)
}

// browser sends what the page would send; hdr overrides, "" removes.
func (e *webEnv) browser(method, path, body string, hdr map[string]string) (*http.Response, []byte) {
	e.t.Helper()
	h := map[string]string{"Authorization": ""}
	if method != "GET" {
		h["Origin"], h["X-Kirok"], h["Content-Type"] = e.ts.URL, "1", "application/json"
	}
	if e.cookie != "" {
		h["Cookie"] = "kirok_session=" + e.cookie
	}
	for k, v := range hdr {
		h[k] = v
	}
	rq, _ := http.NewRequest(method, e.ts.URL+path, strings.NewReader(body))
	for k, v := range h {
		if k == "Host" {
			rq.Host = v
		} else if v != "" {
			rq.Header.Set(k, v)
		}
	}
	resp, err := (&http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}).Do(rq)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	var buf bytes.Buffer
	_, _ = buf.ReadFrom(resp.Body)
	return resp, buf.Bytes()
}

func (e *webEnv) ok(method, path, body string, want int) map[string]any {
	e.t.Helper()
	resp, b := e.browser(method, "/web/api"+path, body, nil)
	if resp.StatusCode != want {
		e.t.Fatalf("%s %s: %d %s", method, path, resp.StatusCode, b)
	}
	return jsonOf(e.t, b)
}

func (e *webEnv) login() {
	e.t.Helper()
	code := e.phone("POST", "/v1/web/login-code", nil, 200)["code"].(string)
	resp, b := e.browser("POST", "/web/api/login", `{"code":"`+code+`"}`, nil)
	if resp.StatusCode != 200 || len(resp.Cookies()) != 1 {
		e.t.Fatalf("login: %d %s", resp.StatusCode, b)
	}
	e.cookie = resp.Cookies()[0].Value
}

func item(uid string) string { return "/d/" + devA + "/items/" + uid }

func (e *webEnv) rev(uid string) int64 {
	return int64(e.ok("GET", item(uid), "", 200)["rev"].(float64))
}

func snapshotDir(t *testing.T, dir string) string {
	t.Helper()
	var b strings.Builder
	_ = filepath.Walk(dir, func(p string, fi os.FileInfo, err error) error {
		if err != nil {
			t.Fatal(err)
		}
		fmt.Fprintln(&b, p, fi.Size(), fi.ModTime().UnixNano())
		return nil
	})
	return b.String()
}

// The whole round: web edit → phone applies one field, refuses another →
// conflict → trash → restore → purge. The Markdown folder never changes.
func TestWebRound(t *testing.T) {
	md := ""
	var logs bytes.Buffer
	e := newWeb(t, func(c *config.Config, root string) {
		md = filepath.Join(root, "notes")
		_ = os.MkdirAll(md, 0o700)
		_ = os.WriteFile(filepath.Join(md, "note.md"), []byte("x"), 0o600)
		c.Sinks.Markdown.Dir = md
		c.Sinks.Markdown.Options = sinks.Options{Enabled: true}
	})
	log.SetOutput(&logs)
	defer log.SetOutput(os.Stderr)
	before := snapshotDir(t, md)

	for _, d := range []string{"library", "Kirok"} {
		if _, err := os.Stat(filepath.Join(e.root, d)); err == nil {
			t.Fatalf("%s exists before the phone sent anything", d)
		}
	}
	e.login()
	e.put(uid1, docJSON(uid1, evil, nil))
	e.put(uid2, docJSON(uid2, "둘째", map[string]any{"recorded_at": "2026-12-29T00:00:00Z"}))
	e.phone("PUT", "/v1/library/"+devA+"/info", []byte(`{"name":"시험 폰","synced_at":"2026-12-28T10:00:00Z"}`), 204)

	resp, b := e.browser("GET", "/web/api/d/"+devA+"/items", "", nil)
	if resp.StatusCode != 200 || bytes.Contains(b, []byte("<script")) {
		t.Fatalf("items: %d %s", resp.StatusCode, b)
	}
	its := jsonOf(t, b)["items"].([]any)
	first, second := its[0].(map[string]any), its[1].(map[string]any)
	if first["uid"] != uid2 || second["title"] != evil || second["todo_count"] != 2.0 || second["todo_done"] != 1.0 || second["snippet"] != "분기 예산을 정했다" || second["future"] != "kept" || second["transcript"] != nil || second["note"] != nil || second["base"] != nil {
		t.Fatalf("items: %s", b)
	}
	for q, n := range map[string]int{"budget": 2, "둘째": 1, "예산 메모": 2, "없는말": 0, "표 만들기": 2} {
		got := e.ok("GET", "/d/"+devA+"/items?q="+url.QueryEscape(q), "", 200)["items"].([]any)
		if len(got) != n {
			t.Errorf("search %q: %d", q, len(got))
		}
		if q == "budget" && got[0].(map[string]any)["match"] != "안녕하세요 Budget 이야기입니다" {
			t.Errorf("match: %v", got[0])
		}
	}

	rev := e.rev(uid1)
	v := e.ok("PATCH", item(uid1), fmt.Sprintf(`{"rev":%d,"set":{"title":"새 제목","note":"새 메모\n둘째 줄"}}`, rev), 200)
	if v["doc"].(map[string]any)["title"] != "새 제목" || v["rev"].(float64) <= float64(rev) {
		t.Fatalf("patch: %v", v)
	}
	// Same rev again: 409 with the current values.
	v = e.ok("PATCH", item(uid1), fmt.Sprintf(`{"rev":%d,"set":{"title":"다른 창"}}`, rev), 409)
	if v["error_code"] != "rev_mismatch" || v["doc"].(map[string]any)["title"] != "새 제목" || v["edit"] == nil {
		t.Fatalf("409: %v", v)
	}
	edit := e.phone("GET", "/v1/library/"+devA, nil, 200)["edits"].([]any)[0].(map[string]any)
	if edit["base"].(map[string]any)["title"] != "t:"+evil || edit["action"] != "" || edit["rev"] != 1.0 {
		t.Fatalf("edit: %v", edit)
	}
	result := func(id any, rev any, body string, want int) {
		t.Helper()
		e.phone("POST", fmt.Sprintf("/v1/library/%s/edits/%s/result", devA, id), []byte(fmt.Sprintf(`{"rev":%v,%s}`, rev, body)), want)
	}
	// The phone took the title; its note had changed.
	e.put(uid1, docJSON(uid1, "새 제목", map[string]any{"note": "폰 메모"}))
	result(edit["id"], 99, `"outcome":"applied"`, 409)
	result(edit["id"], 1, `"outcome":"conflict","fields":{"title":"applied","note":"conflict"}`, 204)
	result(edit["id"], 1, `"outcome":"conflict","fields":{"title":"applied","note":"conflict"}`, 204)
	v = e.ok("GET", item(uid1), "", 200)
	set := v["conflict"].(map[string]any)["set"].(map[string]any)
	if v["edit"] != nil || v["doc"].(map[string]any)["note"] != "폰 메모" || set["note"] != "새 메모\n둘째 줄" || len(set) != 1 {
		t.Fatalf("conflict: %v", v)
	}
	v = e.ok("POST", item(uid1)+"/dismiss-conflict", fmt.Sprintf(`{"rev":%.0f}`, v["rev"]), 200)
	if v["conflict"] != nil {
		t.Fatalf("dismiss: %v", v)
	}

	// Trash, then restore after the phone hid it.
	act := func(name string, want int) map[string]any {
		t.Helper()
		return e.ok("POST", item(uid1)+"/"+name, fmt.Sprintf(`{"rev":%d}`, e.rev(uid1)), want)
	}
	act("purge", 409)
	if v = act("trash", 200); v["doc"].(map[string]any)["trashed"] != true {
		t.Fatalf("trash: %v", v)
	}
	edit = e.phone("GET", "/v1/library/"+devA, nil, 200)["edits"].([]any)[0].(map[string]any)
	e.put(uid1, docJSON(uid1, "새 제목", map[string]any{"trashed": true}))
	result(edit["id"], edit["rev"], `"outcome":"applied"`, 204)
	if v = act("restore", 200); v["doc"].(map[string]any)["trashed"] != false {
		t.Fatalf("restore: %v", v)
	}
	its = e.ok("GET", "/d/"+devA+"/items", "", 200)["items"].([]any)
	if p := its[1].(map[string]any); fmt.Sprint(p["pending"]) != "[restore]" || p["trashed"] != false {
		t.Fatalf("pending: %v", p)
	}
	act("trash", 200)
	act("purge", 200)
	e.phone("DELETE", "/v1/library/"+devA+"/docs/"+uid1, nil, 204)
	e.phone("DELETE", "/v1/library/"+devA+"/docs/"+uid1, nil, 204)
	e.ok("GET", item(uid1), "", 404)

	if after := snapshotDir(t, md); after != before {
		t.Errorf("the Markdown folder changed:\n%s\n%s", before, after)
	}
	for _, secret := range []string{"제목", "메모", "예산", "budget", "시험 폰", e.cookie, token} {
		if strings.Contains(logs.String(), secret) {
			t.Errorf("log holds %q:\n%s", secret, logs.String())
		}
	}
	e.phone("DELETE", "/v1/library/"+devA, nil, 204)
	if m := e.phone("GET", "/v1/library/"+devA, nil, 200); len(m["docs"].(map[string]any)) != 0 {
		t.Fatalf("device still there: %v", m)
	}
}

// /v1 opens only with the token, /web/api only with the cookie, and no
// spelling of a path gets from one to the other.
func TestWebAuthBoundary(t *testing.T) {
	e := newWeb(t, nil)
	e.put(uid1, docJSON(uid1, "a", nil))
	e.login()
	for _, p := range []string{
		"/v1/health", "//v1/health", "/v1/library/" + devA, "/web/../v1/health", "/web/api/../../v1/health", "/web/%2e%2e/v1/health",
		"/web/..%2fv1/health", "/web//v1/health", "/web%2f..%2fv1/health", "/%2e/v1/health", "/%76%31/health", "/web/./../v1/health",
		"/web/%5c..%5cv1/health", "/web/..;/v1/health", "/WEB/../v1/health",
	} {
		// Raw request line: http.NewRequest and curl may tidy the path.
		rq := httptest.NewRequest("GET", "http://127.0.0.1/", nil)
		u, err := url.ParseRequestURI(p)
		if err != nil {
			t.Fatal(p, err)
		}
		rq.URL, rq.RequestURI = u, p
		rq.AddCookie(&http.Cookie{Name: cookieHTTP, Value: e.cookie})
		w := httptest.NewRecorder()
		e.s.Handler().ServeHTTP(w, rq)
		if w.Code != 401 && w.Code != 404 {
			t.Errorf("%s with the cookie: %d %s", p, w.Code, w.Body)
		}
	}
	for _, p := range []string{"/web/api/session", "/web/api/devices", "/web/api/d/" + devA + "/items", "/web/api/x"} {
		if resp, b := e.browser("GET", p, "", map[string]string{"Cookie": "", "Authorization": auth}); resp.StatusCode != 401 {
			t.Errorf("%s with the token: %d %s", p, resp.StatusCode, b)
		}
	}
	resp, _ := e.browser("GET", "/", "", map[string]string{"Cookie": ""})
	if resp.StatusCode != 302 || resp.Header.Get("Location") != "/web/" {
		t.Errorf("/: %d", resp.StatusCode)
	}
	resp, b := e.browser("GET", "/web/", "", map[string]string{"Cookie": ""})
	h := resp.Header
	if resp.StatusCode != 200 || !bytes.Contains(b, []byte("<html")) || h.Get("Content-Security-Policy") != webCSP || h.Get("X-Content-Type-Options") != "nosniff" || h.Get("Referrer-Policy") != "no-referrer" || h.Get("Cache-Control") != "no-store" {
		t.Errorf("/web/: %d %v", resp.StatusCode, h)
	}
	if resp, _ := e.browser("GET", "/web/web.go", "", nil); resp.StatusCode != 404 {
		t.Errorf("unknown asset: %d", resp.StatusCode)
	}

	off := newWeb(t, func(c *config.Config, _ string) { c.Web.Enabled, c.Readable.Enabled = false, false })
	if resp, _ := off.browser("GET", "/web/", "", nil); resp.StatusCode != 401 {
		t.Errorf("/web/ while off: %d", resp.StatusCode)
	}
	off.phone("GET", "/v1/library/"+devA, nil, 503)
	off.phone("GET", "/v1/readable/"+devA, nil, 503)
	caps := off.phone("GET", "/v1/health", nil, 200)["capabilities"].(map[string]any)
	if caps["library"] != false || caps["readable"] != false {
		t.Errorf("caps while off: %v", caps)
	}
}

func TestWebOriginAndHost(t *testing.T) {
	e := newWeb(t, func(c *config.Config, _ string) { c.PublicURL = "https://pc.example.ts.net" })
	e.put(uid1, docJSON(uid1, "a", nil))
	e.login()
	patch := func(hdr map[string]string) int {
		t.Helper()
		resp, _ := e.browser("PATCH", "/web/api"+item(uid1), fmt.Sprintf(`{"rev":%d,"set":{"note":"x%d"}}`, e.rev(uid1), time.Now().UnixNano()), hdr)
		return resp.StatusCode
	}
	if c := patch(nil); c != 200 {
		t.Fatalf("good request: %d", c)
	}
	for name, hdr := range map[string]map[string]string{
		"no origin":     {"Origin": ""},
		"other site":    {"Origin": "https://evil.example"},
		"other port":    {"Origin": "http://127.0.0.1:1"},
		"no port":       {"Origin": "http://127.0.0.1"},
		"https":         {"Origin": strings.Replace(e.ts.URL, "http:", "https:", 1)},
		"null":          {"Origin": "null"},
		"suffix":        {"Origin": e.ts.URL + ".evil.example"},
		"no x-kirok":    {"X-Kirok": ""},
		"foreign host":  {"Host": "evil.example", "Origin": "http://evil.example"},
		"host trick":    {"Host": "127.0.0.1.evil.example", "Origin": "http://127.0.0.1.evil.example"},
		"public prefix": {"Host": "pc.example.ts.net.evil.example", "Origin": "https://pc.example.ts.net.evil.example"},
	} {
		if c := patch(hdr); c != 403 {
			t.Errorf("%s: %d", name, c)
		}
	}
	if c := patch(map[string]string{"Content-Type": "text/plain"}); c != 415 {
		t.Errorf("text/plain: %d", c)
	}
	if resp, _ := e.browser("GET", "/web/", "", map[string]string{"Host": "evil.example"}); resp.StatusCode != 403 {
		t.Errorf("static with foreign host: %d", resp.StatusCode)
	}

	// Through tailscale serve: https from loopback gets the __Host- cookie.
	login := func(remote, proto, origin string) *httptest.ResponseRecorder {
		t.Helper()
		code := e.phone("POST", "/v1/web/login-code", nil, 200)
		if !strings.HasPrefix(code["url"].(string), "https://pc.example.ts.net/web/#code=") {
			t.Fatalf("url: %v", code)
		}
		rq := httptest.NewRequest("POST", "http://pc.example.ts.net/web/api/login", strings.NewReader(`{"code":"`+code["code"].(string)+`"}`))
		rq.RemoteAddr = remote
		rq.Header.Set("Origin", origin)
		rq.Header.Set("X-Kirok", "1")
		rq.Header.Set("Content-Type", "application/json")
		if proto != "" {
			rq.Header.Set("X-Forwarded-Proto", proto)
		}
		w := httptest.NewRecorder()
		e.s.Handler().ServeHTTP(w, rq)
		return w
	}
	for _, proto := range []string{"https", ""} { // public_url alone says https too
		w := login("127.0.0.1:5000", proto, "https://pc.example.ts.net")
		c := w.Header().Get("Set-Cookie")
		if w.Code != 200 || !strings.HasPrefix(c, "__Host-kirok=") || !strings.Contains(c, "Secure") || !strings.Contains(c, "HttpOnly") || !strings.Contains(c, "SameSite=Strict") || !strings.Contains(c, "Path=/") {
			t.Errorf("https login (%q): %d %s", proto, w.Code, c)
		}
	}
	// Forwarding headers from another machine mean nothing.
	if w := login("192.0.2.7:5000", "https", "https://pc.example.ts.net"); w.Code != 403 {
		t.Errorf("forged X-Forwarded-Proto: %d", w.Code)
	}
	if w := login("127.0.0.1:5000", "http", "https://pc.example.ts.net"); w.Code != 403 {
		t.Errorf("http behind the proxy with an https origin: %d", w.Code)
	}
}

func TestWebLoginLimitPerAddress(t *testing.T) {
	e := newWeb(t, func(c *config.Config, _ string) { c.PublicURL = "https://pc.example.ts.net" })
	now := time.Now()
	e.s.webAuth.now = func() time.Time { return now }
	try := func(from, code string) int {
		t.Helper()
		resp, _ := e.browser("POST", "/web/api/login", `{"code":"`+code+`"}`, map[string]string{"Cookie": "", "X-Forwarded-For": from})
		return resp.StatusCode
	}
	code := func() string { return e.phone("POST", "/v1/web/login-code", nil, 200)["code"].(string) }

	for i := 0; i < loginTries; i++ {
		try("100.64.0.1", "WRONG")
	}
	if c := try("100.64.0.1", code()); c != 429 {
		t.Errorf("the guesser: %d", c)
	}
	// What the client writes before the proxy's entry does not count.
	if c := try("9.9.9.9, 100.64.0.1", code()); c != 429 {
		t.Errorf("the guesser with a made-up chain: %d", c)
	}
	if c := try("100.64.0.2", code()); c != 200 {
		t.Errorf("another address: %d", c)
	}
	// Changing the address does not go on for ever.
	for i := loginTries; i < loginTotal; i++ {
		if c := try(fmt.Sprintf("100.64.1.%d", i), "WRONG"); c != 401 {
			t.Fatalf("try %d: %d", i, c)
		}
	}
	if c := try("100.64.0.3", code()); c != 429 {
		t.Errorf("after %d failures of all: %d", loginTotal, c)
	}
	now = now.Add(loginWindow)
	if c := try("100.64.0.1", code()); c != 200 {
		t.Errorf("a minute later: %d", c)
	}
}

// Without a proxy a local program could name any address and never be limited.
func TestWebLoginLimitWithoutProxy(t *testing.T) {
	for _, public := range []string{"", "http://192.168.0.5:8787"} {
		e := newWeb(t, nil)
		e.s.cfg.PublicURL = public
		host := "127.0.0.1"
		try := func(from string) int {
			t.Helper()
			rq := httptest.NewRequest("POST", "http://"+host+"/web/api/login", strings.NewReader(`{"code":"WRONG"}`))
			rq.RemoteAddr = "127.0.0.1:5000"
			for k, v := range map[string]string{"Origin": "http://" + host, "X-Kirok": "1", "Content-Type": "application/json", "X-Forwarded-For": from} {
				rq.Header.Set(k, v)
			}
			w := httptest.NewRecorder()
			e.s.Handler().ServeHTTP(w, rq)
			return w.Code
		}
		for i := 0; i < loginTries; i++ {
			if c := try(fmt.Sprintf("100.64.0.%d", i)); c != 401 {
				t.Fatalf("%q try %d: %d", public, i, c)
			}
		}
		if c := try("100.64.9.9"); c != 429 {
			t.Errorf("%q: a new forged address is not limited: %d", public, c)
		}
	}
}

func TestClientAddr(t *testing.T) {
	proxied := &Server{cfg: &config.Config{PublicURL: "https://pc.example.ts.net"}}
	for _, public := range []string{"", "http://pc.example.ts.net", "https://", "::"} {
		r := &http.Request{RemoteAddr: "127.0.0.1:5000", Header: http.Header{"X-Forwarded-For": {"100.64.0.7"}}}
		if got := (&Server{cfg: &config.Config{PublicURL: public}}).clientAddr(r); got != "127.0.0.1" {
			t.Errorf("public_url %q: %s", public, got)
		}
	}
	for _, c := range []struct{ remote, forwarded, want string }{
		{"127.0.0.1:5000", "", "127.0.0.1"},
		{"127.0.0.1:5000", "100.64.0.7", "100.64.0.7"},
		{"[::1]:5000", "1.2.3.4, fd7a::1", "fd7a::1"},
		{"127.0.0.1:5000", "not an address", "127.0.0.1"},
		{"192.168.0.9:5000", "100.64.0.7", "192.168.0.9"},
	} {
		r := &http.Request{RemoteAddr: c.remote, Header: http.Header{}}
		if c.forwarded != "" {
			r.Header.Set("X-Forwarded-For", c.forwarded)
		}
		if got := proxied.clientAddr(r); got != c.want {
			t.Errorf("%s %q: %s, want %s", c.remote, c.forwarded, got, c.want)
		}
	}
}

func TestWebLoginCodesAndSessions(t *testing.T) {
	e := newWeb(t, nil)
	now := time.Now()
	e.s.webAuth.now = func() time.Time { return now }
	try := func(code string) int {
		t.Helper()
		resp, _ := e.browser("POST", "/web/api/login", `{"code":"`+code+`"}`, map[string]string{"Cookie": ""})
		return resp.StatusCode
	}
	code := e.phone("POST", "/v1/web/login-code", nil, 200)["code"].(string)
	if c := try(strings.ToLower(strings.Replace(code, "-", " ", 1))); c != 200 {
		t.Fatalf("typed code: %d", c)
	}
	if c := try(code); c != 401 {
		t.Errorf("used twice: %d", c)
	}
	code = e.phone("POST", "/v1/web/login-code", nil, 200)["code"].(string)
	now = now.Add(codeTTL)
	if c := try(code); c != 401 {
		t.Errorf("expired: %d", c)
	}
	code = e.phone("POST", "/v1/web/login-code", nil, 200)["code"].(string)
	for i := 1; i < loginTries; i++ {
		if c := try("WRONG"); c != 401 {
			t.Fatalf("try %d: %d", i, c)
		}
	}
	if c := try(code); c != 429 {
		t.Errorf("after %d failures: %d", loginTries, c)
	}
	now = now.Add(loginWindow)
	if c := try(code); c != 200 {
		t.Errorf("a minute later: %d", c)
	}

	// Two browsers; sessions survive a restart, but not a new token.
	e.login()
	a := e.cookie
	e.login()
	b := e.cookie
	raw, _ := os.ReadFile(filepath.Join(e.root, "library", "sessions.json"))
	if len(raw) == 0 || bytes.Contains(raw, []byte(a)) {
		t.Fatalf("session file: %s", raw)
	}
	again := newWebAuth(e.s.webAuth.dir, token)
	if !again.valid(a) || newWebAuth(e.s.webAuth.dir, "other").valid(a) {
		t.Error("restart or token change")
	}
	status := func(c string) int {
		resp, _ := e.browser("GET", "/web/api/session", "", map[string]string{"Cookie": "kirok_session=" + c})
		return resp.StatusCode
	}
	e.ok("POST", "/logout", `{}`, 200)
	if status(a) != 200 || status(b) != 401 {
		t.Error("logout must end only this browser")
	}
	e.login()
	e.ok("POST", "/logout", `{"all":true}`, 200)
	if status(a) != 401 || status(e.cookie) != 401 {
		t.Error("logout everywhere")
	}
	e.login()
	now = now.Add(sessionTTL)
	if status(e.cookie) != 401 {
		t.Error("session outlived 30 days")
	}
}

func TestLibraryRejects(t *testing.T) {
	e := newWeb(t, nil)
	e.login()
	base := "/v1/library/" + devA + "/docs/"
	doc := docJSON(uid1, "a", nil)
	for name, c := range map[string]struct {
		path string
		body []byte
		sha  string
		want int
	}{
		"hash":        {base + uid1, doc, hashOf([]byte("x")), 422},
		"no hash":     {base + uid1, doc, "", 400},
		"other uid":   {base + uid2, doc, hashOf(doc), 400},
		"bad device":  {"/v1/library/xyz/docs/" + uid1, doc, hashOf(doc), 400},
		"bad uid":     {base + "..%2f..%2fx", doc, hashOf(doc), 400},
		"not json":    {base + uid1, []byte("[1]"), hashOf([]byte("[1]")), 400},
		"wrong types": {base + uid1, docJSON(uid1, "a", map[string]any{"tags": 3}), "auto", 400},
		"8 MiB":       {base + uid1, docJSON(uid1, "a", map[string]any{"x": strings.Repeat("a", 8<<20)}), "auto", 413},
	} {
		if c.sha == "auto" {
			c.sha = hashOf(c.body)
		}
		if resp, b := req(t, "PUT", e.ts.URL+c.path, c.body, map[string]string{"X-Content-SHA256": c.sha}); resp.StatusCode != c.want {
			t.Errorf("%s: %d %s", name, resp.StatusCode, b)
		}
	}
	// More than the 2 MiB of the other routes is fine.
	e.put(uid1, docJSON(uid1, "a", map[string]any{"note": strings.Repeat("가", 1<<20)}))
	e.put(uid2, docJSON(uid2, "b", map[string]any{"base": map[string]string{"title": "t"}}))
	rev := e.rev(uid1)
	for _, set := range []string{
		`{}`, `null`, `{"title":null}`, `{"title":" "}`, `{"title":"a\nb"}`, `{"note":"\u0000"}`, `{"other":"x"}`, `{"tags":"x"}`,
		`{"title":"` + strings.Repeat("가", 201) + `"}`, `{"note":"` + strings.Repeat("a", 20001) + `"}`,
		`{"tags":["` + strings.Repeat("a", 31) + `"]}`, `{"tags":["1","2","3","4","5","6","7","8","9","10","11"]}`,
	} {
		e.ok("PATCH", item(uid1), fmt.Sprintf(`{"rev":%d,"set":%s}`, rev, set), 400)
	}
	e.ok("PATCH", item(uid1), `{"set":{"title":"x"}}`, 400)
	e.ok("PATCH", item(uid2), fmt.Sprintf(`{"rev":%d,"set":{"summary":"x"}}`, e.rev(uid2)), 409)
	e.ok("GET", "/d/"+devB+"/items", "", 404)
	if e.rev(uid1) != rev {
		t.Error("a rejected edit changed the recording")
	}
}

func TestReadableHTTP(t *testing.T) {
	e := newWeb(t, nil)
	base := "/v1/readable/" + devA + "/"
	name := "2026-12-28 1430 제목 [1a1a1a1a].md"
	e.phone("PUT", base+url.PathEscape(name), []byte("본문"), 204)
	if f := e.phone("GET", "/v1/readable/"+devA, nil, 200)["files"].(map[string]any); f[name] != hashOf([]byte("본문")) {
		t.Fatalf("files: %v", f)
	}
	for _, bad := range []string{"..%2fx.md", "%2e%2e%2f%2e%2e%2fx.html", "a%5cb.md", "a.txt", ".x.md", "CON.md", "a%00.md", "a%E2%80%AEb.md"} {
		e.phone("PUT", base+bad, []byte("x"), 400)
	}
	e.phone("DELETE", base+url.PathEscape(name), nil, 204)
	if left, _ := os.ReadDir(filepath.Join(e.root, "Kirok")); len(left) != 0 {
		t.Errorf("left over: %v", left)
	}
}
