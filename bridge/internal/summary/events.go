package summary

// Events (bridge 0.8.0): appointments found in the transcript. Like
// evidence, the schema and prompt mention them only when requested, and a
// broken value never fails the summary.

import (
	"fmt"
	"strings"
	"time"
)

// Output clamps for events.
const (
	MaxEvents     = 20
	MaxEventTitle = 100 // runes
	MaxEventWhen  = 100
	MaxEventNote  = 300
)

func eventsSchema() obj {
	return arrOf(object(obj{
		"title": str(), "date": str(), "start": str(), "end": str(),
		"end_date": str(), "when": str(), "note": str(),
	}, "title", "date", "start", "end", "end_date", "when", "note"))
}

const eventsRules = `
[일정]
- events: 앞으로 있을 모임·회의·예약·행사·마감처럼 달력에 적을 일. 최대 20개, 없으면 빈 배열.
- 이미 지난 일을 이야기한 것, 취소된 일, 정해지지 않은 가정은 넣지 않는다.
- "언제까지 하기" 같은 할 일을 유형별 섹션에 이미 적었으면 events에 다시 적지 않는다. 모임·예약처럼 정해진 때에 하는 일은 할 일과 겹쳐도 넣는다.
- 모든 필드는 문자열이고 모르면 빈 문자열이다. title은 짧은 일정 이름.
- date: YYYY-MM-DD. 말한 날짜를 녹음한 날 기준으로 확실히 풀 수 있을 때만 채우고, 아니면 비운다. 지어내지 마라. date·start·end·end_date에는 추정표기를 쓰지 않는다.
- end_date: 여러 날 걸치는 일정의 마지막 날(YYYY-MM-DD), 하루짜리면 빈 문자열.
- start, end: 24시간 HH:MM. 오전·오후를 말하지 않았고 문맥으로도 모르면 비운다. 끝나는 때를 말하지 않았으면 end를 비운다.
- when: 전사문에서 말한 시간 표현 그대로. note: 장소·준비물처럼 일정에 필요한 말만 짧게.
- 반복되는 일정은 가장 가까운 한 번만 적고 when에 반복 표현을 남긴다.
`

var weekdays = [...]string{"일", "월", "화", "수", "목", "금", "토"}

// eventsGuidance adds a small calendar to the rules, because models are
// unreliable at weekday arithmetic. Only values formatted from a parsed
// time are written here, never the request's own text.
func eventsGuidance(recordedAt string) string {
	t, err := time.Parse(time.RFC3339, strings.TrimSpace(recordedAt))
	if err != nil {
		return eventsRules + "- 녹음한 날을 모른다. 내일·금요일처럼 녹음한 날이 있어야 풀 수 있는 날짜는 date를 비운다.\n"
	}
	day := func(d time.Time) string { return d.Format("2006-01-02") + "(" + weekdays[d.Weekday()] + ")" }
	var b strings.Builder
	b.WriteString(eventsRules)
	fmt.Fprintf(&b, "- 녹음한 때는 %s %s이다. 내일은 %s, 모레는 %s이다. 한 주는 월요일에 시작한다.\n",
		day(t), t.Format("15:04"), day(t.AddDate(0, 0, 1)), day(t.AddDate(0, 0, 2)))
	monday := t.AddDate(0, 0, -(int(t.Weekday())+6)%7)
	for w, name := range []string{"이번 주", "다음 주", "다다음 주"} {
		days := make([]string, 7)
		for i := range days {
			days[i] = day(monday.AddDate(0, 0, 7*w+i))
		}
		b.WriteString("  " + name + ": " + strings.Join(days, " ") + "\n")
	}
	return b.String()
}

// SanitizeEvents keeps at most MaxEvents entries with a title. Every field
// is always present as a string; a bad date or time becomes "". ok=false
// means there was no array (the caller drops events, keeps the summary).
func SanitizeEvents(v any) ([]any, bool) {
	arr, ok := v.([]any)
	if !ok {
		return nil, false
	}
	out := []any{}
	for _, ev := range arr {
		if len(out) == MaxEvents {
			break
		}
		e, ok := ev.(map[string]any)
		if !ok {
			continue
		}
		text := func(k string, max int) string {
			s, _ := e[k].(string)
			return truncRunes(s, max)
		}
		// The length check is needed because Go accepts "9:05" for 15:04.
		clock := func(k, layout string) string {
			s, _ := e[k].(string)
			s = strings.TrimSpace(s)
			if _, err := time.Parse(layout, s); err != nil || len(s) != len(layout) {
				return ""
			}
			return s
		}
		title := text("title", MaxEventTitle)
		if title == "" {
			continue
		}
		date, endDate := clock("date", time.DateOnly), clock("end_date", time.DateOnly)
		if date == "" || endDate <= date { // same day = not a multi-day event
			endDate = ""
		}
		start, end := clock("start", "15:04"), clock("end", "15:04")
		if start == "" {
			end = ""
		}
		out = append(out, map[string]any{
			"title": title, "date": date, "start": start, "end": end, "end_date": endDate,
			"when": text("when", MaxEventWhen), "note": text("note", MaxEventNote),
		})
	}
	return out, true
}
