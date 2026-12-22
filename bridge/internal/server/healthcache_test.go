package server

import (
	"context"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

type checkResult struct {
	version     string
	unconfirmed bool
}

// gatedCheck is a checker that ends only when the test sends a result or its context ends.
type gatedCheck struct {
	calls   atomic.Int32
	started chan struct{}
	results chan checkResult
}

func (g *gatedCheck) run(ctx context.Context) []provider.Status {
	g.calls.Add(1)
	g.started <- struct{}{}
	select {
	case r := <-g.results:
		s := provider.Status{Name: "agy", Installed: true, Version: r.version}
		if r.unconfirmed {
			s.Version, s.Unconfirmed = "", true
		}
		return []provider.Status{s}
	case <-ctx.Done():
		return []provider.Status{{Name: "agy", Installed: true, Unconfirmed: true}}
	}
}

func newGated(t *testing.T) (*healthCache, *gatedCheck, *atomic.Int64) {
	t.Helper()
	g := &gatedCheck{started: make(chan struct{}, 8), results: make(chan checkResult)}
	h := newHealthCache(g.run, func() []provider.Status {
		return []provider.Status{{Name: "agy", Installed: true, Unconfirmed: true, Error: provider.MsgUnconfirmed}}
	})
	h.firstWait = time.Minute
	var clock atomic.Int64
	clock.Store(1_000)
	h.now = func() time.Time { return time.Unix(clock.Load(), 0) }
	t.Cleanup(h.close)
	return h, g, &clock
}

// finish hands a result to the running check and waits until it is stored.
func finish(t *testing.T, h *healthCache, g *gatedCheck, r checkResult) {
	t.Helper()
	h.mu.Lock()
	done := h.inflight
	h.mu.Unlock()
	if done == nil {
		t.Fatal("no refresh is running")
	}
	g.results <- r
	<-done
}

func TestHealthCacheRequestCancelDoesNotCancelCheck(t *testing.T) {
	h, g, _ := newGated(t)
	ctx, cancel := context.WithCancel(context.Background())
	got := make(chan []provider.Status, 1)
	go func() { got <- h.get(ctx) }()
	<-g.started
	cancel() // the phone hung up
	if st := <-got; !st[0].Unconfirmed {
		t.Fatalf("got %+v", st)
	}
	finish(t, h, g, checkResult{version: "1"})
	if st := h.get(context.Background()); st[0].Version != "1" || g.calls.Load() != 1 {
		t.Fatalf("got %+v after %d checks", st, g.calls.Load())
	}
}

func TestHealthCacheFirstCallIsBounded(t *testing.T) {
	h, g, _ := newGated(t)
	h.firstWait = time.Millisecond
	if st := h.get(context.Background()); !st[0].Unconfirmed || st[0].Error != provider.MsgUnconfirmed {
		t.Fatalf("got %+v", st)
	}
	<-g.started
	finish(t, h, g, checkResult{version: "1"})
}

func TestHealthCacheServesStaleAndRefreshesOnce(t *testing.T) {
	h, g, clock := newGated(t)
	h.mu.Lock()
	h.storeLocked([]provider.Status{{Name: "agy", Version: "1"}})
	h.mu.Unlock()
	if h.get(context.Background()); g.calls.Load() != 0 {
		t.Fatal("a fresh value must not trigger a check")
	}
	clock.Add(61)
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if st := h.get(context.Background()); st[0].Version != "1" {
				t.Errorf("got %+v", st)
			}
		}()
	}
	wg.Wait() // all answered while the check is still running
	<-g.started
	finish(t, h, g, checkResult{version: "2"})
	if st := h.get(context.Background()); st[0].Version != "2" || g.calls.Load() != 1 {
		t.Fatalf("got %+v after %d checks", st, g.calls.Load())
	}
}

func TestHealthCacheKeepsConfirmedValueAndRetriesUnconfirmed(t *testing.T) {
	h, g, clock := newGated(t)
	h.mu.Lock()
	h.storeLocked([]provider.Status{{Name: "agy", Version: "1"}})
	h.mu.Unlock()
	clock.Add(61)
	h.get(context.Background())
	<-g.started
	finish(t, h, g, checkResult{unconfirmed: true})
	if st := h.get(context.Background()); st[0].Version != "1" || st[0].Unconfirmed {
		t.Fatalf("got %+v", st)
	}
	<-g.started // no 60 s wait after an unfinished check
	finish(t, h, g, checkResult{version: "2"})
}

func TestHealthCacheCloseStopsCheckAndDropsResult(t *testing.T) {
	h, g, _ := newGated(t)
	got := make(chan []provider.Status, 1)
	go func() { got <- h.get(context.Background()) }()
	<-g.started
	h.close()
	<-got
	if h.has {
		t.Fatalf("a cancelled check was cached: %+v", h.value)
	}
	h.get(context.Background())
	if g.calls.Load() != 1 {
		t.Fatal("a closed cache must not start checks")
	}
}
