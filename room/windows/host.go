package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"embed"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf16"
)

//go:embed local dashboard.html power.ps1
var files embed.FS

const gateway = "https://payam-room.azerish25.chatgpt.site/host"

type member struct {
	ID, Seen, Joined, Online int64
	Name                     string
}
type stats struct{ Src, Total, Bytes int64 }
type media struct{ Calls, Packets, Bytes int64 }
type task struct {
	ID, Kind, Name, Nonce, Body string
	Src, Dst                    int64
}
type reply struct {
	ID    string `json:"id"`
	Allow bool   `json:"allow"`
}
type response struct {
	Code    string
	Work    []task
	Members []member
	Traffic []stats
	Media   media
	Now     int64
}
type event struct {
	Time       int64
	Kind, Name string
	Src, Dst   int64
}
type snapshot struct {
	Code, Status, Power                                     string
	Members                                                 []member
	Traffic                                                 []stats
	Media                                                   media
	Events                                                  []event
	Received, Sent, Handled, Reconnects, Last, Now, Started int64
	Locked, Awake                                           bool
}
type server struct {
	mu sync.Mutex
	snapshot
	client               *http.Client
	token, instance, key string
	stop                 chan struct{}
	done                 chan struct{}
	restore              chan struct{}
	powerDone            chan struct{}
}

func secret() string {
	var b [32]byte
	if _, err := rand.Read(b[:]); err != nil {
		panic(err)
	}
	return hex.EncodeToString(b[:])
}
func validHex(v string, n int) bool {
	if len(v) != n {
		return false
	}
	_, err := hex.DecodeString(v)
	return err == nil
}
func newServer() *server {
	key, _ := files.ReadFile("local/host.key")
	if v := os.Getenv("PAYAM_HOST_KEY"); v != "" {
		key = []byte(v)
	}
	return &server{key: strings.TrimSpace(string(key)), instance: secret(), token: secret(),
		client:   &http.Client{Timeout: 13 * time.Second, CheckRedirect: func(_ *http.Request, _ []*http.Request) error { return http.ErrUseLastResponse }},
		snapshot: snapshot{Status: "connecting", Power: "starting", Started: time.Now().UnixMilli()},
		stop:     make(chan struct{}), done: make(chan struct{}), restore: make(chan struct{}), powerDone: make(chan struct{})}
}

func (s *server) rpc(ctx context.Context, op string, fields map[string]any) (out response, err error) {
	if !validHex(s.key, 64) {
		return out, errors.New("key")
	}
	if fields == nil {
		fields = make(map[string]any)
	}
	fields["op"] = op
	fields["instance"] = s.instance
	data, err := json.Marshal(fields)
	if err != nil {
		return out, err
	}
	req, err := http.NewRequestWithContext(ctx, "POST", gateway, bytes.NewReader(data))
	if err != nil {
		return out, err
	}
	req.Header.Set("X-Room-Host", s.key)
	req.Header.Set("Content-Type", "application/json")
	res, err := s.client.Do(req)
	if err != nil {
		return out, errors.New("offline")
	}
	defer res.Body.Close()
	buf, err := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	if err != nil {
		return out, errors.New("offline")
	}
	s.mu.Lock()
	s.Sent += int64(len(data))
	s.Received += int64(len(buf))
	s.mu.Unlock()
	if res.StatusCode == 409 {
		return out, errors.New("busy")
	}
	if res.StatusCode == 403 {
		return out, errors.New("key")
	}
	if res.StatusCode != 200 || json.Unmarshal(buf, &out) != nil {
		return out, fmt.Errorf("HTTP %d", res.StatusCode)
	}
	return out, nil
}

// The gateway authenticates the device and password. The local host performs
// admission control and routes valid opaque envelopes to room members only.
func permit(job task, roster map[int64]bool, locked bool) bool {
	if !validHex(job.ID, 32) {
		return false
	}
	switch job.Kind {
	case "join":
		if locked || len(utf16.Encode([]rune(job.Name))) > 40 || strings.TrimSpace(job.Name) == "" {
			return false
		}
		ok := false
		for _, r := range job.Name {
			if unicode.IsControl(r) {
				return false
			}
			ok = ok || unicode.IsNumber(r) || unicode.IsLetter(r)
		}
		return ok
	case "text", "signal":
		if job.Src == job.Dst || !roster[job.Src] || !roster[job.Dst] || !validHex(job.Nonce, 24) {
			return false
		}
		if len(job.Body) > 31000 || (job.Kind == "text" && len(job.Body) > 12500) {
			return false
		}
		b, err := base64.StdEncoding.DecodeString(job.Body)
		return err == nil && len(b) >= 28
	}
	return false
}
func (s *server) logEvent(e event) {
	e.Time = time.Now().UnixMilli()
	s.Events = append([]event{e}, s.Events...)
	if len(s.Events) > 40 {
		s.Events = s.Events[:40]
	}
}
func (s *server) consume(r response) []reply {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.Status != "online" {
		if s.Last != 0 {
			s.Reconnects++
		}
		s.logEvent(event{Kind: "connected"})
	}
	s.Status = "online"
	s.Last = time.Now().UnixMilli()
	s.Now = r.Now
	s.Code = r.Code
	s.Members = r.Members
	s.Traffic = r.Traffic
	s.Media = r.Media
	ids := map[int64]bool{}
	for _, p := range r.Members {
		ids[p.ID] = true
	}
	result := make([]reply, 0, len(r.Work))
	for _, job := range r.Work {
		allow := permit(job, ids, s.Locked)
		result = append(result, reply{ID: job.ID, Allow: allow})
		if !allow {
			s.logEvent(event{Kind: "refused", Name: job.Name})
			continue
		}
		s.Handled++
		if job.Kind != "signal" {
			s.logEvent(event{Kind: job.Kind, Name: job.Name, Src: job.Src, Dst: job.Dst})
		}
	}
	return result
}
func (s *server) run(ctx context.Context) {
	defer close(s.done)
	var replies []reply
	backoff := time.Second
	first := true
	for ctx.Err() == nil {
		r, err := s.rpc(ctx, "sync", map[string]any{"quick": first, "replies": replies})
		if ctx.Err() != nil {
			break
		}
		if err != nil {
			s.mu.Lock()
			s.Status = err.Error()
			s.mu.Unlock()
			select {
			case <-ctx.Done():
			case <-time.After(backoff):
			}
			if backoff < 8*time.Second {
				backoff *= 2
			}
			first = true
			continue
		}
		first = false
		backoff = time.Second
		replies = s.consume(r)
	}
	c, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	_, _ = s.rpc(c, "off", nil)
}
