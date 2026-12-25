// Command sms sends the gateway's one-time codes as text messages (see README.md).
package main

import (
	"cmp"
	"context"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"

	"github.com/aether/backend/internal/server"
	"github.com/aether/backend/internal/sms"
	"github.com/aether/backend/internal/webhook"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	if err := run(logger); err != nil {
		logger.Error("sms service stopped", "err", err)
		os.Exit(1)
	}
}

func run(logger *slog.Logger) error {
	secret, err := webhook.SecretFromEnv("AETHER_OTP_WEBHOOK_SECRET")
	if err != nil {
		return err
	}
	twilio := sms.Twilio{
		BaseURL:    sms.TwilioURL,
		AccountSID: os.Getenv("TWILIO_ACCOUNT_SID"),
		APIKey:     os.Getenv("TWILIO_API_KEY"),
		APISecret:  os.Getenv("TWILIO_API_SECRET"),
		From:       os.Getenv("AETHER_SMS_FROM"),
	}
	if twilio.AccountSID == "" || twilio.APIKey == "" || twilio.APISecret == "" || twilio.From == "" {
		return errors.New("TWILIO_ACCOUNT_SID, TWILIO_API_KEY, TWILIO_API_SECRET and AETHER_SMS_FROM are required")
	}
	mux := http.NewServeMux()
	mux.Handle("POST /otp", sms.Handler(secret, twilio, logger))
	mux.Handle("GET /healthz", server.HealthHandler(nil))
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	addr := cmp.Or(os.Getenv("AETHER_SMS_ADDR"), "127.0.0.1:8091")
	logger.Info("sms service starting", "addr", addr)
	return server.Serve(ctx, addr, os.Getenv("AETHER_SMS_TLS_CERT"), os.Getenv("AETHER_SMS_TLS_KEY"), mux)
}
