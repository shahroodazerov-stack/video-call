package relay_test

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"strconv"
	"sync"
	"testing"
	"time"

	"google.golang.org/protobuf/proto"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/codec"
	"github.com/aether/backend/internal/relay"
	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/store/memory"
	"github.com/aether/backend/internal/ulid"
	"github.com/aether/backend/internal/wire"
)

const wait = 3 * time.Second

func randBytes(n int) []byte {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return b
}

// pipeConn is an in-process relay.Conn.
type pipeConn struct {
	in, out chan []byte
	done    chan struct{}
	once    sync.Once
}

func newPipe() *pipeConn {
	return &pipeConn{in: make(chan []byte, 64), out: make(chan []byte, 1024), done: make(chan struct{})}
}

func (c *pipeConn) ReadFrame(ctx context.Context) ([]byte, error) {
	select {
	case b := <-c.in:
		return b, nil
	case <-c.done:
		return nil, errors.New("closed")
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (c *pipeConn) WriteFrame(_ context.Context, b []byte) error {
	select {
	case <-c.done:
		return errors.New("closed")
	case c.out <- append([]byte(nil), b...):
		return nil
	}
}

func (c *pipeConn) Close(string) error {
	c.once.Do(func() { close(c.done) })
	return nil
}

type env struct {
	t     *testing.T
	mem   *memory.Store
	codec *codec.Codec
	relay *relay.Relay
}

func newEnv(t *testing.T, bus relay.Bus) *env { return newEnvWith(t, memory.New(), bus) }

// newEnvSharing builds a second relay replica over the same storage.
func newEnvSharing(t *testing.T, other *env, bus relay.Bus) *env {
	return newEnvWith(t, other.mem, bus)
}

func newEnvWith(t *testing.T, m *memory.Store, bus relay.Bus) *env {
	t.Helper()
	c, err := codec.New()
	if err != nil {
		t.Fatal(err)
	}
	if bus == nil {
		bus = relay.NewMemoryBus()
	}
	r := relay.New(relay.Config{
		Accounts: m, Mailbox: m, Bus: bus, Codec: c,
		Bundles: func(_ context.Context, user ulid.ID, device uint8) (*wire.PreKeyBundle, error) {
			if device == 2 {
				return nil, store.ErrNotFound
			}
			return &wire.PreKeyBundle{UserId: user.Bytes(), DeviceId: uint32(device), RegistrationId: 7}, nil
		},
		Calls: func(_ context.Context, from auth.Principal, sig *wire.CallSignal) ([]*wire.ServerFrame, error) {
			return []*wire.ServerFrame{{Body: &wire.ServerFrame_Call{Call: &wire.CallSignal{CallId: sig.CallId, FromUser: from.UserID.Bytes()}}}}, nil
		},
	})
	t.Cleanup(r.Close)
	return &env{t: t, mem: m, codec: c, relay: r}
}

// user registers an account with n devices.
func (e *env) user(n int) ulid.ID {
	e.t.Helper()
	ctx := context.Background()
	u, err := e.mem.Register(ctx, store.Registration{
		User: store.User{ID: ulid.New(), PhoneHash: randBytes(32)}, IdentityKey: randBytes(32),
		Primary: store.Device{AuthKey: randBytes(32), RegistrationID: 1},
	})
	if err != nil {
		e.t.Fatal(err)
	}
	for i := 1; i < n; i++ {
		if _, err := e.mem.AddDevice(ctx, store.Device{UserID: u.ID, AuthKey: randBytes(32), RegistrationID: 2}); err != nil {
			e.t.Fatal(err)
		}
	}
	return u.ID
}

type client struct {
	t     *testing.T
	e     *env
	p     auth.Principal
	conn  *pipeConn
	seq   uint32
	stop  context.CancelFunc
	ended chan error
	// early holds frames (mailbox drain) that arrived before the connect handshake's pong.
	early     []*wire.ServerFrame
	closeOnce sync.Once
}

func (e *env) connect(user ulid.ID, device uint8) *client {
	e.t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	c := &client{t: e.t, e: e, p: auth.Principal{UserID: user, DeviceID: device}, conn: newPipe(), stop: cancel, ended: make(chan error, 1)}
	go func() { c.ended <- e.relay.Serve(ctx, c.p, c.conn) }()
	e.t.Cleanup(c.close)
	// Wait until the session is subscribed and the initial mailbox drain has run: a ping round trip
	// proves the read loop is up, which starts after Subscribe.
	c.send(&wire.ClientFrame{Body: &wire.ClientFrame_Ping{Ping: &wire.Ping{ClientTs: 1}}})
	for {
		f := c.recv(wait)
		if f == nil {
			e.t.Fatal("no pong after connect")
		}
		if f.GetPong() != nil {
			break
		}
		c.early = append(c.early, f)
	}
	return c
}

func (c *client) close() {
	c.closeOnce.Do(func() {
		c.stop()
		select {
		case <-c.ended:
		case <-time.After(wait):
			c.t.Error("session did not end")
		}
	})
}

func (c *client) send(f *wire.ClientFrame) uint32 {
	c.t.Helper()
	c.seq++
	f.Seq = c.seq
	b, err := proto.Marshal(f)
	if err != nil {
		c.t.Fatal(err)
	}
	c.conn.in <- c.e.codec.Encode(b)
	return c.seq
}

// next returns the next frame that is not a pong.
func (c *client) next() *wire.ServerFrame {
	c.t.Helper()
	if len(c.early) > 0 {
		f := c.early[0]
		c.early = c.early[1:]
		return f
	}
	for {
		f := c.recv(wait)
		if f == nil {
			c.t.Fatal("timed out waiting for a server frame")
		}
		if f.GetPong() == nil {
			return f
		}
	}
}

func (c *client) recv(d time.Duration) *wire.ServerFrame {
	c.t.Helper()
	select {
	case raw := <-c.conn.out:
		payload, err := c.e.codec.Decode(raw)
		if err != nil {
			c.t.Fatal(err)
		}
		var f wire.ServerFrame
		if err := proto.Unmarshal(payload, &f); err != nil {
			c.t.Fatal(err)
		}
		return &f
	case <-time.After(d):
		return nil
	}
}

// quiet asserts no non-pong frame arrives for d.
func (c *client) quiet(d time.Duration) {
	c.t.Helper()
	if len(c.early) > 0 {
		c.t.Fatalf("unexpected frame %v", c.early[0])
	}
	deadline := time.After(d)
	for {
		select {
		case <-deadline:
			return
		default:
		}
		if f := c.recv(20 * time.Millisecond); f != nil && f.GetPong() == nil {
			c.t.Fatalf("unexpected frame %v", f)
		}
	}
}

func message(to ulid.ID, device uint32, flags uint32) *wire.EncryptedMessage {
	return &wire.EncryptedMessage{
		Id: ulid.New().Bytes(), Recipient: to.Bytes(), RecipientDevice: device,
		Type: wire.EncryptedMessage_CIPHERTEXT, Ciphertext: randBytes(120), Flags: flags,
		SenderUser: randBytes(16), SenderDevice: 5, // forged; the relay must overwrite these
	}
}

func sendMsg(c *client, m *wire.EncryptedMessage) *wire.ServerReceipt {
	c.t.Helper()
	seq := c.send(&wire.ClientFrame{Body: &wire.ClientFrame_Send{Send: m}})
	f := c.next()
	if f.GetReceipt() == nil {
		c.t.Fatalf("want receipt, got %v", f)
	}
	if len(f.AckSeq) != 1 || f.AckSeq[0] != seq {
		c.t.Fatalf("ack_seq %v want [%d]", f.AckSeq, seq)
	}
	return f.GetReceipt()
}

func TestLiveFanOutToEveryRecipientDevice(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(2), e.user(3)
	a1 := e.connect(alice, 1)
	bobs := []*client{e.connect(bob, 1), e.connect(bob, 2), e.connect(bob, 3)}
	m := message(bob, 0, 0)
	r := sendMsg(a1, m)
	if !bytes.Equal(r.MessageId, m.Id) || r.DeliveredDevices != 3 || r.QueuedDevices != 3 || r.ServerTs == 0 {
		t.Fatalf("receipt %+v", r)
	}
	for _, b := range bobs {
		d := b.next().GetDeliver()
		if d == nil || !bytes.Equal(d.Id, m.Id) || !bytes.Equal(d.Ciphertext, m.Ciphertext) {
			t.Fatalf("deliver %v", d)
		}
		if !bytes.Equal(d.SenderUser, alice.Bytes()) || d.SenderDevice != 1 || d.ServerTs != r.ServerTs {
			t.Fatalf("sender not stamped by server: %x/%d", d.SenderUser, d.SenderDevice)
		}
	}
	// Specific device addressing.
	m2 := message(bob, 2, 0)
	if r := sendMsg(a1, m2); r.QueuedDevices != 1 {
		t.Fatalf("queued %d", r.QueuedDevices)
	}
	if d := bobs[1].next().GetDeliver(); !bytes.Equal(d.Id, m2.Id) {
		t.Fatal("device 2 missed its message")
	}
	bobs[0].quiet(100 * time.Millisecond)
	bobs[2].quiet(10 * time.Millisecond)
}

func TestSelfSyncSkipsSendingDevice(t *testing.T) {
	e := newEnv(t, nil)
	alice := e.user(2)
	a1, a2 := e.connect(alice, 1), e.connect(alice, 2)
	m := message(alice, 0, uint32(wire.EncryptedMessage_SELF_SYNC))
	if r := sendMsg(a1, m); r.QueuedDevices != 1 {
		t.Fatalf("self-sync fan-out to %d devices", r.QueuedDevices)
	}
	if d := a2.next().GetDeliver(); !bytes.Equal(d.Id, m.Id) {
		t.Fatal("linked device missed self-sync")
	}
	a1.quiet(100 * time.Millisecond)
}

func TestOfflineMailboxDrainAndAck(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(1)
	a := e.connect(alice, 1)
	var ids []ulid.ID
	for range 3 {
		m := message(bob, 0, 0)
		if r := sendMsg(a, m); r.DeliveredDevices != 1 || r.QueuedDevices != 1 {
			t.Fatalf("receipt %+v", r)
		}
		id, _ := ulid.FromBytes(m.Id)
		ids = append(ids, id)
	}
	b := e.connect(bob, 1)
	var got [][]byte
	for range 3 {
		got = append(got, b.next().GetDeliver().GetId())
	}
	for i := range ids {
		if !bytes.Equal(got[i], ids[i].Bytes()) {
			t.Fatalf("mailbox order %d", i)
		}
	}
	b.quiet(100 * time.Millisecond)
	b.send(&wire.ClientFrame{Body: &wire.ClientFrame_Ack{Ack: &wire.AckBatch{
		Kind: wire.AckBatch_SERVER_DELIVERY, MessageIds: append(ids[0].Bytes(), ids[1].Bytes()...)}}})
	if f := b.next(); len(f.AckSeq) != 1 || f.Body != nil {
		t.Fatalf("ack reply %v", f)
	}
	pending, err := e.mem.Pending(context.Background(), bob, 1, 0, time.Now(), 10)
	if err != nil || len(pending) != 1 || pending[0].MessageID != ids[2] {
		t.Fatalf("pending after ack: %v %v", pending, err)
	}
	b.close()
	b2 := e.connect(bob, 1)
	if d := b2.next().GetDeliver(); !bytes.Equal(d.Id, ids[2].Bytes()) {
		t.Fatal("unacked message not redelivered")
	}
	b2.quiet(100 * time.Millisecond)
}

func TestEphemeralIsNeverPersisted(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(1)
	a := e.connect(alice, 1)
	r := sendMsg(a, message(bob, 0, uint32(wire.EncryptedMessage_EPHEMERAL)))
	if r.QueuedDevices != 0 {
		t.Fatalf("ephemeral queued %d", r.QueuedDevices)
	}
	if p, _ := e.mem.Pending(context.Background(), bob, 1, 0, time.Now(), 10); len(p) != 0 {
		t.Fatal("ephemeral message hit the mailbox")
	}
}

func TestSealedSenderStripsIdentity(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(1)
	a, b := e.connect(alice, 1), e.connect(bob, 1)
	m := message(bob, 0, 0)
	m.Type = wire.EncryptedMessage_UNIDENTIFIED_SENDER
	sendMsg(a, m)
	d := b.next().GetDeliver()
	if d.SenderUser != nil || d.SenderDevice != 0 {
		t.Fatalf("sealed sender leaked %x/%d", d.SenderUser, d.SenderDevice)
	}
}

func TestScheduledDeliveryWaitsForDeliverAt(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(1)
	a, b := e.connect(alice, 1), e.connect(bob, 1)
	m := message(bob, 0, 0)
	m.DeliverAt = uint64(time.Now().Add(400 * time.Millisecond).UnixMilli())
	if r := sendMsg(a, m); r.DeliveredDevices != 0 || r.QueuedDevices != 1 {
		t.Fatalf("receipt %+v", r)
	}
	b.quiet(200 * time.Millisecond)
	if p, _ := e.mem.Pending(context.Background(), bob, 1, 0, time.Now(), 10); len(p) != 0 {
		t.Fatal("scheduled message visible before deliver_at")
	}
	if d := b.next().GetDeliver(); !bytes.Equal(d.Id, m.Id) {
		t.Fatal("scheduled message not delivered")
	}
}

func TestReceiptsRouteToSenderAndReaderDevices(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(2)
	a := e.connect(alice, 1)
	b1, b2 := e.connect(bob, 1), e.connect(bob, 2)
	m := message(bob, 1, 0)
	sendMsg(a, m)
	b1.next()
	b1.send(&wire.ClientFrame{Body: &wire.ClientFrame_Ack{Ack: &wire.AckBatch{
		Kind: wire.AckBatch_READ, MessageIds: m.Id, SenderUser: alice.Bytes(), ChatId: alice.Bytes()}}})
	b1.next() // ack_seq
	for _, c := range []*client{a, b2} {
		ack := c.next().GetAck()
		if ack == nil || ack.Kind != wire.AckBatch_READ || !bytes.Equal(ack.MessageIds, m.Id) || !bytes.Equal(ack.SenderUser, bob.Bytes()) || ack.SenderDevice != 1 {
			t.Fatalf("receipt %v", ack)
		}
	}
	b1.quiet(100 * time.Millisecond)
	// Malformed id batches are rejected.
	b1.send(&wire.ClientFrame{Body: &wire.ClientFrame_Ack{Ack: &wire.AckBatch{Kind: wire.AckBatch_READ, MessageIds: []byte{1, 2, 3}}}})
	if f := b1.next(); f.GetError().GetCode() != wire.ServerError_BAD_FRAME {
		t.Fatalf("want BAD_FRAME, got %v", f)
	}
}

func TestTypingIsLiveOnly(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(1)
	a, b := e.connect(alice, 1), e.connect(bob, 1)
	a.send(&wire.ClientFrame{Body: &wire.ClientFrame_Presence{Presence: &wire.PresenceUpdate{
		State: wire.PresenceUpdate_TYPING, ChatId: bob.Bytes(), UserId: randBytes(16)}}})
	p := b.next().GetPresence()
	if p.GetState() != wire.PresenceUpdate_TYPING || !bytes.Equal(p.UserId, alice.Bytes()) {
		t.Fatalf("presence %v", p)
	}
	if pend, _ := e.mem.Pending(context.Background(), bob, 1, 0, time.Now(), 10); len(pend) != 0 {
		t.Fatal("typing persisted")
	}
}

func TestSyncCursorPages(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(1)
	a := e.connect(alice, 1)
	for range 5 {
		sendMsg(a, message(bob, 0, 0))
	}
	ctx := context.Background()
	pend, _ := e.mem.Pending(ctx, bob, 1, 0, time.Now(), 10)
	if len(pend) != 5 {
		t.Fatalf("pending %d", len(pend))
	}
	// Explicit catch-up from the second entry, two at a time (a fresh session also drains everything first).
	b := e.connect(bob, 1)
	for range 5 {
		b.next()
	}
	b.send(&wire.ClientFrame{Body: &wire.ClientFrame_Sync{Sync: &wire.SyncCursor{StreamPos: strconv.FormatInt(pend[1].Seq, 10), Limit: 2}}})
	// Re-sent ids were already delivered on this connection, so only the cursor comes back.
	sc := b.next().GetSync()
	if sc == nil || !sc.HasMore || sc.StreamPos != strconv.FormatInt(pend[3].Seq, 10) {
		t.Fatalf("cursor %v", sc)
	}
	b.next() // ack_seq frame
	b.send(&wire.ClientFrame{Body: &wire.ClientFrame_Sync{Sync: &wire.SyncCursor{StreamPos: sc.StreamPos, Limit: 2}}})
	sc = b.next().GetSync()
	if sc.HasMore || sc.StreamPos != strconv.FormatInt(pend[4].Seq, 10) {
		t.Fatalf("final cursor %v", sc)
	}
	// A new connection re-syncing from a cursor receives exactly the later envelopes.
	b.close()
	b2 := e.connect(bob, 1)
	for range 5 {
		b2.next()
	}
	b2.quiet(50 * time.Millisecond)
}

func TestControlFramesAndErrors(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(2)
	a := e.connect(alice, 1)

	a.send(&wire.ClientFrame{Body: &wire.ClientFrame_Ping{Ping: &wire.Ping{ClientTs: 99}}})
	var pong *wire.Pong
	for pong == nil || pong.ClientTs != 99 {
		f := a.recv(wait)
		if f == nil {
			t.Fatal("no pong")
		}
		pong = f.GetPong()
	}

	unknown := message(ulid.New(), 0, 0)
	a.send(&wire.ClientFrame{Body: &wire.ClientFrame_Send{Send: unknown}})
	if a.next().GetError().GetCode() != wire.ServerError_UNKNOWN_RECIPIENT {
		t.Fatal("unknown recipient accepted")
	}
	big := message(bob, 0, 0)
	big.Ciphertext = make([]byte, 200<<10)
	a.send(&wire.ClientFrame{Body: &wire.ClientFrame_Send{Send: big}})
	if a.next().GetError().GetCode() != wire.ServerError_PAYLOAD_TOO_LARGE {
		t.Fatal("oversized ciphertext accepted")
	}
	a.conn.in <- []byte{0x7f, 1, 2, 3}
	if a.next().GetError().GetCode() != wire.ServerError_BAD_FRAME {
		t.Fatal("garbage accepted")
	}
	a.conn.in <- e.codec.Encode([]byte{0xff, 0xff, 0xff})
	if a.next().GetError().GetCode() != wire.ServerError_BAD_FRAME {
		t.Fatal("malformed protobuf accepted")
	}
	a.send(&wire.ClientFrame{Body: &wire.ClientFrame_Story{Story: &wire.StoryFrame{}}})
	if a.next().GetError().GetCode() != wire.ServerError_BAD_FRAME {
		t.Fatal("unsupported frame accepted")
	}

	a.send(&wire.ClientFrame{Body: &wire.ClientFrame_PrekeyRequest{PrekeyRequest: &wire.PreKeyBundleRequest{UserId: bob.Bytes()}}})
	f := a.next()
	if f.GetPrekeyBundle().GetDeviceId() != 1 || len(f.AckSeq) != 1 {
		t.Fatalf("bundle %v", f)
	}
	a.quiet(50 * time.Millisecond) // device 2 has no bundle and is skipped

	a.send(&wire.ClientFrame{Body: &wire.ClientFrame_Call{Call: &wire.CallSignal{CallId: []byte("c1")}}})
	if call := a.next().GetCall(); string(call.GetCallId()) != "c1" || !bytes.Equal(call.FromUser, alice.Bytes()) {
		t.Fatalf("call handler not invoked: %v", call)
	}
}

func TestServerSequenceIsMonotonic(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(1)
	a, b := e.connect(alice, 1), e.connect(bob, 1)
	for range 20 {
		a.send(&wire.ClientFrame{Body: &wire.ClientFrame_Send{Send: message(bob, 0, 0)}})
	}
	var last uint32
	for range 20 {
		f := b.next()
		if f.Seq <= last {
			t.Fatalf("seq %d after %d", f.Seq, last)
		}
		last = f.Seq
	}
	if e.relay.Online() != 2 {
		t.Fatalf("online %d", e.relay.Online())
	}
}

// TestSenderKeyFanOutCopiesOneCiphertextToEveryMemberDevice covers Phase 110 (gap G4): one SENDER_KEY envelope with
// a recipient list reaches every device of every listed user (and the sender's other devices) with the identical
// ciphertext, the list is stripped from delivered copies and offline members get it from their mailbox.
func TestSenderKeyFanOutCopiesOneCiphertextToEveryMemberDevice(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob, carol, ghost := e.user(2), e.user(2), e.user(1), ulid.New()
	group := ulid.New()
	a1, a2 := e.connect(alice, 1), e.connect(alice, 2)
	b1, b2 := e.connect(bob, 1), e.connect(bob, 2)
	packed := append(append(append(append([]byte{}, bob.Bytes()...), carol.Bytes()...), alice.Bytes()...), ghost.Bytes()...)
	packed = append(packed, bob.Bytes()...) // duplicates are delivered once
	m := &wire.EncryptedMessage{
		Id: ulid.New().Bytes(), Recipient: group.Bytes(), Type: wire.EncryptedMessage_SENDER_KEY,
		Ciphertext: randBytes(300), GroupId: group.Bytes(), GroupEpoch: 3, FanoutRecipients: packed,
	}
	r := sendMsg(a1, m)
	// bob ×2 + carol ×1 + alice's second device; never the sending device, never the unknown account.
	if r.QueuedDevices != 4 || r.DeliveredDevices != 4 {
		t.Fatalf("receipt %+v", r)
	}
	for _, c := range []*client{b1, b2, a2} {
		d := c.next().GetDeliver()
		if d == nil || !bytes.Equal(d.Ciphertext, m.Ciphertext) || !bytes.Equal(d.Id, m.Id) {
			t.Fatalf("deliver %v", d)
		}
		if len(d.FanoutRecipients) != 0 || !bytes.Equal(d.Recipient, group.Bytes()) || !bytes.Equal(d.GroupId, group.Bytes()) {
			t.Fatalf("fan-out copy leaks the member list or loses the group: %v", d)
		}
		if !bytes.Equal(d.SenderUser, alice.Bytes()) || d.SenderDevice != 1 || d.Type != wire.EncryptedMessage_SENDER_KEY {
			t.Fatalf("sender not stamped: %v", d)
		}
	}
	a1.quiet(50 * time.Millisecond)
	// Carol was offline: the copy waits in her mailbox.
	c1 := e.connect(carol, 1)
	if d := c1.next().GetDeliver(); d == nil || !bytes.Equal(d.Ciphertext, m.Ciphertext) {
		t.Fatalf("offline member missed the fan-out: %v", d)
	}
	// A retry of the same id is deduplicated (mailbox key and per-connection window): nobody sees it twice.
	sendMsg(a1, m)
	b1.quiet(50 * time.Millisecond)
	c1.quiet(10 * time.Millisecond)
}

// Rework 030: a SENDER_HIDDEN fan-out is stored and delivered without the sender's identity.
func TestSenderHiddenFanOutIsNotStamped(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(2), e.user(1)
	group := ulid.New()
	a1, a2, b1 := e.connect(alice, 1), e.connect(alice, 2), e.connect(bob, 1)
	m := &wire.EncryptedMessage{
		Id: ulid.New().Bytes(), Recipient: group.Bytes(), Type: wire.EncryptedMessage_SENDER_KEY, Ciphertext: randBytes(64),
		GroupId: group.Bytes(), Flags: uint32(wire.EncryptedMessage_SENDER_HIDDEN),
		FanoutRecipients: append(append([]byte{}, alice.Bytes()...), bob.Bytes()...),
	}
	if r := sendMsg(a1, m); r.DeliveredDevices != 2 {
		t.Fatalf("receipt %+v", r)
	}
	for _, c := range []*client{a2, b1} {
		d := c.next().GetDeliver()
		if d == nil || len(d.SenderUser) != 0 || d.SenderDevice != 0 || d.ServerTs == 0 {
			t.Fatalf("hidden sender stamped: %v", d)
		}
	}
	a1.quiet(20 * time.Millisecond)
}

// Phase 161: a story is one Sender-Key fan-out whose expires_at bounds its mailbox lifetime on the server.
func TestStoryFanOutExpiresFromTheMailbox(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob, carol := e.user(1), e.user(1), e.user(1)
	audience := ulid.New()
	a1, b1 := e.connect(alice, 1), e.connect(bob, 1)
	now := time.Now()
	m := &wire.EncryptedMessage{
		Id: ulid.New().Bytes(), Recipient: audience.Bytes(), Type: wire.EncryptedMessage_SENDER_KEY,
		Ciphertext: randBytes(200), GroupId: audience.Bytes(), FanoutRecipients: append(append([]byte{}, bob.Bytes()...), carol.Bytes()...),
		ExpiresAt: uint64(now.Add(24 * time.Hour).UnixMilli()),
	}
	if r := sendMsg(a1, m); r.DeliveredDevices != 2 || r.QueuedDevices != 2 {
		t.Fatalf("receipt %+v", r)
	}
	if d := b1.next().GetDeliver(); d == nil || d.ExpiresAt != m.ExpiresAt {
		t.Fatalf("live copy lost its expiry: %v", d)
	}
	ctx := context.Background()
	if live, _ := e.mem.Pending(ctx, carol, 1, 0, now.Add(23*time.Hour), 10); len(live) != 1 {
		t.Fatalf("offline viewer's story missing before expiry: %d", len(live))
	}
	if gone, _ := e.mem.Pending(ctx, carol, 1, 0, now.Add(25*time.Hour), 10); len(gone) != 0 {
		t.Fatal("expired story still in the mailbox")
	}
	// A story whose lifetime already ended is refused; a far-future expiry is capped at the mailbox retention.
	expired := proto.Clone(m).(*wire.EncryptedMessage)
	expired.Id, expired.ExpiresAt = ulid.New().Bytes(), uint64(now.Add(-time.Minute).UnixMilli())
	a1.send(&wire.ClientFrame{Body: &wire.ClientFrame_Send{Send: expired}})
	if f := a1.next(); f.GetError().GetCode() != wire.ServerError_BAD_FRAME {
		t.Fatalf("expired story accepted: %v", f)
	}
	far := proto.Clone(m).(*wire.EncryptedMessage)
	far.Id, far.FanoutRecipients, far.ExpiresAt = ulid.New().Bytes(), carol.Bytes(), uint64(now.Add(90*24*time.Hour).UnixMilli())
	sendMsg(a1, far)
	b1.quiet(20 * time.Millisecond)
	if kept, _ := e.mem.Pending(ctx, carol, 1, 0, now.Add(31*24*time.Hour), 10); len(kept) != 0 {
		t.Fatal("client expiry outlived the mailbox retention")
	}
}

func TestSenderKeyFanOutValidation(t *testing.T) {
	e := newEnv(t, nil)
	alice, bob := e.user(1), e.user(1)
	a := e.connect(alice, 1)
	cases := map[string]*wire.EncryptedMessage{
		"pairwise type": {Type: wire.EncryptedMessage_CIPHERTEXT, FanoutRecipients: bob.Bytes()},
		"ragged list":   {Type: wire.EncryptedMessage_SENDER_KEY, FanoutRecipients: bob.Bytes()[:7]},
		"too many":      {Type: wire.EncryptedMessage_SENDER_KEY, FanoutRecipients: make([]byte, 16*1025)},
		"one device":    {Type: wire.EncryptedMessage_SENDER_KEY, FanoutRecipients: bob.Bytes(), RecipientDevice: 1},
	}
	for name, m := range cases {
		m.Id, m.Recipient, m.Ciphertext = ulid.New().Bytes(), ulid.New().Bytes(), randBytes(10)
		a.send(&wire.ClientFrame{Body: &wire.ClientFrame_Send{Send: m}})
		if f := a.next(); f.GetError().GetCode() != wire.ServerError_BAD_FRAME {
			t.Fatalf("%s: want BAD_FRAME, got %v", name, f)
		}
	}
	nobody := &wire.EncryptedMessage{Id: ulid.New().Bytes(), Recipient: ulid.New().Bytes(), Ciphertext: randBytes(10),
		Type: wire.EncryptedMessage_SENDER_KEY, FanoutRecipients: ulid.New().Bytes()}
	a.send(&wire.ClientFrame{Body: &wire.ClientFrame_Send{Send: nobody}})
	if f := a.next(); f.GetError().GetCode() != wire.ServerError_UNKNOWN_RECIPIENT {
		t.Fatalf("want UNKNOWN_RECIPIENT, got %v", f)
	}
}

// Account deletion ends every live session of the account, on whichever replica holds it, and leaves other
// accounts' sessions alone.
func TestRevokeSessionsEndsTheAccountsSessionsOnEveryReplica(t *testing.T) {
	bus := relay.NewMemoryBus()
	a := newEnv(t, bus)
	b := newEnvSharing(t, a, bus)
	victim, other := a.user(2), a.user(1)
	primary := a.connect(victim, 1)
	companion := b.connect(victim, 2)
	bystander := a.connect(other, 1)

	if err := a.relay.RevokeSessions(context.Background(), victim, []uint8{1, 2}); err != nil {
		t.Fatal(err)
	}
	for _, c := range []*client{primary, companion} {
		f := c.next()
		if f.GetError().GetCode() != wire.ServerError_UNAUTHORIZED {
			t.Fatalf("revoked session got %v", f)
		}
		select {
		case err := <-c.ended:
			if err != nil {
				t.Fatalf("revoked session ended with %v", err)
			}
			c.closeOnce.Do(func() {})
		case <-time.After(wait):
			t.Fatal("revoked session still running")
		}
	}
	bystander.quiet(100 * time.Millisecond)
	bystander.send(&wire.ClientFrame{Body: &wire.ClientFrame_Ping{Ping: &wire.Ping{ClientTs: 2}}})
	if f := bystander.recv(wait); f.GetPong() == nil {
		t.Fatalf("bystander session not alive: %v", f)
	}
}
