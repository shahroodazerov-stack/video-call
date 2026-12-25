// Package smoke drives a running gateway the way two real clients would (phase 195): health, phone registration,
// device-key authentication, prekey publication, an end-to-end encrypted message relayed over the WebSocket
// transport, a chunked and resumable media upload with ranged download, TURN credentials, 1:1 call signalling
// through the relay and an SFU room grant. It is used by cmd/smoke against the docker compose stack and by its
// own tests against an in-process gateway.
package smoke

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/coder/websocket"
	"google.golang.org/protobuf/proto"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/codec"
	"github.com/aether/backend/internal/ulid"
	"github.com/aether/backend/internal/wire"
)

// Config selects the gateway under test.
type Config struct {
	// BaseURL is the gateway origin, e.g. https://localhost:8443.
	BaseURL string
	// OTP is the development verification code the gateway accepts (AETHER_DEV_OTP).
	OTP string
	// InsecureLoopbackTLS accepts the stack's self-signed certificate; it is refused for non-loopback hosts.
	InsecureLoopbackTLS bool
	// RequireSFU fails (instead of skipping) the room step when the gateway has no LiveKit configured.
	RequireSFU bool
	// RequireTURN fails (instead of skipping) the TURN step when the gateway has no TURN secret configured.
	RequireTURN bool
	// HTTPClient overrides the client (tests); TLS options are then ignored.
	HTTPClient *http.Client
	Timeout    time.Duration
}

// Status of one smoke step.
type Status string

const (
	Pass Status = "PASS"
	Fail Status = "FAIL"
	Skip Status = "SKIP"
)

// Step is one line of the pass/fail summary.
type Step struct {
	Name     string
	Status   Status
	Detail   string
	Duration time.Duration
}

// Report is the ordered result of a run.
type Report struct{ Steps []Step }

// OK reports whether no step failed.
func (r Report) OK() bool {
	for _, s := range r.Steps {
		if s.Status == Fail {
			return false
		}
	}
	return len(r.Steps) > 0
}

// Summary renders the pass/fail table.
func (r Report) Summary() string {
	var b strings.Builder
	passed, skipped, failed := 0, 0, 0
	for _, s := range r.Steps {
		fmt.Fprintf(&b, "%-4s %-28s %7.0fms  %s\n", s.Status, s.Name, float64(s.Duration.Microseconds())/1000, s.Detail)
		switch s.Status {
		case Pass:
			passed++
		case Skip:
			skipped++
		case Fail:
			failed++
		}
	}
	fmt.Fprintf(&b, "smoke: %d passed, %d skipped, %d failed\n", passed, skipped, failed)
	return b.String()
}

var errSkip = errors.New("skipped")

type skipError struct{ reason string }

func (e skipError) Error() string   { return e.reason }
func (e skipError) Is(t error) bool { return t == errSkip }

// Run executes every step in order; a failing step stops the run because later steps depend on it.
func Run(ctx context.Context, cfg Config) Report {
	if cfg.Timeout == 0 {
		cfg.Timeout = 10 * time.Second
	}
	r := &runner{cfg: cfg}
	steps := []struct {
		name string
		fn   func(context.Context) (string, error)
	}{
		{"health", r.health},
		{"register two accounts", r.register},
		{"device-key auth tokens", r.tokens},
		{"publish prekeys", r.publishKeys},
		{"relay websocket connect", r.connect},
		{"e2ee message A->B", r.message},
		{"chunked media upload/resume", r.media},
		{"turn credentials", r.turn},
		{"call signalling A<->B", r.callSignal},
		{"sfu room grant", r.room},
		{"report a user", r.report},
	}
	var report Report
	defer r.close()
	for _, s := range steps {
		start := time.Now()
		sctx, cancel := context.WithTimeout(ctx, cfg.Timeout)
		detail, err := s.fn(sctx)
		cancel()
		step := Step{Name: s.name, Status: Pass, Detail: detail, Duration: time.Since(start)}
		if errors.Is(err, errSkip) {
			step.Status, step.Detail = Skip, err.Error()
		} else if err != nil {
			step.Status, step.Detail = Fail, err.Error()
		}
		report.Steps = append(report.Steps, step)
		if step.Status == Fail {
			break
		}
	}
	return report
}

type client struct {
	name      string
	identity  ed25519.PrivateKey
	authKey   ed25519.PrivateKey
	agreement *ecdh.PrivateKey
	signedPre *ecdh.PrivateKey
	user      ulid.ID
	device    uint8
	token     string
	ws        *websocket.Conn
	seq       uint32
}

type runner struct {
	cfg        Config
	http       *http.Client
	codec      *codec.Codec
	alice, bob *client
}

func (r *runner) close() {
	for _, c := range []*client{r.alice, r.bob} {
		if c != nil && c.ws != nil {
			_ = c.ws.Close(websocket.StatusNormalClosure, "smoke done")
		}
	}
}

func (r *runner) url(path string) string { return strings.TrimRight(r.cfg.BaseURL, "/") + path }

func (r *runner) health(ctx context.Context) (string, error) {
	if r.cfg.HTTPClient != nil {
		r.http = r.cfg.HTTPClient
	} else {
		transport := http.DefaultTransport.(*http.Transport).Clone()
		if r.cfg.InsecureLoopbackTLS {
			u, err := url.Parse(r.cfg.BaseURL)
			if err != nil {
				return "", err
			}
			if !isLoopback(u.Hostname()) {
				return "", fmt.Errorf("refusing to skip TLS verification for non-loopback host %q", u.Hostname())
			}
			transport.TLSClientConfig = &tls.Config{InsecureSkipVerify: true, MinVersion: tls.VersionTLS13} //nolint:gosec // loopback dev stack only
		}
		r.http = &http.Client{Transport: transport}
	}
	c, err := codec.New()
	if err != nil {
		return "", err
	}
	r.codec = c
	for _, path := range []string{"/healthz", "/readyz"} {
		if _, err := r.do(ctx, http.MethodGet, path, "", nil, nil, http.StatusOK); err != nil {
			return "", err
		}
	}
	return "healthz and readyz 200", nil
}

func isLoopback(host string) bool {
	if host == "localhost" {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func (r *runner) register(ctx context.Context) (string, error) {
	var err error
	if r.alice, err = r.newAccount(ctx, "alice"); err != nil {
		return "", err
	}
	if r.bob, err = r.newAccount(ctx, "bob"); err != nil {
		return "", err
	}
	return fmt.Sprintf("alice=%s bob=%s (primary devices)", r.alice.user, r.bob.user), nil
}

func (r *runner) newAccount(ctx context.Context, name string) (*client, error) {
	c := &client{name: name}
	var err error
	if _, c.identity, err = ed25519.GenerateKey(rand.Reader); err != nil {
		return nil, err
	}
	if _, c.authKey, err = ed25519.GenerateKey(rand.Reader); err != nil {
		return nil, err
	}
	if c.agreement, err = ecdh.X25519().GenerateKey(rand.Reader); err != nil {
		return nil, err
	}
	if c.signedPre, err = ecdh.X25519().GenerateKey(rand.Reader); err != nil {
		return nil, err
	}
	phone, err := testPhone()
	if err != nil {
		return nil, err
	}
	var started struct {
		SessionID string `json:"session_id"`
	}
	if _, err := r.do(ctx, http.MethodPost, "/v1/auth/phone/start", "", map[string]string{"phone": phone}, &started, http.StatusOK); err != nil {
		return nil, fmt.Errorf("%s phone start: %w", name, err)
	}
	agreementPub := c.agreement.PublicKey().Bytes()
	body := map[string]any{
		"session_id":                   started.SessionID,
		"code":                         r.cfg.OTP,
		"identity_key":                 b64(c.identity.Public().(ed25519.PublicKey)),
		"identity_agreement_key":       b64(agreementPub),
		"identity_agreement_signature": b64(ed25519.Sign(c.identity, append([]byte{0x05}, agreementPub...))),
		"auth_key":                     b64(c.authKey.Public().(ed25519.PublicKey)),
		"registration_id":              registrationID(),
	}
	var registered struct {
		UserID   string `json:"user_id"`
		DeviceID uint8  `json:"device_id"`
	}
	if _, err := r.do(ctx, http.MethodPost, "/v1/auth/phone/verify", "", body, &registered, http.StatusOK); err != nil {
		return nil, fmt.Errorf("%s phone verify: %w", name, err)
	}
	if c.user, err = ulid.Parse(registered.UserID); err != nil {
		return nil, err
	}
	c.device = registered.DeviceID
	return c, nil
}

// testPhone returns a number in the +1 555-01xx fictional range plus random digits, unique per run.
func testPhone() (string, error) {
	n, err := rand.Int(rand.Reader, big.NewInt(10_000_000))
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("+1555%07d", n.Int64()), nil
}

func registrationID() uint32 {
	var b [4]byte
	_, _ = rand.Read(b[:])
	return binary.BigEndian.Uint32(b[:])&(1<<31-1) | 1
}

func (r *runner) tokens(ctx context.Context) (string, error) {
	for _, c := range []*client{r.alice, r.bob} {
		var ch struct {
			Nonce string `json:"nonce"`
		}
		ref := map[string]any{"user_id": c.user.String(), "device_id": c.device}
		if _, err := r.do(ctx, http.MethodPost, "/v1/auth/challenge", "", ref, &ch, http.StatusOK); err != nil {
			return "", fmt.Errorf("%s challenge: %w", c.name, err)
		}
		nonce, err := unb64(ch.Nonce)
		if err != nil {
			return "", err
		}
		sig := ed25519.Sign(c.authKey, auth.DeviceAuthMessage(nonce, c.user, c.device))
		var tok struct {
			AccessToken string `json:"access_token"`
		}
		req := map[string]any{"user_id": c.user.String(), "device_id": c.device, "nonce": b64(nonce), "signature": b64(sig)}
		if _, err := r.do(ctx, http.MethodPost, "/v1/auth/token", "", req, &tok, http.StatusOK); err != nil {
			return "", fmt.Errorf("%s token: %w", c.name, err)
		}
		c.token = tok.AccessToken
		if _, err := r.do(ctx, http.MethodGet, "/v1/devices", c.token, nil, nil, http.StatusOK); err != nil {
			return "", fmt.Errorf("%s authenticated call: %w", c.name, err)
		}
	}
	return "challenge signed with device keys; bearer tokens accepted", nil
}

func (r *runner) publishKeys(ctx context.Context) (string, error) {
	for _, c := range []*client{r.alice, r.bob} {
		pub := c.signedPre.PublicKey().Bytes()
		otk, err := ecdh.X25519().GenerateKey(rand.Reader)
		if err != nil {
			return "", err
		}
		up := &wire.PreKeyUpload{
			SignedPrekey:   &wire.SignedPreKey{KeyId: 1, PublicKey: pub, Signature: ed25519.Sign(c.identity, append([]byte{0x05}, pub...)), CreatedAt: uint64(time.Now().Unix())},
			OneTimePrekeys: []*wire.OneTimePreKey{{KeyId: 1, PublicKey: otk.PublicKey().Bytes()}},
		}
		raw, err := proto.Marshal(up)
		if err != nil {
			return "", err
		}
		if _, err := r.doRaw(ctx, http.MethodPut, "/v1/keys", c.token, "application/x-protobuf", raw, http.StatusNoContent); err != nil {
			return "", fmt.Errorf("%s upload keys: %w", c.name, err)
		}
	}
	return "signed + one-time prekeys uploaded for both devices", nil
}

func (r *runner) connect(ctx context.Context) (string, error) {
	for _, c := range []*client{r.alice, r.bob} {
		ws, _, err := websocket.Dial(ctx, strings.Replace(r.url("/v1/relay/ws"), "http", "ws", 1), &websocket.DialOptions{
			HTTPClient: r.http,
			HTTPHeader: http.Header{"Authorization": {"Bearer " + c.token}},
		})
		if err != nil {
			return "", fmt.Errorf("%s dial: %w", c.name, err)
		}
		ws.SetReadLimit(1 << 20)
		c.ws = ws
		if err := r.send(ctx, c, &wire.ClientFrame{Body: &wire.ClientFrame_Ping{Ping: &wire.Ping{ClientTs: uint64(time.Now().UnixMilli())}}}); err != nil {
			return "", err
		}
		if _, err := r.await(ctx, c, func(f *wire.ServerFrame) bool { return f.GetPong() != nil }); err != nil {
			return "", fmt.Errorf("%s pong: %w", c.name, err)
		}
	}
	return "both devices connected; ping/pong over zstd-framed protobuf", nil
}

func (r *runner) send(ctx context.Context, c *client, f *wire.ClientFrame) error {
	c.seq++
	f.Seq = c.seq
	raw, err := proto.Marshal(f)
	if err != nil {
		return err
	}
	return c.ws.Write(ctx, websocket.MessageBinary, r.codec.Encode(raw))
}

func (r *runner) await(ctx context.Context, c *client, match func(*wire.ServerFrame) bool) (*wire.ServerFrame, error) {
	for {
		_, data, err := c.ws.Read(ctx)
		if err != nil {
			return nil, err
		}
		payload, err := r.codec.Decode(data)
		if err != nil {
			return nil, err
		}
		var f wire.ServerFrame
		if err := proto.Unmarshal(payload, &f); err != nil {
			return nil, err
		}
		if f.GetError() != nil && !match(&f) {
			return nil, fmt.Errorf("server error: %s", f.GetError().String())
		}
		if match(&f) {
			return &f, nil
		}
	}
}

// message: Alice fetches Bob's prekey bundle, verifies the signed prekey against Bob's identity key, encrypts with
// an ephemeral X25519 agreement (HKDF-SHA256 → AES-256-GCM) and sends it through the relay; Bob decrypts it. The
// gateway only ever sees the ephemeral public key and ciphertext.
func (r *runner) message(ctx context.Context) (string, error) {
	raw, err := r.doRaw(ctx, http.MethodGet, fmt.Sprintf("/v1/keys/%s/%d", r.bob.user, r.bob.device), r.alice.token, "", nil, http.StatusOK)
	if err != nil {
		return "", fmt.Errorf("fetch bundle: %w", err)
	}
	var bundle wire.PreKeyBundle
	if err := proto.Unmarshal(raw, &bundle); err != nil {
		return "", err
	}
	sp := bundle.GetSignedPrekey()
	if !ed25519.Verify(bundle.GetIdentityKey(), append([]byte{0x05}, sp.GetPublicKey()...), sp.GetSignature()) {
		return "", errors.New("bundle signed prekey does not verify against the identity key")
	}
	bobPre, err := ecdh.X25519().NewPublicKey(sp.GetPublicKey())
	if err != nil {
		return "", err
	}
	plaintext := make([]byte, 100)
	if _, err := rand.Read(plaintext); err != nil {
		return "", err
	}
	eph, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return "", err
	}
	sealed, err := seal(eph, bobPre, plaintext)
	if err != nil {
		return "", err
	}
	id := ulid.New()
	msg := &wire.EncryptedMessage{
		Id: id.Bytes(), Recipient: r.bob.user.Bytes(), RecipientDevice: uint32(r.bob.device),
		Type: wire.EncryptedMessage_CIPHERTEXT, Ciphertext: sealed,
	}
	if err := r.send(ctx, r.alice, &wire.ClientFrame{Body: &wire.ClientFrame_Send{Send: msg}}); err != nil {
		return "", err
	}
	if _, err := r.await(ctx, r.alice, func(f *wire.ServerFrame) bool { return f.GetReceipt() != nil }); err != nil {
		return "", fmt.Errorf("server receipt: %w", err)
	}
	got, err := r.await(ctx, r.bob, func(f *wire.ServerFrame) bool { return bytes.Equal(f.GetDeliver().GetId(), id.Bytes()) })
	if err != nil {
		return "", fmt.Errorf("delivery: %w", err)
	}
	opened, err := open(r.bob.signedPre, got.GetDeliver().GetCiphertext())
	if err != nil {
		return "", fmt.Errorf("decrypt: %w", err)
	}
	if !bytes.Equal(opened, plaintext) {
		return "", errors.New("decrypted plaintext differs")
	}
	if ulid.ID(got.GetDeliver().GetSenderUser()) != r.alice.user {
		return "", errors.New("relay did not stamp the authenticated sender")
	}
	if err := r.send(ctx, r.bob, &wire.ClientFrame{Body: &wire.ClientFrame_Ack{Ack: &wire.AckBatch{Kind: wire.AckBatch_SERVER_DELIVERY, MessageIds: id.Bytes()}}}); err != nil {
		return "", err
	}
	return fmt.Sprintf("%d-byte ciphertext delivered and decrypted; sender stamped by relay", len(sealed)), nil
}

const sealInfo = "aether-smoke-v1"

func seal(eph *ecdh.PrivateKey, to *ecdh.PublicKey, plaintext []byte) ([]byte, error) {
	secret, err := eph.ECDH(to)
	if err != nil {
		return nil, err
	}
	aead, err := aeadFor(secret, eph.PublicKey().Bytes(), to.Bytes())
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, aead.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return nil, err
	}
	out := append(append([]byte{}, eph.PublicKey().Bytes()...), nonce...)
	return aead.Seal(out, nonce, plaintext, eph.PublicKey().Bytes()), nil
}

func open(recipient *ecdh.PrivateKey, sealed []byte) ([]byte, error) {
	if len(sealed) < 32+12+16 {
		return nil, errors.New("ciphertext too short")
	}
	ephPub, err := ecdh.X25519().NewPublicKey(sealed[:32])
	if err != nil {
		return nil, err
	}
	secret, err := recipient.ECDH(ephPub)
	if err != nil {
		return nil, err
	}
	aead, err := aeadFor(secret, sealed[:32], recipient.PublicKey().Bytes())
	if err != nil {
		return nil, err
	}
	return aead.Open(nil, sealed[32:32+aead.NonceSize()], sealed[32+aead.NonceSize():], sealed[:32])
}

func aeadFor(secret, ephPub, recipientPub []byte) (cipher.AEAD, error) {
	salt := append(append([]byte{}, ephPub...), recipientPub...)
	key, err := hkdf.Key(sha256.New, secret, salt, sealInfo, 32)
	if err != nil {
		return nil, err
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}

const chunk = 64 << 10

// media uploads 2.5 chunks with tus, simulating a dropped connection after the first chunk (resume from HEAD's
// Upload-Offset), then downloads a byte range through a signed URL.
func (r *runner) media(ctx context.Context) (string, error) {
	blob := make([]byte, 2*chunk+chunk/2)
	if _, err := rand.Read(blob); err != nil {
		return "", err
	}
	h := map[string]string{"Tus-Resumable": "1.0.0", "Upload-Length": strconv.Itoa(len(blob))}
	resp, err := r.request(ctx, http.MethodPost, "/v1/media/uploads", r.alice.token, h, nil, http.StatusCreated)
	if err != nil {
		return "", fmt.Errorf("create: %w", err)
	}
	loc, err := url.Parse(resp.Header.Get("Location"))
	if err != nil || loc.Path == "" {
		return "", fmt.Errorf("bad Location %q", resp.Header.Get("Location"))
	}
	mediaID := loc.Path[strings.LastIndex(loc.Path, "/")+1:]
	if err := r.patch(ctx, loc.Path, blob, 0); err != nil {
		return "", err
	}
	head, err := r.request(ctx, http.MethodHead, loc.Path, r.alice.token, map[string]string{"Tus-Resumable": "1.0.0"}, nil, http.StatusOK)
	if err != nil {
		return "", fmt.Errorf("head: %w", err)
	}
	offset, err := strconv.Atoi(head.Header.Get("Upload-Offset"))
	if err != nil || offset != chunk {
		return "", fmt.Errorf("resume offset %q, want %d", head.Header.Get("Upload-Offset"), chunk)
	}
	for off := offset; off < len(blob); off += chunk {
		if err := r.patch(ctx, loc.Path, blob, off); err != nil {
			return "", err
		}
	}
	var signed struct {
		URL string `json:"url"`
	}
	if _, err := r.do(ctx, http.MethodPost, "/v1/media/"+mediaID+"/url", r.alice.token, nil, &signed, http.StatusOK); err != nil {
		return "", fmt.Errorf("sign url: %w", err)
	}
	su, err := url.Parse(signed.URL)
	if err != nil {
		return "", err
	}
	from, to := chunk-100, chunk+99
	rng, err := r.request(ctx, http.MethodGet, su.RequestURI(), "", map[string]string{"Range": fmt.Sprintf("bytes=%d-%d", from, to)}, nil, http.StatusPartialContent)
	if err != nil {
		return "", fmt.Errorf("ranged download: %w", err)
	}
	got, err := io.ReadAll(rng.Body)
	_ = rng.Body.Close()
	if err != nil {
		return "", err
	}
	if !bytes.Equal(got, blob[from:to+1]) {
		return "", errors.New("ranged download differs from the uploaded bytes")
	}
	return fmt.Sprintf("%d bytes in 3 chunks, resumed at %d, range across a chunk boundary verified", len(blob), offset), nil
}

func (r *runner) patch(ctx context.Context, path string, blob []byte, offset int) error {
	end := min(offset+chunk, len(blob))
	sum := sha256.Sum256(blob[offset:end])
	h := map[string]string{
		"Tus-Resumable":   "1.0.0",
		"Content-Type":    "application/offset+octet-stream",
		"Upload-Offset":   strconv.Itoa(offset),
		"Upload-Checksum": "sha256 " + base64.StdEncoding.EncodeToString(sum[:]),
	}
	resp, err := r.request(ctx, http.MethodPatch, path, r.alice.token, h, blob[offset:end], http.StatusNoContent)
	if err != nil {
		return fmt.Errorf("patch at %d: %w", offset, err)
	}
	if got := resp.Header.Get("Upload-Offset"); got != strconv.Itoa(end) {
		return fmt.Errorf("patch at %d: Upload-Offset %q, want %d", offset, got, end)
	}
	return nil
}

func (r *runner) turn(ctx context.Context) (string, error) {
	var creds struct {
		Username string   `json:"username"`
		Password string   `json:"password"`
		URIs     []string `json:"uris"`
	}
	status, err := r.do(ctx, http.MethodGet, "/v1/calls/turn", r.alice.token, nil, &creds, http.StatusOK)
	if status == http.StatusServiceUnavailable && !r.cfg.RequireTURN {
		return "", skipError{"gateway has no TURN secret configured"}
	}
	if err != nil {
		return "", err
	}
	if creds.Username == "" || creds.Password == "" || len(creds.URIs) == 0 {
		return "", errors.New("incomplete TURN credentials")
	}
	return fmt.Sprintf("ephemeral credentials for %d TURN URIs", len(creds.URIs)), nil
}

func (r *runner) callSignal(ctx context.Context) (string, error) {
	callID := ulid.New().Bytes()
	offer := &wire.CallSignal{CallId: callID, ToUser: r.bob.user.Bytes(),
		Payload: &wire.CallSignal_Offer{Offer: &wire.CallSignal_SdpOffer{Sdp: "v=0 smoke-offer"}}}
	if err := r.send(ctx, r.alice, &wire.ClientFrame{Body: &wire.ClientFrame_Call{Call: offer}}); err != nil {
		return "", err
	}
	got, err := r.await(ctx, r.bob, func(f *wire.ServerFrame) bool { return f.GetCall().GetOffer() != nil })
	if err != nil {
		return "", fmt.Errorf("offer: %w", err)
	}
	if ulid.ID(got.GetCall().GetFromUser()) != r.alice.user {
		return "", errors.New("offer not stamped with the caller")
	}
	answer := &wire.CallSignal{CallId: callID, ToUser: r.alice.user.Bytes(), ToDevice: uint32(r.alice.device),
		Payload: &wire.CallSignal_Answer{Answer: &wire.CallSignal_SdpAnswer{Sdp: "v=0 smoke-answer"}}}
	if err := r.send(ctx, r.bob, &wire.ClientFrame{Body: &wire.ClientFrame_Call{Call: answer}}); err != nil {
		return "", err
	}
	if _, err := r.await(ctx, r.alice, func(f *wire.ServerFrame) bool { return f.GetCall().GetAnswer().GetSdp() == "v=0 smoke-answer" }); err != nil {
		return "", fmt.Errorf("answer: %w", err)
	}
	return "offer rang the callee, answer reached the caller", nil
}

func (r *runner) room(ctx context.Context) (string, error) {
	var grant struct {
		Room  string `json:"room"`
		URL   string `json:"url"`
		Token string `json:"token"`
	}
	status, err := r.do(ctx, http.MethodPost, "/v1/calls/rooms", r.alice.token, nil, &grant, http.StatusCreated)
	if status == http.StatusServiceUnavailable && !r.cfg.RequireSFU {
		return "", skipError{"gateway has no LiveKit SFU configured"}
	}
	if err != nil {
		return "", err
	}
	if grant.Room == "" || grant.Token == "" {
		return "", errors.New("empty room grant")
	}
	var joined struct {
		Participants int `json:"participants"`
	}
	if _, err := r.do(ctx, http.MethodPost, "/v1/calls/rooms/"+grant.Room+"/token", r.bob.token, nil, &joined, http.StatusOK); err != nil {
		return "", fmt.Errorf("join: %w", err)
	}
	return fmt.Sprintf("room %s granted, %d participants after join (SFU %s)", grant.Room, joined.Participants, grant.URL), nil
}

// report files a user report. Only the Rust gateway has the route (backend-rs/docs/contract, 09).
func (r *runner) report(ctx context.Context) (string, error) {
	id := ulid.New().String()
	body := map[string]any{
		"id": id, "reported_user": r.bob.user.String(), "reason": "spam", "context": "direct", "note": "smoke test",
		"messages": []map[string]any{{"id": ulid.New().String(), "sent_at": time.Now().UnixMilli(), "kind": "text", "text": "buy now"}},
	}
	status, err := r.do(ctx, http.MethodPost, "/v1/reports", r.alice.token, body, nil, http.StatusCreated)
	if status == http.StatusNotFound {
		return "", skipError{"gateway takes no user reports"}
	}
	if err != nil {
		return "", err
	}
	return "report " + id + " accepted", nil
}

// --- HTTP helpers ---

func (r *runner) do(ctx context.Context, method, path, token string, in, out any, want int) (int, error) {
	var body []byte
	contentType := ""
	if in != nil {
		var err error
		if body, err = json.Marshal(in); err != nil {
			return 0, err
		}
		contentType = "application/json"
	}
	resp, err := r.transmit(ctx, method, path, token, contentType, nil, body)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return resp.StatusCode, err
	}
	if resp.StatusCode != want {
		return resp.StatusCode, fmt.Errorf("%s %s: HTTP %d %s", method, path, resp.StatusCode, strings.TrimSpace(string(data)))
	}
	if out != nil {
		if err := json.Unmarshal(data, out); err != nil {
			return resp.StatusCode, err
		}
	}
	return resp.StatusCode, nil
}

func (r *runner) doRaw(ctx context.Context, method, path, token, contentType string, body []byte, want int) ([]byte, error) {
	resp, err := r.transmit(ctx, method, path, token, contentType, nil, body)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != want {
		return nil, fmt.Errorf("%s %s: HTTP %d %s", method, path, resp.StatusCode, strings.TrimSpace(string(data)))
	}
	return data, nil
}

// request returns the response (body unread for the caller to consume or ignore) when the status matches.
func (r *runner) request(ctx context.Context, method, path, token string, headers map[string]string, body []byte, want int) (*http.Response, error) {
	resp, err := r.transmit(ctx, method, path, token, "", headers, body)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != want {
		data, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		_ = resp.Body.Close()
		return nil, fmt.Errorf("%s %s: HTTP %d %s", method, path, resp.StatusCode, strings.TrimSpace(string(data)))
	}
	if method != http.MethodGet {
		_ = resp.Body.Close()
	}
	return resp, nil
}

func (r *runner) transmit(ctx context.Context, method, path, token, contentType string, headers map[string]string, body []byte) (*http.Response, error) {
	var reader io.Reader
	if body != nil {
		reader = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, r.url(path), reader)
	if err != nil {
		return nil, err
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	return r.http.Do(req)
}

func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// unb64 accepts the padded/unpadded standard and URL alphabets the gateway may emit.
func unb64(s string) ([]byte, error) {
	for _, enc := range []*base64.Encoding{base64.RawURLEncoding, base64.URLEncoding, base64.RawStdEncoding, base64.StdEncoding} {
		if b, err := enc.DecodeString(s); err == nil {
			return b, nil
		}
	}
	return nil, fmt.Errorf("not base64: %q", s)
}
