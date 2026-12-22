package transcribe

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

// front starts a proxy in front of a runner that reads the upload and then calls work. The idle limit is short, so a
// "long" transcription takes milliseconds here.
func front(t *testing.T, timeoutSec int, work func(w http.ResponseWriter, r *http.Request)) (url string, codes chan string) {
	t.Helper()
	old := uploadIdle
	uploadIdle = 100 * time.Millisecond
	runner := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.Copy(io.Discard, r.Body)
		work(w, r)
	}))
	c := config.Default().Transcribe
	c.Enabled, c.URL, c.TimeoutSec = true, runner.URL, timeoutSec
	codes = make(chan string, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		res, status, code := Run(w, r, c)
		codes <- code
		w.WriteHeader(status)
		json.NewEncoder(w).Encode(map[string]any{"code": code, "result": res})
	}))
	t.Cleanup(func() { srv.Close(); runner.Close(); uploadIdle = old })
	return srv.URL, codes
}

func upload(t *testing.T, ctx context.Context, url string) (*http.Response, error) {
	t.Helper()
	var b bytes.Buffer
	m := multipart.NewWriter(&b)
	f, _ := m.CreateFormFile("file", "a.wav")
	f.Write([]byte("audio"))
	m.Close()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, &b)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", m.FormDataContentType())
	return http.DefaultClient.Do(req)
}

// A runner that works longer than the upload idle limit must not lose the request.
func TestRunnerMayOutliveUploadIdle(t *testing.T) {
	url, _ := front(t, 60, func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(400 * time.Millisecond)
		io.WriteString(w, `{"text":"ok","words":[]}`)
	})
	resp, err := upload(t, context.Background(), url)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if body, _ := io.ReadAll(resp.Body); resp.StatusCode != 200 {
		t.Fatalf("got %d %s", resp.StatusCode, body)
	}
}

// Without a read deadline a phone that hangs up still stops the runner.
func TestClientDisconnectCancelsRunner(t *testing.T) {
	started, stopped := make(chan struct{}), make(chan struct{})
	url, codes := front(t, 60, func(w http.ResponseWriter, r *http.Request) {
		close(started)
		select {
		case <-r.Context().Done():
			close(stopped)
		case <-time.After(5 * time.Second):
		}
	})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() {
		<-started
		time.Sleep(250 * time.Millisecond) // past the idle limit
		cancel()
	}()
	if resp, err := upload(t, ctx, url); err == nil {
		resp.Body.Close()
		t.Fatalf("got a response (%d) before the hang-up", resp.StatusCode)
	}
	select {
	case <-stopped:
	case <-time.After(3 * time.Second):
		t.Fatal("the runner request was not cancelled")
	}
	if code := <-codes; code != "client_cancelled" {
		t.Fatalf("got %q", code)
	}
	if ctx.Err() == nil {
		t.Fatal("cancelled before the client hung up")
	}
}

// timeout_sec stays the upper limit of the whole transcription.
func TestTimeoutStillEndsALongTranscription(t *testing.T) {
	url, _ := front(t, 1, func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-r.Context().Done():
		case <-time.After(5 * time.Second):
		}
	})
	start := time.Now()
	resp, err := upload(t, context.Background(), url)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusGatewayTimeout {
		t.Fatalf("got %d", resp.StatusCode)
	}
	if d := time.Since(start); d < 900*time.Millisecond || d > 3*time.Second {
		t.Fatalf("ended after %v", d)
	}
}
