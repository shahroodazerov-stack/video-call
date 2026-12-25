package server

import (
	"context"
	"errors"
	"net"
	"net/http"
	"time"
)

// Serve runs a supporting service until ctx ends. Without a certificate it only listens on a loopback IP address,
// because its requests carry phone numbers, codes or reports.
func Serve(ctx context.Context, addr, certFile, keyFile string, h http.Handler) error {
	srv := &http.Server{
		Addr:              addr,
		Handler:           h,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       2 * time.Minute,
	}
	listen := srv.ListenAndServe
	if (certFile == "") != (keyFile == "") {
		return errors.New("the TLS certificate and key must be set together")
	}
	if certFile != "" {
		cfg, err := LoadTLS(certFile, keyFile)
		if err != nil {
			return err
		}
		srv.TLSConfig = cfg
		listen = func() error { return srv.ListenAndServeTLS("", "") }
	} else if !isLoopback(addr) {
		return errors.New("a TLS certificate and key are required to listen on " + addr + " (only a loopback IP may go without)")
	}
	errc := make(chan error, 1)
	go func() { errc <- listen() }()
	select {
	case err := <-errc:
		return err
	case <-ctx.Done():
	}
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return srv.Shutdown(shutdownCtx)
}

func isLoopback(addr string) bool {
	host, _, err := net.SplitHostPort(addr)
	ip := net.ParseIP(host)
	return err == nil && ip != nil && ip.IsLoopback()
}
