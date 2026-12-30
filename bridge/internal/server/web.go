package server

import (
	"encoding/json"
	"errors"
	"log"
	"mime"
	"net"
	"net/http"
	"net/url"
	"path"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/Stopthinkingman/kirok/bridge/internal/library"
	"github.com/Stopthinkingman/kirok/bridge/internal/web"
)

const webCSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

const (
	cookieHTTPS = "__Host-kirok"
	cookieHTTP  = "kirok_session"
	maxQuery    = 200
)

// Fixed, because mime.TypeByExtension depends on the PC (Windows registry).
var assetTypes = map[string]string{
	".html": "text/html; charset=utf-8",
	".js":   "text/javascript; charset=utf-8",
	".css":  "text/css; charset=utf-8",
	".svg":  "image/svg+xml",
	".png":  "image/png",
}

// isWebPath decides which requests skip the device token. Only a path that is
// already clean and not specially encoded counts, and those go to a router of
// their own that knows no /v1 route.
func isWebPath(u *url.URL) bool {
	p := u.Path
	if u.RawPath != "" || strings.ContainsAny(p, "\\%") {
		return false
	}
	if p == "/" || p == "/web" || p == "/web/" {
		return true
	}
	return strings.HasPrefix(p, "/web/") && path.Clean(p) == p
}

func (s *Server) webHandler() http.Handler {
	mux := http.NewServeMux()
	toWeb := func(w http.ResponseWriter, r *http.Request) { http.Redirect(w, r, "/web/", http.StatusFound) }
	mux.HandleFunc("GET /{$}", toWeb)
	mux.HandleFunc("GET /web", toWeb)
	mux.HandleFunc("GET /web/", handleAsset)
	mux.HandleFunc("POST /web/api/login", s.handleLogin)

	api := func(pattern string, h http.HandlerFunc) {
		mux.HandleFunc(pattern, func(w http.ResponseWriter, r *http.Request) {
			if !s.webAuth.valid(sessionCookie(r, s.isHTTPS(r))) {
				writeError(w, http.StatusUnauthorized, "unauthorized", "log in first")
				return
			}
			h(w, r)
		})
	}
	api("GET /web/api/", func(w http.ResponseWriter, _ *http.Request) {
		writeError(w, http.StatusNotFound, "not_found", "no such address")
	})
	api("GET /web/api/session", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "version": Version})
	})
	api("POST /web/api/logout", s.handleLogout)
	api("GET /web/api/devices", s.handleWebDevices)
	api("GET /web/api/d/{device}/items", s.handleWebItems)
	api("GET /web/api/d/{device}/items/{uid}", s.handleWebItem)
	api("GET /web/api/d/{device}/items/{uid}/events.ics", s.handleWebCalendar)
	api("PATCH /web/api/d/{device}/items/{uid}", s.handleWebPatch)
	api("POST /web/api/d/{device}/items/{uid}/{action}", s.handleWebAction)

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Security-Policy", webCSP)
		w.Header().Set("Referrer-Policy", "no-referrer")
		if !s.allowedHost(r) {
			writeError(w, http.StatusForbidden, "bad_host", "this address is not allowed")
			return
		}
		if r.Method != http.MethodGet && r.Method != http.MethodHead && !s.sameOrigin(w, r) {
			return
		}
		mux.ServeHTTP(w, r)
	})
}

func handleAsset(w http.ResponseWriter, r *http.Request) {
	name := strings.TrimPrefix(r.URL.Path, "/web/")
	if name == "" {
		name = "index.html"
	}
	typ := assetTypes[path.Ext(name)]
	data, err := web.Assets.ReadFile("assets/" + name)
	if err != nil || typ == "" {
		writeError(w, http.StatusNotFound, "not_found", "no such address")
		return
	}
	w.Header().Set("Content-Type", typ)
	_, _ = w.Write(data)
}

func fromLoopback(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	return err == nil && net.ParseIP(host).IsLoopback()
}

// behindProxy: an https public_url can only be served by a proxy in front,
// such as tailscale serve. That is the one proxy the bridge trusts.
func (s *Server) behindProxy() bool {
	pub, err := url.Parse(s.cfg.PublicURL)
	return err == nil && pub.Scheme == "https" && pub.Host != ""
}

// clientAddr is who is asking. Behind tailscale serve every request comes from
// this PC, and the proxy adds the caller's address as the last one of
// X-Forwarded-For. Without that proxy, or from another machine, the header is
// only what the caller wrote and is not believed.
func (s *Server) clientAddr(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	if v := r.Header.Values("X-Forwarded-For"); len(v) > 0 && s.behindProxy() && fromLoopback(r) {
		all := strings.Split(v[len(v)-1], ",")
		if ip := net.ParseIP(strings.TrimSpace(all[len(all)-1])); ip != nil {
			return ip.String()
		}
	}
	return host
}

// isHTTPS: the bridge itself speaks plain HTTP, so only a proxy on this PC
// (tailscale serve) can have added TLS. Nobody else's headers count.
func (s *Server) isHTTPS(r *http.Request) bool {
	if !fromLoopback(r) {
		return false
	}
	if proto := r.Header.Values("X-Forwarded-Proto"); len(proto) > 0 {
		return len(proto) == 1 && strings.EqualFold(proto[0], "https")
	}
	pub, err := url.Parse(s.cfg.PublicURL)
	return err == nil && pub.Scheme == "https" && strings.EqualFold(pub.Host, r.Host)
}

func hostname(hostport string) string {
	if h, _, err := net.SplitHostPort(hostport); err == nil {
		hostport = h
	}
	return strings.ToLower(strings.TrimSuffix(strings.Trim(hostport, "[]"), "."))
}

// allowedHost stops DNS rebinding: a foreign name that resolves to this PC.
func (s *Server) allowedHost(r *http.Request) bool {
	h := hostname(r.Host)
	if h == "" {
		return false
	}
	ip := net.ParseIP(h)
	if h == "localhost" || ip.IsLoopback() {
		return true
	}
	if pub, err := url.Parse(s.cfg.PublicURL); err == nil && pub.Host != "" && h == hostname(pub.Host) {
		return true
	}
	listen := hostname(s.cfg.Listen)
	if lip := net.ParseIP(listen); listen == "" || lip.IsUnspecified() {
		// Listening everywhere: the address this connection came in on.
		local, _ := r.Context().Value(http.LocalAddrContextKey).(*net.TCPAddr)
		return ip != nil && local != nil && ip.Equal(local.IP)
	}
	return h == listen
}

// sameOrigin checks a changing request. The Origin must be exactly the
// address in use: another port on this host is another program.
func (s *Server) sameOrigin(w http.ResponseWriter, r *http.Request) bool {
	scheme := "http"
	if s.isHTTPS(r) {
		scheme = "https"
	}
	origin := r.Header.Values("Origin")
	if len(origin) != 1 || !strings.EqualFold(origin[0], scheme+"://"+r.Host) || r.Header.Get("X-Kirok") != "1" {
		writeError(w, http.StatusForbidden, "bad_origin", "the request did not come from this page")
		return false
	}
	if typ, _, err := mime.ParseMediaType(r.Header.Get("Content-Type")); err != nil || typ != "application/json" {
		writeError(w, http.StatusUnsupportedMediaType, "bad_request", "Content-Type must be application/json")
		return false
	}
	return true
}

func cookieName(https bool) string {
	if https {
		return cookieHTTPS
	}
	return cookieHTTP
}

func sessionCookie(r *http.Request, https bool) string {
	c, err := r.Cookie(cookieName(https))
	if err != nil {
		return ""
	}
	return c.Value
}

func setSessionCookie(w http.ResponseWriter, https bool, value string, maxAge int) {
	http.SetCookie(w, &http.Cookie{
		Name: cookieName(https), Value: value, Path: "/", MaxAge: maxAge,
		HttpOnly: true, Secure: https, SameSite: http.SameSiteStrictMode,
	})
}

// localURL is the address of this bridge as seen from this PC.
func localURL(listen string) string {
	host, port, err := net.SplitHostPort(listen)
	if err != nil {
		return "http://" + listen
	}
	if ip := net.ParseIP(host); host == "" || ip.IsUnspecified() {
		host = "127.0.0.1"
	}
	return "http://" + net.JoinHostPort(host, port)
}

func (s *Server) handleLoginCode(w http.ResponseWriter, _ *http.Request) {
	code, exp := s.webAuth.newCode()
	local := localURL(s.cfg.Listen)
	base := strings.TrimRight(s.cfg.PublicURL, "/")
	if base == "" {
		base = local
	}
	writeJSON(w, http.StatusOK, map[string]string{
		"code": code, "expires_at": exp.UTC().Format(time.RFC3339),
		"url": base + "/web/#code=" + code, "local_url": local + "/web/#code=" + code,
	})
}

func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Code string `json:"code"`
	}
	if !decodeJSON(w, r, &req) {
		return
	}
	secret, err := s.webAuth.login(req.Code, s.clientAddr(r))
	switch {
	case errors.Is(err, errLoginLimit):
		w.Header().Set("Retry-After", "60")
		writeError(w, http.StatusTooManyRequests, "rate_limited", "too many failed logins; try again in a minute")
	case errors.Is(err, errLoginCode):
		log.Print("web: login failed")
		writeError(w, http.StatusUnauthorized, "bad_code", "the code is wrong, used or expired")
	case err != nil:
		writeStoreError(w, err)
	default:
		log.Print("web: login")
		setSessionCookie(w, s.isHTTPS(r), secret, int(sessionTTL.Seconds()))
		writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	}
}

func (s *Server) handleLogout(w http.ResponseWriter, r *http.Request) {
	var req struct {
		All bool `json:"all"`
	}
	if !decodeJSON(w, r, &req) {
		return
	}
	https := s.isHTTPS(r)
	if err := s.webAuth.logout(sessionCookie(r, https), req.All); err != nil {
		writeStoreError(w, err)
		return
	}
	setSessionCookie(w, https, "", -1)
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (s *Server) handleWebDevices(w http.ResponseWriter, _ *http.Request) {
	devs, err := s.library.Devices()
	if err != nil {
		writeStoreError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, devs)
}

func (s *Server) handleWebItems(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query().Get("q")
	if utf8.RuneCountInString(q) > maxQuery {
		writeError(w, http.StatusBadRequest, "bad_request", "the search is too long")
		return
	}
	items, err := s.library.Items(r.Context(), r.PathValue("device"), q)
	if err != nil {
		if r.Context().Err() == nil {
			writeStoreError(w, err)
		}
		return
	}
	s.writeBig(w, http.StatusOK, map[string]any{"items": items})
}

func (s *Server) handleWebItem(w http.ResponseWriter, r *http.Request) {
	v, err := s.library.Get(r.PathValue("device"), r.PathValue("uid"))
	s.writeView(w, v, err)
}

// writeView sends the recording as it is now, also when the change lost to
// another one.
func (s *Server) writeView(w http.ResponseWriter, v *library.View, err error) {
	switch {
	case errors.Is(err, library.ErrRev) && v != nil:
		s.writeBig(w, http.StatusConflict, struct {
			Code    string `json:"error_code"`
			Message string `json:"error_message"`
			*library.View
		}{"rev_mismatch", "it was changed in the meantime", v})
	case err != nil:
		writeStoreError(w, err)
	default:
		s.writeBig(w, http.StatusOK, v)
	}
}

type webChange struct {
	Rev *int64          `json:"rev"`
	Set json.RawMessage `json:"set"`
}

func decodeChange(w http.ResponseWriter, r *http.Request) (c webChange, ok bool) {
	if !decodeJSON(w, r, &c) {
		return c, false
	}
	if c.Rev == nil || *c.Rev < 0 {
		writeError(w, http.StatusBadRequest, "bad_request", "rev is required")
		return c, false
	}
	return c, true
}

func (s *Server) handleWebPatch(w http.ResponseWriter, r *http.Request) {
	c, ok := decodeChange(w, r)
	if !ok {
		return
	}
	set, err := library.ParseSet(c.Set)
	if err != nil {
		writeStoreError(w, err)
		return
	}
	v, err := s.library.Patch(r.PathValue("device"), r.PathValue("uid"), *c.Rev, set)
	s.writeView(w, v, err)
}

func (s *Server) handleWebAction(w http.ResponseWriter, r *http.Request) {
	c, ok := decodeChange(w, r)
	if !ok {
		return
	}
	dev, uid, action := r.PathValue("device"), r.PathValue("uid"), r.PathValue("action")
	var v *library.View
	var err error
	switch action {
	case "dismiss-conflict":
		v, err = s.library.Dismiss(dev, uid, *c.Rev)
	case library.ActionTrash, library.ActionRestore, library.ActionPurge:
		v, err = s.library.Act(dev, uid, *c.Rev, action)
	default:
		writeError(w, http.StatusNotFound, "not_found", "no such action")
		return
	}
	s.writeView(w, v, err)
}
