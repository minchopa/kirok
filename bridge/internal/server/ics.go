package server

// The dated events of a summary as a calendar file (RFC 5545), for calendar
// apps to import. Times are floating: what was said is the time of the place,
// and the recording does not say which zone that was.

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

type icsEvent struct {
	Title   string `json:"title"`
	Date    string `json:"date"`
	EndDate string `json:"end_date"`
	Time    string `json:"time"`
	EndTime string `json:"end_time"`
	Place   string `json:"place"`
	Said    string `json:"said"`
}

type icsSummary struct {
	Key     string     `json:"key"`
	Primary bool       `json:"primary"`
	Events  []icsEvent `json:"events"`
}

// pickSummary is the one the page shows: the asked key, the primary, the first.
func pickSummary(all []icsSummary, key string) (s icsSummary) {
	for _, v := range all {
		if key != "" && v.Key == key {
			return v
		}
	}
	for _, v := range all {
		if v.Primary {
			return v
		}
	}
	if len(all) > 0 {
		s = all[0]
	}
	return s
}

// calendar returns nil when no event has a date.
func calendar(recording, uid string, events []icsEvent, now time.Time) []byte {
	var b strings.Builder
	line := func(s string) { foldLine(&b, s) }
	line("BEGIN:VCALENDAR")
	line("VERSION:2.0")
	line("PRODID:-//Kirok//Kirok Bridge//KO")
	line("CALSCALE:GREGORIAN")
	line("METHOD:PUBLISH")
	n := 0
	for _, e := range events {
		start, end, ok := eventTimes(e)
		if !ok || strings.TrimSpace(e.Title) == "" {
			continue
		}
		n++
		line("BEGIN:VEVENT")
		// The same event keeps its id, so importing again does not double it.
		id := sha256.Sum256([]byte(strings.Join([]string{uid, e.Title, e.Date, e.Time}, "\x00")))
		line(fmt.Sprintf("UID:%x@kirok", id[:16]))
		line("DTSTAMP:" + now.UTC().Format("20060102T150405Z"))
		line(start)
		if end != "" {
			line(end)
		}
		line("SUMMARY:" + icsText(e.Title))
		if e.Place != "" {
			line("LOCATION:" + icsText(e.Place))
		}
		var about []string
		if e.Said != "" {
			about = append(about, "“"+e.Said+"”")
		}
		if recording != "" {
			about = append(about, "녹음: "+recording)
		}
		if len(about) > 0 {
			line("DESCRIPTION:" + icsText(strings.Join(about, "\n")))
		}
		line("END:VEVENT")
	}
	if n == 0 {
		return nil
	}
	line("END:VCALENDAR")
	return []byte(b.String())
}

// eventTimes gives the DTSTART and DTEND lines. The end of an all-day event is
// the day after its last one. A time without an end gets none made up.
func eventTimes(e icsEvent) (start, end string, ok bool) {
	day, err := time.Parse("2006-01-02", e.Date)
	if err != nil {
		return "", "", false
	}
	last := day
	if d, err := time.Parse("2006-01-02", e.EndDate); err == nil && d.After(day) {
		last = d
	}
	const date, stamp = "20060102", "20060102T150405"
	at, err := time.Parse("15:04", e.Time)
	if err != nil || len(e.Time) != 5 {
		return "DTSTART;VALUE=DATE:" + day.Format(date), "DTEND;VALUE=DATE:" + last.AddDate(0, 0, 1).Format(date), true
	}
	clock := func(d, t time.Time) time.Time {
		return d.Add(time.Duration(t.Hour())*time.Hour + time.Duration(t.Minute())*time.Minute)
	}
	from := clock(day, at)
	start = "DTSTART:" + from.Format(stamp)
	to := from
	if until, err := time.Parse("15:04", e.EndTime); err == nil && len(e.EndTime) == 5 {
		to = clock(last, until)
	} else if last.After(day) {
		to = last.AddDate(0, 0, 1)
	}
	if to.After(from) {
		end = "DTEND:" + to.Format(stamp)
	}
	return start, end, true
}

// icsText escapes a TEXT value.
func icsText(s string) string {
	s = strings.ReplaceAll(strings.ReplaceAll(s, "\r\n", "\n"), "\r", "\n")
	var b strings.Builder
	for _, r := range s {
		switch {
		case r == '\\' || r == ';' || r == ',':
			b.WriteByte('\\')
			b.WriteRune(r)
		case r == '\n' || r == '\u2028' || r == '\u2029':
			b.WriteString(`\n`)
		case r == '\t':
			b.WriteRune(r)
		case !unicode.IsControl(r):
			b.WriteRune(r)
		}
	}
	return b.String()
}

// foldLine writes s with CRLF, in lines of at most 75 octets, without cutting a
// character in two. A continuation starts with a space, which counts.
func foldLine(b *strings.Builder, s string) {
	const max = 75
	room := max
	for len(s) > room {
		cut := room
		for cut > 0 && !utf8.RuneStart(s[cut]) {
			cut--
		}
		b.WriteString(s[:cut])
		b.WriteString("\r\n ")
		s, room = s[cut:], max-1
	}
	b.WriteString(s)
	b.WriteString("\r\n")
}

func (s *Server) handleWebCalendar(w http.ResponseWriter, r *http.Request) {
	uid := r.PathValue("uid")
	v, err := s.library.Get(r.PathValue("device"), uid)
	if err != nil {
		writeStoreError(w, err)
		return
	}
	var all []icsSummary
	var title string
	_ = json.Unmarshal(v.Doc["summaries"], &all)
	_ = json.Unmarshal(v.Doc["title"], &title)
	body := calendar(title, uid, pickSummary(all, r.URL.Query().Get("key")).Events, time.Now())
	if body == nil {
		writeError(w, http.StatusNotFound, "not_found", "no event with a date")
		return
	}
	w.Header().Set("Content-Type", "text/calendar; charset=utf-8")
	w.Header().Set("Content-Disposition", `attachment; filename="kirok-events.ics"`)
	_, _ = w.Write(body)
}
