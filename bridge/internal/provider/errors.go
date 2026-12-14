package provider

import (
	"errors"
	"fmt"
	"regexp"
	"strings"
)

// Standard error codes returned to the app.
const (
	CodeAuthExpired         = "auth_expired"
	CodeRateLimited         = "rate_limited"
	CodeProviderUnavailable = "provider_unavailable"
	CodeInvalidOutput       = "invalid_output"
	CodeTimeout             = "timeout"
)

// Fixed client-facing messages. These are the only texts that may reach
// an HTTP response for a provider failure: raw CLI stderr/stdout (which
// can echo transcript content or account details) never leaves the bridge.
const (
	MsgAuthExpired   = "provider authentication expired"
	MsgRateLimited   = "provider rate limited"
	MsgUnavailable   = "provider unavailable"
	MsgInvalidOutput = "invalid summary output"
	MsgTimeout       = "provider execution timed out"
	MsgExecFailed    = "provider execution failed"
	MsgNotConfigured = "provider not configured"
	MsgShuttingDown  = "bridge shutting down"
)

// Error is a provider failure with a standardized code. Message is for
// internal logs only and must never contain CLI output; clients get
// PublicMessage instead.
type Error struct {
	Code    string
	Message string
	// Public optionally overrides the code's default client message; it
	// must be one of the Msg* constants.
	Public string
}

// PublicMessage returns the fixed, safe client-facing message for err.
// It never returns err's own text.
func PublicMessage(err error) string {
	var pe *Error
	if errors.As(err, &pe) {
		switch pe.Public {
		case MsgAuthExpired, MsgRateLimited, MsgUnavailable, MsgInvalidOutput,
			MsgTimeout, MsgExecFailed, MsgNotConfigured, MsgShuttingDown:
			return pe.Public
		}
		return MessageForCode(pe.Code)
	}
	return MsgExecFailed
}

// MessageForCode maps a standardized code to its fixed client message.
func MessageForCode(code string) string {
	switch code {
	case CodeAuthExpired:
		return MsgAuthExpired
	case CodeRateLimited:
		return MsgRateLimited
	case CodeInvalidOutput:
		return MsgInvalidOutput
	case CodeTimeout:
		return MsgTimeout
	case CodeProviderUnavailable:
		return MsgUnavailable
	}
	return MsgExecFailed
}

func (e *Error) Error() string { return e.Code + ": " + e.Message }

// Errorf builds an *Error.
func Errorf(code, format string, args ...any) *Error {
	return &Error{Code: code, Message: fmt.Sprintf(format, args...)}
}

// CodeOf extracts the standardized code from err (provider_unavailable if unknown).
func CodeOf(err error) string {
	var pe *Error
	if errors.As(err, &pe) {
		return pe.Code
	}
	return CodeProviderUnavailable
}

// Patterns are checked in order; the first match wins. Rate limits come
// first because quota messages sometimes mention the account/login too.
var classifyRules = []struct {
	code     string
	patterns []string
}{
	{CodeRateLimited, []string{
		"rate limit", "rate_limit", "ratelimit", "too many requests",
		"usage limit", "quota", "resource_exhausted", "resource exhausted",
		"limit reached", "hit your limit", "exceeded your", "credit balance",
	}},
	{CodeAuthExpired, []string{
		"not logged in", "log in", "login", "logged out", "sign in", "signin",
		"unauthorized", "unauthenticated", "authentication",
		"invalid api key", "oauth", "token expired", "token has expired",
		"session expired", "credentials", "reauthenticate", "re-authenticate",
	}},
}

// HTTP status codes only count as standalone numbers (not inside ids or
// token counts).
var (
	reRateStatus = regexp.MustCompile(`(^|[^0-9a-z])429([^0-9a-z]|$)`)
	reAuthStatus = regexp.MustCompile(`(^|[^0-9a-z])40[13]([^0-9a-z]|$)`)
)

// Classify maps CLI error text to an error code. Unknown failures are
// provider_unavailable so the caller falls back to the next provider.
func Classify(text string) string {
	t := strings.ToLower(text)
	if reRateStatus.MatchString(t) {
		return CodeRateLimited
	}
	for _, r := range classifyRules {
		for _, p := range r.patterns {
			if strings.Contains(t, p) {
				return r.code
			}
		}
		if r.code == CodeRateLimited && reAuthStatus.MatchString(t) {
			return CodeAuthExpired
		}
	}
	return CodeProviderUnavailable
}
