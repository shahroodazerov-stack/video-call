package main

import (
	"encoding/base64"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/aether/backend/internal/moderation"
	"github.com/aether/backend/internal/ulid"
	"github.com/aether/backend/internal/webhook"
)

var secret = []byte("report-secret-report-secret-0001")

func deliver(t *testing.T, h http.Handler, body, signature string) int {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/reports", strings.NewReader(body))
	req.Header.Set(webhook.Header, signature)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec.Code
}

func report(id, user, reason string) string {
	return `{"id":"` + id + `","reporter":"` + ulid.New().String() + `","reported_user":"` + user + `","reason":"` + reason +
		`","context":"direct","note":"\u001b[2Jrude","messages":[{"id":"m1","sent_at":1,"kind":"text","text":"buy now"}],` +
		`"received_at":1798145960000,"added_later":true}`
}

func command(t *testing.T, args ...string) (string, error) {
	t.Helper()
	var out strings.Builder
	err := run(args[0], args[1:], &out)
	return out.String(), err
}

func TestReportToDecision(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("AETHER_MODERATION_DIR", dir)
	t.Setenv(secretName, base64.StdEncoding.EncodeToString(secret))
	store, err := moderation.Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	h := moderation.Handler(secret, store, slog.New(slog.DiscardHandler))
	status := http.StatusServiceUnavailable
	var acted struct {
		User, Action string
		Until        int64
		IssuedAt     int64 `json:"issued_at"`
	}
	gateway := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		if r.URL.Path != "/v1/moderation/actions" || r.Header.Get(webhook.Header) != webhook.Sign(secret, body) {
			t.Errorf("unexpected or unsigned request to %s", r.URL.Path)
		}
		_ = json.Unmarshal(body, &acted)
		w.WriteHeader(status)
	}))
	defer gateway.Close()
	t.Setenv("AETHER_GATEWAY_URL", gateway.URL)

	spam, child, user := ulid.New().String(), ulid.New().String(), ulid.New().String()
	for _, body := range []string{report(spam, user, "spam"), report(spam, user, "spam"), report(child, user, "child_safety")} {
		if code := deliver(t, h, body, webhook.Sign(secret, []byte(body))); code != 204 {
			t.Fatalf("delivery: %d", code)
		}
	}
	if out, err := command(t, "list"); err != nil || !strings.HasPrefix(out, child) || !strings.HasSuffix(out, "2 open\n") {
		t.Fatalf("list: %v\n%s", err, out)
	}
	if out, err := command(t, "show", spam); err != nil || !strings.Contains(out, "buy now") || strings.Contains(out, "\x1b") {
		t.Fatalf("show: %v\n%q", err, out)
	}

	// The report stays open while the gateway has not carried out the suspension.
	if _, err := command(t, "suspend", "-days", "7", spam); err == nil {
		t.Fatal("a failed suspension was reported as done")
	}
	if _, err := store.Get(spam); err != nil {
		t.Fatal(err)
	}
	status = http.StatusNoContent
	if _, err := command(t, "suspend", "-days", "7", "-note", "spam wave", spam); err != nil {
		t.Fatal(err)
	}
	if left := time.Until(time.UnixMilli(acted.Until)); acted.User != user || acted.Action != "suspend" || acted.IssuedAt == 0 ||
		left < 6*24*time.Hour || left > 8*24*time.Hour {
		t.Fatalf("gateway got %+v", acted)
	}
	if _, err := command(t, "dismiss", child); err != nil {
		t.Fatal(err)
	}
	if _, err := command(t, "reinstate", user); err != nil || acted.Action != "reinstate" {
		t.Fatalf("reinstate: %v %+v", err, acted)
	}
	log, _ := os.ReadFile(filepath.Join(dir, "decisions.jsonl"))
	if strings.Count(string(log), "\n") != 3 || !strings.Contains(string(log), "spam wave") {
		t.Fatalf("decision log:\n%s", log)
	}

	// A late second delivery does not reopen a closed report.
	body := report(spam, user, "spam")
	if code := deliver(t, h, body, webhook.Sign(secret, []byte(body))); code != 204 {
		t.Fatalf("late delivery: %d", code)
	}
	if open, err := store.List(); err != nil || len(open) != 0 {
		t.Fatalf("open again: %v %v", open, err)
	}

	// Retention deletes closed reports, never child safety ones.
	if n, err := store.Purge(time.Now().Add(-time.Hour)); n != 0 || err != nil {
		t.Fatalf("purged %d too early, %v", n, err)
	}
	if n, err := store.Purge(time.Now().Add(time.Hour)); n != 1 || err != nil {
		t.Fatalf("purged %d, %v", n, err)
	}
	if _, err := os.Stat(filepath.Join(dir, "kept", child+".json")); err != nil {
		t.Fatal(err)
	}
}

func TestRefusesForgedAndMalformedReports(t *testing.T) {
	store, err := moderation.Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	h := moderation.Handler(secret, store, slog.New(slog.DiscardHandler))
	good := report(ulid.New().String(), ulid.New().String(), "spam")
	if code := deliver(t, h, good, webhook.Sign([]byte("not the secret"), []byte(good))); code != 401 {
		t.Errorf("forged: %d", code)
	}
	for _, body := range []string{"{}", "[", report("../../etc/passwd", ulid.New().String(), "spam"), report(ulid.New().String(), "x", "spam")} {
		if code := deliver(t, h, body, webhook.Sign(secret, []byte(body))); code != 400 {
			t.Errorf("%.40s: %d", body, code)
		}
	}
	if open, err := store.List(); err != nil || len(open) != 0 {
		t.Errorf("stored %v %v", open, err)
	}
}
