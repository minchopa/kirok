package jobs

import (
	"errors"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
	"github.com/Stopthinkingman/kirok/bridge/internal/summary"
)

func TestHourlySummaryLimit(t *testing.T) {
	m := New(func(string) provider.Provider { return nil }, 8, time.Second, time.Hour)
	now := time.Date(2026, 12, 17, 10, 0, 0, 0, time.UTC)
	m.now = func() time.Time { return now }
	m.SetHourlyLimit(2)
	sub := func(key string) Submission {
		return Submission{IdempotencyKey: key, Template: summary.TemplateMemo, Transcript: "hello", Meta: summary.Meta{}, Order: []string{"agy"}}
	}
	v1, existing, err := m.Submit(sub("k1"))
	if err != nil || existing {
		t.Fatal(err, existing)
	}
	if _, _, err := m.Submit(sub("k2")); err != nil {
		t.Fatal(err)
	}
	// Idempotent hit is not a new job and does not count against the limit.
	if _, existing, err := m.Submit(sub("k1")); err != nil || !existing {
		t.Fatal("idempotent hit should succeed", err, existing)
	}
	_, _, err = m.Submit(sub("k3"))
	var rl *RateLimitedError
	if !errors.As(err, &rl) || rl.RetryAfter != time.Hour {
		t.Fatalf("expected hourly limit, got %v", err)
	}
	// Polish jobs are not summaries and are not blocked.
	// Advance past the first job's hour.
	now = now.Add(time.Hour + time.Second)
	if _, _, err := m.Submit(sub("k4")); err != nil {
		t.Fatalf("limit should release after an hour: %v", err)
	}
	_ = v1
}
