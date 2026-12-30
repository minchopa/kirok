package server

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"strings"
	"sync"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/safefs"
)

const (
	sessionTTL   = 30 * 24 * time.Hour
	maxSessions  = 100
	codeTTL      = 5 * time.Minute
	maxCodes     = 10
	loginWindow  = time.Minute
	loginTries   = 10  // failures of one address in loginWindow
	loginTotal   = 100 // and of all addresses together
	sessionsFile = "sessions.json"
	// No I, L, O, U, 0, 1: easy to read aloud and to type. 30 letters, 8 of them.
	codeAlphabet = "ABCDEFGHJKMNPQRSTVWXYZ23456789"
)

var (
	errLoginLimit = errors.New("too many failed logins")
	errLoginCode  = errors.New("wrong, used or expired code")
)

// webAuth holds login codes (memory only) and sessions (hashes only, kept in
// the library folder over restarts).
type webAuth struct {
	dir string
	key []byte // the pairing token: a new token ends every session
	now func() time.Time

	mu       sync.Mutex
	codes    map[string]time.Time // code → expiry
	failures []loginFailure       // of the last loginWindow, at most loginTotal
	sessions map[string]time.Time // keyed hash → expiry; nil = not loaded yet
}

func newWebAuth(dir, token string) *webAuth {
	return &webAuth{dir: dir, key: []byte(token), now: time.Now, codes: map[string]time.Time{}}
}

func (a *webAuth) mac(kind, s string) string {
	h := hmac.New(sha256.New, a.key)
	h.Write([]byte(kind + "\x00" + s))
	return hex.EncodeToString(h.Sum(nil))
}

// newCode returns a one-time code such as ABCD-EFGH.
func (a *webAuth) newCode() (string, time.Time) {
	a.mu.Lock()
	defer a.mu.Unlock()
	now := a.now()
	oldest := ""
	for c, exp := range a.codes {
		if !now.Before(exp) {
			delete(a.codes, c)
		} else if oldest == "" || exp.Before(a.codes[oldest]) {
			oldest = c
		}
	}
	if len(a.codes) >= maxCodes {
		delete(a.codes, oldest)
	}
	code := make([]byte, 0, 8)
	for len(code) < 8 {
		var b [1]byte
		_, _ = rand.Read(b[:])
		if int(b[0]) < 256/len(codeAlphabet)*len(codeAlphabet) {
			code = append(code, codeAlphabet[int(b[0])%len(codeAlphabet)])
		}
	}
	exp := now.Add(codeTTL)
	a.codes[string(code)] = exp
	return string(code[:4]) + "-" + string(code[4:]), exp
}

type loginFailure struct {
	at   time.Time
	from string
}

// limited: after loginTries failures within a minute nothing is accepted from
// that address, not even a right code, so that one who guesses does not lock
// the others out. loginTotal bounds those who change their address.
func (a *webAuth) limited(from string, now time.Time) bool {
	for len(a.failures) > 0 && now.Sub(a.failures[0].at) >= loginWindow {
		a.failures = a.failures[1:]
	}
	own := 0
	for _, f := range a.failures {
		if f.from == from {
			own++
		}
	}
	return own >= loginTries || len(a.failures) >= loginTotal
}

// login trades a code for a session secret; from is the address that asks.
func (a *webAuth) login(code, from string) (string, error) {
	code = strings.ToUpper(strings.NewReplacer("-", "", " ", "").Replace(code))
	a.mu.Lock()
	defer a.mu.Unlock()
	now := a.now()
	if a.limited(from, now) {
		return "", errLoginLimit
	}
	found := ""
	for c, exp := range a.codes {
		if subtle.ConstantTimeCompare([]byte(c), []byte(code)) == 1 && now.Before(exp) {
			found = c
		}
	}
	if found == "" {
		a.failures = append(a.failures, loginFailure{now, from})
		return "", errLoginCode
	}
	delete(a.codes, found)
	var b [32]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	secret := base64.RawURLEncoding.EncodeToString(b[:])
	a.load()
	for len(a.sessions) >= maxSessions {
		oldest := ""
		for h, exp := range a.sessions {
			if oldest == "" || exp.Before(a.sessions[oldest]) {
				oldest = h
			}
		}
		delete(a.sessions, oldest)
	}
	a.sessions[a.mac("session", secret)] = now.Add(sessionTTL)
	return secret, a.save()
}

func (a *webAuth) valid(secret string) bool {
	if secret == "" || len(secret) > 100 {
		return false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	a.load()
	exp, ok := a.sessions[a.mac("session", secret)]
	return ok && a.now().Before(exp)
}

// logout ends one session, or all of them.
func (a *webAuth) logout(secret string, all bool) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.load()
	if all {
		clear(a.sessions)
		clear(a.codes)
	} else {
		delete(a.sessions, a.mac("session", secret))
	}
	return a.save()
}

type sessionFile struct {
	// Key is a keyed hash of a constant: it shows whether the token is the same.
	Key      string               `json:"key"`
	Sessions map[string]time.Time `json:"sessions"`
}

func (a *webAuth) load() {
	if a.sessions != nil {
		return
	}
	a.sessions = map[string]time.Time{}
	root, err := safefs.Open(a.dir, false)
	if err != nil {
		return
	}
	defer root.Close()
	data, _, err := safefs.ReadFile(root, sessionsFile)
	var f sessionFile
	if err != nil || json.Unmarshal(data, &f) != nil || f.Key != a.mac("key", "") {
		return
	}
	for h, exp := range f.Sessions {
		if a.now().Before(exp) {
			a.sessions[h] = exp
		}
	}
}

func (a *webAuth) save() error {
	for h, exp := range a.sessions {
		if !a.now().Before(exp) {
			delete(a.sessions, h)
		}
	}
	root, err := safefs.Open(a.dir, len(a.sessions) > 0)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	defer root.Close()
	data, err := json.Marshal(sessionFile{Key: a.mac("key", ""), Sessions: a.sessions})
	if err != nil {
		return err
	}
	return safefs.WriteFile(root, sessionsFile, data)
}
