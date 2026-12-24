// Package transcribe forwards a bounded upload to a local OpenAI-compatible runner.
package transcribe

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"mime/multipart"
	"net/http"
	"path"
	"strings"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

type Word struct {
	Word  string  `json:"word"`
	Start float64 `json:"start"`
	End   float64 `json:"end"`
}
type Result struct {
	Text     string `json:"text"`
	Words    []Word `json:"words"`
	Language string `json:"language"`
	Model    string `json:"model"`
}

var client = &http.Client{
	Transport:     &http.Transport{Proxy: nil},
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

// uploadIdle is a variable so tests can shorten it.
var uploadIdle = 60 * time.Second

const (
	uploadChunk = 1 << 20
	maxInFlight = 2
)

var (
	inflightSem     = make(chan struct{}, maxInFlight)
	errBodyTooLarge = errors.New("runner body too large")
	errRunnerBusy   = errors.New("runner busy")
	errBadRequest   = errors.New("runner bad request")
)

// uploadDeadlines extends the connection deadlines while a (possibly slow) upload makes progress.
// The server-wide ReadTimeout is only 60s, while a large audio upload may take longer on a slow link.
type uploadDeadlines struct {
	rc        *http.ResponseController
	readIdle  time.Duration
	writeIdle time.Duration
	since     int64
	lastAt    time.Time
}

func newUploadDeadlines(w http.ResponseWriter, timeout time.Duration) *uploadDeadlines {
	d := &uploadDeadlines{rc: http.NewResponseController(w), readIdle: uploadIdle, writeIdle: timeout + 30*time.Second}
	d.extend()
	return d
}

func (d *uploadDeadlines) extend() {
	now := time.Now()
	_ = d.rc.SetReadDeadline(now.Add(d.readIdle))
	_ = d.rc.SetWriteDeadline(now.Add(d.writeIdle))
	d.since, d.lastAt = 0, now
}

// uploadDone keeps only the write deadline. net/http keeps a background read open after the
// body to notice a disconnect, and an expired read deadline there cancels the request while
// the runner is still working.
func (d *uploadDeadlines) uploadDone() {
	_ = d.rc.SetReadDeadline(time.Time{})
	_ = d.rc.SetWriteDeadline(time.Now().Add(d.writeIdle))
}

func (d *uploadDeadlines) progress(n int) {
	if n <= 0 {
		return
	}
	d.since += int64(n)
	if d.since >= uploadChunk || time.Since(d.lastAt) >= d.readIdle/4 {
		d.extend()
	}
}

type uploadReader struct {
	r io.Reader
	d *uploadDeadlines
}

func (r *uploadReader) Read(p []byte) (int, error) {
	if int64(len(p)) > uploadChunk {
		p = p[:uploadChunk]
	}
	n, err := r.r.Read(p)
	r.d.progress(n)
	return n, err
}

func (r *uploadReader) Close() error {
	if c, ok := r.r.(io.Closer); ok {
		return c.Close()
	}
	return nil
}

// Run returns only fixed public error codes. Never forward runner diagnostics.
func Run(w http.ResponseWriter, r *http.Request, c config.TranscribeConfig) (*Result, int, string) {
	if !c.Enabled || c.Validate() != nil {
		return nil, 503, "transcribe_disabled"
	}
	timeout := time.Duration(c.TimeoutSec) * time.Second
	limit := int64(c.MaxBodyMB) << 20
	if r.ContentLength > limit {
		return nil, 413, "body_too_large"
	}
	select {
	case inflightSem <- struct{}{}:
		defer func() { <-inflightSem }()
	default:
		w.Header().Set("Retry-After", "5")
		return nil, 429, "transcribe_busy"
	}
	dl := newUploadDeadlines(w, timeout)
	r.Body = http.MaxBytesReader(w, &uploadReader{r: r.Body, d: dl}, limit)
	// Spill large files to temporary storage so fields can arrive in any order.
	if err := r.ParseMultipartForm(1 << 20); err != nil {
		var large *http.MaxBytesError
		if errors.As(err, &large) || errors.Is(err, multipart.ErrMessageTooLarge) {
			return nil, 413, "body_too_large"
		}
		return nil, 400, "bad_request"
	}
	form := r.MultipartForm
	defer form.RemoveAll()
	// Count trailing bytes even for chunked uploads.
	if _, err := io.Copy(io.Discard, r.Body); err != nil {
		var large *http.MaxBytesError
		if errors.As(err, &large) {
			return nil, 413, "body_too_large"
		}
		return nil, 400, "bad_request"
	}
	files := form.File["file"]
	if len(files) != 1 || files[0].Size == 0 {
		return nil, 400, "bad_request"
	}
	file, err := files[0].Open()
	if err != nil {
		return nil, 500, "upload_failed"
	}
	defer file.Close()
	language := r.PostForm.Get("language")
	transcriptMode := strings.ToLower(strings.TrimSpace(r.PostForm.Get("transcript_mode")))
	if transcriptMode == "" {
		transcriptMode = strings.ToLower(strings.TrimSpace(c.TranscriptMode))
	}
	// mode is a client hint. The runner only receives supported STT fields.
	if len(language) > 64 || len(r.PostForm.Get("mode")) > 64 {
		return nil, 400, "bad_request"
	}
	if transcriptMode != "" && transcriptMode != "clean" && transcriptMode != "verbatim" {
		return nil, 400, "bad_request"
	}
	dl.uploadDone()
	ctx, cancel := context.WithTimeout(r.Context(), timeout)
	defer cancel()
	result, err := forward(ctx, c, file, files[0], language, transcriptMode)
	if errors.Is(err, errBodyTooLarge) {
		return nil, 413, "body_too_large"
	}
	if errors.Is(err, errRunnerBusy) {
		w.Header().Set("Retry-After", "5")
		return nil, 429, "transcribe_busy"
	}
	if errors.Is(err, errBadRequest) {
		return nil, 400, "bad_request"
	}
	if errors.Is(err, context.DeadlineExceeded) || ctx.Err() == context.DeadlineExceeded {
		return nil, 504, "transcribe_timeout"
	}
	if errors.Is(err, context.Canceled) || r.Context().Err() == context.Canceled {
		return nil, 499, "client_cancelled"
	}
	if err != nil {
		return nil, 502, "transcribe_failed"
	}
	return result, 200, ""
}

// safeUploadName mirrors the Android upload allowlist. The runner passes the name to ffmpeg,
// so it must never come from a client-controlled container extension.
func safeUploadName(name string) string {
	name = strings.ReplaceAll(name, "\\", "/")
	ext := strings.TrimPrefix(strings.ToLower(path.Ext(name)), ".")
	if audioExtensions[ext] {
		return "audio." + ext
	}
	return "audio"
}

var audioExtensions = map[string]bool{
	"m4a": true, "mp4": true, "mp3": true, "wav": true, "ogg": true, "opus": true,
	"flac": true, "aac": true, "amr": true, "3gp": true, "webm": true, "mka": true,
	"wma": true, "aiff": true,
}

func forward(ctx context.Context, c config.TranscribeConfig, file io.Reader, h *multipart.FileHeader, language, transcriptMode string) (*Result, error) {
	// Build only the envelope in memory and stream the file between its halves.
	var buf bytes.Buffer
	m := multipart.NewWriter(&buf)
	m.WriteField("model", c.Model)
	m.WriteField("response_format", "verbose_json")
	m.WriteField("timestamp_granularities[]", "word")
	if language != "" {
		m.WriteField("language", language)
	}
	if transcriptMode != "" {
		m.WriteField("transcript_mode", transcriptMode)
	}
	m.CreateFormFile("file", safeUploadName(h.Filename))
	split := buf.Len()
	m.Close()
	body := io.MultiReader(bytes.NewReader(buf.Bytes()[:split]), file, bytes.NewReader(buf.Bytes()[split:]))
	req, err := http.NewRequestWithContext(ctx, "POST", c.URL, body)
	if err != nil {
		return nil, err
	}
	req.ContentLength = int64(buf.Len()) + h.Size
	req.Header.Set("Content-Type", m.FormDataContentType())
	if c.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+c.APIKey)
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	invalid := errors.New("invalid runner response")
	switch resp.StatusCode {
	case 200:
	case 400:
		return nil, errBadRequest
	case 413:
		return nil, errBodyTooLarge
	case 429:
		return nil, errRunnerBusy
	case 504:
		return nil, context.DeadlineExceeded
	default:
		return nil, invalid
	}
	const maxResponse = 16 << 20
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxResponse+1))
	if err != nil {
		return nil, err
	}
	var raw struct {
		Text     *string         `json:"text"`
		Words    []Word          `json:"words"`
		Language string          `json:"language"`
		Duration float64         `json:"duration"`
		Error    json.RawMessage `json:"error"`
	}
	if len(data) > maxResponse || json.Unmarshal(data, &raw) != nil || raw.Text == nil || len(raw.Error) > 0 {
		return nil, invalid
	}
	if raw.Language == "" {
		raw.Language = language
	}
	if len(raw.Words) == 0 {
		raw.Words = []Word{}
		if *raw.Text != "" && raw.Duration > 0 {
			raw.Words = append(raw.Words, Word{Word: *raw.Text, End: raw.Duration})
		}
	}
	return &Result{Text: *raw.Text, Words: raw.Words, Language: raw.Language, Model: c.Model}, nil
}
