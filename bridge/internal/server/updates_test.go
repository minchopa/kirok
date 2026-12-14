package server

import (
	"context"
	"errors"
	"io"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

func TestUpdatesProxy(t *testing.T) {
	cfg := config.Default()
	cfg.Token = token
	s := New(cfg, nil, nil, func(context.Context) []provider.Status { return nil })
	defer s.Close()
	h := s.Handler()
	get := func(path string, auth bool, status int) string {
		t.Helper()
		r := httptest.NewRequest("GET", "/v1/"+path, nil)
		if auth {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != status || strings.Contains(w.Body.String(), "secret") {
			t.Fatalf("%s: %d %s", path, w.Code, w.Body.String())
		}
		return w.Body.String()
	}
	const latest = "updates/latest"
	const asset = "updates/asset/"
	for _, path := range []string{latest, asset + "test.apk"} {
		get(path, false, 401)
		if !strings.Contains(get(path, true, 503), "updates_disabled") {
			t.Fatal("missing disabled code")
		}
	}
	if !strings.Contains(get("health", true, 200), `"updates":false`) {
		t.Fatal("updates enabled by default")
	}
	s.updates.Config.Enabled = true
	if !strings.Contains(get("health", true, 200), `"updates":true`) {
		t.Fatal("missing capability")
	}
	fail := ""
	s.updates.Run = func(ctx context.Context, out io.Writer, args ...string) error {
		if ctx.Done() == nil {
			t.Fatal("missing timeout")
		}
		if args[1] == fail {
			return errors.New("secret")
		}
		var data string
		switch strings.Join(args, " ") {
		case "api repos/Stopthinkingman/kirok/releases/latest":
			data = `{"tag_name":"v1","name":"Kirok","body":"notes","author":"secret","assets":[{"id":1,"name":"test.apk","size":3,"url":"secret"},{"id":2,"name":"SHA256SUMS","size":4},{"id":3,"name":"test.zip","size":2},{"id":4,"name":"../test.apk","size":1},{"id":5,"name":"big.apk","size":157286401}]}`
		case "api repos/Stopthinkingman/kirok/releases/assets/1 -H Accept: application/octet-stream":
			data = "apk"
		case "api repos/Stopthinkingman/kirok/releases/assets/2 -H Accept: application/octet-stream":
			data = "hash"
		default:
			t.Fatalf("unexpected command %v", args)
		}
		_, err := io.WriteString(out, data)
		return err
	}
	if got := strings.TrimSpace(get(latest, true, 200)); got != `{"tag_name":"v1","name":"Kirok","body":"notes","assets":[{"name":"test.apk","size":3,"url":"/v1/updates/asset/test.apk"},{"name":"SHA256SUMS","size":4,"url":"/v1/updates/asset/SHA256SUMS"}]}` {
		t.Fatal(got)
	}
	if get(asset+"test.apk", true, 200) != "apk" || get(asset+"SHA256SUMS", true, 200) != "hash" {
		t.Fatal("wrong asset")
	}
	for _, name := range []string{"%2e%2e%2ftest.apk", "a..apk", "a%5Cb.apk", "a/b.apk", "test.zip", "big.apk", "missing.apk"} {
		get(asset+name, true, 404)
	}
	fail = "repos/Stopthinkingman/kirok/releases/assets/1"
	get(asset+"test.apk", true, 502)
	fail = "repos/Stopthinkingman/kirok/releases/latest"
	get(latest, true, 502)
}
