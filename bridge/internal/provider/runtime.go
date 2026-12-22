package provider

import (
	"strings"
	"sync"
	"time"
)

type runtimeState struct {
	mu      sync.Mutex
	health  map[string]Status
	lastOK  map[string]time.Time
	lastErr map[string]string
}

var providerState = runtimeState{
	health:  map[string]Status{},
	lastOK:  map[string]time.Time{},
	lastErr: map[string]string{},
}

// UpdateHealth stores the latest self-check/health status so jobs can skip unusable CLIs.
func UpdateHealth(st []Status) {
	providerState.mu.Lock()
	defer providerState.mu.Unlock()
	providerState.health = make(map[string]Status, len(st))
	for _, s := range st {
		providerState.health[s.Name] = s
		if s.Unconfirmed {
			continue // says nothing new about the last error
		}
		if s.Error != "" {
			providerState.lastErr[s.Name] = s.Error
		} else {
			delete(providerState.lastErr, s.Name)
		}
	}
}

// RecordSuccess records a successful provider run (shown as last_ok_at in health).
func RecordSuccess(name string) {
	providerState.mu.Lock()
	defer providerState.mu.Unlock()
	providerState.lastOK[name] = time.Now()
	delete(providerState.lastErr, name)
	if s, ok := providerState.health[name]; ok && s.Error != "" {
		s.Error = ""
		s.LastError = ""
		providerState.health[name] = s
	}
}

// RecordError records the last non-secret error message for a provider.
func RecordError(name, message string) {
	providerState.mu.Lock()
	defer providerState.mu.Unlock()
	if message == "" {
		message = MsgExecFailed
	}
	providerState.lastErr[name] = message
}

// Decorate fills last_ok_at/last_error from the runtime state into a health snapshot.
func Decorate(st []Status) []Status {
	providerState.mu.Lock()
	defer providerState.mu.Unlock()
	out := make([]Status, len(st))
	for i, s := range st {
		if t, ok := providerState.lastOK[s.Name]; ok {
			s.LastOKAt = t.UTC().Format(time.RFC3339)
		}
		if e := providerState.lastErr[s.Name]; e != "" {
			s.LastError = e
			if s.Error == "" {
				s.Error = e
			}
		}
		out[i] = s
	}
	return out
}

// SkipReason reports whether a provider should be skipped based on the last self-check
// (missing binary, version failure, or not logged in). An unconfirmed check never skips.
func SkipReason(name string) (code, message string, skip bool) {
	providerState.mu.Lock()
	defer providerState.mu.Unlock()
	s, ok := providerState.health[name]
	if !ok || !s.Enabled || s.Unconfirmed {
		return "", "", false
	}
	if s.LoggedIn != nil && !*s.LoggedIn {
		return CodeAuthExpired, MsgAuthExpired, true
	}
	if !s.Installed || s.Error != "" {
		return CodeProviderUnavailable, MsgUnavailable, true
	}
	return "", "", false
}

// ResetRuntime clears the in-memory provider status (tests).
func ResetRuntime() {
	providerState.mu.Lock()
	defer providerState.mu.Unlock()
	providerState.health = map[string]Status{}
	providerState.lastOK = map[string]time.Time{}
	providerState.lastErr = map[string]string{}
}

func isNotLoggedInText(s string) bool {
	t := strings.ToLower(s)
	return strings.Contains(t, "not logged in") || strings.Contains(t, "logged out") || strings.Contains(t, "login required") || strings.Contains(t, "please log in")
}
