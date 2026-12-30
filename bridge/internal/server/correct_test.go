package server

import (
	"encoding/json"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

const correctText = "벨로나 출시는 다음 주입니다 그래서 오늘 회의에서는 다음 달 일정과 준비물을 하나씩 확인했습니다"

func correctBody(key string, utts []map[string]any) []byte {
	b, _ := json.Marshal(map[string]any{"idempotency_key": key, "utterances": utts, "glossary": []map[string]any{{"term": "벨로라", "misheard": []string{"벨로나"}}}})
	return b
}

func TestCorrectEndpoint(t *testing.T) {
	var calls atomic.Int32
	ts := newTestServer(t, func(name string, r provider.Request) (json.RawMessage, error) {
		calls.Add(1)
		if !strings.Contains(r.Prompt, "잘못 들린 말") || !strings.Contains(r.Prompt, "<glossary>") || !strings.Contains(string(r.Schema), `"corrections"`) {
			return nil, provider.Errorf(provider.CodeInvalidOutput, "wrong prompt")
		}
		return json.RawMessage(`{"corrections":[{"u":7,"from":"벨로나","to":"벨로라","kind":"name","confidence":"high","reason":"용어집 표기"},{"u":7,"from":"없는말","to":"있는말","kind":"name","confidence":"high","reason":""}]}`), nil
	})
	b := correctBody("c1", []map[string]any{{"u": 7, "text": correctText}})
	resp, m := do(t, "POST", ts.URL+"/v1/correct", "Bearer "+token, b)
	if resp.StatusCode != http.StatusAccepted {
		t.Fatalf("%d %v", resp.StatusCode, m)
	}
	id := m["job_id"].(string)
	done := waitJob(t, ts.URL+"/v1/correct/", id)
	if done["status"] != "done" {
		t.Fatalf("correct failed: %v", done)
	}
	items := done["result"].(map[string]any)["corrections"].([]any)
	if len(items) != 1 || items[0].(map[string]any)["to"] != "벨로라" {
		t.Fatalf("validated result expected: %v", items)
	}
	// Same key and input → cached result, no second CLI call.
	resp, m = do(t, "POST", ts.URL+"/v1/correct", "Bearer "+token, b)
	if resp.StatusCode != http.StatusOK || m["job_id"] != id || calls.Load() != 1 {
		t.Fatalf("idempotent reuse: %d %v calls=%d", resp.StatusCode, m, calls.Load())
	}
	// A correct id is not visible as polish or summary, and vice versa.
	for _, p := range []string{"/v1/polish/", "/v1/summaries/"} {
		if resp, _ := do(t, "GET", ts.URL+p+id, "Bearer "+token, nil); resp.StatusCode != http.StatusNotFound {
			t.Errorf("correct job leaked into %s: %d", p, resp.StatusCode)
		}
	}
	pb, _ := json.Marshal(map[string]any{"idempotency_key": "p1", "utterances": []map[string]any{{"u": 1, "text": "어 그니까 저희가 생각한 거는 이렇습니다"}}})
	_, pm := do(t, "POST", ts.URL+"/v1/polish", "Bearer "+token, pb)
	if resp, _ := do(t, "GET", ts.URL+"/v1/correct/"+pm["job_id"].(string), "Bearer "+token, nil); resp.StatusCode != http.StatusNotFound {
		t.Errorf("polish id must be 404 under /v1/correct: %d", resp.StatusCode)
	}
	// Bad input and missing auth.
	for _, bad := range [][]byte{correctBody("c2", nil), correctBody("", []map[string]any{{"u": 1, "text": "가나"}}), correctBody("c3", []map[string]any{{"u": 1, "text": "가"}, {"u": 1, "text": "나"}})} {
		if resp, _ := do(t, "POST", ts.URL+"/v1/correct", "Bearer "+token, bad); resp.StatusCode != http.StatusBadRequest {
			t.Errorf("want 400, got %d", resp.StatusCode)
		}
	}
	if resp, _ := do(t, "POST", ts.URL+"/v1/correct", "", b); resp.StatusCode != http.StatusUnauthorized {
		t.Errorf("unauthenticated correct must be 401, got %d", resp.StatusCode)
	}
	if resp, _ := do(t, "GET", ts.URL+"/v1/correct/"+id, "Bearer wrong", nil); resp.StatusCode != http.StatusUnauthorized {
		t.Errorf("unauthenticated get must be 401, got %d", resp.StatusCode)
	}
}

func TestCorrectBatchCapFailsTheJob(t *testing.T) {
	ts := newTestServer(t, func(name string, r provider.Request) (json.RawMessage, error) {
		return json.RawMessage(`{"corrections":[{"u":1,"from":"가나다라마","to":"가나다라바","kind":"homophone","confidence":"high","reason":""}]}`), nil
	})
	b := correctBody("cap", []map[string]any{{"u": 1, "text": strings.TrimSpace(strings.Repeat("가나다라마 ", 9))}})
	_, m := do(t, "POST", ts.URL+"/v1/correct", "Bearer "+token, b)
	done := waitJob(t, ts.URL+"/v1/correct/", m["job_id"].(string))
	if done["status"] != "failed" || done["error_code"] != provider.CodeInvalidOutput {
		t.Fatalf("over-cap batch must fail as invalid_output: %v", done)
	}
}

func TestHealthAdvertisesCorrect(t *testing.T) {
	ts := newTestServer(t, func(string, provider.Request) (json.RawMessage, error) { return nil, nil })
	_, m := do(t, "GET", ts.URL+"/v1/health", "Bearer "+token, nil)
	c := m["capabilities"].(map[string]any)
	lim := c["limits"].(map[string]any)
	if m["version"] != "0.10.0" || c["correct"] != true || lim["correct_utterances"] != float64(60) {
		t.Fatalf("health: %v", m)
	}
}
