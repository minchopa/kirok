// Package pair generates pairing tokens, detects the tailnet URL and
// renders the pairing payload as a terminal QR code.
package pair

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os/exec"
	"strings"
	"time"

	"rsc.io/qr"
)

// NewToken returns a 256-bit URL-safe random token.
func NewToken() (string, error) {
	var b [32]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(b[:]), nil
}

// Payload is what the app scans.
type Payload struct {
	V     int    `json:"v"`
	Type  string `json:"type"`
	URL   string `json:"url"`
	Token string `json:"token"`
}

// NewPayload builds a version-1 payload.
func NewPayload(baseURL, token string) Payload {
	return Payload{V: 1, Type: "kirok-bridge", URL: strings.TrimRight(baseURL, "/"), Token: token}
}

// ValidateURL accepts only absolute https URLs without credentials. The
// Android app only talks HTTPS, so plain http is rejected unless
// allowInsecureHTTP is set (development/testing only).
func ValidateURL(raw string, allowInsecureHTTP bool) error {
	u, err := url.Parse(raw)
	if err != nil {
		return err
	}
	if u.Host == "" || (u.Scheme != "https" && u.Scheme != "http") {
		return errors.New("url must be an absolute https:// URL")
	}
	if u.Scheme == "http" && !allowInsecureHTTP {
		return errors.New("url must use https:// (the app refuses plain http; pass --allow-insecure-http only for development)")
	}
	if u.User != nil {
		return errors.New("url must not contain credentials")
	}
	return nil
}

// TailscaleStatus is the subset of `tailscale status --json` we read.
type TailscaleStatus struct {
	Self struct {
		DNSName string `json:"DNSName"`
	} `json:"Self"`
}

// URLFromStatus derives https://<magicdns-name> from status JSON.
func URLFromStatus(statusJSON []byte) (string, error) {
	var st TailscaleStatus
	if err := json.Unmarshal(statusJSON, &st); err != nil {
		return "", fmt.Errorf("parse tailscale status: %w", err)
	}
	name := strings.TrimSuffix(st.Self.DNSName, ".")
	if name == "" {
		return "", errors.New("tailscale reports no MagicDNS name (is MagicDNS/HTTPS enabled?)")
	}
	return "https://" + name, nil
}

// DetectTailscaleURL runs `tailscale status --json`.
func DetectTailscaleURL(ctx context.Context) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "tailscale", "status", "--json").Output()
	if err != nil {
		return "", fmt.Errorf("tailscale status: %w", err)
	}
	return URLFromStatus(out)
}

// RenderQR renders text as a QR code using half-block characters, light
// modules drawn as blocks (suits dark terminals), with a quiet zone.
func RenderQR(text string) (string, error) {
	code, err := qr.Encode(text, qr.M)
	if err != nil {
		return "", err
	}
	const quiet = 2
	n := code.Size
	dark := func(x, y int) bool {
		if x < 0 || y < 0 || x >= n || y >= n {
			return false
		}
		return code.Black(x, y)
	}
	var b strings.Builder
	for y := -quiet; y < n+quiet; y += 2 {
		for x := -quiet; x < n+quiet; x++ {
			top, bottom := !dark(x, y), !dark(x, y+1)
			switch {
			case top && bottom:
				b.WriteRune('█')
			case top:
				b.WriteRune('▀')
			case bottom:
				b.WriteRune('▄')
			default:
				b.WriteRune(' ')
			}
		}
		b.WriteByte('\n')
	}
	return b.String(), nil
}
