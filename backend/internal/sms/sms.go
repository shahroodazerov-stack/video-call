// Package sms turns the gateway's signed one-time-code webhook into text messages sent through Twilio.
package sms

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/aether/backend/internal/httpx"
	"github.com/aether/backend/internal/webhook"
)

// TwilioURL is the production API origin.
const TwilioURL = "https://api.twilio.com"

// Twilio sends messages with an API key.
type Twilio struct {
	BaseURL    string
	AccountSID string
	APIKey     string
	APISecret  string
	// From is a sender (E.164 number, short code or alphanumeric id) or a Messaging Service SID (MG...).
	From string
}

// The gateways give up on the webhook after 5 s, so the provider gets a little less.
var client = &http.Client{Timeout: 4 * time.Second}

// Send queues body for delivery to the number to. Twilio drops the message if it is still queued after ttl.
// Errors never contain the number, the text or the credentials.
func (t Twilio) Send(ctx context.Context, to, body string, ttl time.Duration) error {
	form := url.Values{"To": {to}, "Body": {body}, "ValidityPeriod": {strconv.Itoa(int(ttl.Seconds()))}}
	if strings.HasPrefix(t.From, "MG") && len(t.From) == 34 {
		form.Set("MessagingServiceSid", t.From)
	} else {
		form.Set("From", t.From)
	}
	endpoint := t.BaseURL + "/2010-04-01/Accounts/" + url.PathEscape(t.AccountSID) + "/Messages.json"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.SetBasicAuth(t.APIKey, t.APISecret)
	resp, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("twilio: %w", err)
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode/100 == 2 {
		return nil
	}
	// The error's message can quote the phone number, so only its number is kept (twilio.com/docs/api/errors).
	var e struct {
		Code int `json:"code"`
	}
	_ = json.NewDecoder(io.LimitReader(resp.Body, 64<<10)).Decode(&e)
	return fmt.Errorf("twilio: status %d, error code %d", resp.StatusCode, e.Code)
}

var (
	e164    = regexp.MustCompile(`^\+[1-9][0-9]{6,14}$`)
	otpCode = regexp.MustCompile(`^[0-9]{4,10}$`)
)

// Handler accepts the gateway's POST {"to","code","ttl_s"} and answers 204 once Twilio has accepted the message.
func Handler(secret []byte, t Twilio, logger *slog.Logger) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, ok := webhook.Read(w, r, secret, 4<<10)
		if !ok {
			return
		}
		var req struct {
			To   string `json:"to"`
			Code string `json:"code"`
			TTL  int    `json:"ttl_s"`
		}
		if json.Unmarshal(body, &req) != nil || !e164.MatchString(req.To) || !otpCode.MatchString(req.Code) ||
			req.TTL < 1 || req.TTL > 36000 {
			httpx.WriteError(w, http.StatusBadRequest, "invalid_request", "to, code or ttl_s is not valid")
			return
		}
		text := req.Code + " is your Aether code. Do not share it with anyone."
		if err := t.Send(r.Context(), req.To, text, time.Duration(req.TTL)*time.Second); err != nil {
			logger.Error("code not sent", "err", err)
			httpx.WriteError(w, http.StatusBadGateway, "not_sent", "the SMS provider did not accept the message")
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
}
