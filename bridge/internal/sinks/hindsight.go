package sinks

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

type obj = map[string]any
type httpError struct {
	status int
	retry  time.Duration
}

func (httpError) Error() string { return "sink HTTP failure" }

var client = &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}

func request(ctx context.Context, method, endpoint, token string, body obj, out any) error {
	b, err := json.Marshal(body)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, method, endpoint, bytes.NewReader(b))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("Notion-Version", "2025-09-03")
	}
	res, err := client.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	if res.StatusCode/100 != 2 {
		seconds, _ := strconv.Atoi(res.Header.Get("Retry-After"))
		return httpError{res.StatusCode, time.Duration(seconds) * time.Second}
	}
	if out != nil {
		return json.NewDecoder(res.Body).Decode(out)
	}
	return nil
}

type hindsight struct{ base, bank string }

func (h hindsight) Name() string { return "hindsight" }
func (h hindsight) Deliver(ctx context.Context, r Record) error {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	if h.base == "" {
		h.base = "http://127.0.0.1:8888"
	}
	if h.bank == "" {
		h.bank = "shared"
	}
	u, err := url.Parse(h.base)
	if err != nil || u.User != nil || u.RawQuery != "" || u.Fragment != "" || (!net.ParseIP(u.Hostname()).IsLoopback() && u.Hostname() != "localhost") {
		return errors.New("expected loopback")
	}
	doc := render(r)
	item := obj{"content": "[Kirok / " + doc.Type + "] " + doc.Title + "\n" + doc.Body, "context": "Kirok 녹음 요약", "document_id": r.key(), "update_mode": "replace", "tags": []string{"kirok", doc.Type}, "metadata": obj{"source": "kirok-bridge", "recording_id": r.ID}}
	if _, err := time.Parse(time.RFC3339, r.Meta.RecordedAt); err == nil {
		item["timestamp"] = r.Meta.RecordedAt
	}
	data, _ := json.Marshal(item)
	sum := sha256.Sum256(data)
	sum[6] = sum[6]&15 | 0x50
	sum[8] = sum[8]&63 | 0x80
	id := fmt.Sprintf("%x-%x-%x-%x-%x", sum[:4], sum[4:6], sum[6:8], sum[8:10], sum[10:16])
	return request(ctx, "POST", strings.TrimRight(h.base, "/")+"/v1/default/banks/"+url.PathEscape(h.bank)+"/memories", "", obj{"async": true, "operation_id": id, "items": []obj{item}}, nil)
}
