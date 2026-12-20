package calls

import (
	"context"
	"errors"
	"time"

	"google.golang.org/protobuf/proto"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/ulid"
	"github.com/aether/backend/internal/wire"
)

// MaxCallIDLen bounds client-chosen call ids.
const MaxCallIDLen = 64

// signalError carries the ServerError code the relay reports to the sending device.
type signalError struct {
	code wire.ServerError_Code
	msg  string
}

func (e *signalError) Error() string                          { return e.msg }
func (e *signalError) ServerErrorCode() wire.ServerError_Code { return e.code }

var (
	ErrBadSignal       error = &signalError{wire.ServerError_BAD_FRAME, "calls: malformed call signal"}
	ErrUnknownCallee   error = &signalError{wire.ServerError_UNKNOWN_RECIPIENT, "calls: unknown callee or device"}
	ErrTURNUnavailable error = &signalError{wire.ServerError_INTERNAL, "calls: TURN is not configured"}
)

// Router delivers server frames to a user's devices (implemented by relay.Relay). A zero msgID is live-only.
type Router interface {
	Route(ctx context.Context, user ulid.ID, devices []uint8, msgID ulid.ID, frame *wire.ServerFrame, deliverAt time.Time) (int, int, error)
}

// Signaler routes 1:1 call signalling between devices.
//
//   - offer / ringing / ice / ice_restart / answer are live-only: a stale offer must never ring later.
//   - an offer with to_device = 0 rings every callee device; the other payloads must name a device.
//   - an answer also tells the callee's other devices to stop ringing (hangup ANSWERED_ELSEWHERE).
//   - hangup is also queued in the mailbox so offline devices can record a missed call.
//   - turn_request is answered directly with fresh TURN credentials.
type Signaler struct {
	Accounts store.AccountStore
	Router   Router
	TURN     *TURN
}

func (s *Signaler) devices(ctx context.Context, user ulid.ID) ([]uint8, error) {
	ds, err := s.Accounts.ListDevices(ctx, user)
	if errors.Is(err, store.ErrNotFound) {
		return nil, ErrUnknownCallee
	}
	if err != nil {
		return nil, err
	}
	out := make([]uint8, 0, len(ds))
	for _, d := range ds {
		out = append(out, d.DeviceID)
	}
	return out, nil
}

func call(sig *wire.CallSignal) *wire.ServerFrame {
	return &wire.ServerFrame{Body: &wire.ServerFrame_Call{Call: sig}}
}

// Handle processes one CallSignal from an authenticated device and returns frames for that device.
func (s *Signaler) Handle(ctx context.Context, from auth.Principal, sig *wire.CallSignal) ([]*wire.ServerFrame, error) {
	if l := len(sig.GetCallId()); l == 0 || l > MaxCallIDLen {
		return nil, ErrBadSignal
	}
	if _, ok := sig.Payload.(*wire.CallSignal_TurnRequest); ok {
		if !s.TURN.Enabled() {
			return nil, ErrTURNUnavailable
		}
		return []*wire.ServerFrame{call(&wire.CallSignal{
			CallId:  sig.CallId,
			Payload: &wire.CallSignal_TurnCredentials{TurnCredentials: s.TURN.Credentials(from.UserID)},
		})}, nil
	}
	callee, err := ulid.FromBytes(sig.GetToUser())
	if err != nil {
		return nil, ErrBadSignal
	}
	all, err := s.devices(ctx, callee)
	if err != nil {
		return nil, err
	}
	var targets []uint8
	if dev := sig.GetToDevice(); dev == 0 {
		switch sig.Payload.(type) {
		case *wire.CallSignal_Offer, *wire.CallSignal_Hangup:
			targets = all
		default:
			return nil, ErrBadSignal
		}
	} else {
		for _, d := range all {
			if uint32(d) == dev {
				targets = []uint8{d}
			}
		}
	}
	// Never echo to the sending device (a user calling their own other device is allowed).
	targets = without(targets, callee, from)
	if len(targets) == 0 {
		return nil, ErrUnknownCallee
	}

	out := proto.Clone(sig).(*wire.CallSignal)
	out.FromUser, out.FromDevice = from.UserID.Bytes(), uint32(from.DeviceID)
	msgID := ulid.ID{}
	switch p := sig.Payload.(type) {
	case *wire.CallSignal_Offer:
		if p.Offer.GetSdp() == "" && len(p.Offer.GetSealed()) == 0 {
			return nil, ErrBadSignal
		}
	case *wire.CallSignal_Answer:
		if p.Answer.GetSdp() == "" && len(p.Answer.GetSealed()) == 0 {
			return nil, ErrBadSignal
		}
	case *wire.CallSignal_IceRestart:
		if p.IceRestart.GetSdp() == "" && len(p.IceRestart.GetSealed()) == 0 {
			return nil, ErrBadSignal
		}
	case *wire.CallSignal_Ice:
		if len(p.Ice.GetCandidates()) == 0 && len(p.Ice.GetSealed()) == 0 {
			return nil, ErrBadSignal
		}
	case *wire.CallSignal_Ringing:
	case *wire.CallSignal_Hangup:
		msgID = ulid.New()
	default:
		// turn_credentials (server → client only) and empty payloads.
		return nil, ErrBadSignal
	}
	if _, _, err := s.Router.Route(ctx, callee, targets, msgID, call(out), time.Time{}); err != nil {
		return nil, err
	}
	if _, ok := sig.Payload.(*wire.CallSignal_Answer); ok {
		// Stop the answering user's other devices from ringing.
		mine, err := s.devices(ctx, from.UserID)
		if err != nil {
			return nil, err
		}
		others := without(mine, from.UserID, from)
		if len(others) > 0 {
			stop := &wire.CallSignal{
				CallId: sig.CallId, FromUser: from.UserID.Bytes(), FromDevice: uint32(from.DeviceID),
				ToUser: from.UserID.Bytes(),
				Payload: &wire.CallSignal_Hangup{Hangup: &wire.CallSignal_HangupDetail{
					Reason: wire.CallSignal_HangupDetail_ANSWERED_ELSEWHERE}},
			}
			if _, _, err := s.Router.Route(ctx, from.UserID, others, ulid.ID{}, call(stop), time.Time{}); err != nil {
				return nil, err
			}
		}
	}
	return []*wire.ServerFrame{{}}, nil
}

func without(devices []uint8, owner ulid.ID, p auth.Principal) []uint8 {
	if owner != p.UserID {
		return devices
	}
	out := devices[:0:0]
	for _, d := range devices {
		if d != p.DeviceID {
			out = append(out, d)
		}
	}
	return out
}
