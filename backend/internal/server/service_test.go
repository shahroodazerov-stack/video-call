package server

import (
	"context"
	"net/http"
	"testing"
)

func TestServeNeedsTLSBeyondLoopback(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	for _, addr := range []string{":0", "0.0.0.0:0", "example.org:0", "192.0.2.1:0"} {
		if Serve(ctx, addr, "", "", http.NotFoundHandler()) == nil {
			t.Errorf("served plain HTTP on %q", addr)
		}
	}
	if Serve(ctx, "127.0.0.1:0", "cert.pem", "", http.NotFoundHandler()) == nil {
		t.Error("accepted a certificate without a key")
	}
	if err := Serve(ctx, "127.0.0.1:0", "", "", http.NotFoundHandler()); err != nil && err != http.ErrServerClosed {
		t.Error(err)
	}
}
