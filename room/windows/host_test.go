package main

import (
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestLaptopAdmission(t *testing.T) {
	s := newServer()
	roster := []member{{ID: 1, Name: "یک"}, {ID: 2, Name: "دو"}}
	job := task{ID: secret()[:32], Kind: "join", Name: "درسا"}
	text := task{ID: secret()[:32], Kind: "text", Src: 1, Dst: 2, Body: base64.StdEncoding.EncodeToString(make([]byte, 48)), Nonce: secret()[:24]}
	smuggle := text
	smuggle.Dst = 30
	duplicate := text
	duplicate.Dst = 1
	malformed := text
	malformed.Body = "!"
	badName := job
	badName.Name = "  "
	result := s.consume(response{Members: roster, Work: []task{job, text, smuggle, duplicate, malformed, badName}})
	for i, reply := range result {
		if reply.Allow != (i < 2) {
			t.Fatalf("decision %d was %v", i, reply.Allow)
		}
	}
	if s.Handled != 2 {
		t.Fatal("incorrect handled count")
	}
	s.Locked = true
	result = s.consume(response{Members: roster, Work: []task{job, text}})
	if result[0].Allow || !result[1].Allow {
		t.Fatal("lock must apply to entries only")
	}
	for i := 0; i < 65; i++ {
		s.logEvent(event{Kind: "test"})
	}
	if len(s.Events) != 40 {
		t.Fatal("unbounded log")
	}
}
func TestDashboard(t *testing.T) {
	s := newServer()
	s.key = secret()
	fetch := func(path, method, from, token, body string) (int, string) {
		r := httptest.NewRequest(method, origin+path, strings.NewReader(body))
		if from != "" {
			r.Header.Set("Origin", from)
		}
		if token != "" {
			r.Header.Set("X-Action", token)
		}
		w := httptest.NewRecorder()
		s.ServeHTTP(w, r)
		return w.Code, w.Body.String()
	}
	code, body := fetch("/", "GET", "", "", "")
	if code != 200 || !strings.Contains(body, s.token) || strings.Contains(body, s.key) {
		t.Fatal("bad homepage")
	}
	code, body = fetch("/state", "GET", "", s.token, "")
	if code != 200 || !json.Valid([]byte(body)) || strings.Contains(body, s.key) || strings.Contains(body, s.token) {
		t.Fatal("state")
	}
	for _, tc := range []struct{ path, method, from, token string }{
		{"/action", "POST", origin, ""}, {"/state", "GET", "", ""}, {"/action", "POST", "", s.token},
		{"/action", "POST", "https://example.com", s.token}, {"/action", "GET", origin, s.token},
	} {
		code, _ = fetch(tc.path, tc.method, tc.from, tc.token, `{"Op":"stop"}`)
		if code != http.StatusForbidden {
			t.Fatal("unexpected dashboard access")
		}
	}
	r := httptest.NewRequest("GET", "http://example.com/", nil)
	w := httptest.NewRecorder()
	s.ServeHTTP(w, r)
	if w.Code != http.StatusForbidden {
		t.Fatal("must require loopback host")
	}
	for _, op := range []string{"lock", "unlock", "restore", "restore", "stop", "stop"} {
		code, _ = fetch("/action", "POST", origin, s.token, `{"Op":"`+op+`"}`)
		if code != 200 {
			t.Fatal(op)
		}
		if (op == "lock") != s.Locked {
			t.Fatal("locked", op)
		}
	}
	select {
	case <-s.stop:
	default:
		t.Fatal("no stop request")
	}
	select {
	case <-s.restore:
	default:
		t.Fatal("no restore request")
	}
}
