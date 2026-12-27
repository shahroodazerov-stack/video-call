// Package linkpreview is the privacy link-preview proxy (Phase 076).
//
//	GET /v1/preview?url=https://...   →  {"url","title","description","site_name","thumb_hash","image_width","image_height"}
//
// The server, not the phone, fetches the page so the linked site never sees the user's IP address, cookies or
// headers: upstream requests carry only a fixed User-Agent and Accept header, no cookie jar, and nothing copied
// from the client request (no X-Forwarded-For/Forwarded/X-Real-IP). Upstream Set-Cookie and other headers are
// never relayed. The Open Graph image is reduced to a ~25-byte ThumbHash so the response stays under
// [MaxResponseBytes] (15 KB) — small enough for a 2G link. Only public http(s) addresses on ports 80/443 are
// dialled (re-checked for every redirect hop and DNS answer), so the proxy cannot be used to reach internal
// services.
package linkpreview

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	_ "image/gif" // registers decoders for Open Graph images
	_ "image/jpeg"
	_ "image/png"
	"io"
	"mime"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode/utf8"

	"golang.org/x/net/html"

	"github.com/aether/backend/internal/httpx"
)

const (
	// MaxResponseBytes bounds the JSON returned to the client.
	MaxResponseBytes = 15 << 10
	maxHTMLBytes     = 512 << 10
	maxImageBytes    = 2 << 20
	maxImagePixels   = 40_000_000
	maxURLLength     = 2048
	maxTitleRunes    = 300
	maxDescRunes     = 1000
	maxSiteRunes     = 100
	maxRedirects     = 3
	fetchTimeout     = 8 * time.Second
	userAgent        = "AetherLinkPreview/1.0 (+privacy proxy; no cookies)"
	cacheTTL         = time.Hour
	cacheEntries     = 4096
)

// Preview is the response body.
type Preview struct {
	URL         string      `json:"url"`
	Title       string      `json:"title,omitempty"`
	Description string      `json:"description,omitempty"`
	SiteName    string      `json:"site_name,omitempty"`
	ThumbHash   httpx.Bytes `json:"thumb_hash,omitempty"`
	ImageWidth  int         `json:"image_width,omitempty"`
	ImageHeight int         `json:"image_height,omitempty"`
}

// Service implements the endpoint.
type Service struct {
	// Client fetches upstream pages; NewClient() in production. Must not have a cookie jar.
	Client *http.Client
	Now    func() time.Time
	// ExtraPorts widens the 80/443 URL policy (tests against httptest servers only; the production dialer
	// enforces 80/443 regardless).
	ExtraPorts []string

	mu    sync.Mutex
	cache map[string]cached
	order []string
}

type cached struct {
	preview Preview
	expires time.Time
}

var (
	errBlocked  = errors.New("destination address is not public")
	errNotHTML  = errors.New("not an HTML page")
	errTooLarge = errors.New("upstream body too large")
)

// Routes registers the endpoint behind authn (only signed-in clients may use the proxy).
func (s *Service) Routes(mux *http.ServeMux, authn func(http.Handler) http.Handler) {
	mux.Handle("GET /v1/preview", authn(http.HandlerFunc(s.preview)))
}

func (s *Service) preview(w http.ResponseWriter, r *http.Request) {
	target, err := validateURL(r.URL.Query().Get("url"), s.ExtraPorts)
	if err != nil {
		httpx.WriteError(w, http.StatusBadRequest, "BAD_URL", err.Error())
		return
	}
	key := target.String()
	if p, ok := s.lookup(key); ok {
		writePreview(w, p)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), fetchTimeout)
	defer cancel()
	p, err := s.fetch(ctx, target)
	switch {
	case errors.Is(err, errBlocked):
		httpx.WriteError(w, http.StatusUnprocessableEntity, "BLOCKED_DESTINATION", "destination is not a public web address")
		return
	case errors.Is(err, errNotHTML):
		httpx.WriteError(w, http.StatusUnprocessableEntity, "NOT_HTML", "the link does not point to a web page")
		return
	case err != nil:
		httpx.WriteError(w, http.StatusBadGateway, "UPSTREAM", "the page could not be fetched")
		return
	}
	s.store(key, p)
	writePreview(w, p)
}

func writePreview(w http.ResponseWriter, p Preview) {
	body, _ := json.Marshal(fitBudget(p))
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "private, max-age=3600")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(body)
}

// fitBudget guarantees the encoded preview is under MaxResponseBytes, dropping the least useful fields first.
func fitBudget(p Preview) Preview {
	for _, shrink := range []func(*Preview){
		func(*Preview) {},
		func(p *Preview) { p.Description = truncate(p.Description, maxDescRunes/4) },
		func(p *Preview) { p.Description = "" },
		func(p *Preview) { p.Title = truncate(p.Title, maxTitleRunes/4) },
		func(p *Preview) { p.URL = truncate(p.URL, maxURLLength/4) },
	} {
		shrink(&p)
		if b, err := json.Marshal(p); err == nil && len(b) < MaxResponseBytes {
			return p
		}
	}
	return Preview{URL: truncate(p.URL, 256)}
}

func portAllowed(port string, extra []string) bool {
	if port == "" || port == "80" || port == "443" {
		return true
	}
	for _, p := range extra {
		if p == port {
			return true
		}
	}
	return false
}

func validateURL(raw string, extraPorts []string) (*url.URL, error) {
	if raw == "" || len(raw) > maxURLLength {
		return nil, errors.New("url is required and must be at most 2048 bytes")
	}
	u, err := url.Parse(raw)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Hostname() == "" || u.User != nil {
		return nil, errors.New("only absolute http(s) URLs without credentials are allowed")
	}
	if !portAllowed(u.Port(), extraPorts) {
		return nil, errors.New("only ports 80 and 443 are allowed")
	}
	u.Fragment = ""
	return u, nil
}

func (s *Service) fetch(ctx context.Context, target *url.URL) (Preview, error) {
	page, final, err := s.get(ctx, target, "text/html,application/xhtml+xml", maxHTMLBytes, isHTML, true)
	if err != nil {
		return Preview{}, err
	}
	meta := parseMeta(page, final, s.ExtraPorts)
	p := Preview{
		URL:         final.String(),
		Title:       truncate(meta.title, maxTitleRunes),
		Description: truncate(meta.description, maxDescRunes),
		SiteName:    truncate(meta.siteName, maxSiteRunes),
	}
	if meta.canonical != nil {
		p.URL = meta.canonical.String()
	}
	if meta.image != nil {
		// A broken or oversized image only costs the thumbnail, never the preview.
		if data, _, err := s.get(ctx, meta.image, "image/*", maxImageBytes, isImage, false); err == nil {
			if hash, w, h, err := decodeThumb(data); err == nil {
				p.ThumbHash, p.ImageWidth, p.ImageHeight = hash, w, h
			}
		}
	}
	return p, nil
}

func decodeThumb(data []byte) ([]byte, int, int, error) {
	cfg, _, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil {
		return nil, 0, 0, err
	}
	if cfg.Width*cfg.Height > maxImagePixels {
		return nil, 0, 0, errTooLarge
	}
	img, _, err := image.Decode(bytes.NewReader(data))
	if err != nil {
		return nil, 0, 0, err
	}
	return ImageThumbHash(img)
}

// get performs one privacy-preserving GET: fresh request, fixed headers, no cookies, bounded body. With truncate,
// bodies over limit are cut (an HTML head is all that is needed); otherwise they fail with errTooLarge.
func (s *Service) get(
	ctx context.Context, u *url.URL, accept string, limit int64, okType func(string) bool, truncate bool,
) ([]byte, *url.URL, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return nil, nil, err
	}
	req.Header = http.Header{"User-Agent": {userAgent}, "Accept": {accept}}
	resp, err := s.Client.Do(req)
	if err != nil {
		if errors.Is(err, errBlocked) {
			return nil, nil, errBlocked
		}
		return nil, nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return nil, nil, fmt.Errorf("upstream status %d", resp.StatusCode)
	}
	if !okType(resp.Header.Get("Content-Type")) {
		return nil, nil, errNotHTML
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil {
		return nil, nil, err
	}
	if int64(len(body)) > limit {
		if !truncate {
			return nil, nil, errTooLarge
		}
		body = body[:limit]
	}
	return body, resp.Request.URL, nil
}

func isHTML(contentType string) bool {
	mt, _, err := mime.ParseMediaType(contentType)
	return err == nil && (mt == "text/html" || mt == "application/xhtml+xml")
}

func isImage(contentType string) bool {
	mt, _, err := mime.ParseMediaType(contentType)
	return err == nil && strings.HasPrefix(mt, "image/")
}

type pageMeta struct {
	title, description, siteName string
	image, canonical             *url.URL
}

// parseMeta reads Open Graph / Twitter / HTML metadata from the document head.
func parseMeta(page []byte, base *url.URL, extraPorts []string) pageMeta {
	var m pageMeta
	var htmlTitle, metaDesc, twTitle, twDesc, twImage, ogImage, ogURL string
	z := html.NewTokenizer(bytes.NewReader(page))
	inTitle := false
	for {
		tt := z.Next()
		switch tt {
		case html.ErrorToken:
			return finishMeta(m, base, extraPorts, htmlTitle, metaDesc, twTitle, twDesc, twImage, ogImage, ogURL)
		case html.StartTagToken, html.SelfClosingTagToken:
			name, hasAttr := z.TagName()
			switch string(name) {
			case "title":
				inTitle = tt == html.StartTagToken
			case "body":
				return finishMeta(m, base, extraPorts, htmlTitle, metaDesc, twTitle, twDesc, twImage, ogImage, ogURL)
			case "meta":
				if !hasAttr {
					continue
				}
				var key, content string
				for {
					k, v, more := z.TagAttr()
					switch strings.ToLower(string(k)) {
					case "property", "name":
						key = strings.ToLower(strings.TrimSpace(string(v)))
					case "content":
						content = clean(string(v))
					}
					if !more {
						break
					}
				}
				switch key {
				case "og:title":
					m.title = content
				case "og:description":
					m.description = content
				case "og:site_name":
					m.siteName = content
				case "og:image", "og:image:url", "og:image:secure_url":
					if ogImage == "" {
						ogImage = content
					}
				case "og:url":
					ogURL = content
				case "twitter:title":
					twTitle = content
				case "twitter:description":
					twDesc = content
				case "twitter:image":
					twImage = content
				case "description":
					metaDesc = content
				}
			}
		case html.TextToken:
			if inTitle && htmlTitle == "" {
				htmlTitle = clean(string(z.Text()))
			}
		case html.EndTagToken:
			if name, _ := z.TagName(); string(name) == "title" {
				inTitle = false
			} else if string(name) == "head" {
				return finishMeta(m, base, extraPorts, htmlTitle, metaDesc, twTitle, twDesc, twImage, ogImage, ogURL)
			}
		}
	}
}

func finishMeta(m pageMeta, base *url.URL, extraPorts []string, htmlTitle, metaDesc, twTitle, twDesc, twImage, ogImage, ogURL string) pageMeta {
	m.title = firstNonEmpty(m.title, twTitle, htmlTitle)
	m.description = firstNonEmpty(m.description, twDesc, metaDesc)
	if m.siteName == "" {
		m.siteName = strings.TrimPrefix(base.Hostname(), "www.")
	}
	m.image = resolve(base, firstNonEmpty(ogImage, twImage), extraPorts)
	m.canonical = resolve(base, ogURL, extraPorts)
	return m
}

func resolve(base *url.URL, ref string, extraPorts []string) *url.URL {
	if ref == "" {
		return nil
	}
	u, err := base.Parse(ref)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil {
		return nil
	}
	if !portAllowed(u.Port(), extraPorts) {
		return nil
	}
	u.Fragment = ""
	return u
}

func firstNonEmpty(v ...string) string {
	for _, s := range v {
		if s != "" {
			return s
		}
	}
	return ""
}

func clean(s string) string {
	s = strings.ToValidUTF8(s, "\uFFFD")
	return strings.Join(strings.Fields(s), " ")
}

func truncate(s string, maxRunes int) string {
	if utf8.RuneCountInString(s) <= maxRunes {
		return s
	}
	r := []rune(s)
	return strings.TrimSpace(string(r[:maxRunes-1])) + "…"
}

func (s *Service) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

func (s *Service) lookup(key string) (Preview, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	c, ok := s.cache[key]
	if !ok || s.now().After(c.expires) {
		return Preview{}, false
	}
	return c.preview, true
}

func (s *Service) store(key string, p Preview) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cache == nil {
		s.cache = make(map[string]cached)
	}
	if _, exists := s.cache[key]; !exists {
		s.order = append(s.order, key)
	}
	s.cache[key] = cached{preview: p, expires: s.now().Add(cacheTTL)}
	for len(s.order) > cacheEntries {
		delete(s.cache, s.order[0])
		s.order = s.order[1:]
	}
}

// NewClient returns the production upstream client: public addresses on 80/443 only, no proxy, no cookies,
// at most maxRedirects hops.
func NewClient() *http.Client {
	dialer := &net.Dialer{Timeout: 5 * time.Second, Control: guardDial}
	transport := &http.Transport{
		Proxy:                 nil,
		DialContext:           dialer.DialContext,
		ForceAttemptHTTP2:     true,
		MaxIdleConns:          64,
		IdleConnTimeout:       30 * time.Second,
		TLSHandshakeTimeout:   5 * time.Second,
		ResponseHeaderTimeout: 6 * time.Second,
	}
	return &http.Client{
		Transport: transport,
		Timeout:   fetchTimeout,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) >= maxRedirects {
				return errors.New("too many redirects")
			}
			if _, err := validateURL(req.URL.String(), nil); err != nil {
				return errBlocked
			}
			// Keep the request anonymous across hops: drop anything net/http would carry over.
			req.Header = http.Header{"User-Agent": {userAgent}, "Accept": via[0].Header.Values("Accept")}
			return nil
		},
	}
}

// guardDial runs after DNS resolution, so it sees the real address being dialled (no DNS-rebinding bypass).
func guardDial(_, address string, _ syscall.RawConn) error {
	host, port, err := net.SplitHostPort(address)
	if err != nil {
		return errBlocked
	}
	if port != "80" && port != "443" {
		return errBlocked
	}
	addr, err := netip.ParseAddr(host)
	if err != nil || !IsPublic(addr) {
		return errBlocked
	}
	return nil
}

var nonPublic = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"), // carrier-grade NAT
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"),
	netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("240.0.0.0/4"),
	netip.MustParsePrefix("64:ff9b::/96"), // NAT64 can map to private IPv4
	netip.MustParsePrefix("2001:db8::/32"),
	// These carry an IPv4 address inside them, which a translator or tunnel may forward to a private host.
	netip.MustParsePrefix("64:ff9b:1::/48"), // local-use NAT64
	netip.MustParsePrefix("2002::/16"),      // 6to4
	netip.MustParsePrefix("::/96"),          // deprecated IPv4-compatible
}

// IsPublic reports whether addr is a globally routable unicast address.
func IsPublic(addr netip.Addr) bool {
	addr = addr.Unmap()
	if !addr.IsValid() || !addr.IsGlobalUnicast() || addr.IsPrivate() || addr.IsLoopback() ||
		addr.IsLinkLocalUnicast() || addr.IsMulticast() || addr.IsUnspecified() {
		return false
	}
	for _, p := range nonPublic {
		if p.Contains(addr) {
			return false
		}
	}
	return true
}
