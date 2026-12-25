// Package auth implements registration (phone OTP and passkeys), Ed25519 device challenge-response with
// EdDSA JWT issuance, the companion device registry and PQXDH prekey distribution (Phase 009).
package auth

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/aether/backend/internal/webhook"
)

var (
	ErrBadPhone        = errors.New("auth: phone number must be E.164 (+ and 8-15 digits)")
	ErrOTPUnavailable  = errors.New("auth: no OTP delivery configured")
	ErrBadCode         = errors.New("auth: wrong or expired code")
	ErrTooManyAttempts = errors.New("auth: too many attempts")
	ErrRateLimited     = errors.New("auth: rate limited")
)

// NormalizePhone strips formatting characters and validates E.164.
func NormalizePhone(raw string) (string, error) {
	var b strings.Builder
	for i, r := range strings.TrimSpace(raw) {
		switch {
		case r == '+' && i == 0:
			b.WriteRune(r)
		case r >= '0' && r <= '9':
			b.WriteRune(r)
		case r == ' ' || r == '-' || r == '(' || r == ')' || r == '.':
		default:
			return "", ErrBadPhone
		}
	}
	s := b.String()
	if len(s) < 9 || len(s) > 16 || s[0] != '+' || s[1] == '0' {
		return "", ErrBadPhone
	}
	return s, nil
}

// PhoneHasher maps E.164 numbers to keyed hashes; the server never stores phone numbers.
type PhoneHasher struct{ pepper []byte }

func NewPhoneHasher(pepper []byte) PhoneHasher { return PhoneHasher{pepper: pepper} }

func (h PhoneHasher) Hash(e164 string) []byte {
	m := hmac.New(sha256.New, h.pepper)
	m.Write([]byte(e164))
	return m.Sum(nil)
}

// OTPSender delivers a verification code to a phone number.
type OTPSender interface {
	Send(ctx context.Context, e164, code string, ttl time.Duration) error
}

// WebhookSender POSTs {"to","code","ttl_s"} to an SMS gateway, authenticated with
// X-Aether-Signature: hex(HMAC-SHA256(secret, body)).
type WebhookSender struct {
	URL    string
	Secret []byte
	Client *http.Client
}

func (w WebhookSender) Send(ctx context.Context, e164, code string, ttl time.Duration) error {
	body, _ := json.Marshal(map[string]any{"to": e164, "code": code, "ttl_s": int(ttl.Seconds())})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, w.URL, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set(webhook.Header, webhook.Sign(w.Secret, body))
	client := w.Client
	if client == nil {
		client = &http.Client{Timeout: 5 * time.Second}
	}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("otp webhook: status %d", resp.StatusCode)
	}
	return nil
}

// randomCode returns a uniformly random 6-digit code.
func randomCode() (string, error) {
	var b [8]byte
	for {
		if _, err := rand.Read(b[:]); err != nil {
			return "", err
		}
		v := binary.BigEndian.Uint64(b[:])
		const limit = (1<<64 - 1) / 1_000_000 * 1_000_000
		if v < limit {
			return fmt.Sprintf("%06d", v%1_000_000), nil
		}
	}
}

func codeHash(sessionID []byte, code string) []byte {
	h := sha256.New()
	h.Write(sessionID)
	h.Write([]byte(code))
	return h.Sum(nil)
}

func codesEqual(a, b []byte) bool { return subtle.ConstantTimeCompare(a, b) == 1 }

// limiter is a per-key minimum-interval limiter (per replica) for OTP sends.
type limiter struct {
	mu       sync.Mutex
	interval time.Duration
	last     map[string]time.Time
}

func newLimiter(interval time.Duration) *limiter {
	return &limiter{interval: interval, last: map[string]time.Time{}}
}

func (l *limiter) allow(key string, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if t, ok := l.last[key]; ok && now.Sub(t) < l.interval {
		return false
	}
	if len(l.last) > 100_000 {
		for k, t := range l.last {
			if now.Sub(t) >= l.interval {
				delete(l.last, k)
			}
		}
	}
	l.last[key] = now
	return true
}
