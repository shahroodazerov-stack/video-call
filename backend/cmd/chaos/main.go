// Command chaos runs the phase-187 2G chaos suite: the phase-195 smoke flow through a 32 kbps / 800 ms RTT /
// 25 % loss link with a 15 s blackout every minute, against a running gateway (the docker stack).
//
//	go run ./cmd/chaos -url https://localhost:8443 -otp "$AETHER_DEV_OTP" -require-sfu -require-turn
package main

import (
	"context"
	"flag"
	"fmt"
	"os"
	"time"

	"github.com/aether/backend/internal/chaos"
)

func main() {
	cfg := chaos.SuiteConfig{Profile: chaos.TwoG}
	flag.StringVar(&cfg.GatewayURL, "url", "https://localhost:8443", "gateway origin")
	flag.StringVar(&cfg.OTP, "otp", os.Getenv("AETHER_DEV_OTP"), "development OTP accepted by the gateway (AETHER_DEV_OTP)")
	flag.BoolVar(&cfg.RequireSFU, "require-sfu", false, "fail instead of skipping when LiveKit is not configured")
	flag.BoolVar(&cfg.RequireTURN, "require-turn", false, "fail instead of skipping when TURN is not configured")
	flag.DurationVar(&cfg.StepTimeout, "step-timeout", 5*time.Minute, "timeout per smoke step")
	flag.DurationVar(&cfg.FirstBlackoutAfter, "first-blackout", 20*time.Second, "when the first 15 s outage starts")
	flag.Int64Var(&cfg.Profile.Seed, "seed", chaos.TwoG.Seed, "loss pattern seed")
	flag.IntVar(&cfg.Profile.RateBitsPerSec, "rate", chaos.TwoG.RateBitsPerSec, "link rate per direction in bit/s")
	flag.Parse()
	if cfg.OTP == "" {
		fmt.Fprintln(os.Stderr, "chaos: -otp (or AETHER_DEV_OTP) is required")
		os.Exit(2)
	}
	report, err := chaos.RunSuite(context.Background(), cfg)
	if err != nil {
		fmt.Fprintln(os.Stderr, "chaos:", err)
		os.Exit(2)
	}
	fmt.Print(report.Summary())
	if !report.OK() {
		fmt.Println("RESULT: FAIL")
		os.Exit(1)
	}
	fmt.Println("RESULT: PASS")
}
