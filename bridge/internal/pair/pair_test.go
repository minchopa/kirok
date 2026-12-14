package pair

import (
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
)

func TestNewToken(t *testing.T) {
	a, _ := NewToken()
	b, _ := NewToken()
	if a == b {
		t.Fatal("tokens must be random")
	}
	raw, err := base64.RawURLEncoding.DecodeString(a)
	if err != nil || len(raw) != 32 {
		t.Fatalf("token must be 32 random bytes, got %d (%v)", len(raw), err)
	}
}

func TestURLFromStatus(t *testing.T) {
	u, err := URLFromStatus([]byte(`{"Self":{"DNSName":"my-pc.tail1234.ts.net."}}`))
	if err != nil || u != "https://my-pc.tail1234.ts.net" {
		t.Fatalf("%q %v", u, err)
	}
	if _, err := URLFromStatus([]byte(`{"Self":{"DNSName":""}}`)); err == nil {
		t.Error("empty DNSName must error")
	}
}

func TestValidateURL(t *testing.T) {
	for _, ok := range []string{"https://a.ts.net", "https://192.168.0.2:8787"} {
		if err := ValidateURL(ok, false); err != nil {
			t.Errorf("%s: %v", ok, err)
		}
	}
	for _, bad := range []string{"a.ts.net", "ftp://x", "https://u:p@x", "", "http://192.168.0.2:8787", "HTTP://a.ts.net", "https://"} {
		if ValidateURL(bad, false) == nil {
			t.Errorf("%s should be rejected", bad)
		}
	}
}

func TestValidateURLAllowInsecureHTTP(t *testing.T) {
	if err := ValidateURL("http://192.168.0.2:8787", true); err != nil {
		t.Errorf("http must be accepted with allowInsecureHTTP: %v", err)
	}
	for _, bad := range []string{"ftp://x", "http://u:p@x", "http://", "a.ts.net"} {
		if ValidateURL(bad, true) == nil {
			t.Errorf("%s should still be rejected with allowInsecureHTTP", bad)
		}
	}
}

func TestPayloadAndQR(t *testing.T) {
	p := NewPayload("https://a.ts.net/", "tok")
	b, _ := json.Marshal(p)
	if string(b) != `{"v":1,"type":"kirok-bridge","url":"https://a.ts.net","token":"tok"}` {
		t.Errorf("payload = %s", b)
	}
	q, err := RenderQR(string(b))
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimRight(q, "\n"), "\n")
	if len(lines) < 10 || !strings.ContainsAny(q, "█▀▄") {
		t.Errorf("unexpected QR rendering:\n%s", q)
	}
}
