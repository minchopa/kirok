package server

import (
	"bytes"
	"context"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

func TestTranscribe(t *testing.T) {
	cfg := config.Default()
	cfg.Token = "tok-123"
	c := &cfg.Transcribe
	c.APIKey = "tok-123"
	c.MaxBodyMB = 1
	c.TimeoutSec = 1
	s := New(cfg, nil, nil, func(context.Context) []provider.Status { return nil })
	defer s.Close()
	handler := s.Handler()
	mock := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer tok-123" {
			t.Error("incorrect runner authorization")
		}
		file, _, err := r.FormFile("file")
		if err != nil {
			t.Error(err)
			return
		}
		defer file.Close()
		data, _ := io.ReadAll(file)
		if string(data) != "audio" || r.FormValue("language") != "ko" || r.FormValue("model") != c.Model || r.FormValue("response_format") != "verbose_json" || r.FormValue("timestamp_granularities[]") != "word" {
			t.Error("wrong upload")
		}
		switch r.URL.Path {
		case "/slow":
			select {
			case <-r.Context().Done():
			case <-time.After(2 * time.Second):
			}
		case "/redirect":
			http.Redirect(w, r, "/ok", 307)
		case "/error":
			http.Error(w, "runner-secret transcript", 500)
		case "/bad":
			io.WriteString(w, `{"error":"runner-secret transcript"}`)
		default:
			io.WriteString(w, `{"text":"안녕","words":[{"word":"안녕","start":0,"end":1.2,"extra":"runner-secret"}],"model":"ignored"}`)
		}
	}))
	defer mock.Close()
	post := func(path string, size, status int, want string) {
		c.URL = mock.URL + path
		var b bytes.Buffer
		m := multipart.NewWriter(&b)
		f, _ := m.CreateFormFile("file", "test.wav")
		f.Write([]byte("audio"))
		if size > 0 {
			f.Write(make([]byte, size))
		}
		m.WriteField("language", "ko")
		m.WriteField("mode", "call")
		m.WriteField("model", "ignored")
		m.Close()
		r := httptest.NewRequest("POST", "/v1/transcribe", &b)
		r.ContentLength = -1
		r.Header.Set("Content-Type", m.FormDataContentType())
		if status != 401 {
			r.Header.Set("Authorization", "Bearer tok-123")
		}
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, r)
		body := w.Body.String()
		if w.Code != status || !strings.Contains(body, want) || strings.Contains(body, "runner-secret") || strings.Contains(body, "transcript") || strings.Contains(body, "ignored") {
			t.Errorf("%s: %d %s", path, w.Code, body)
		}
	}
	post("/ok", 0, 401, "unauthorized")
	post("/ok", 0, 503, "transcribe_disabled")
	c.Enabled = true
	r := httptest.NewRequest("GET", "/v1/health", nil)
	r.Header.Set("Authorization", "Bearer tok-123")
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, r)
	if !strings.Contains(w.Body.String(), `"transcribe":true`) || !strings.Contains(w.Body.String(), `"transcribe_model":"`+c.Model+`"`) {
		t.Fatal(w.Body.String())
	}
	post("/ok", 0, 200, `"words":[{"word":"안녕","start":0,"end":1.2}],"language":"ko","model":"`+c.Model)
	post("/ok", 1<<20, 413, "body_too_large")
	for _, path := range []string{"/redirect", "/error", "/bad"} {
		post(path, 0, 502, "transcribe_failed")
	}
	post("/slow", 0, 504, "transcribe_timeout")
	for _, url := range []string{"http://example.com", "http://169.254.169.254", "http://127.0.0.1@example.com", "file:///etc/passwd"} {
		c.URL = url
		if cfg.Validate() == nil {
			t.Errorf("allowed %s", url)
		}
	}
}
