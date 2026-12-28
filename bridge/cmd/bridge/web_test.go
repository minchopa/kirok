package main

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestRunWeb(t *testing.T) {
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.URL.Path != "/v1/web/login-code" || r.Header.Get("Authorization") != "Bearer tok" {
			w.WriteHeader(401)
			return
		}
		_, _ = w.Write([]byte(`{"code":"ABCD-EFGH","url":"https://pc.example/web/#code=ABCD-EFGH","local_url":"http://127.0.0.1:1/web/#code=ABCD-EFGH"}`))
	}))
	path := filepath.Join(t.TempDir(), "c.yaml")
	_ = os.WriteFile(path, []byte("token: tok\nlisten: "+strings.TrimPrefix(ts.URL, "http://")+"\n"), 0o600)
	var out bytes.Buffer
	if err := runWeb([]string{"--config", path}, &out); err != nil || !strings.HasPrefix(out.String(), "https://pc.example/web/#code=ABCD-EFGH\n") {
		t.Fatalf("%v %s", err, &out)
	}
	ts.Close()
	if err := runWeb([]string{"--config", path}, &out); err == nil || !strings.Contains(err.Error(), "꺼져") || strings.Contains(err.Error(), "\n") {
		t.Errorf("off: %v", err)
	}
}
