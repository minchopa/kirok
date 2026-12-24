package transcribe

import (
	"bytes"
	"context"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

func TestForwardSanitizesUploadName(t *testing.T) {
	for _, tc := range []struct{ name, want string }{
		{"evil.m3u8", "audio"},
		{"../evil.m3u8", "audio"},
		{"voice.WAV", "audio.wav"},
		{"audio", "audio"},
		{"clip.mp3", "audio.mp3"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			got := make(chan string, 1)
			runner := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				f, h, err := r.FormFile("file")
				if err != nil {
					t.Errorf("runner form: %v", err)
					return
				}
				io.Copy(io.Discard, f)
				f.Close()
				got <- h.Filename
				io.WriteString(w, `{"text":"ok","words":[]}`)
			}))
			defer runner.Close()

			var body bytes.Buffer
			m := multipart.NewWriter(&body)
			part, _ := m.CreateFormFile("file", tc.name)
			part.Write([]byte("audio"))
			m.Close()
			req := httptest.NewRequest(http.MethodPost, "/", &body)
			req.Header.Set("Content-Type", m.FormDataContentType())
			if err := req.ParseMultipartForm(1 << 20); err != nil {
				t.Fatal(err)
			}
			h := req.MultipartForm.File["file"][0]
			f, err := h.Open()
			if err != nil {
				t.Fatal(err)
			}
			defer f.Close()
			c := config.Default().Transcribe
			c.URL = runner.URL
			if _, err := forward(context.Background(), c, f, h, "", ""); err != nil {
				t.Fatal(err)
			}
			if name := <-got; name != tc.want {
				t.Fatalf("runner got filename %q, want %q", name, tc.want)
			}
		})
	}
}
