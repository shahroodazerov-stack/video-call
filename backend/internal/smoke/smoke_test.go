package smoke

import (
	"cmp"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"io"
	"log/slog"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/aether/backend/internal/app"
	"github.com/aether/backend/internal/config"
)

// The whole smoke flow against an in-process gateway with in-memory stores, TURN and LiveKit configured.
func TestSmokeAgainstInProcessGateway(t *testing.T) {
	t.Setenv("AETHER_DEV_OTP", "246810")
	t.Setenv("AETHER_TURN_SECRET", "smoke-turn-secret")
	t.Setenv("AETHER_TURN_URIS", "turn:127.0.0.1:3478?transport=udp")
	t.Setenv("AETHER_LIVEKIT_URL", "ws://127.0.0.1:7880")
	t.Setenv("AETHER_LIVEKIT_API_KEY", "smoke-key")
	t.Setenv("AETHER_LIVEKIT_API_SECRET", "smoke-livekit-secret-0123456789abcdef")
	srv := gateway(t)

	report := Run(context.Background(), Config{BaseURL: srv.URL, OTP: "246810", HTTPClient: srv.Client(), RequireSFU: true, RequireTURN: true})
	t.Log("\n" + report.Summary())
	if !report.OK() {
		t.Fatal("smoke failed")
	}
	for _, s := range report.Steps {
		// The Go gateway takes no user reports.
		if want := map[string]Status{"report a user": Skip}[s.Name]; s.Status != cmp.Or(want, Pass) {
			t.Errorf("%s: %s", s.Name, s.Status)
		}
	}
	if len(report.Steps) != 11 {
		t.Fatalf("%d steps ran", len(report.Steps))
	}
}

func TestOptionalServicesAreSkippedNotFailed(t *testing.T) {
	t.Setenv("AETHER_DEV_OTP", "246810")
	srv := gateway(t)
	report := Run(context.Background(), Config{BaseURL: srv.URL, OTP: "246810", HTTPClient: srv.Client()})
	if !report.OK() {
		t.Fatal("\n" + report.Summary())
	}
	if !strings.Contains(report.Summary(), "SKIP turn credentials") || !strings.Contains(report.Summary(), "SKIP sfu room grant") {
		t.Fatalf("expected TURN and SFU skips:\n%s", report.Summary())
	}
}

func TestWrongOTPFailsAndStops(t *testing.T) {
	t.Setenv("AETHER_DEV_OTP", "246810")
	srv := gateway(t)
	report := Run(context.Background(), Config{BaseURL: srv.URL, OTP: "000000", HTTPClient: srv.Client()})
	if report.OK() || len(report.Steps) != 2 || report.Steps[1].Status != Fail {
		t.Fatalf("want failure at registration:\n%s", report.Summary())
	}
}

func TestInsecureTLSIsRefusedForRemoteHosts(t *testing.T) {
	report := Run(context.Background(), Config{BaseURL: "https://gateway.example.org", InsecureLoopbackTLS: true})
	if report.OK() || !strings.Contains(report.Steps[0].Detail, "non-loopback") {
		t.Fatalf("\n%s", report.Summary())
	}
}

func TestSealOpenRoundTripAndTamperDetection(t *testing.T) {
	bob, _ := ecdh.X25519().GenerateKey(rand.Reader)
	eph, _ := ecdh.X25519().GenerateKey(rand.Reader)
	sealed, err := seal(eph, bob.PublicKey(), []byte("hello"))
	if err != nil {
		t.Fatal(err)
	}
	if got, err := open(bob, sealed); err != nil || string(got) != "hello" {
		t.Fatalf("open: %q %v", got, err)
	}
	sealed[len(sealed)-1] ^= 1
	if _, err := open(bob, sealed); err == nil {
		t.Fatal("tampered ciphertext opened")
	}
}

func gateway(t *testing.T) *httptest.Server {
	t.Helper()
	cfg, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	st, checks, closeFn, err := app.OpenStores(context.Background(), cfg, logger)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(closeFn)
	gw, err := app.New(cfg, st, checks, app.OTPSender(cfg))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(gw.Close)
	srv := httptest.NewTLSServer(gw.Handler)
	t.Cleanup(srv.Close)
	return srv
}
