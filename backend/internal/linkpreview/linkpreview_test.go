package linkpreview

import (
	"bytes"
	"encoding/json"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
)

func noAuth(h http.Handler) http.Handler { return h }

type upstream struct {
	srv     *httptest.Server
	hits    atomic.Int32
	headers atomic.Value // http.Header of the last page request
}

func (u *upstream) port() string {
	parsed, _ := url.Parse(u.srv.URL)
	return parsed.Port()
}

func newUpstream(t *testing.T, page func(base string) string) *upstream {
	t.Helper()
	u := &upstream{}
	var pngBytes bytes.Buffer
	img := image.NewRGBA(image.Rect(0, 0, 320, 160))
	for y := 0; y < 160; y++ {
		for x := 0; x < 320; x++ {
			img.Set(x, y, color.RGBA{R: uint8(x), G: uint8(y), B: 128, A: 255})
		}
	}
	if err := png.Encode(&pngBytes, img); err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	mux.HandleFunc("/article", func(w http.ResponseWriter, r *http.Request) {
		u.hits.Add(1)
		u.headers.Store(r.Header.Clone())
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		http.SetCookie(w, &http.Cookie{Name: "tracker", Value: "abc"})
		_, _ = w.Write([]byte(page(u.srv.URL)))
	})
	mux.HandleFunc("/moved", func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "/article", http.StatusFound)
	})
	mux.HandleFunc("/img.png", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "image/png")
		_, _ = w.Write(pngBytes.Bytes())
	})
	mux.HandleFunc("/file.zip", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/zip")
		_, _ = w.Write([]byte("PK"))
	})
	u.srv = httptest.NewServer(mux)
	t.Cleanup(u.srv.Close)
	return u
}

const ogPage = `<!doctype html><html><head>
<title>Fallback title</title>
<meta property="og:title" content="  The   Real Title ">
<meta property="og:description" content="A description.">
<meta property="og:site_name" content="Example News">
<meta property="og:image" content="/img.png">
<meta name="description" content="meta description">
</head><body><meta property="og:title" content="ignored after head"></body></html>`

func call(t *testing.T, s *Service, target string, header http.Header) *httptest.ResponseRecorder {
	t.Helper()
	mux := http.NewServeMux()
	s.Routes(mux, noAuth)
	req := httptest.NewRequest(http.MethodGet, "/v1/preview?url="+url.QueryEscape(target), nil)
	for k, v := range header {
		req.Header[k] = v
	}
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, req)
	return rec
}

func decode(t *testing.T, rec *httptest.ResponseRecorder) Preview {
	t.Helper()
	if rec.Code != http.StatusOK {
		t.Fatalf("status %d: %s", rec.Code, rec.Body.String())
	}
	var p Preview
	if err := json.Unmarshal(rec.Body.Bytes(), &p); err != nil {
		t.Fatal(err)
	}
	return p
}

func TestPreviewExtractsOpenGraphAndThumbHash(t *testing.T) {
	up := newUpstream(t, func(string) string { return ogPage })
	s := &Service{Client: up.srv.Client(), ExtraPorts: []string{up.port()}}
	rec := call(t, s, up.srv.URL+"/moved#frag", nil)
	p := decode(t, rec)
	if p.Title != "The Real Title" || p.Description != "A description." || p.SiteName != "Example News" {
		t.Fatalf("metadata: %+v", p)
	}
	if !strings.HasSuffix(p.URL, "/article") {
		t.Fatalf("final URL after redirect: %s", p.URL)
	}
	if len(p.ThumbHash) < 15 || len(p.ThumbHash) > 30 || p.ImageWidth != 320 || p.ImageHeight != 160 {
		t.Fatalf("thumb: %d bytes %dx%d", len(p.ThumbHash), p.ImageWidth, p.ImageHeight)
	}
	if rec.Body.Len() >= MaxResponseBytes {
		t.Fatalf("response %d bytes", rec.Body.Len())
	}
}

func TestUpstreamSeesNoClientIdentityAndCookiesAreNotRelayed(t *testing.T) {
	up := newUpstream(t, func(string) string { return ogPage })
	s := &Service{Client: up.srv.Client(), ExtraPorts: []string{up.port()}}
	rec := call(t, s, up.srv.URL+"/article", http.Header{
		"Cookie":          {"session=secret"},
		"X-Forwarded-For": {"203.0.113.9"},
		"X-Real-Ip":       {"203.0.113.9"},
		"Forwarded":       {"for=203.0.113.9"},
		"Authorization":   {"Bearer token"},
		"Accept-Language": {"de-DE"},
	})
	decode(t, rec)
	got := up.headers.Load().(http.Header)
	for _, h := range []string{"Cookie", "X-Forwarded-For", "X-Real-Ip", "Forwarded", "Authorization", "Accept-Language", "Referer"} {
		if v := got.Get(h); v != "" {
			t.Errorf("upstream received %s: %q", h, v)
		}
	}
	if got.Get("User-Agent") != userAgent {
		t.Errorf("user agent %q", got.Get("User-Agent"))
	}
	if c := rec.Header().Get("Set-Cookie"); c != "" {
		t.Errorf("Set-Cookie relayed: %q", c)
	}
}

func TestFallbacksCacheAndBudget(t *testing.T) {
	huge := strings.Repeat("é", 50_000)
	up := newUpstream(t, func(string) string {
		return `<html><head><title>Plain page</title><meta name="description" content="` + huge + `"></head></html>`
	})
	s := &Service{Client: up.srv.Client(), ExtraPorts: []string{up.port()}}
	rec := call(t, s, up.srv.URL+"/article", nil)
	p := decode(t, rec)
	if p.Title != "Plain page" || p.SiteName != "127.0.0.1" || len(p.ThumbHash) != 0 {
		t.Fatalf("fallbacks: %+v", p)
	}
	if rec.Body.Len() >= MaxResponseBytes {
		t.Fatalf("response %d bytes exceeds budget", rec.Body.Len())
	}
	call(t, s, up.srv.URL+"/article", nil)
	if up.hits.Load() != 1 {
		t.Fatalf("cache miss: %d upstream hits", up.hits.Load())
	}
}

func TestRejectsBadAndNonPublicDestinations(t *testing.T) {
	up := newUpstream(t, func(string) string { return ogPage })
	direct := &Service{Client: up.srv.Client(), ExtraPorts: []string{up.port()}}
	for _, bad := range []string{"", "ftp://example.com/x", "javascript:alert(1)", "https://user:pw@example.com/", "http://example.com:8080/"} {
		if rec := call(t, direct, bad, nil); rec.Code != http.StatusBadRequest {
			t.Errorf("%q: status %d", bad, rec.Code)
		}
	}
	if rec := call(t, direct, up.srv.URL+"/file.zip", nil); rec.Code != http.StatusUnprocessableEntity {
		t.Errorf("non-HTML: status %d", rec.Code)
	}
	// The production client refuses loopback (the httptest server) and private ranges after DNS resolution.
	guarded := &Service{Client: NewClient(), ExtraPorts: []string{up.port()}}
	loopback := strings.Replace(up.srv.URL, "http://127.0.0.1:", "http://localhost:", 1)
	for _, target := range []string{"http://127.0.0.1/", "http://localhost/", "http://10.0.0.1/", loopback + "/article"} {
		rec := call(t, guarded, target, nil)
		if rec.Code != http.StatusUnprocessableEntity && rec.Code != http.StatusBadRequest {
			t.Errorf("%s: status %d (%s)", target, rec.Code, rec.Body.String())
		}
	}
}

func TestDialGuard(t *testing.T) {
	for _, addr := range []string{"[::1]:443", "127.0.0.1:80", "10.0.0.1:443", "169.254.169.254:80", "8.8.8.8:8080", "garbage"} {
		if guardDial("tcp", addr, nil) == nil {
			t.Errorf("dial to %s allowed", addr)
		}
	}
	if err := guardDial("tcp", "8.8.8.8:443", nil); err != nil {
		t.Errorf("public dial refused: %v", err)
	}
}

func TestIsPublic(t *testing.T) {
	cases := map[string]bool{
		"8.8.8.8": true, "2606:4700::1111": true,
		"127.0.0.1": false, "10.1.2.3": false, "172.16.0.1": false, "192.168.1.1": false, "169.254.169.254": false,
		"100.64.0.1": false, "0.0.0.0": false, "::1": false, "fe80::1": false, "fd00::1": false, "::ffff:10.0.0.1": false,
		"64:ff9b::a00:1": false, "64:ff9b:1::a00:1": false, "2002:a00:1::1": false, "::a00:1": false, "224.0.0.1": false,
	}
	for addr, want := range cases {
		if got := IsPublic(netip.MustParseAddr(addr)); got != want {
			t.Errorf("IsPublic(%s) = %v", addr, got)
		}
	}
}

func TestThumbHashShape(t *testing.T) {
	opaque := bytes.Repeat([]byte{200, 30, 30, 255}, 16)
	h, err := ThumbHash(4, 4, opaque)
	if err != nil {
		t.Fatal(err)
	}
	// 5 header bytes + (27 luminance + 5 + 5 chroma AC nibbles) = 5 + 19.
	if len(h) != 24 || h[2]>>7 != 0 {
		t.Fatalf("opaque hash %d bytes, alpha bit %d", len(h), h[2]>>7)
	}
	transparent := bytes.Repeat([]byte{200, 30, 30, 0, 10, 10, 10, 255}, 8)
	ha, err := ThumbHash(4, 4, transparent)
	if err != nil {
		t.Fatal(err)
	}
	if ha[2]>>7 != 1 {
		t.Fatal("alpha flag not set")
	}
	if _, err := ThumbHash(101, 1, make([]byte, 404)); err == nil {
		t.Fatal("oversized input accepted")
	}
	wide := image.NewRGBA(image.Rect(0, 0, 400, 100))
	if hh, w, hgt, err := ImageThumbHash(wide); err != nil || w != 400 || hgt != 100 || hh[4]>>7 != 1 {
		t.Fatalf("landscape: err=%v %dx%d", err, w, hgt)
	}
}
