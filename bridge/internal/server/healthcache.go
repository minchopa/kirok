package server

import (
	"context"
	"sync"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
)

const (
	healthTTL = 60 * time.Second
	// healthLimit bounds one refresh (version + login commands, run in parallel per CLI).
	healthLimit = 30 * time.Second
	// healthFirstWait bounds how long a request waits when nothing is cached
	// yet. The app gives up on /v1/health after 10 s.
	healthFirstWait = 8 * time.Second
)

// healthCache serves provider status without tying a check to the request that
// triggered it: a stale value is returned at once while one shared refresh runs
// on the server's lifetime.
type healthCache struct {
	check     HealthFunc
	unchecked func() []provider.Status
	firstWait time.Duration
	now       func() time.Time

	life context.Context
	stop context.CancelFunc

	mu       sync.Mutex
	value    []provider.Status
	has      bool
	at       time.Time     // zero = stale
	inflight chan struct{} // closed when the running refresh ends; nil = none
	closed   bool
}

func newHealthCache(check HealthFunc, unchecked func() []provider.Status) *healthCache {
	life, stop := context.WithCancel(context.Background())
	return &healthCache{check: check, unchecked: unchecked, firstWait: healthFirstWait, now: time.Now, life: life, stop: stop}
}

// get returns the cached status, starting a background refresh when it is
// stale. With nothing cached it waits for the refresh, at most firstWait, and
// then answers with the unconfirmed snapshot.
func (h *healthCache) get(ctx context.Context) []provider.Status {
	h.mu.Lock()
	if (!h.has || h.at.IsZero() || h.now().Sub(h.at) > healthTTL) && h.inflight == nil && !h.closed {
		h.inflight = make(chan struct{})
		go h.refresh(h.inflight)
	}
	value, has, wait := h.value, h.has, h.inflight
	h.mu.Unlock()
	if has {
		return value
	}
	if wait != nil {
		t := time.NewTimer(h.firstWait)
		defer t.Stop()
		select {
		case <-wait:
		case <-t.C:
		case <-ctx.Done():
		}
		h.mu.Lock()
		value, has = h.value, h.has
		h.mu.Unlock()
		if has {
			return value
		}
	}
	return h.unchecked()
}

func (h *healthCache) refresh(done chan struct{}) {
	ctx, cancel := context.WithTimeout(h.life, healthLimit)
	defer cancel()
	st := h.check(ctx)
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.life.Err() == nil { // a cancelled check is not a result
		h.storeLocked(st)
	}
	h.inflight = nil
	close(done)
}

// storeLocked keeps the last confirmed status of a CLI whose new check did not
// finish, and leaves the cache stale so the next request checks again.
func (h *healthCache) storeLocked(st []provider.Status) {
	old := map[string]provider.Status{}
	for _, s := range h.value {
		old[s.Name] = s
	}
	out := make([]provider.Status, len(st))
	h.at = h.now()
	for i, s := range st {
		if s.Unconfirmed {
			h.at = time.Time{}
			if prev, ok := old[s.Name]; ok && !prev.Unconfirmed {
				s = prev
			}
		}
		out[i] = s
	}
	h.value, h.has = out, true
}

// close cancels a running refresh and waits for it to end.
func (h *healthCache) close() {
	h.mu.Lock()
	h.closed = true
	wait := h.inflight
	h.mu.Unlock()
	h.stop()
	if wait != nil {
		<-wait
	}
}

// SeedHealth stores an already finished check (the startup self-check), so the
// first /v1/health answers at once.
func (s *Server) SeedHealth(st []provider.Status) {
	s.hc.mu.Lock()
	defer s.hc.mu.Unlock()
	s.hc.storeLocked(st)
}
