package server

import (
	"bytes"
	"context"
	"encoding/json"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/ask"
	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/jobs"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

// orderServer runs a bridge on its own config file. run is called with the provider each job starts with.
func orderServer(t *testing.T, run func(name string)) (url, path string) {
	t.Helper()
	path = filepath.Join(t.TempDir(), "config.yaml")
	if err := os.WriteFile(path, []byte("token: "+token+"\nfallback_order: [agy, claude, codex]\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := config.Load(path)
	if err != nil {
		t.Fatal(err)
	}
	factory := func(name string) provider.Provider {
		return fakeProvider{name: name, fn: func(provider.Request) (json.RawMessage, error) {
			run(name)
			return json.RawMessage(callJSON), nil
		}}
	}
	m := jobs.New(factory, 32, 5*time.Second, time.Hour)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	go m.Run(ctx)
	s := New(cfg, m, ask.New(factory, 5*time.Second), func(context.Context) []provider.Status { return nil })
	s.AllowProviderOrder(path)
	ts := httptest.NewServer(s.Handler())
	t.Cleanup(ts.Close)
	return ts.URL, path
}

func putOrder(t *testing.T, url, body string) (int, map[string]any) {
	resp, m := do(t, "PUT", url+"/v1/providers/order", "Bearer "+token, []byte(body))
	return resp.StatusCode, m
}

func TestProviderOrderAppliesToTheNextJobs(t *testing.T) {
	started, release := make(chan string, 8), make(chan struct{}, 8)
	url, path := orderServer(t, func(name string) { started <- name; <-release })
	auth := "Bearer " + token
	do(t, "POST", url+"/v1/summaries", auth, body("running", nil))
	if got := <-started; got != "agy" {
		t.Fatalf("first job uses %s", got)
	}
	do(t, "POST", url+"/v1/summaries", auth, body("queued", nil))
	code, m := putOrder(t, url, `{"fallback_order":["codex","agy","claude"]}`)
	if code != 200 || !reflect.DeepEqual(m["fallback_order"], []any{"codex", "agy", "claude"}) {
		t.Fatalf("%d %v", code, m)
	}
	do(t, "POST", url+"/v1/summaries", auth, body("next", nil))
	do(t, "POST", url+"/v1/summaries", auth, body("own order", map[string]any{"fallback_order": []string{"claude"}}))
	for _, want := range []string{"agy", "codex", "claude"} { // queued before, after, and with its own order
		release <- struct{}{}
		if got := <-started; got != want {
			t.Fatalf("job uses %s, want %s", got, want)
		}
	}
	release <- struct{}{}
	for _, route := range []struct{ path, body string }{
		{"/v1/polish", `{"idempotency_key":"p","utterances":[{"i":0,"speaker":"A","text":"음 그래요"}]}`},
		{"/v1/correct", `{"idempotency_key":"c","utterances":[{"i":0,"speaker":"A","text":"음 그래요"}]}`},
		{"/v1/ask", `{"question":"뭐라고 했나요?","transcript":"화자1: 내일 갈게요."}`},
	} {
		go func() {
			req := httptest.NewRequest("POST", url+route.path, strings.NewReader(route.body))
			req.RequestURI = ""
			req.Header.Set("Authorization", auth)
			if resp, err := http.DefaultClient.Do(req); err == nil {
				resp.Body.Close()
			}
		}()
		select {
		case got := <-started:
			if got != "codex" {
				t.Fatalf("%s uses %s", route.path, got)
			}
		case <-time.After(5 * time.Second):
			t.Fatalf("%s did not start", route.path)
		}
		// Polish and correct may retry with the next provider, as the fake answer is no valid result for them.
		for drained := false; !drained; {
			release <- struct{}{}
			select {
			case <-started:
			case <-time.After(200 * time.Millisecond):
				drained = true
			}
		}
		for len(release) > 0 {
			<-release
		}
	}
	_, health := do(t, "GET", url+"/v1/health", auth, nil)
	if !reflect.DeepEqual(health["fallback_order"], []any{"codex", "agy", "claude"}) || health["capabilities"].(map[string]any)["provider_order"] != true {
		t.Fatalf("health %v", health)
	}
	if saved, err := config.Load(path); err != nil || saved.FallbackOrder[0] != "codex" || saved.Token != token {
		t.Fatalf("saved %v %v", saved, err)
	}
}

func TestProviderOrderRefusals(t *testing.T) {
	var logs bytes.Buffer
	log.SetOutput(&logs)
	defer log.SetOutput(os.Stderr)
	url, path := orderServer(t, func(string) {})
	before, _ := os.ReadFile(path)
	for _, c := range []struct {
		body string
		code int
	}{
		{`{"fallback_order":[]}`, 400}, {`{}`, 400}, {`null`, 400}, {``, 400}, {`[]`, 400},
		{`{"fallback_order":["agy","claude"]}`, 400},
		{`{"fallback_order":["agy","claude","claude"]}`, 400},
		{`{"fallback_order":["agy","claude","codex","agy"]}`, 400},
		{`{"fallback_order":["agy","claude","sh"]}`, 400},
		{`{"fallback_order":["claude","agy","codex"],"providers":{"agy":{"disabled":true}}}`, 400},
		{`{"fallback_order":["claude","agy","codex"]} {}`, 400},
		{`{"fallback_order":["` + strings.Repeat("a", maxOrderBytes) + `"]}`, 413},
	} {
		if code, m := putOrder(t, url, c.body); code != c.code {
			t.Errorf("%.80s: %d %v", c.body, code, m)
		}
	}
	good := []byte(`{"fallback_order":["claude","agy","codex"]}`)
	if resp, _ := do(t, "PUT", url+"/v1/providers/order", "", good); resp.StatusCode != 401 {
		t.Errorf("without a token: %d", resp.StatusCode)
	}
	if resp, _ := do(t, "PUT", url+"/v1/providers/order", "Bearer wrong", good); resp.StatusCode != 401 {
		t.Errorf("with a wrong token: %d", resp.StatusCode)
	}
	if after, _ := os.ReadFile(path); !bytes.Equal(before, after) {
		t.Fatal("a refused request changed the file")
	}
	// A file that cannot be saved: the order in effect stays.
	if err := os.WriteFile(path, []byte("token: "+token+"\n  broken: ["), 0o600); err != nil {
		t.Fatal(err)
	}
	if code, m := putOrder(t, url, string(good)); code != 500 || m["error_code"] != "save_failed" {
		t.Errorf("%d %v", code, m)
	}
	if _, h := do(t, "GET", url+"/v1/health", "Bearer "+token, nil); h["fallback_order"].([]any)[0] != "agy" {
		t.Errorf("order in effect %v", h["fallback_order"])
	}
	// Taken out by hand: refused until the restart.
	os.WriteFile(path, []byte("token: "+token+"\nfallback_order: [claude]\n"), 0o600)
	if code, m := putOrder(t, url, string(good)); code != 409 || m["error_code"] != "config_changed" {
		t.Errorf("%d %v", code, m)
	}
	if strings.Contains(logs.String(), token) {
		t.Error("the token was logged")
	}
}

func TestProviderOrderIsNotOfferedWithoutAConfigFile(t *testing.T) {
	ts := newTestServer(t, func(string, provider.Request) (json.RawMessage, error) { return json.RawMessage(callJSON), nil })
	if code, _ := putOrder(t, ts.URL, `{"fallback_order":["claude","agy","codex"]}`); code != 404 {
		t.Fatalf("status %d", code)
	}
	if _, h := do(t, "GET", ts.URL+"/v1/health", "Bearer "+token, nil); h["capabilities"].(map[string]any)["provider_order"] != false {
		t.Fatal("offered")
	}
}

func TestProviderOrderConcurrently(t *testing.T) {
	url, path := orderServer(t, func(string) {})
	orders := []string{`["agy","claude","codex"]`, `["codex","claude","agy"]`, `["claude","codex","agy"]`}
	var wg sync.WaitGroup
	for i := range 12 {
		wg.Add(2)
		go func() {
			defer wg.Done()
			if code, m := putOrder(t, url, `{"fallback_order":`+orders[i%3]+`}`); code != 200 {
				t.Errorf("%d %v", code, m)
			}
		}()
		go func() {
			defer wg.Done()
			do(t, "GET", url+"/v1/health", "Bearer "+token, nil)
			do(t, "POST", url+"/v1/summaries", "Bearer "+token, body(string(rune('a'+i)), nil))
		}()
	}
	wg.Wait()
	_, h := do(t, "GET", url+"/v1/health", "Bearer "+token, nil)
	saved, err := config.Load(path)
	if err != nil {
		t.Fatal(err)
	}
	inEffect, _ := json.Marshal(h["fallback_order"])
	onDisk, _ := json.Marshal(saved.FallbackOrder)
	if !bytes.Equal(inEffect, onDisk) {
		t.Fatalf("in effect %s, on disk %s", inEffect, onDisk)
	}
}
