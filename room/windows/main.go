package main

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"flag"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/signal"
	"runtime"
	"strings"
	"time"
)

const addr = "127.0.0.1:9464"
const origin = "http://" + addr

func finish(ch chan struct{}) {
	select {
	case <-ch:
	default:
		close(ch)
	}
}
func (s *server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'nonce-"+s.token+"'; connect-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
	if r.Host != addr || r.Header.Get("Origin") != "" && r.Header.Get("Origin") != origin {
		http.Error(w, "denied", 403)
		return
	}
	if r.URL.Path == "/" && r.Method == "GET" {
		b, _ := files.ReadFile("dashboard.html")
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		fmt.Fprint(w, strings.ReplaceAll(string(b), "__ACTION_TOKEN__", s.token))
		return
	}
	if r.URL.Path == "/ready" && r.Method == "GET" {
		w.Header().Set("X-Payam-Host", "1")
		w.WriteHeader(204)
		return
	}
	if subtle.ConstantTimeCompare([]byte(r.Header.Get("X-Action")), []byte(s.token)) != 1 {
		http.Error(w, "denied", 403)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	if r.URL.Path == "/state" && r.Method == "GET" {
		var mem runtime.MemStats
		runtime.ReadMemStats(&mem)
		s.mu.Lock()
		defer s.mu.Unlock()
		_ = json.NewEncoder(w).Encode(struct {
			snapshot
			Heap    uint64
			Battery int
			AC      bool
			Clock   int64
		}{s.snapshot, mem.Alloc, battery(), onAC(), time.Now().UnixMilli()})
		return
	}
	if r.URL.Path != "/action" || r.Method != "POST" || r.Header.Get("Origin") != origin {
		http.Error(w, "denied", 403)
		return
	}
	var a struct {
		Op string
		ID int64
	}
	if json.NewDecoder(http.MaxBytesReader(w, r.Body, 512)).Decode(&a) != nil {
		http.Error(w, "bad request", 400)
		return
	}
	switch a.Op {
	case "kick":
		if a.ID <= 0 {
			http.Error(w, "missing", 400)
			return
		}
		if _, err := s.rpc(r.Context(), "kick", map[string]any{"id": a.ID}); err != nil {
			http.Error(w, "offline", 503)
			return
		}
		s.mu.Lock()
		s.logEvent(event{Kind: "kick", Src: a.ID})
		for i, p := range s.Members {
			if p.ID == a.ID {
				s.Members[i].Online = 0
			}
		}
		s.mu.Unlock()
	case "lock", "unlock":
		s.mu.Lock()
		s.Locked = a.Op == "lock"
		s.logEvent(event{Kind: a.Op})
		s.mu.Unlock()
	case "restore":
		s.mu.Lock()
		finish(s.restore)
		s.mu.Unlock()
	case "stop":
		s.mu.Lock()
		finish(s.stop)
		s.mu.Unlock()
	default:
		http.Error(w, "unknown", 400)
		return
	}
	fmt.Fprint(w, `{"ok":true}`)
}
func (s *server) setPower(state string, awake bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.Power = state
	s.Awake = awake
}
func main() {
	noOpen := flag.Bool("no-open", false, "Leave the dashboard in the background")
	flag.Parse()
	listener, err := net.Listen("tcp4", addr)
	if err != nil {
		c := http.Client{Timeout: 2 * time.Second, Transport: &http.Transport{}, CheckRedirect: func(_ *http.Request, _ []*http.Request) error { return http.ErrUseLastResponse }}
		if r, e := c.Get(origin + "/ready"); e == nil {
			r.Body.Close()
			if r.Header.Get("X-Payam-Host") == "1" {
				if !*noOpen {
					openDashboard()
				}
				return
			}
		}
		showError("Port 9464 is already in use. Close the previous Aether server, then try again.")
		return
	}
	s := newServer()
	h := &http.Server{Handler: s, ReadHeaderTimeout: 4 * time.Second, ReadTimeout: 6 * time.Second, WriteTimeout: 20 * time.Second, IdleTimeout: 12 * time.Second, MaxHeaderBytes: 8192}
	ctx, cancel := context.WithCancel(context.Background())
	interrupts := make(chan os.Signal, 1)
	signal.Notify(interrupts, os.Interrupt)
	go s.power()
	go s.run(ctx)
	go func() {
		if err := h.Serve(listener); err != nil && err != http.ErrServerClosed {
			cancel()
		}
	}()
	if !*noOpen {
		openDashboard()
	}
	fmt.Println("Payamresan server dashboard", origin)
	select {
	case <-s.stop:
	case <-ctx.Done():
	case <-interrupts:
	}
	cancel()
	s.mu.Lock()
	finish(s.restore)
	s.mu.Unlock()
	stop, release := context.WithTimeout(context.Background(), 5*time.Second)
	defer release()
	_ = h.Shutdown(stop)
	<-s.done
	select {
	case <-s.powerDone:
	case <-time.After(15 * time.Second):
	}
}
