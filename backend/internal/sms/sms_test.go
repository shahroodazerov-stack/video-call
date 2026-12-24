package sms

import (
	"bytes"
	"context"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/webhook"
)

var secret = []byte("webhook-secret-webhook-secret-01")

// setup returns the service in front of a stand-in for Twilio that answers status and records the last form.
func setup(t *testing.T, status int, answer string) (service *httptest.Server, form *url.Values, logs *bytes.Buffer) {
	form, logs = &url.Values{}, &bytes.Buffer{}
	twilio := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, pass, _ := r.BasicAuth()
		if r.URL.Path != "/2010-04-01/Accounts/AC1/Messages.json" || user != "SK1" || pass != "key-secret" {
			t.Errorf("request to %s as %s", r.URL.Path, user)
		}
		_ = r.ParseForm()
		*form = r.PostForm
		w.WriteHeader(status)
		_, _ = w.Write([]byte(answer))
	}))
	t.Cleanup(twilio.Close)
	service = httptest.NewServer(Handler(secret,
		Twilio{BaseURL: twilio.URL, AccountSID: "AC1", APIKey: "SK1", APISecret: "key-secret", From: "+15005550006"},
		slog.New(slog.NewTextHandler(logs, nil))))
	t.Cleanup(service.Close)
	return service, form, logs
}

func TestGatewayCodeReachesTwilio(t *testing.T) {
	service, form, _ := setup(t, 201, `{}`)
	sender := auth.WebhookSender{URL: service.URL, Secret: secret}
	if err := sender.Send(context.Background(), "+447700900123", "042133", 10*time.Minute); err != nil {
		t.Fatal(err)
	}
	if form.Get("To") != "+447700900123" || form.Get("From") != "+15005550006" || form.Get("ValidityPeriod") != "600" ||
		!strings.HasPrefix(form.Get("Body"), "042133 ") {
		t.Fatalf("form %v", form)
	}
}

func TestProviderFailureIsReportedWithoutTheNumber(t *testing.T) {
	service, _, logs := setup(t, 400, `{"code":21211,"message":"Invalid 'To' Phone Number: +447700900123"}`)
	sender := auth.WebhookSender{URL: service.URL, Secret: secret}
	if err := sender.Send(context.Background(), "+447700900123", "042133", 10*time.Minute); err == nil {
		t.Fatal("the gateway must learn that nothing was sent")
	}
	if l := logs.String(); !strings.Contains(l, "21211") || strings.Contains(l, "7700900123") || strings.Contains(l, "042133") {
		t.Fatalf("log %q", l)
	}
}

func TestRejectsUnsignedAndInvalidRequests(t *testing.T) {
	service, form, _ := setup(t, 201, `{}`)
	valid := `{"code":"042133","to":"+447700900123","ttl_s":600}`
	for _, c := range []struct {
		body, signature string
		want            int
	}{
		{valid, "", 401},
		{valid, webhook.Sign([]byte("another secret"), []byte(valid)), 401},
		{`{"code":"buy now","to":"+447700900123","ttl_s":600}`, "ok", 400},
		{`{"code":"042133","to":"whatsapp:+447700900123","ttl_s":600}`, "ok", 400},
		{`{"code":"042133","to":"+447700900123"}`, "ok", 400},
		{strings.Repeat("x", 5000), "ok", 413},
	} {
		if c.signature == "ok" {
			c.signature = webhook.Sign(secret, []byte(c.body))
		}
		req, _ := http.NewRequest(http.MethodPost, service.URL, strings.NewReader(c.body))
		req.Header.Set(webhook.Header, c.signature)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		_ = resp.Body.Close()
		if resp.StatusCode != c.want {
			t.Errorf("%.60s: %d, want %d", c.body, resp.StatusCode, c.want)
		}
	}
	if len(*form) != 0 {
		t.Fatal("a rejected request reached the provider")
	}
}
