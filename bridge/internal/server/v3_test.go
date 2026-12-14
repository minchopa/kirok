package server

import (
	"encoding/json"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

const customOK = `{"title":"주간보고","type":"custom","summary":"이번 주 정리","keywords":["보고"],
 "custom_details":{"sections":[{"heading":"한 일","items":["견적"]}],"action_items":["보내기"]},
 "evidence":[{"section":"summary","index":0,"sub":-1,"u":[1,99]}]}`

func waitJob(t *testing.T, url, id string) map[string]any {
	t.Helper()
	for i := 0; i < 100; i++ {
		_, m := do(t, "GET", url+id, "Bearer "+token, nil)
		if m["status"] == "done" || m["status"] == "failed" {
			return m
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("job did not finish")
	return nil
}

func TestCustomTemplateNotesEvidence(t *testing.T) {
	var prompts []string
	ts := newTestServer(t, func(name string, r provider.Request) (json.RawMessage, error) {
		prompts = append(prompts, r.Prompt)
		return json.RawMessage(customOK), nil
	})
	b := body("k1", map[string]any{
		"template":         "custom",
		"transcript":       "[u0 00:01] 나: 안녕\n[u1 00:05] 김팀장: 견적",
		"custom_template":  map[string]any{"name": "주간보고", "instructions": "보고 형식", "sections": []string{"한 일"}},
		"notes":            []map[string]string{{"t": "00:05", "kind": "note", "text": "견적 얘기"}},
		"include_evidence": true,
		"language":         "ko",
	})
	resp, m := do(t, "POST", ts.URL+"/v1/summaries", "Bearer "+token, b)
	if resp.StatusCode != http.StatusAccepted {
		t.Fatalf("status %d %v", resp.StatusCode, m)
	}
	done := waitJob(t, ts.URL+"/v1/summaries/", m["job_id"].(string))
	res := done["result"].(map[string]any)
	if res["type"] != "custom" || res["custom_details"] == nil {
		t.Fatalf("result %v", res)
	}
	ev := res["evidence"].([]any)
	if len(ev) != 1 || len(ev[0].(map[string]any)["u"].([]any)) != 1 {
		t.Errorf("evidence must drop numbers beyond the transcript: %v", ev)
	}
	if !strings.Contains(prompts[0], "<notes>") || !strings.Contains(prompts[0], "[근거]") {
		t.Error("prompt must include notes and evidence instructions")
	}

	// Same key, different notes → not served from cache.
	b2 := body("k1", map[string]any{
		"template":         "custom",
		"transcript":       "[u0 00:01] 나: 안녕\n[u1 00:05] 김팀장: 견적",
		"custom_template":  map[string]any{"name": "주간보고", "instructions": "보고 형식", "sections": []string{"한 일"}},
		"notes":            []map[string]string{{"t": "00:05", "kind": "note", "text": "다른 메모"}},
		"include_evidence": true,
		"language":         "ko",
	})
	resp, m = do(t, "POST", ts.URL+"/v1/summaries", "Bearer "+token, b2)
	if resp.StatusCode != http.StatusAccepted {
		t.Fatalf("changed notes must create a new job, got %d", resp.StatusCode)
	}
	waitJob(t, ts.URL+"/v1/summaries/", m["job_id"].(string))
	// Identical request → cached 200.
	resp, _ = do(t, "POST", ts.URL+"/v1/summaries", "Bearer "+token, b2)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("identical request must hit the cache, got %d", resp.StatusCode)
	}
}

func TestV3FieldValidation(t *testing.T) {
	ts := newTestServer(t, func(string, provider.Request) (json.RawMessage, error) { return nil, nil })
	cases := []map[string]any{
		{"template": "custom"},
		{"template": "custom", "custom_template": map[string]any{"name": "", "instructions": "x"}},
		{"language": "xx"},
		{"notes": []map[string]string{{"kind": "exec", "text": "a"}}},
		{"glossary": []map[string]any{{"term": strings.Repeat("a", 61)}}},
	}
	for i, c := range cases {
		resp, m := do(t, "POST", ts.URL+"/v1/summaries", "Bearer "+token, body("v", c))
		if resp.StatusCode != http.StatusBadRequest || m["error_code"] != "bad_request" {
			t.Errorf("case %d: %d %v", i, resp.StatusCode, m)
		}
		if msg, _ := m["error_message"].(string); strings.Contains(msg, strings.Repeat("a", 61)) {
			t.Errorf("case %d: error echoes input", i)
		}
	}
}

func TestOldRequestUnchangedKeyAndPrompt(t *testing.T) {
	var calls atomic.Int32
	var prompt string
	ts := newTestServer(t, func(name string, r provider.Request) (json.RawMessage, error) {
		calls.Add(1)
		prompt = r.Prompt
		return json.RawMessage(`{"title":"t","type":"call","summary":"s","keywords":[],"call_details":{"counterparty":"","purpose":"","commitments":[],"my_todos":[],"their_todos":[]}}`), nil
	})
	_, m := do(t, "POST", ts.URL+"/v1/summaries", "Bearer "+token, body("old", nil))
	waitJob(t, ts.URL+"/v1/summaries/", m["job_id"].(string))
	if strings.Contains(prompt, "<notes>") || strings.Contains(prompt, "<glossary>") || strings.Contains(prompt, "[근거]") {
		t.Error("v0.2 request must not get v0.3 prompt blocks")
	}
}

func TestPolishEndpoint(t *testing.T) {
	ts := newTestServer(t, func(name string, r provider.Request) (json.RawMessage, error) {
		if !strings.Contains(r.Prompt, "<utterances>") {
			return nil, provider.Errorf(provider.CodeInvalidOutput, "wrong prompt")
		}
		return json.RawMessage(`{"utterances":[{"u":12,"text":"저희가 생각한 것은 이렇습니다."}]}`), nil
	})
	b, _ := json.Marshal(map[string]any{"idempotency_key": "p1", "utterances": []map[string]any{{"u": 12, "text": "어 그니까 저희가 저희가 생각한 거는 이렇습니다"}}})
	resp, m := do(t, "POST", ts.URL+"/v1/polish", "Bearer "+token, b)
	if resp.StatusCode != http.StatusAccepted {
		t.Fatalf("%d %v", resp.StatusCode, m)
	}
	id := m["job_id"].(string)
	done := waitJob(t, ts.URL+"/v1/polish/", id)
	if done["status"] != "done" {
		t.Fatalf("polish failed: %v", done)
	}
	// A polish id is not visible as a summary.
	if resp, _ := do(t, "GET", ts.URL+"/v1/summaries/"+id, "Bearer "+token, nil); resp.StatusCode != http.StatusNotFound {
		t.Errorf("polish job leaked into /v1/summaries: %d", resp.StatusCode)
	}
	bad, _ := json.Marshal(map[string]any{"idempotency_key": "p2", "utterances": []map[string]any{}})
	if resp, _ := do(t, "POST", ts.URL+"/v1/polish", "Bearer "+token, bad); resp.StatusCode != http.StatusBadRequest {
		t.Errorf("empty utterances must be 400, got %d", resp.StatusCode)
	}
}

func TestPolishRejectsSummarizedOutput(t *testing.T) {
	ts := newTestServer(t, func(name string, r provider.Request) (json.RawMessage, error) {
		return json.RawMessage(`{"utterances":[{"u":1,"text":"요약"}]}`), nil // far below 30%
	})
	b, _ := json.Marshal(map[string]any{"idempotency_key": "p3", "utterances": []map[string]any{{"u": 1, "text": strings.Repeat("긴 문장입니다 ", 10)}}})
	_, m := do(t, "POST", ts.URL+"/v1/polish", "Bearer "+token, b)
	done := waitJob(t, ts.URL+"/v1/polish/", m["job_id"].(string))
	if done["status"] != "failed" || done["error_code"] != provider.CodeInvalidOutput {
		t.Fatalf("length-ratio violation must fail: %v", done)
	}
}

func TestMultiAsk(t *testing.T) {
	ts := newTestServer(t, func(name string, r provider.Request) (json.RawMessage, error) {
		if !strings.Contains(r.Prompt, "<sources>") || !strings.Contains(string(r.Schema), `"ref"`) {
			return nil, provider.Errorf(provider.CodeInvalidOutput, "not multi")
		}
		return json.RawMessage(`{"answer":"1월 15일입니다.","citations":[{"ref":"r1","u":41,"t":"14:20","quote":"1월 15일까지는"},{"ref":"r9","u":1,"t":"","quote":"없는 녹음"}],"follow_ups":[]}`), nil
	})
	b, _ := json.Marshal(map[string]any{
		"question": "납기가 언제였지?",
		"sources": []map[string]string{
			{"ref": "r1", "title": "A사 회의", "recorded_at": "2026-12-03", "summary": "납기 논의", "excerpt": "[u41 14:20] 나: 1월 15일까지는"},
			{"ref": "r2", "title": "통화", "summary": "", "excerpt": ""},
		},
	})
	resp, m := do(t, "POST", ts.URL+"/v1/ask", "Bearer "+token, b)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("%d %v", resp.StatusCode, m)
	}
	cits := m["citations"].([]any)
	if len(cits) != 1 || cits[0].(map[string]any)["ref"] != "r1" || cits[0].(map[string]any)["u"] != float64(41) {
		t.Fatalf("citations %v", cits)
	}
	badRef, _ := json.Marshal(map[string]any{"question": "q", "sources": []map[string]string{{"ref": "recording-17"}}})
	if resp, _ := do(t, "POST", ts.URL+"/v1/ask", "Bearer "+token, badRef); resp.StatusCode != http.StatusBadRequest {
		t.Errorf("non r<n> ref must be 400, got %d", resp.StatusCode)
	}
}
