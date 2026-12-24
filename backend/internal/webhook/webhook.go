// Package webhook signs and verifies the requests that the gateways and the supporting services send each other:
// X-Aether-Signature is hex(HMAC-SHA256(secret, body)).
package webhook

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"

	"github.com/aether/backend/internal/httpx"
)

// Header carries the signature.
const Header = "X-Aether-Signature"

// Sign returns the signature of body.
func Sign(secret, body []byte) string {
	mac := hmac.New(sha256.New, secret)
	mac.Write(body)
	return hex.EncodeToString(mac.Sum(nil))
}

// Read returns the request body if it is signed with secret and at most limit bytes long. Otherwise it answers the
// request and returns false.
func Read(w http.ResponseWriter, r *http.Request, secret []byte, limit int64) ([]byte, bool) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		httpx.WriteError(w, http.StatusRequestEntityTooLarge, "too_large", "body too large")
		return nil, false
	}
	if err != nil {
		httpx.WriteError(w, http.StatusBadRequest, "invalid_body", "unreadable body")
		return nil, false
	}
	if !hmac.Equal([]byte(r.Header.Get(Header)), []byte(Sign(secret, body))) {
		httpx.WriteError(w, http.StatusUnauthorized, "bad_signature", "signature does not match")
		return nil, false
	}
	return body, true
}

// SecretFromEnv reads a required shared secret: standard base64 of at least 32 bytes.
func SecretFromEnv(name string) ([]byte, error) {
	secret, err := base64.StdEncoding.DecodeString(os.Getenv(name))
	if err != nil {
		return nil, fmt.Errorf("%s: %w", name, err)
	}
	if len(secret) < 32 {
		return nil, fmt.Errorf("%s must be set to at least 32 bytes in base64", name)
	}
	return secret, nil
}
