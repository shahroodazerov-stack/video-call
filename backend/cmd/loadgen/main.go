// Command loadgen measures a running gateway (the Go one or the Rust port in backend-rs/) the way a fleet of phones
// loads it: it registers N accounts, holds N idle relay sessions (WebSocket over TCP, or with -transport h3 the
// length-prefixed duplex stream over HTTP/3, one QUIC connection per phone), then has P of them send messages to
// the others while every receiver acknowledges. With -pid it samples the server process from /proc, so the report
// shows resident memory per idle session and CPU time per relayed message — the numbers that decide how many
// users one small box can carry.
//
//	go run ./cmd/loadgen -url https://127.0.0.1:8443 -otp 123456 -insecure-loopback-tls -pid $(pgrep aether-server)
package main

import (
	"bufio"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"google.golang.org/protobuf/proto"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/codec"
	"github.com/aether/backend/internal/ulid"
	"github.com/aether/backend/internal/wire"
)

type options struct {
	url, otp            string
	insecure            bool
	accounts, senders   int
	messages, window    int
	payload, concurrent int
	pid                 int
	settle              time.Duration
	transport           string
}

type account struct {
	user    ulid.ID
	device  uint8
	authKey ed25519.PrivateKey
	token   string
	conn    relayConn
	wmu     sync.Mutex
	seq     uint32
	credit  chan struct{} // one token per in-flight send, returned by the server receipt
}

type lg struct {
	o       options
	http    *http.Client
	codec   *codec.Codec
	accts   []*account
	lat     []time.Duration
	latMu   sync.Mutex
	recv    atomic.Int64
	pending sync.WaitGroup
}

func main() {
	var o options
	flag.StringVar(&o.url, "url", "https://127.0.0.1:8443", "gateway base URL")
	flag.StringVar(&o.otp, "otp", "123456", "the gateway's AETHER_DEV_OTP")
	flag.BoolVar(&o.insecure, "insecure-loopback-tls", false, "skip TLS verification (loopback only)")
	flag.IntVar(&o.accounts, "accounts", 1000, "accounts, each holding one idle relay session")
	flag.IntVar(&o.senders, "senders", 100, "accounts that send during the throughput phase")
	flag.IntVar(&o.messages, "messages", 200, "messages per sender")
	flag.IntVar(&o.window, "window", 8, "unacknowledged sends per sender")
	flag.IntVar(&o.payload, "payload", 256, "ciphertext bytes per message")
	flag.IntVar(&o.concurrent, "concurrency", 32, "parallel registrations and dials")
	flag.IntVar(&o.pid, "pid", 0, "server process id to sample from /proc (0 = no server metrics)")
	flag.DurationVar(&o.settle, "settle", 3*time.Second, "pause before sampling idle memory")
	flag.StringVar(&o.transport, "transport", "ws", "relay transport: ws (WebSocket over TLS/TCP) or h3 (stream over QUIC)")
	flag.Parse()
	if o.senders*2 > o.accounts {
		fail(errors.New("-senders must be at most half of -accounts"))
	}
	if err := run(o); err != nil {
		fail(err)
	}
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, "loadgen:", err)
	os.Exit(1)
}

func run(o options) error {
	ctx := context.Background()
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.MaxIdleConnsPerHost = o.concurrent
	if o.insecure {
		if !strings.Contains(o.url, "127.0.0.1") && !strings.Contains(o.url, "localhost") && !strings.Contains(o.url, "[::1]") {
			return errors.New("refusing -insecure-loopback-tls for a non-loopback URL")
		}
		tr.TLSClientConfig = &tls.Config{InsecureSkipVerify: true, MinVersion: tls.VersionTLS13} //nolint:gosec // loopback only
	}
	c, err := codec.New()
	if err != nil {
		return err
	}
	l := &lg{o: o, http: &http.Client{Transport: tr, Timeout: 30 * time.Second}, codec: c}

	base := l.sample()
	t0 := time.Now()
	if err := l.parallel(o.accounts, l.register); err != nil {
		return fmt.Errorf("register: %w", err)
	}
	regDur := time.Since(t0)
	afterReg := l.sample()

	t0 = time.Now()
	if err := l.parallel(o.accounts, l.dial); err != nil {
		return fmt.Errorf("connect: %w", err)
	}
	dialDur := time.Since(t0)
	time.Sleep(o.settle)
	idle := l.sample()

	total := o.senders * o.messages
	l.pending.Add(total)
	t0 = time.Now()
	var wg sync.WaitGroup
	errs := make(chan error, o.senders)
	for i := 0; i < o.senders; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			if err := l.sendAll(ctx, l.accts[i], l.accts[o.accounts-1-i]); err != nil {
				errs <- err
			}
		}(i)
	}
	wg.Wait()
	close(errs)
	if err := <-errs; err != nil {
		return fmt.Errorf("send: %w", err)
	}
	done := make(chan struct{})
	go func() { l.pending.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(60 * time.Second):
		return fmt.Errorf("only %d of %d messages delivered", l.recv.Load(), total)
	}
	sendDur := time.Since(t0)
	busy := l.sample()

	for _, a := range l.accts {
		if a.conn != nil {
			a.conn.Close()
		}
	}

	l.report(regDur, dialDur, sendDur, base, afterReg, idle, busy)
	return nil
}

// parallel runs f(0..n) with o.concurrent workers.
func (l *lg) parallel(n int, f func(int) error) error {
	if l.accts == nil {
		l.accts = make([]*account, n)
	}
	var next atomic.Int64
	var firstErr error
	var once sync.Once
	var wg sync.WaitGroup
	for w := 0; w < l.o.concurrent; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				i := int(next.Add(1) - 1)
				if i >= n {
					return
				}
				if err := f(i); err != nil {
					once.Do(func() { firstErr = err })
					return
				}
			}
		}()
	}
	wg.Wait()
	return firstErr
}

func (l *lg) register(i int) error {
	ctx := context.Background()
	a := &account{credit: make(chan struct{}, l.o.window)}
	_, ik, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	if _, a.authKey, err = ed25519.GenerateKey(rand.Reader); err != nil {
		return err
	}
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000_000))
	if err != nil {
		return err
	}
	phone := fmt.Sprintf("+1555%09d", n.Int64())
	var started struct {
		SessionID string `json:"session_id"`
	}
	if err := l.do(ctx, "/v1/auth/phone/start", "", map[string]string{"phone": phone}, &started); err != nil {
		return err
	}
	agree := make([]byte, 32)
	_, _ = rand.Read(agree)
	var reg struct {
		UserID   string `json:"user_id"`
		DeviceID uint8  `json:"device_id"`
	}
	var rid [4]byte
	_, _ = rand.Read(rid[:])
	body := map[string]any{
		"session_id":                   started.SessionID,
		"code":                         l.o.otp,
		"identity_key":                 b64(ik.Public().(ed25519.PublicKey)),
		"identity_agreement_key":       b64(agree),
		"identity_agreement_signature": b64(ed25519.Sign(ik, append([]byte{0x05}, agree...))),
		"auth_key":                     b64(a.authKey.Public().(ed25519.PublicKey)),
		"registration_id":              binary.BigEndian.Uint32(rid[:])&(1<<31-1) | 1,
	}
	if err := l.do(ctx, "/v1/auth/phone/verify", "", body, &reg); err != nil {
		return err
	}
	if a.user, err = ulid.Parse(reg.UserID); err != nil {
		return err
	}
	a.device = reg.DeviceID
	var ch struct {
		Nonce string `json:"nonce"`
	}
	ref := map[string]any{"user_id": reg.UserID, "device_id": a.device}
	if err := l.do(ctx, "/v1/auth/challenge", "", ref, &ch); err != nil {
		return err
	}
	nonce, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(ch.Nonce, "="))
	if err != nil {
		if nonce, err = base64.StdEncoding.DecodeString(ch.Nonce); err != nil {
			return err
		}
	}
	sig := ed25519.Sign(a.authKey, auth.DeviceAuthMessage(nonce, a.user, a.device))
	var tok struct {
		AccessToken string `json:"access_token"`
	}
	req := map[string]any{"user_id": reg.UserID, "device_id": a.device, "nonce": b64(nonce), "signature": b64(sig)}
	if err := l.do(ctx, "/v1/auth/token", "", req, &tok); err != nil {
		return err
	}
	a.token = tok.AccessToken
	l.accts[i] = a
	return nil
}

func (l *lg) dial(i int) error {
	a := l.accts[i]
	var (
		c   relayConn
		err error
	)
	switch l.o.transport {
	case "ws":
		c, err = l.dialWS(a.token)
	case "h3":
		c, err = l.dialH3(a.token)
	default:
		return fmt.Errorf("unknown transport %q", l.o.transport)
	}
	if err != nil {
		return err
	}
	a.conn = c
	go l.readLoop(a)
	return nil
}

// relayConn carries codec frames in either relay transport.
type relayConn interface {
	WriteFrame(ctx context.Context, frame []byte) error
	ReadFrame(ctx context.Context) ([]byte, error)
	Close()
}

type wsConn struct{ ws *websocket.Conn }

func (c wsConn) WriteFrame(ctx context.Context, f []byte) error {
	return c.ws.Write(ctx, websocket.MessageBinary, f)
}

func (c wsConn) ReadFrame(ctx context.Context) ([]byte, error) {
	_, data, err := c.ws.Read(ctx)
	return data, err
}

func (c wsConn) Close() { _ = c.ws.Close(websocket.StatusNormalClosure, "loadgen done") }

func (l *lg) dialWS(token string) (relayConn, error) {
	ws, _, err := websocket.Dial(context.Background(), strings.Replace(l.o.url, "http", "ws", 1)+"/v1/relay/ws", &websocket.DialOptions{
		HTTPClient: l.http,
		HTTPHeader: http.Header{"Authorization": {"Bearer " + token}},
	})
	if err != nil {
		return nil, err
	}
	ws.SetReadLimit(1 << 20)
	return wsConn{ws}, nil
}

// h3Conn is `POST /v1/relay/stream` over its own QUIC connection, as Cronet opens it from a phone.
type h3Conn struct {
	tr   *http3.Transport
	out  *io.PipeWriter
	body io.ReadCloser
	in   *bufio.Reader
}

func (c *h3Conn) WriteFrame(_ context.Context, f []byte) error {
	buf := make([]byte, 4+len(f))
	binary.BigEndian.PutUint32(buf, uint32(len(f)))
	copy(buf[4:], f)
	_, err := c.out.Write(buf)
	return err
}

func (c *h3Conn) ReadFrame(context.Context) ([]byte, error) {
	var hdr [4]byte
	if _, err := io.ReadFull(c.in, hdr[:]); err != nil {
		return nil, err
	}
	n := binary.BigEndian.Uint32(hdr[:])
	if n == 0 || n > 1<<20 {
		return nil, fmt.Errorf("frame length %d out of range", n)
	}
	f := make([]byte, n)
	_, err := io.ReadFull(c.in, f)
	return f, err
}

func (c *h3Conn) Close() {
	_ = c.out.Close()
	_ = c.body.Close()
	_ = c.tr.Close()
}

func (l *lg) dialH3(token string) (relayConn, error) {
	tr := &http3.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: l.o.insecure, NextProtos: []string{http3.NextProtoH3}}, //nolint:gosec // loopback benchmarking only, behind a flag
		QUICConfig:      &quic.Config{MaxIdleTimeout: 300 * time.Second},
	}
	pr, pw := io.Pipe()
	req, err := http.NewRequest(http.MethodPost, l.o.url+"/v1/relay/stream", pr)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Content-Type", "application/vnd.aether.frames")
	resp, err := tr.RoundTrip(req)
	if err != nil {
		_ = tr.Close()
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		_ = resp.Body.Close()
		_ = tr.Close()
		return nil, fmt.Errorf("relay stream: %s", resp.Status)
	}
	return &h3Conn{tr: tr, out: pw, body: resp.Body, in: bufio.NewReaderSize(resp.Body, 4096)}, nil
}

func (l *lg) write(ctx context.Context, a *account, f *wire.ClientFrame) error {
	a.wmu.Lock()
	defer a.wmu.Unlock()
	a.seq++
	f.Seq = a.seq
	raw, err := proto.Marshal(f)
	if err != nil {
		return err
	}
	return a.conn.WriteFrame(ctx, l.codec.Encode(raw))
}

// readLoop acknowledges deliveries (recording send→deliver latency) and returns send credit on receipts.
func (l *lg) readLoop(a *account) {
	ctx := context.Background()
	for {
		data, err := a.conn.ReadFrame(ctx)
		if err != nil {
			return
		}
		payload, err := l.codec.Decode(data)
		if err != nil {
			return
		}
		var f wire.ServerFrame
		if proto.Unmarshal(payload, &f) != nil {
			return
		}
		switch {
		case f.GetReceipt() != nil:
			select {
			case <-a.credit:
			default:
			}
		case f.GetDeliver() != nil:
			d := f.GetDeliver()
			if ct := d.GetCiphertext(); len(ct) >= 8 {
				sent := time.Unix(0, int64(binary.BigEndian.Uint64(ct[:8])))
				l.latMu.Lock()
				l.lat = append(l.lat, time.Since(sent))
				l.latMu.Unlock()
			}
			ack := &wire.ClientFrame{Body: &wire.ClientFrame_Ack{Ack: &wire.AckBatch{Kind: wire.AckBatch_SERVER_DELIVERY, MessageIds: d.GetId()}}}
			if l.write(ctx, a, ack) != nil {
				return
			}
			l.recv.Add(1)
			l.pending.Done()
		}
	}
}

func (l *lg) sendAll(ctx context.Context, from, to *account) error {
	ct := make([]byte, l.o.payload)
	_, _ = rand.Read(ct)
	for m := 0; m < l.o.messages; m++ {
		from.credit <- struct{}{}
		binary.BigEndian.PutUint64(ct[:8], uint64(time.Now().UnixNano()))
		msg := &wire.EncryptedMessage{
			Id: ulid.New().Bytes(), Recipient: to.user.Bytes(), RecipientDevice: uint32(to.device),
			Type: wire.EncryptedMessage_CIPHERTEXT, Ciphertext: append([]byte(nil), ct...),
		}
		if err := l.write(ctx, from, &wire.ClientFrame{Body: &wire.ClientFrame_Send{Send: msg}}); err != nil {
			return err
		}
	}
	return nil
}

func (l *lg) do(ctx context.Context, path, token string, in, out any) error {
	body, err := json.Marshal(in)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(l.o.url, "/")+path, strings.NewReader(string(body)))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := l.http.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return err
	}
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("POST %s: HTTP %d: %s", path, resp.StatusCode, strings.TrimSpace(string(raw)))
	}
	return json.Unmarshal(raw, out)
}

func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// proc is one /proc sample of the server.
type proc struct {
	rssKiB, hwmKiB int64
	cpuTicks       int64
	threads        int64
	ok             bool
}

func (l *lg) sample() proc {
	if l.o.pid == 0 {
		return proc{}
	}
	var p proc
	status, err := os.ReadFile(fmt.Sprintf("/proc/%d/status", l.o.pid))
	if err != nil {
		return p
	}
	for _, line := range strings.Split(string(status), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		v, _ := strconv.ParseInt(fields[1], 10, 64)
		switch fields[0] {
		case "VmRSS:":
			p.rssKiB = v
		case "VmHWM:":
			p.hwmKiB = v
		case "Threads:":
			p.threads = v
		}
	}
	stat, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", l.o.pid))
	if err != nil {
		return p
	}
	// Fields after the parenthesised command name; utime and stime are fields 14 and 15 overall.
	rest := strings.Fields(string(stat[strings.LastIndexByte(string(stat), ')')+1:]))
	if len(rest) > 13 {
		ut, _ := strconv.ParseInt(rest[11], 10, 64)
		st, _ := strconv.ParseInt(rest[12], 10, 64)
		p.cpuTicks = ut + st
	}
	p.ok = true
	return p
}

func (l *lg) report(reg, dial, send time.Duration, base, afterReg, idle, busy proc) {
	o := l.o
	total := o.senders * o.messages
	fmt.Printf("accounts            %d registered in %v (%.0f/s)\n", o.accounts, reg.Round(time.Millisecond), float64(o.accounts)/reg.Seconds())
	fmt.Printf("relay sessions      %d connected in %v\n", o.accounts, dial.Round(time.Millisecond))
	fmt.Printf("messages            %d x %d B in %v: %.0f msg/s end to end (window %d per sender, %d senders)\n",
		total, o.payload, send.Round(time.Millisecond), float64(total)/send.Seconds(), o.window, o.senders)
	sort.Slice(l.lat, func(i, j int) bool { return l.lat[i] < l.lat[j] })
	if n := len(l.lat); n > 0 {
		q := func(p float64) time.Duration { return l.lat[min(n-1, int(p*float64(n)))].Round(10 * time.Microsecond) }
		fmt.Printf("latency send→deliver p50 %v  p90 %v  p99 %v  max %v\n", q(0.50), q(0.90), q(0.99), l.lat[n-1].Round(10*time.Microsecond))
	}
	if !base.ok {
		return
	}
	const tick = 100 // USER_HZ
	fmt.Printf("server RSS          start %.1f MiB, after registration %.1f MiB, %d idle sessions %.1f MiB (%.1f KiB/session), peak %.1f MiB\n",
		mib(base.rssKiB), mib(afterReg.rssKiB), o.accounts, mib(idle.rssKiB),
		float64(idle.rssKiB-afterReg.rssKiB)/float64(o.accounts), mib(busy.hwmKiB))
	cpu := float64(busy.cpuTicks-idle.cpuTicks) / tick
	fmt.Printf("server CPU          %.2f s for the message phase (%.1f µs/message, %.0f%% of one core), %d threads\n",
		cpu, cpu*1e6/float64(total), 100*cpu/send.Seconds(), busy.threads)
	fmt.Printf("server CPU (setup)  %.2f s for registration + connect\n", float64(idle.cpuTicks-base.cpuTicks)/tick)
}

func mib(kib int64) float64 { return float64(kib) / 1024 }
