package calls_test

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	lkauth "github.com/livekit/protocol/auth"
	"github.com/redis/go-redis/v9"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/calls"
	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/store/memory"
	"github.com/aether/backend/internal/ulid"
	"github.com/aether/backend/internal/wire"
)

func randBytes(n int) []byte {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return b
}

func TestTURNCredentialsMatchCoturnRESTScheme(t *testing.T) {
	user, err := ulid.Parse("01J9ZQ4V6K3M8N2P5R7T9W1X3Y")
	if err != nil {
		t.Fatal(err)
	}
	turn := &calls.TURN{
		Secret: []byte("aether-turn-secret"), URIs: []string{"turns:turn.aether.local:443?transport=tcp"}, TTL: 24 * time.Hour,
		Now: func() time.Time { return time.Unix(1_800_000_000, 0) },
	}
	c := turn.Credentials(user)
	if c.Username != "1800086400:01J9ZQ4V6K3M8N2P5R7T9W1X3Y" {
		t.Fatalf("username %q", c.Username)
	}
	// Independent reference: Python hmac.new(secret, username, sha1) → base64.
	if c.Password != "5UOcveF92H7kWtj1And+75JNYes=" {
		t.Fatalf("password %q", c.Password)
	}
	if c.TtlS != 86400 || len(c.Uris) != 1 || !turn.Enabled() {
		t.Fatalf("creds %v", c)
	}
	if (&calls.TURN{URIs: c.Uris}).Enabled() || (*calls.TURN)(nil).Enabled() {
		t.Fatal("TURN without secret reported enabled")
	}
}

type route struct {
	user    ulid.ID
	devices []uint8
	msgID   ulid.ID
	frame   *wire.ServerFrame
}

type fakeRouter struct {
	mu     sync.Mutex
	routes []route
}

func (f *fakeRouter) Route(_ context.Context, user ulid.ID, devices []uint8, msgID ulid.ID, frame *wire.ServerFrame, _ time.Time) (int, int, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.routes = append(f.routes, route{user, append([]uint8(nil), devices...), msgID, frame})
	return len(devices), 0, nil
}

func (f *fakeRouter) take() []route {
	f.mu.Lock()
	defer f.mu.Unlock()
	r := f.routes
	f.routes = nil
	return r
}

type signalEnv struct {
	mem        *memory.Store
	router     *fakeRouter
	sig        *calls.Signaler
	alice, bob ulid.ID
}

func newSignalEnv(t *testing.T) *signalEnv {
	mem := memory.New()
	reg := func(n int) ulid.ID {
		u, err := mem.Register(context.Background(), store.Registration{
			User: store.User{ID: ulid.New(), PhoneHash: randBytes(32)}, IdentityKey: randBytes(32),
			Primary: store.Device{AuthKey: randBytes(32), RegistrationID: 1}})
		if err != nil {
			t.Fatal(err)
		}
		for i := 1; i < n; i++ {
			if _, err := mem.AddDevice(context.Background(), store.Device{UserID: u.ID, AuthKey: randBytes(32)}); err != nil {
				t.Fatal(err)
			}
		}
		return u.ID
	}
	r := &fakeRouter{}
	return &signalEnv{mem: mem, router: r, alice: reg(2), bob: reg(3), sig: &calls.Signaler{
		Accounts: mem, Router: r,
		TURN: &calls.TURN{Secret: []byte("s"), URIs: []string{"turn:turn.aether.local:3478"}, TTL: time.Hour},
	}}
}

func TestSignalRouting(t *testing.T) {
	e := newSignalEnv(t)
	ctx := context.Background()
	alice1 := auth.Principal{UserID: e.alice, DeviceID: 1}
	bob2 := auth.Principal{UserID: e.bob, DeviceID: 2}
	callID := []byte("call-1")

	// Offer rings every callee device, stamped with the real sender.
	if _, err := e.sig.Handle(ctx, alice1, &wire.CallSignal{CallId: callID, ToUser: e.bob.Bytes(), FromUser: randBytes(16),
		Payload: &wire.CallSignal_Offer{Offer: &wire.CallSignal_SdpOffer{Sdp: "v=0", Video: true}}}); err != nil {
		t.Fatal(err)
	}
	rs := e.router.take()
	if len(rs) != 1 || rs[0].user != e.bob || len(rs[0].devices) != 3 || !rs[0].msgID.IsZero() {
		t.Fatalf("offer routes %+v", rs)
	}
	if c := rs[0].frame.GetCall(); string(c.FromUser) != string(e.alice.Bytes()) || c.FromDevice != 1 || !c.GetOffer().Video {
		t.Fatalf("offer frame %v", c)
	}

	// Ringing must target a device.
	if _, err := e.sig.Handle(ctx, bob2, &wire.CallSignal{CallId: callID, ToUser: e.alice.Bytes(),
		Payload: &wire.CallSignal_Ringing{Ringing: &wire.CallSignal_RingingNotice{}}}); !errors.Is(err, calls.ErrBadSignal) {
		t.Fatalf("untargeted ringing: %v", err)
	}
	// Answer goes to the caller's device and silences the callee's other devices.
	if _, err := e.sig.Handle(ctx, bob2, &wire.CallSignal{CallId: callID, ToUser: e.alice.Bytes(), ToDevice: 1,
		Payload: &wire.CallSignal_Answer{Answer: &wire.CallSignal_SdpAnswer{Sdp: "v=0"}}}); err != nil {
		t.Fatal(err)
	}
	rs = e.router.take()
	if len(rs) != 2 || rs[0].user != e.alice || len(rs[0].devices) != 1 || rs[0].devices[0] != 1 {
		t.Fatalf("answer routes %+v", rs)
	}
	if rs[1].user != e.bob || len(rs[1].devices) != 2 || rs[1].devices[0] != 1 || rs[1].devices[1] != 3 ||
		rs[1].frame.GetCall().GetHangup().GetReason() != wire.CallSignal_HangupDetail_ANSWERED_ELSEWHERE {
		t.Fatalf("answered-elsewhere %+v", rs[1])
	}
	// ICE and ICE restart are targeted and live-only.
	for _, p := range []any{
		&wire.CallSignal_Ice{Ice: &wire.CallSignal_IceCandidates{Candidates: []*wire.CallSignal_IceCandidate{{Candidate: "candidate:1 1 udp 1 10.0.0.1 9 typ host"}}}},
		&wire.CallSignal_IceRestart{IceRestart: &wire.CallSignal_IceRestartOffer{Sdp: "v=0 restart"}},
	} {
		s := &wire.CallSignal{CallId: callID, ToUser: e.bob.Bytes(), ToDevice: 2}
		switch v := p.(type) {
		case *wire.CallSignal_Ice:
			s.Payload = v
		case *wire.CallSignal_IceRestart:
			s.Payload = v
		}
		if _, err := e.sig.Handle(ctx, alice1, s); err != nil {
			t.Fatal(err)
		}
		if rs := e.router.take(); len(rs) != 1 || rs[0].devices[0] != 2 || !rs[0].msgID.IsZero() {
			t.Fatalf("ice routes %+v", rs)
		}
	}
	// End-to-end sealed variants carry no SDP or candidates in clear: routed by kind, payload relayed byte-exact.
	sealed := []byte{0x02, 0xde, 0xad, 0xbe, 0xef}
	for _, p := range []any{
		&wire.CallSignal_Offer{Offer: &wire.CallSignal_SdpOffer{Sealed: sealed}},
		&wire.CallSignal_Answer{Answer: &wire.CallSignal_SdpAnswer{Sealed: sealed}},
		&wire.CallSignal_Ice{Ice: &wire.CallSignal_IceCandidates{Sealed: sealed}},
		&wire.CallSignal_IceRestart{IceRestart: &wire.CallSignal_IceRestartOffer{Sealed: sealed}},
	} {
		s := &wire.CallSignal{CallId: callID, ToUser: e.bob.Bytes(), ToDevice: 2}
		switch v := p.(type) {
		case *wire.CallSignal_Offer:
			s.Payload = v
		case *wire.CallSignal_Answer:
			s.Payload = v
		case *wire.CallSignal_Ice:
			s.Payload = v
		case *wire.CallSignal_IceRestart:
			s.Payload = v
		}
		if _, err := e.sig.Handle(ctx, alice1, s); err != nil {
			t.Fatalf("sealed %T: %v", p, err)
		}
		rs := e.router.take()
		if len(rs) == 0 || rs[0].devices[0] != 2 {
			t.Fatalf("sealed routes %+v", rs)
		}
		c := rs[0].frame.GetCall()
		got := c.GetOffer().GetSealed()
		if got == nil {
			got = c.GetAnswer().GetSealed()
		}
		if got == nil {
			got = c.GetIce().GetSealed()
		}
		if got == nil {
			got = c.GetIceRestart().GetSealed()
		}
		if string(got) != string(sealed) {
			t.Fatalf("sealed %T relayed as %x", p, got)
		}
	}
	// Hangup is queued (mailbox id) so offline devices can show a missed call.
	if _, err := e.sig.Handle(ctx, alice1, &wire.CallSignal{CallId: callID, ToUser: e.bob.Bytes(),
		Payload: &wire.CallSignal_Hangup{Hangup: &wire.CallSignal_HangupDetail{Reason: wire.CallSignal_HangupDetail_NORMAL}}}); err != nil {
		t.Fatal(err)
	}
	if rs := e.router.take(); len(rs) != 1 || rs[0].msgID.IsZero() || len(rs[0].devices) != 3 {
		t.Fatalf("hangup routes %+v", rs)
	}

	// TURN credentials on request, never routed.
	frames, err := e.sig.Handle(ctx, alice1, &wire.CallSignal{CallId: callID, Payload: &wire.CallSignal_TurnRequest{TurnRequest: &wire.CallSignal_TurnCredentialsRequest{}}})
	if err != nil || len(frames) != 1 {
		t.Fatal(err)
	}
	if tc := frames[0].GetCall().GetTurnCredentials(); !strings.HasSuffix(tc.GetUsername(), ":"+e.alice.String()) || tc.GetPassword() == "" {
		t.Fatalf("turn %v", tc)
	}
	if len(e.router.take()) != 0 {
		t.Fatal("turn request was routed")
	}

	bad := []*wire.CallSignal{
		{ToUser: e.bob.Bytes(), Payload: &wire.CallSignal_Offer{Offer: &wire.CallSignal_SdpOffer{Sdp: "v=0"}}},                                    // no call id
		{CallId: make([]byte, 65), ToUser: e.bob.Bytes(), Payload: &wire.CallSignal_Offer{Offer: &wire.CallSignal_SdpOffer{Sdp: "v=0"}}},          // call id too long
		{CallId: callID, ToUser: []byte{1}, Payload: &wire.CallSignal_Offer{Offer: &wire.CallSignal_SdpOffer{Sdp: "v=0"}}},                        // bad user
		{CallId: callID, ToUser: e.bob.Bytes(), Payload: &wire.CallSignal_Offer{Offer: &wire.CallSignal_SdpOffer{}}},                              // empty SDP
		{CallId: callID, ToUser: e.bob.Bytes(), ToDevice: 1, Payload: &wire.CallSignal_Ice{Ice: &wire.CallSignal_IceCandidates{}}},                // no candidates
		{CallId: callID, ToUser: e.bob.Bytes(), ToDevice: 1, Payload: &wire.CallSignal_TurnCredentials{TurnCredentials: &wire.TurnCredentials{}}}, // server-only payload
		{CallId: callID, ToUser: e.bob.Bytes(), ToDevice: 1},                                                                                      // empty
	}
	for i, s := range bad {
		if _, err := e.sig.Handle(ctx, alice1, s); !errors.Is(err, calls.ErrBadSignal) {
			t.Errorf("bad signal %d accepted: %v", i, err)
		}
	}
	for _, s := range []*wire.CallSignal{
		{CallId: callID, ToUser: ulid.New().Bytes(), Payload: &wire.CallSignal_Offer{Offer: &wire.CallSignal_SdpOffer{Sdp: "v=0"}}},
		{CallId: callID, ToUser: e.bob.Bytes(), ToDevice: 6, Payload: &wire.CallSignal_Answer{Answer: &wire.CallSignal_SdpAnswer{Sdp: "v=0"}}},
		{CallId: callID, ToUser: e.alice.Bytes(), ToDevice: 1, Payload: &wire.CallSignal_Answer{Answer: &wire.CallSignal_SdpAnswer{Sdp: "v=0"}}}, // to itself
	} {
		if _, err := e.sig.Handle(ctx, alice1, s); !errors.Is(err, calls.ErrUnknownCallee) {
			t.Errorf("unknown callee accepted: %v", err)
		}
	}
	e.sig.TURN = nil
	if _, err := e.sig.Handle(ctx, alice1, &wire.CallSignal{CallId: callID, Payload: &wire.CallSignal_TurnRequest{TurnRequest: &wire.CallSignal_TurnCredentialsRequest{}}}); !errors.Is(err, calls.ErrTURNUnavailable) {
		t.Fatalf("turn disabled: %v", err)
	}
}

func newBroker(rooms calls.RoomRegistry, now *time.Time) *calls.Broker {
	return &calls.Broker{Rooms: rooms, URL: "wss://sfu.aether.local", APIKey: "APIaether", APISecret: "a-livekit-secret-of-sufficient-length",
		TokenTTL: time.Hour, RoomTTL: 24 * time.Hour, Now: func() time.Time { return *now }}
}

func runBroker(t *testing.T, rooms calls.RoomRegistry) {
	ctx := context.Background()
	now := time.Now()
	b := newBroker(rooms, &now)
	owner := auth.Principal{UserID: ulid.New(), DeviceID: 1}
	g, err := b.CreateRoom(ctx, owner, "")
	if err != nil {
		t.Fatal(err)
	}
	if g.Participants != 1 || g.MaxParticipants != 64 || g.URL != b.URL {
		t.Fatalf("grant %+v", g)
	}
	v, err := lkauth.ParseAPIToken(g.Token)
	if err != nil || v.APIKey() != b.APIKey || v.Identity() != calls.Identity(owner) {
		t.Fatalf("token: %v", err)
	}
	_, grants, err := v.Verify(b.APISecret)
	if err != nil {
		t.Fatal(err)
	}
	if !grants.Video.RoomJoin || grants.Video.Room != g.Room || grants.Video.RoomCreate || grants.Video.RoomAdmin ||
		grants.RoomConfig == nil || grants.RoomConfig.MaxParticipants != 64 {
		t.Fatalf("grants %+v", grants.Video)
	}
	if _, _, err := v.Verify("wrong-secret-wrong-secret-wrong-secret"); err == nil {
		t.Fatal("token verified with the wrong secret")
	}

	// 63 more devices fill the room; the 65th is refused; re-joining keeps one slot.
	var members []auth.Principal
	for i := range 63 {
		p := auth.Principal{UserID: ulid.New(), DeviceID: uint8(1 + i%6)}
		members = append(members, p)
		if g, err := b.Join(ctx, p, g.Room); err != nil || g.Participants != i+2 {
			t.Fatalf("join %d: %+v %v", i, g, err)
		}
	}
	late := auth.Principal{UserID: ulid.New(), DeviceID: 1}
	if _, err := b.Join(ctx, late, g.Room); !errors.Is(err, calls.ErrRoomFull) {
		t.Fatalf("65th participant: %v", err)
	}
	if g2, err := b.Join(ctx, owner, g.Room); err != nil || g2.Participants != 64 {
		t.Fatalf("rejoin: %+v %v", g2, err)
	}
	if err := b.Leave(ctx, members[0], g.Room); err != nil {
		t.Fatal(err)
	}
	if _, err := b.Join(ctx, late, g.Room); err != nil {
		t.Fatalf("join after leave: %v", err)
	}
	// Slots expire with their tokens.
	now = now.Add(2 * time.Hour)
	if g3, err := b.Join(ctx, members[1], g.Room); err != nil || g3.Participants != 1 {
		t.Fatalf("after expiry: %+v %v", g3, err)
	}
	if _, err := b.Join(ctx, owner, ulid.New().String()); !errors.Is(err, calls.ErrRoomNotFound) {
		t.Fatalf("unknown room: %v", err)
	}
	if _, err := b.Join(ctx, owner, "not-a-room"); !errors.Is(err, calls.ErrRoomNotFound) {
		t.Fatalf("malformed room: %v", err)
	}
}

func TestBrokerMemory(t *testing.T) { runBroker(t, calls.NewMemoryRooms()) }

func TestBrokerDisabled(t *testing.T) {
	now := time.Now()
	b := newBroker(calls.NewMemoryRooms(), &now)
	b.APISecret = ""
	if _, err := b.CreateRoom(context.Background(), auth.Principal{UserID: ulid.New(), DeviceID: 1}, ""); !errors.Is(err, calls.ErrLiveKitDisabled) {
		t.Fatal(err)
	}
}

func TestIntegrationBrokerRedis(t *testing.T) {
	if os.Getenv("AETHER_IT") != "1" {
		t.Skip("set AETHER_IT=1 with `docker compose up -d redis` to run Redis integration tests")
	}
	addr := os.Getenv("AETHER_REDIS_ADDR")
	if addr == "" {
		addr = "localhost:6379"
	}
	rdb := redis.NewClient(&redis.Options{Addr: addr})
	t.Cleanup(func() { _ = rdb.Close() })
	runBroker(t, calls.NewRedisRooms(rdb))
}

// TestIntegrationLiveKitAcceptsBrokerTokens asks the compose LiveKit server to validate a brokered token.
func TestIntegrationLiveKitAcceptsBrokerTokens(t *testing.T) {
	if os.Getenv("AETHER_IT") != "1" {
		t.Skip("set AETHER_IT=1 with `docker compose up -d livekit` to run LiveKit integration tests")
	}
	env := func(k, def string) string {
		if v := os.Getenv(k); v != "" {
			return v
		}
		return def
	}
	now := time.Now()
	b := newBroker(calls.NewMemoryRooms(), &now)
	b.APIKey = env("AETHER_LIVEKIT_API_KEY", "aether-dev")
	b.APISecret = env("AETHER_LIVEKIT_API_SECRET", "dev-livekit-secret-change-me-0123456789")
	g, err := b.CreateRoom(context.Background(), auth.Principal{UserID: ulid.New(), DeviceID: 1}, "")
	if err != nil {
		t.Fatal(err)
	}
	base := env("AETHER_LIVEKIT_HTTP", "http://localhost:7880")
	check := func(token string) int {
		resp, err := http.Get(base + "/rtc/validate?access_token=" + url.QueryEscape(token))
		if err != nil {
			t.Fatal(err)
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
		return resp.StatusCode
	}
	if code := check(g.Token); code != http.StatusOK {
		t.Fatalf("LiveKit rejected the brokered token: %d", code)
	}
	b.APISecret = "not-the-livekit-secret-not-the-livekit-secret"
	forged, err := b.Join(context.Background(), auth.Principal{UserID: ulid.New(), DeviceID: 1}, g.Room)
	if err != nil {
		t.Fatal(err)
	}
	if code := check(forged.Token); code == http.StatusOK {
		t.Fatal("LiveKit accepted a token signed with the wrong secret")
	}
}

func TestBrokerRequestedRoomIsCreateOrJoin(t *testing.T) {
	ctx := context.Background()
	now := time.Now()
	b := newBroker(calls.NewMemoryRooms(), &now)
	room := ulid.New().String()
	first := auth.Principal{UserID: ulid.New(), DeviceID: 1}
	second := auth.Principal{UserID: ulid.New(), DeviceID: 2}
	g1, err := b.CreateRoom(ctx, first, room)
	if err != nil || g1.Room != room || g1.Participants != 1 {
		t.Fatalf("first: %+v %v", g1, err)
	}
	// A racing member "creating" the same group room joins it instead of resetting its slots.
	g2, err := b.CreateRoom(ctx, second, room)
	if err != nil || g2.Room != room || g2.Participants != 2 {
		t.Fatalf("second: %+v %v", g2, err)
	}
	if _, err := b.CreateRoom(ctx, first, "not-a-ulid"); !errors.Is(err, calls.ErrBadRoomID) {
		t.Fatalf("bad id: %v", err)
	}
}

func TestIdentityMatchesClientParticipantID(t *testing.T) {
	u := ulid.New()
	want := hex.EncodeToString(u[:]) + ":3"
	if got := calls.Identity(auth.Principal{UserID: u, DeviceID: 3}); got != want {
		t.Fatalf("identity %q, want %q", got, want)
	}
}
