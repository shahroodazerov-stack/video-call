package relay

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/codec"
	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/ulid"
	"github.com/aether/backend/internal/wire"
)

const (
	drainPage         = 100
	maxSyncLimit      = 500
	maxCiphertext     = 192 << 10
	dedupeWindow      = 4096
	scheduleHorizon   = 24 * time.Hour
	maxAckIDsPerBatch = 1000
	// maxFanout bounds one Sender-Key fan-out: a full 1,024-member group (Phase 110).
	maxFanout = 1024
	// mailboxRetention is the mailbox default (migration 0001); a client-set expires_at may only shorten it.
	mailboxRetention = 30 * 24 * time.Hour
)

var (
	errSessionClosed  = errors.New("relay: session closed")
	errSessionRevoked = errors.New("relay: session revoked")
)

// revokeMarker tags the empty bus delivery that ends a device's session (account deletion). Routed messages always
// carry a frame, so an empty delivery with this id can only come from RevokeSessions.
var revokeMarker = ulid.ID{0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff}

// RevokeSessions ends the live sessions of user's devices on every replica: each session gets an UNAUTHORIZED
// error frame and is closed. Used after account deletion, when no new token or session can be opened any more.
func (r *Relay) RevokeSessions(ctx context.Context, user ulid.ID, devices []uint8) error {
	var first error
	for _, d := range devices {
		if err := r.cfg.Bus.Publish(ctx, user, d, Delivery{MessageID: revokeMarker}); err != nil && first == nil {
			first = err
		}
	}
	return first
}

// CallHandler processes CallSignal frames (Phase 012). It returns frames to send back to the caller.
type CallHandler func(ctx context.Context, from auth.Principal, sig *wire.CallSignal) ([]*wire.ServerFrame, error)

// Config wires a Relay.
type Config struct {
	Accounts store.AccountStore
	Mailbox  store.MailboxStore
	Bus      Bus
	Codec    *codec.Codec
	// Bundles serves PreKeyBundleRequest frames (consuming one-time keys).
	Bundles func(ctx context.Context, user ulid.ID, device uint8) (*wire.PreKeyBundle, error)
	Calls   CallHandler
	Logger  *slog.Logger
	Now     func() time.Time
}

// Relay routes frames between device sessions.
type Relay struct {
	cfg    Config
	ctx    context.Context
	cancel context.CancelFunc
	timers sync.WaitGroup
	online atomic.Int64
}

func New(cfg Config) *Relay {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.Logger == nil {
		cfg.Logger = slog.Default()
	}
	ctx, cancel := context.WithCancel(context.Background())
	return &Relay{cfg: cfg, ctx: ctx, cancel: cancel}
}

// SetCallHandler installs the CallSignal handler. Call it before serving sessions.
func (r *Relay) SetCallHandler(h CallHandler) { r.cfg.Calls = h }

// Close stops scheduled deliveries.
func (r *Relay) Close() {
	r.cancel()
	r.timers.Wait()
}

// Online is the number of live sessions on this replica.
func (r *Relay) Online() int64 { return r.online.Load() }

// errorFrame builds a ServerError reply.
func errorFrame(code wire.ServerError_Code, msg string, ref uint32) *wire.ServerFrame {
	return &wire.ServerFrame{Body: &wire.ServerFrame_Error{Error: &wire.ServerError{Code: code, Message: msg, RefSeq: ref}}}
}

type session struct {
	r      *Relay
	p      auth.Principal
	conn   Conn
	seq    atomic.Uint32
	wmu    sync.Mutex
	smu    sync.Mutex
	seen   map[ulid.ID]struct{}
	ring   []ulid.ID
	cursor atomic.Int64 // highest mailbox seq sent
	closed bool         // guarded by wmu; set once Serve returns so stray goroutines never touch the conn
}

// Serve runs one device session until the connection fails or ctx ends.
func (r *Relay) Serve(ctx context.Context, p auth.Principal, conn Conn) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	r.online.Add(1)
	defer r.online.Add(-1)
	s := &session{r: r, p: p, conn: conn, seen: make(map[ulid.ID]struct{}, dedupeWindow)}

	live, err := r.cfg.Bus.Subscribe(ctx, p.UserID, p.DeviceID)
	if err != nil {
		return fmt.Errorf("subscribe: %w", err)
	}
	errc := make(chan error, 3)
	go func() {
		// The initial catch-up drain ends the session only if it fails.
		if err := s.drain(ctx, 0, maxSyncLimit*1000, false); err != nil {
			errc <- err
		}
	}()
	go func() {
		for d := range live {
			if err := s.deliver(ctx, d); err != nil {
				errc <- err
				return
			}
		}
		errc <- ctx.Err()
	}()
	go func() { errc <- s.readLoop(ctx) }()
	err = <-errc
	cancel()
	s.wmu.Lock()
	s.closed = true
	s.wmu.Unlock()
	_ = conn.Close("session closed")
	if errors.Is(err, context.Canceled) || errors.Is(err, errSessionRevoked) {
		return nil
	}
	return err
}

// markSeen records a mailbox message id; it reports false if it was already sent on this connection.
func (s *session) markSeen(id ulid.ID) bool {
	if id.IsZero() {
		return true
	}
	s.smu.Lock()
	defer s.smu.Unlock()
	if _, dup := s.seen[id]; dup {
		return false
	}
	s.seen[id] = struct{}{}
	s.ring = append(s.ring, id)
	if len(s.ring) > dedupeWindow {
		delete(s.seen, s.ring[0])
		s.ring = s.ring[1:]
	}
	return true
}

// writeRaw sends a serialized ServerFrame (without seq), stamping this connection's next sequence number by
// appending field 1 (protobuf merges concatenated messages, last scalar wins).
func (s *session) writeRaw(ctx context.Context, frame []byte) error {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	if s.closed {
		return errSessionClosed
	}
	seq := s.seq.Add(1)
	b := protowire.AppendTag(append([]byte(nil), frame...), 1, protowire.VarintType)
	b = protowire.AppendVarint(b, uint64(seq))
	return s.conn.WriteFrame(ctx, s.r.cfg.Codec.Encode(b))
}

func (s *session) send(ctx context.Context, f *wire.ServerFrame) error {
	b, err := proto.Marshal(f)
	if err != nil {
		return err
	}
	return s.writeRaw(ctx, b)
}

func (s *session) deliver(ctx context.Context, d Delivery) error {
	if d.MessageID == revokeMarker && len(d.Frame) == 0 {
		_ = s.send(ctx, errorFrame(wire.ServerError_UNAUTHORIZED, "account deleted", 0))
		return errSessionRevoked
	}
	if !s.markSeen(d.MessageID) {
		return nil
	}
	return s.writeRaw(ctx, d.Frame)
}

// drain sends mailbox envelopes with seq > after, up to limit. With reply set it answers a SyncCursor.
func (s *session) drain(ctx context.Context, after int64, limit int, reply bool) error {
	sent := 0
	for sent < limit {
		page := min(drainPage, limit-sent)
		envs, err := s.r.cfg.Mailbox.Pending(ctx, s.p.UserID, s.p.DeviceID, after, s.r.cfg.Now(), page)
		if err != nil {
			return err
		}
		for _, e := range envs {
			if err := s.deliver(ctx, Delivery{MessageID: e.MessageID, Frame: e.Payload}); err != nil {
				return err
			}
			after = e.Seq
			if e.Seq > s.cursor.Load() {
				s.cursor.Store(e.Seq)
			}
		}
		sent += len(envs)
		if len(envs) < page {
			if reply {
				return s.send(ctx, &wire.ServerFrame{Body: &wire.ServerFrame_Sync{Sync: &wire.SyncCursor{
					StreamPos: strconv.FormatInt(after, 10), ServerTs: uint64(s.r.cfg.Now().UnixMilli())}}})
			}
			return nil
		}
	}
	if reply {
		return s.send(ctx, &wire.ServerFrame{Body: &wire.ServerFrame_Sync{Sync: &wire.SyncCursor{
			StreamPos: strconv.FormatInt(after, 10), HasMore: true, ServerTs: uint64(s.r.cfg.Now().UnixMilli())}}})
	}
	return nil
}

func (s *session) readLoop(ctx context.Context) error {
	for {
		raw, err := s.conn.ReadFrame(ctx)
		if err != nil {
			return err
		}
		payload, err := s.r.cfg.Codec.Decode(raw)
		if err != nil {
			if err := s.send(ctx, errorFrame(wire.ServerError_BAD_FRAME, "undecodable frame", 0)); err != nil {
				return err
			}
			continue
		}
		var cf wire.ClientFrame
		if err := proto.Unmarshal(payload, &cf); err != nil {
			if err := s.send(ctx, errorFrame(wire.ServerError_BAD_FRAME, "malformed ClientFrame", 0)); err != nil {
				return err
			}
			continue
		}
		replies, err := s.handle(ctx, &cf)
		if err != nil {
			s.r.cfg.Logger.Warn("relay frame failed", "err", err, "kind", fmt.Sprintf("%T", cf.Body))
			replies = []*wire.ServerFrame{errorFrame(wire.ServerError_INTERNAL, "internal error", cf.Seq)}
		}
		for i, f := range replies {
			if i == 0 && cf.Seq != 0 {
				f.AckSeq = append(f.AckSeq, cf.Seq)
			}
			if err := s.send(ctx, f); err != nil {
				return err
			}
		}
	}
}

func (s *session) handle(ctx context.Context, cf *wire.ClientFrame) ([]*wire.ServerFrame, error) {
	r := s.r
	switch b := cf.Body.(type) {
	case *wire.ClientFrame_Send:
		return r.handleSend(ctx, s.p, b.Send, cf.Seq)
	case *wire.ClientFrame_Ack:
		return r.handleAck(ctx, s.p, b.Ack, cf.Seq)
	case *wire.ClientFrame_Presence:
		return r.handlePresence(ctx, s.p, b.Presence, cf.Seq)
	case *wire.ClientFrame_Sync:
		after, _ := strconv.ParseInt(b.Sync.GetStreamPos(), 10, 64)
		limit := int(b.Sync.GetLimit())
		if limit <= 0 || limit > maxSyncLimit {
			limit = maxSyncLimit
		}
		if err := s.drain(ctx, after, limit, true); err != nil {
			return nil, err
		}
		return []*wire.ServerFrame{{}}, nil
	case *wire.ClientFrame_Ping:
		return []*wire.ServerFrame{{Body: &wire.ServerFrame_Pong{Pong: &wire.Pong{ClientTs: b.Ping.GetClientTs(), ServerTs: uint64(r.cfg.Now().UnixMilli())}}}}, nil
	case *wire.ClientFrame_PrekeyRequest:
		return r.handlePreKeys(ctx, b.PrekeyRequest, cf.Seq)
	case *wire.ClientFrame_Call:
		if r.cfg.Calls == nil {
			return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "call signalling is not enabled", cf.Seq)}, nil
		}
		frames, err := r.cfg.Calls(ctx, s.p, b.Call)
		var coded interface{ ServerErrorCode() wire.ServerError_Code }
		if errors.As(err, &coded) {
			return []*wire.ServerFrame{errorFrame(coded.ServerErrorCode(), err.Error(), cf.Seq)}, nil
		}
		if err != nil {
			return nil, err
		}
		if len(frames) == 0 {
			frames = []*wire.ServerFrame{{}}
		}
		return frames, nil
	default:
		return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "frame type not accepted by the relay", cf.Seq)}, nil
	}
}

// Route persists (unless ephemeral) and publishes a server frame to devices of user. msgID identifies the
// mailbox row; zero means ephemeral (live only). It returns (live, queued) device counts.
func (r *Relay) Route(ctx context.Context, user ulid.ID, devices []uint8, msgID ulid.ID, frame *wire.ServerFrame, deliverAt time.Time) (int, int, error) {
	return r.route(ctx, user, devices, msgID, frame, deliverAt, time.Time{})
}

// route is Route with an optional mailbox expiry (zero = the mailbox default).
func (r *Relay) route(ctx context.Context, user ulid.ID, devices []uint8, msgID ulid.ID, frame *wire.ServerFrame, deliverAt, expiresAt time.Time) (int, int, error) {
	payload, err := proto.Marshal(frame)
	if err != nil {
		return 0, 0, err
	}
	now := r.cfg.Now()
	queued := 0
	if !msgID.IsZero() {
		envs := make([]store.Envelope, 0, len(devices))
		for _, d := range devices {
			envs = append(envs, store.Envelope{
				UserID: user, DeviceID: d, MessageID: msgID, Payload: payload, ServerTS: now, DeliverAt: deliverAt, ExpiresAt: expiresAt,
			})
		}
		if err := r.cfg.Mailbox.Enqueue(ctx, envs); err != nil {
			return 0, 0, err
		}
		queued = len(envs)
	}
	publish := func(ctx context.Context) int {
		live := 0
		for _, d := range devices {
			if err := r.cfg.Bus.Publish(ctx, user, d, Delivery{MessageID: msgID, Frame: payload}); err != nil {
				r.cfg.Logger.Warn("bus publish failed", "err", err)
				continue
			}
			live++
		}
		return live
	}
	if !deliverAt.IsZero() && deliverAt.After(now) {
		if wait := deliverAt.Sub(now); wait <= scheduleHorizon {
			r.timers.Add(1)
			go func() {
				defer r.timers.Done()
				select {
				case <-time.After(wait):
					publish(r.ctx)
				case <-r.ctx.Done():
				}
			}()
		}
		return 0, queued, nil
	}
	return publish(ctx), queued, nil
}

func (r *Relay) devicesOf(ctx context.Context, user ulid.ID, only uint8, exclude *auth.Principal) ([]uint8, error) {
	devs, err := r.cfg.Accounts.ListDevices(ctx, user)
	if errors.Is(err, store.ErrNotFound) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var out []uint8
	for _, d := range devs {
		if only != 0 && d.DeviceID != only {
			continue
		}
		if exclude != nil && exclude.UserID == user && exclude.DeviceID == d.DeviceID {
			continue
		}
		out = append(out, d.DeviceID)
	}
	return out, nil
}

func (r *Relay) handleSend(ctx context.Context, p auth.Principal, m *wire.EncryptedMessage, seq uint32) ([]*wire.ServerFrame, error) {
	id, err := ulid.FromBytes(m.GetId())
	if err != nil {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "message id must be a 16-byte ULID", seq)}, nil
	}
	recipient, err := ulid.FromBytes(m.GetRecipient())
	if err != nil {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_UNKNOWN_RECIPIENT, "recipient must be a 16-byte user id", seq)}, nil
	}
	if len(m.GetCiphertext()) == 0 || len(m.GetCiphertext()) > maxCiphertext {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_PAYLOAD_TOO_LARGE, "ciphertext empty or too large", seq)}, nil
	}
	if len(m.GetFanoutRecipients()) > 0 {
		return r.handleFanout(ctx, p, m, id, recipient, seq)
	}
	now := r.cfg.Now()
	expiresAt, ok := expiryOf(m, now)
	if !ok {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "envelope already expired", seq)}, nil
	}
	out := proto.Clone(m).(*wire.EncryptedMessage)
	if out.Type == wire.EncryptedMessage_UNIDENTIFIED_SENDER {
		// Sealed sender: identity lives only inside the ciphertext.
		out.SenderUser, out.SenderDevice = nil, 0
	} else {
		out.SenderUser, out.SenderDevice = p.UserID.Bytes(), uint32(p.DeviceID)
	}
	out.ServerTs = uint64(now.UnixMilli())
	if m.GetRecipientDevice() > store.MaxDevices {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_UNKNOWN_RECIPIENT, "no such device", seq)}, nil
	}
	devices, err := r.devicesOf(ctx, recipient, uint8(m.GetRecipientDevice()), &p)
	if err != nil {
		return nil, err
	}
	if len(devices) == 0 {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_UNKNOWN_RECIPIENT, "recipient has no such devices", seq)}, nil
	}
	var deliverAt time.Time
	if m.GetDeliverAt() > 0 {
		deliverAt = time.UnixMilli(int64(m.GetDeliverAt()))
	}
	msgID := id
	if m.GetFlags()&uint32(wire.EncryptedMessage_EPHEMERAL) != 0 {
		msgID = ulid.ID{}
		deliverAt = time.Time{}
	}
	live, queued, err := r.route(ctx, recipient, devices, msgID, &wire.ServerFrame{Body: &wire.ServerFrame_Deliver{Deliver: out}}, deliverAt, expiresAt)
	if err != nil {
		return nil, err
	}
	return []*wire.ServerFrame{{Body: &wire.ServerFrame_Receipt{Receipt: &wire.ServerReceipt{
		MessageId: id.Bytes(), ServerTs: out.ServerTs, DeliveredDevices: uint32(live), QueuedDevices: uint32(queued),
	}}}}, nil
}

// handleFanout delivers one Sender-Key ciphertext to every device of every listed user (Phase 110): the client
// encrypts once and the relay copies the identical envelope into each recipient device's mailbox, so a group send
// costs O(1) uplink bytes and O(1) encryptions regardless of group size. The relay never learns more than it already
// does for pairwise sends: which accounts receive an opaque blob. Users without devices are skipped, not errors.
func (r *Relay) handleFanout(ctx context.Context, p auth.Principal, m *wire.EncryptedMessage, id, distribution ulid.ID, seq uint32) ([]*wire.ServerFrame, error) {
	if m.GetType() != wire.EncryptedMessage_SENDER_KEY {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "fan-out requires a SENDER_KEY envelope", seq)}, nil
	}
	packed := m.GetFanoutRecipients()
	if len(packed)%16 != 0 || len(packed)/16 > maxFanout {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "fanout_recipients must be at most 1024 16-byte ids", seq)}, nil
	}
	if m.GetRecipientDevice() != 0 || m.GetFlags()&uint32(wire.EncryptedMessage_EPHEMERAL) != 0 {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "fan-out envelopes address every device and are stored", seq)}, nil
	}
	now := r.cfg.Now()
	expiresAt, ok := expiryOf(m, now)
	if !ok {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "envelope already expired", seq)}, nil
	}
	out := proto.Clone(m).(*wire.EncryptedMessage)
	out.FanoutRecipients = nil
	out.Recipient = distribution.Bytes()
	out.SenderUser, out.SenderDevice = nil, 0
	if m.GetFlags()&uint32(wire.EncryptedMessage_SENDER_HIDDEN) == 0 {
		// SENDER_HIDDEN: the stored copies name no sender; receivers attribute it by the Sender-Key chain's signature.
		out.SenderUser, out.SenderDevice = p.UserID.Bytes(), uint32(p.DeviceID)
	}
	out.ServerTs = uint64(now.UnixMilli())
	var deliverAt time.Time
	if m.GetDeliverAt() > 0 {
		deliverAt = time.UnixMilli(int64(m.GetDeliverAt()))
	}
	frame := &wire.ServerFrame{Body: &wire.ServerFrame_Deliver{Deliver: out}}
	seen := make(map[ulid.ID]struct{}, len(packed)/16)
	live, queued := 0, 0
	for i := 0; i < len(packed); i += 16 {
		var user ulid.ID
		copy(user[:], packed[i:i+16])
		if _, dup := seen[user]; dup {
			continue
		}
		seen[user] = struct{}{}
		devices, err := r.devicesOf(ctx, user, 0, &p)
		if err != nil {
			return nil, err
		}
		if len(devices) == 0 {
			continue
		}
		l, q, err := r.route(ctx, user, devices, id, frame, deliverAt, expiresAt)
		if err != nil {
			return nil, err
		}
		live += l
		queued += q
	}
	if queued == 0 {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_UNKNOWN_RECIPIENT, "no fan-out recipient has a device", seq)}, nil
	}
	return []*wire.ServerFrame{{Body: &wire.ServerFrame_Receipt{Receipt: &wire.ServerReceipt{
		MessageId: id.Bytes(), ServerTs: out.ServerTs, DeliveredDevices: uint32(live), QueuedDevices: uint32(queued),
	}}}}, nil
}

// expiryOf validates EncryptedMessage.expires_at (Phase 161): zero keeps the mailbox default, a past expiry is
// refused (the content is already gone for every recipient), and a later one is capped at the mailbox retention.
func expiryOf(m *wire.EncryptedMessage, now time.Time) (time.Time, bool) {
	if m.GetExpiresAt() == 0 {
		return time.Time{}, true
	}
	at := time.UnixMilli(int64(m.GetExpiresAt()))
	if !at.After(now) {
		return time.Time{}, false
	}
	if limit := now.Add(mailboxRetention); at.After(limit) {
		at = limit
	}
	return at, true
}

func splitIDs(packed []byte) ([]ulid.ID, bool) {
	if len(packed)%16 != 0 || len(packed)/16 > maxAckIDsPerBatch {
		return nil, false
	}
	out := make([]ulid.ID, len(packed)/16)
	for i := range out {
		copy(out[i][:], packed[i*16:])
	}
	return out, true
}

func (r *Relay) handleAck(ctx context.Context, p auth.Principal, a *wire.AckBatch, seq uint32) ([]*wire.ServerFrame, error) {
	ids, ok := splitIDs(a.GetMessageIds())
	if !ok {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "message_ids must be concatenated 16-byte ids (max 1000)", seq)}, nil
	}
	if a.GetKind() == wire.AckBatch_SERVER_DELIVERY {
		if _, err := r.cfg.Mailbox.Ack(ctx, p.UserID, p.DeviceID, ids); err != nil {
			return nil, err
		}
		return []*wire.ServerFrame{{}}, nil
	}
	// End-to-end receipts go to the original sender's devices and to the reader's other devices.
	sender, err := ulid.FromBytes(a.GetSenderUser())
	if err != nil {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_BAD_FRAME, "receipt needs sender_user", seq)}, nil
	}
	receipt := &wire.AckBatch{Kind: a.GetKind(), MessageIds: a.GetMessageIds(), ChatId: a.GetChatId(), SenderUser: p.UserID.Bytes(), Ts: uint64(r.cfg.Now().UnixMilli()), SenderDevice: uint32(p.DeviceID)}
	frame := &wire.ServerFrame{Body: &wire.ServerFrame_Ack{Ack: receipt}}
	targets := []ulid.ID{sender}
	if sender != p.UserID {
		targets = append(targets, p.UserID)
	}
	for _, target := range targets {
		devices, err := r.devicesOf(ctx, target, 0, &p)
		if err != nil {
			return nil, err
		}
		if len(devices) == 0 {
			continue
		}
		if _, _, err := r.Route(ctx, target, devices, ulid.New(), frame, time.Time{}); err != nil {
			return nil, err
		}
	}
	return []*wire.ServerFrame{{}}, nil
}

// maxPresenceFanout bounds a group typing state's member list, as for message fan-out.
const maxPresenceFanout = 1024

func (r *Relay) handlePresence(ctx context.Context, p auth.Principal, u *wire.PresenceUpdate, seq uint32) ([]*wire.ServerFrame, error) {
	chat, err := ulid.FromBytes(u.GetChatId())
	if err != nil {
		// Without a conversation scope there is nobody to tell (the server keeps no contact graph).
		return []*wire.ServerFrame{{}}, nil
	}
	out := &wire.PresenceUpdate{UserId: p.UserID.Bytes(), State: u.GetState(), ChatId: u.GetChatId()}
	// The server clock replaces the client's, but only when the client shared a last-seen time (zero means hidden).
	if u.GetLastSeen() != 0 {
		out.LastSeen = uint64(r.cfg.Now().UnixMilli())
	}
	// A group names its members; otherwise the scope is the peer itself.
	users := []ulid.ID{chat}
	if list := u.GetFanoutRecipients(); len(list) > 0 {
		if len(list)%16 != 0 || len(list)/16 > maxPresenceFanout {
			return []*wire.ServerFrame{{}}, nil
		}
		users = users[:0]
		seen := make(map[ulid.ID]bool, len(list)/16)
		for i := 0; i < len(list); i += 16 {
			id, err := ulid.FromBytes(list[i : i+16])
			if err == nil && !seen[id] {
				seen[id] = true
				users = append(users, id)
			}
		}
	}
	for _, user := range users {
		devices, err := r.devicesOf(ctx, user, 0, &p)
		if err != nil {
			return nil, err
		}
		if _, _, err := r.Route(ctx, user, devices, ulid.ID{}, &wire.ServerFrame{Body: &wire.ServerFrame_Presence{Presence: out}}, time.Time{}); err != nil {
			return nil, err
		}
	}
	return []*wire.ServerFrame{{}}, nil
}

func (r *Relay) handlePreKeys(ctx context.Context, req *wire.PreKeyBundleRequest, seq uint32) ([]*wire.ServerFrame, error) {
	user, err := ulid.FromBytes(req.GetUserId())
	if err != nil || r.cfg.Bundles == nil {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_UNKNOWN_RECIPIENT, "bad user id", seq)}, nil
	}
	var devices []uint8
	if req.GetDeviceId() != 0 {
		devices = []uint8{uint8(req.GetDeviceId())}
	} else if devices, err = r.devicesOf(ctx, user, 0, nil); err != nil {
		return nil, err
	}
	var out []*wire.ServerFrame
	for _, d := range devices {
		b, err := r.cfg.Bundles(ctx, user, d)
		if errors.Is(err, store.ErrNotFound) {
			continue
		}
		if err != nil {
			return nil, err
		}
		out = append(out, &wire.ServerFrame{Body: &wire.ServerFrame_PrekeyBundle{PrekeyBundle: b}})
	}
	if len(out) == 0 {
		return []*wire.ServerFrame{errorFrame(wire.ServerError_PREKEYS_EXHAUSTED, "no bundles available", seq)}, nil
	}
	return out, nil
}

var _ auth.SessionRevoker = (*Relay)(nil)
