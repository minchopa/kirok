package server

import (
	"fmt"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

// unfold joins continued lines and checks the shape of every line on the way.
func unfold(t *testing.T, body []byte) []string {
	t.Helper()
	s := string(body)
	if !strings.HasSuffix(s, "\r\n") || strings.Count(s, "\n") != strings.Count(s, "\r\n") || strings.Count(s, "\r") != strings.Count(s, "\r\n") {
		t.Fatalf("not all lines end with CRLF: %q", s)
	}
	for _, l := range strings.Split(strings.TrimSuffix(s, "\r\n"), "\r\n") {
		if len(l) > 75 {
			t.Errorf("%d octets: %q", len(l), l)
		}
		if !utf8.ValidString(l) {
			t.Errorf("a character was cut: %q", l)
		}
	}
	return strings.Split(strings.TrimSuffix(strings.ReplaceAll(s, "\r\n ", ""), "\r\n"), "\r\n")
}

func has(lines []string, want string) bool {
	for _, l := range lines {
		if l == want {
			return true
		}
	}
	return false
}

func TestCalendarTimes(t *testing.T) {
	for _, c := range []struct {
		e          icsEvent
		start, end string
	}{
		{icsEvent{Date: "2027-01-05"}, "DTSTART;VALUE=DATE:20270105", "DTEND;VALUE=DATE:20270106"},
		{icsEvent{Date: "2027-12-31", EndDate: "2028-01-02"}, "DTSTART;VALUE=DATE:20271231", "DTEND;VALUE=DATE:20280103"},
		{icsEvent{Date: "2027-01-05", EndDate: "2027-01-01"}, "DTSTART;VALUE=DATE:20270105", "DTEND;VALUE=DATE:20270106"},
		{icsEvent{Date: "2027-01-05", Time: "14:30"}, "DTSTART:20270105T143000", ""},
		{icsEvent{Date: "2027-01-05", Time: "14:30", EndTime: "15:00"}, "DTSTART:20270105T143000", "DTEND:20270105T150000"},
		// An end before the start is not believed.
		{icsEvent{Date: "2027-01-05", Time: "14:30", EndTime: "14:00"}, "DTSTART:20270105T143000", ""},
		{icsEvent{Date: "2027-01-05", Time: "22:00", EndDate: "2027-01-06", EndTime: "02:00"}, "DTSTART:20270105T220000", "DTEND:20270106T020000"},
		{icsEvent{Date: "2027-01-05", Time: "09:00", EndDate: "2027-01-07"}, "DTSTART:20270105T090000", "DTEND:20270108T000000"},
		{icsEvent{Date: "2027-01-05", Time: "25:00"}, "DTSTART;VALUE=DATE:20270105", "DTEND;VALUE=DATE:20270106"},
		{icsEvent{Date: "2027-01-05", Time: "9:00"}, "DTSTART;VALUE=DATE:20270105", "DTEND;VALUE=DATE:20270106"},
	} {
		start, end, ok := eventTimes(c.e)
		if !ok || start != c.start || end != c.end {
			t.Errorf("%+v: %q %q %v, want %q %q", c.e, start, end, ok, c.start, c.end)
		}
	}
	for _, date := range []string{"", "내일", "2027-13-01", "2027-02-29", "20270105"} {
		if _, _, ok := eventTimes(icsEvent{Date: date}); ok {
			t.Errorf("%q was taken for a date", date)
		}
	}
}

func TestCalendarEscapesAndFolds(t *testing.T) {
	title := `예산; 검토, 1차\2차` + "\r\nBEGIN:VEVENT"
	long := strings.Repeat("아주 긴 장소 이름 😀 ", 20)
	body := calendar("녹음 제목", "u", []icsEvent{
		{Title: title, Date: "2027-01-05", Place: long, Said: "다음 주 화요일에\n봅시다\x00"},
		{Title: "날짜 없는 일정"},
		{Title: "  ", Date: "2027-01-05"},
	}, time.Date(2026, 12, 30, 1, 2, 3, 0, time.FixedZone("KST", 9*3600)))
	lines := unfold(t, body)
	for _, want := range []string{
		"BEGIN:VCALENDAR", "VERSION:2.0", "DTSTAMP:20261229T160203Z",
		`SUMMARY:예산\; 검토\, 1차\\2차\nBEGIN:VEVENT`,
		"LOCATION:" + long,
		`DESCRIPTION:“다음 주 화요일에\n봅시다”\n녹음: 녹음 제목`,
		"END:VCALENDAR",
	} {
		if !has(lines, want) {
			t.Errorf("no line %q in %q", want, lines)
		}
	}
	// What was said cannot add an event of its own.
	if n := strings.Count(strings.Join(lines, "\n")+"\n", "\nBEGIN:VEVENT\n"); n != 1 {
		t.Errorf("%d events", n)
	}
	if calendar("", "u", []icsEvent{{Title: "x"}}, time.Now()) != nil {
		t.Error("a calendar without any event")
	}
	// The same event keeps its id, another does not share it.
	uidOf := func(e icsEvent) string {
		for _, l := range unfold(t, calendar("", "u", []icsEvent{e}, time.Now())) {
			if strings.HasPrefix(l, "UID:") {
				return l
			}
		}
		return ""
	}
	a, b := icsEvent{Title: "회의", Date: "2027-01-05"}, icsEvent{Title: "회의", Date: "2027-01-06"}
	if uidOf(a) == "" || uidOf(a) != uidOf(a) || uidOf(a) == uidOf(b) {
		t.Error("ids", uidOf(a), uidOf(b))
	}
}

func TestWebCalendarDownload(t *testing.T) {
	e := newWeb(t, nil)
	summary := func(key string, primary bool, title, date string) map[string]any {
		return map[string]any{"key": key, "primary": primary, "summary": "요약",
			"events": []any{map[string]any{"title": title, "date": date, "time": "10:00", "end_time": "11:00"}}}
	}
	e.put(uid1, docJSON(uid1, "분기 회의", map[string]any{"summaries": []any{
		summary("custom:2", false, "다른 요약의 일정", "2027-02-01"), summary("builtin:meeting", true, "예산 확정", "2027-01-05"),
	}}))
	e.put(uid2, docJSON(uid2, "날짜 없음", map[string]any{"summaries": []any{summary("builtin:meeting", true, "언젠가", "")}}))
	path := "/web/api" + item(uid1) + "/events.ics"

	if resp, _ := e.browser("GET", path, "", nil); resp.StatusCode != 401 {
		t.Fatalf("without a session: %d", resp.StatusCode)
	}
	e.login()
	resp, body := e.browser("GET", path, "", nil)
	if resp.StatusCode != 200 || resp.Header.Get("Content-Type") != "text/calendar; charset=utf-8" ||
		resp.Header.Get("Content-Disposition") != `attachment; filename="kirok-events.ics"` {
		t.Fatalf("%d %v", resp.StatusCode, resp.Header)
	}
	lines := unfold(t, body)
	for _, want := range []string{"SUMMARY:예산 확정", "DTSTART:20270105T100000", "DTEND:20270105T110000", "DESCRIPTION:녹음: 분기 회의"} {
		if !has(lines, want) {
			t.Errorf("no line %q in %q", want, lines)
		}
	}
	if strings.Contains(string(body), "다른 요약") {
		t.Error("events of another summary")
	}
	if _, body := e.browser("GET", path+"?key=custom:2", "", nil); !has(unfold(t, body), "SUMMARY:다른 요약의 일정") {
		t.Errorf("the asked summary: %s", body)
	}
	// A change waiting for the phone shows, as it does on the page.
	e.ok("PATCH", item(uid1), fmt.Sprintf(`{"rev":%d,"set":{"title":"새 제목"}}`, e.rev(uid1)), 200)
	if _, body := e.browser("GET", path, "", nil); !has(unfold(t, body), "DESCRIPTION:녹음: 새 제목") {
		t.Errorf("pending title: %s", body)
	}
	for _, p := range []string{"/web/api" + item(uid2) + "/events.ics", "/web/api" + item(strings.Repeat("3c", 16)) + "/events.ics"} {
		if resp, b := e.browser("GET", p, "", nil); resp.StatusCode != 404 {
			t.Errorf("%s: %d %s", p, resp.StatusCode, b)
		}
	}
	if resp, _ := e.browser("GET", "/web/api/d/"+devA+"/items/..%2f..%2fx/events.ics", "", nil); resp.StatusCode == 200 {
		t.Error("a path as id")
	}
}
