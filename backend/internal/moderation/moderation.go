// Package moderation keeps the user reports that the gateway forwards and carries out the moderator's decisions.
//
// A report is one JSON file named after its id: in open/ until somebody decides, then in closed/ until the retention
// period ends, or in kept/ if it is about child safety, where nothing deletes it automatically because the law can
// require its preservation. Decisions are appended to decisions.jsonl.
//
// ponytail: listing reads every open report from disk; move to PostgreSQL when the queue is in the tens of thousands
// or more than one moderator machine is needed.
package moderation

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/aether/backend/internal/httpx"
	"github.com/aether/backend/internal/ulid"
	"github.com/aether/backend/internal/webhook"
)

const (
	openDir   = "open"
	closedDir = "closed"
	keptDir   = "kept"

	childSafety = "child_safety"
)

// Report is a user report as the gateway sends it (backend-rs/docs/contract/09-reports-call-links-moderation.md).
// Times are Unix milliseconds. Texts are the reporter's claim, not proof.
type Report struct {
	ID           string    `json:"id"`
	Reporter     string    `json:"reporter"`
	ReportedUser string    `json:"reported_user"`
	Reason       string    `json:"reason"`
	Context      string    `json:"context"`
	GroupID      string    `json:"group_id,omitempty"`
	Note         string    `json:"note"`
	Messages     []Message `json:"messages"`
	ReceivedAt   int64     `json:"received_at"`
}

// Message is a message the reporter chose to disclose.
type Message struct {
	ID     string `json:"id"`
	SentAt int64  `json:"sent_at"`
	Kind   string `json:"kind"`
	Text   string `json:"text"`
}

// Decision is one line of decisions.jsonl.
type Decision struct {
	At     time.Time `json:"at"`
	By     string    `json:"by"`
	Action string    `json:"action"` // suspend, reinstate or dismiss
	User   string    `json:"user"`
	Report string    `json:"report,omitempty"`
	Until  int64     `json:"until,omitempty"`
	Note   string    `json:"note,omitempty"`
}

// Store is the report directory.
type Store struct{ dir string }

// Open creates the directory layout if needed.
func Open(dir string) (Store, error) {
	for _, d := range []string{openDir, closedDir, keptDir} {
		if err := os.MkdirAll(filepath.Join(dir, d), 0o700); err != nil {
			return Store{}, err
		}
	}
	return Store{dir}, nil
}

func (s Store) path(state, id string) string { return filepath.Join(s.dir, state, id+".json") }

// Add stores a report durably and reports whether it is new.
func (s Store) Add(r Report) (bool, error) {
	if !validID(r.ID) {
		return false, errors.New("invalid report id")
	}
	// Reports only move away from open/, so looking there first cannot miss one that is being closed.
	for _, state := range []string{openDir, closedDir, keptDir} {
		if _, err := os.Stat(s.path(state, r.ID)); err == nil {
			return false, nil
		} else if !errors.Is(err, fs.ErrNotExist) {
			return false, err
		}
	}
	data, err := json.MarshalIndent(r, "", "  ")
	if err != nil {
		return false, err
	}
	f, err := os.CreateTemp(filepath.Join(s.dir, openDir), "*.tmp")
	if err != nil {
		return false, err
	}
	defer func() { _ = os.Remove(f.Name()) }()
	_, err = f.Write(data)
	if err := errors.Join(err, f.Sync(), f.Close()); err != nil {
		return false, err
	}
	if err := os.Rename(f.Name(), s.path(openDir, r.ID)); err != nil {
		return false, err
	}
	return true, syncDir(filepath.Join(s.dir, openDir))
}

// Get returns an open report.
func (s Store) Get(id string) (Report, error) {
	if !validID(id) {
		return Report{}, fmt.Errorf("%q is not a report id", id)
	}
	var r Report
	data, err := os.ReadFile(s.path(openDir, id))
	if errors.Is(err, fs.ErrNotExist) {
		return r, fmt.Errorf("there is no open report %s", id)
	}
	if err != nil {
		return r, err
	}
	return r, json.Unmarshal(data, &r)
}

// List returns the open reports, child safety first and then the oldest first.
func (s Store) List() ([]Report, error) {
	entries, err := os.ReadDir(filepath.Join(s.dir, openDir))
	if err != nil {
		return nil, err
	}
	var out []Report
	for _, e := range entries {
		id, ok := strings.CutSuffix(e.Name(), ".json")
		if !ok {
			continue
		}
		r, err := s.Get(id)
		if err != nil {
			return nil, fmt.Errorf("report %s: %w", id, err)
		}
		out = append(out, r)
	}
	slices.SortStableFunc(out, func(a, b Report) int {
		if (a.Reason == childSafety) != (b.Reason == childSafety) {
			if a.Reason == childSafety {
				return -1
			}
			return 1
		}
		return strings.Compare(a.ID, b.ID)
	})
	return out, nil
}

// Record appends a decision to the log and closes the report it is about, if any.
func (s Store) Record(d Decision) error {
	line, err := json.Marshal(d)
	if err != nil {
		return err
	}
	f, err := os.OpenFile(filepath.Join(s.dir, "decisions.jsonl"), os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	_, err = f.Write(append(line, '\n'))
	if err := errors.Join(err, f.Sync(), f.Close()); err != nil {
		return err
	}
	if d.Report == "" {
		return nil
	}
	r, err := s.Get(d.Report)
	if err != nil {
		return err
	}
	state := closedDir
	if r.Reason == childSafety {
		state = keptDir
	}
	// The file time marks when the report was closed; Purge goes by it.
	if err := os.Chtimes(s.path(openDir, r.ID), d.At, d.At); err != nil {
		return err
	}
	return os.Rename(s.path(openDir, r.ID), s.path(state, r.ID))
}

// Purge deletes reports that were closed before cutoff.
func (s Store) Purge(cutoff time.Time) (int, error) {
	entries, err := os.ReadDir(filepath.Join(s.dir, closedDir))
	if err != nil {
		return 0, err
	}
	n := 0
	for _, e := range entries {
		info, err := e.Info()
		if err != nil {
			return n, err
		}
		if info.ModTime().Before(cutoff) {
			if err := os.Remove(filepath.Join(s.dir, closedDir, e.Name())); err != nil {
				return n, err
			}
			n++
		}
	}
	return n, nil
}

// Handler accepts the gateway's signed reports. It answers 204 once a report is stored, also when it already was, and
// 400 only for a report that can never be accepted: the gateway drops those and retries everything else.
func Handler(secret []byte, s Store, logger *slog.Logger) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// The gateway takes at most 64 KiB from the phone; JSON escaping can make that longer on the way here.
		body, ok := webhook.Read(w, r, secret, 512<<10)
		if !ok {
			return
		}
		var rep Report
		if json.Unmarshal(body, &rep) != nil || !validID(rep.ID) || !validID(rep.Reporter) || !validID(rep.ReportedUser) ||
			rep.Reason == "" {
			httpx.WriteError(w, http.StatusBadRequest, "invalid_report", "not a valid report")
			return
		}
		added, err := s.Add(rep)
		if err != nil {
			logger.Error("report not stored", "report", rep.ID, "err", err)
			httpx.WriteError(w, http.StatusServiceUnavailable, "not_stored", "try again later")
			return
		}
		if added {
			logger.Info("report stored", "report", rep.ID, "reason", rep.Reason)
		}
		w.WriteHeader(http.StatusNoContent)
	})
}

// Gateway carries out decisions through POST /v1/moderation/actions.
type Gateway struct {
	URL    string
	Secret []byte
	Client *http.Client
}

// Act suspends or reinstates user. A zero until means until reinstated.
func (g Gateway) Act(ctx context.Context, user, action string, until int64) error {
	if !validID(user) {
		return fmt.Errorf("%q is not a user id", user)
	}
	body, err := json.Marshal(map[string]any{
		"user": user, "action": action, "until": until, "issued_at": time.Now().UnixMilli(),
	})
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost,
		strings.TrimRight(g.URL, "/")+"/v1/moderation/actions", bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set(webhook.Header, webhook.Sign(g.Secret, body))
	resp, err := g.Client.Do(req)
	if err != nil {
		return err
	}
	defer func() { _ = resp.Body.Close() }()
	switch resp.StatusCode {
	case http.StatusNoContent:
		return nil
	case http.StatusNotFound:
		return errors.New("the gateway has no such account")
	case http.StatusConflict:
		return errors.New("the gateway already has a newer decision about this account")
	default:
		return fmt.Errorf("the gateway answered %d", resp.StatusCode)
	}
}

// validID accepts only the canonical form, because ids become file names.
func validID(s string) bool {
	id, err := ulid.Parse(s)
	return err == nil && id.String() == s
}

func syncDir(path string) error {
	d, err := os.Open(path)
	if err != nil {
		return err
	}
	return errors.Join(d.Sync(), d.Close())
}
