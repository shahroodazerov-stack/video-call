// Command moderation receives user reports from the gateway and lets a moderator act on them (see README.md).
package main

import (
	"cmp"
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/aether/backend/internal/moderation"
	"github.com/aether/backend/internal/server"
	"github.com/aether/backend/internal/webhook"
)

const usage = `usage:
  moderation serve                                    receive reports
  moderation list                                     open reports, child safety first
  moderation show REPORT                              one report in full
  moderation suspend [-days N] [-note TEXT] REPORT    suspend the reported account (default: until reinstated)
  moderation dismiss [-note TEXT] REPORT              close a report without action
  moderation reinstate [-note TEXT] USER              lift a suspension`

const secretName = "AETHER_REPORT_WEBHOOK_SECRET"

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, usage)
		os.Exit(2)
	}
	if err := run(os.Args[1], os.Args[2:], os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, "moderation:", err)
		os.Exit(1)
	}
}

func run(command string, args []string, out io.Writer) error {
	store, err := moderation.Open(cmp.Or(os.Getenv("AETHER_MODERATION_DIR"), "moderation-data"))
	if err != nil {
		return err
	}
	switch command {
	case "serve":
		return serve(store)
	case "list":
		return list(store, out)
	case "show", "suspend", "dismiss", "reinstate":
	default:
		return errors.New("unknown command\n" + usage)
	}

	flags := flag.NewFlagSet(command, flag.ContinueOnError)
	days, note := 0, ""
	if command == "suspend" {
		flags.IntVar(&days, "days", 0, "length of the suspension; 0 lasts until the account is reinstated")
	}
	if command != "show" {
		flags.StringVar(&note, "note", "", "why, for the decision log")
	}
	if err := flags.Parse(args); err != nil {
		return err
	}
	if flags.NArg() != 1 || days < 0 {
		return errors.New("wrong arguments\n" + usage)
	}
	target := flags.Arg(0)
	d := moderation.Decision{
		At: time.Now(), By: cmp.Or(os.Getenv("SUDO_USER"), os.Getenv("USER"), "unknown"), Action: command, Note: note,
	}
	if command == "reinstate" {
		d.User = target
	} else {
		r, err := store.Get(target)
		if err != nil {
			return err
		}
		if command == "show" {
			show(out, r)
			return nil
		}
		d.User, d.Report = r.ReportedUser, r.ID
	}
	if days > 0 {
		d.Until = d.At.AddDate(0, 0, days).UnixMilli()
	}
	if command != "dismiss" {
		if err := act(d); err != nil {
			return err
		}
	}
	if err := store.Record(d); err != nil {
		return err
	}
	_, err = fmt.Fprintf(out, "%s: done for account %s\n", command, d.User)
	return err
}

func act(d moderation.Decision) error {
	secret, err := webhook.SecretFromEnv(secretName)
	if err != nil {
		return err
	}
	url := os.Getenv("AETHER_GATEWAY_URL")
	if url == "" {
		return errors.New("AETHER_GATEWAY_URL is required")
	}
	gw := moderation.Gateway{URL: url, Secret: secret, Client: &http.Client{Timeout: 10 * time.Second}}
	return gw.Act(context.Background(), d.User, d.Action, d.Until)
}

func list(store moderation.Store, out io.Writer) error {
	reports, err := store.List()
	if err != nil {
		return err
	}
	about := map[string]int{}
	for _, r := range reports {
		about[r.ReportedUser]++
	}
	for _, r := range reports {
		fmt.Fprintf(out, "%s  %s  %q  account %s (%d open)\n", r.ID, stamp(r.ReceivedAt), r.Reason, r.ReportedUser, about[r.ReportedUser])
	}
	_, err = fmt.Fprintf(out, "%d open\n", len(reports))
	return err
}

// show quotes everything the reporter wrote: raw text could carry terminal control sequences.
func show(out io.Writer, r moderation.Report) {
	fmt.Fprintf(out, "report    %s\nreceived  %s\nreason    %q in %q\naccount   %s\nreporter  %s\n",
		r.ID, stamp(r.ReceivedAt), r.Reason, r.Context, r.ReportedUser, r.Reporter)
	if r.GroupID != "" {
		fmt.Fprintf(out, "group     %q\n", r.GroupID)
	}
	fmt.Fprintf(out, "note      %q\n", r.Note)
	for _, m := range r.Messages {
		fmt.Fprintf(out, "message   %s  %q  %q\n", stamp(m.SentAt), m.Kind, m.Text)
	}
	fmt.Fprintln(out, "Message texts are what the reporter sent, not proof.")
}

func stamp(ms int64) string { return time.UnixMilli(ms).UTC().Format("2006-01-02 15:04Z") }

func serve(store moderation.Store) error {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	secret, err := webhook.SecretFromEnv(secretName)
	if err != nil {
		return err
	}
	retention, err := time.ParseDuration(cmp.Or(os.Getenv("AETHER_MODERATION_RETENTION"), "2160h"))
	if err != nil || retention <= 0 {
		return errors.New("AETHER_MODERATION_RETENTION must be a positive duration such as 2160h")
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	go func() {
		tick := time.NewTicker(24 * time.Hour)
		defer tick.Stop()
		for {
			if n, err := store.Purge(time.Now().Add(-retention)); err != nil {
				logger.Error("old reports not deleted", "err", err)
			} else if n > 0 {
				logger.Info("old reports deleted", "count", n)
			}
			select {
			case <-ctx.Done():
				return
			case <-tick.C:
			}
		}
	}()
	mux := http.NewServeMux()
	mux.Handle("POST /reports", moderation.Handler(secret, store, logger))
	mux.Handle("GET /healthz", server.HealthHandler(nil))
	addr := cmp.Or(os.Getenv("AETHER_MODERATION_ADDR"), "127.0.0.1:8092")
	logger.Info("moderation service starting", "addr", addr)
	return server.Serve(ctx, addr, os.Getenv("AETHER_MODERATION_TLS_CERT"), os.Getenv("AETHER_MODERATION_TLS_KEY"), mux)
}
