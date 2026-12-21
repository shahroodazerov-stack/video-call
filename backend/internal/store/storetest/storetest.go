// Package storetest is a conformance suite every store implementation must pass.
package storetest

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/ulid"
)

func randBytes(n int) []byte {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return b
}

func register(t *testing.T, s store.AccountStore) store.User {
	t.Helper()
	u, err := s.Register(context.Background(), store.Registration{
		User:        store.User{ID: ulid.New(), PhoneHash: randBytes(32)},
		IdentityKey: randBytes(32),
		Primary:     store.Device{AuthKey: randBytes(32), RegistrationID: 4242},
	})
	if err != nil {
		t.Fatal(err)
	}
	return u
}

// Accounts exercises store.AccountStore.
func Accounts(t *testing.T, s store.AccountStore) {
	ctx := context.Background()
	now := time.Now()

	t.Run("verification lifecycle", func(t *testing.T) {
		v := store.VerificationSession{
			ID: ulid.New(), PhoneHash: randBytes(32), CodeHash: randBytes(32), ExpiresAt: now.Add(time.Minute),
			DiscoveryBucket: 4242, DiscoveryTag: randBytes(32),
		}
		if err := s.CreateVerification(ctx, v); err != nil {
			t.Fatal(err)
		}
		got, err := s.GetVerification(ctx, v.ID)
		if err != nil || !bytes.Equal(got.CodeHash, v.CodeHash) {
			t.Fatalf("get: %v", err)
		}
		if got.DiscoveryBucket != 4242 || !bytes.Equal(got.DiscoveryTag, v.DiscoveryTag) {
			t.Fatalf("discovery entry not kept: %d", got.DiscoveryBucket)
		}
		for want := 1; want <= 3; want++ {
			if n, err := s.BumpVerificationAttempts(ctx, v.ID); err != nil || n != want {
				t.Fatalf("attempts %d %v", n, err)
			}
		}
		_ = s.DeleteVerification(ctx, v.ID)
		if _, err := s.GetVerification(ctx, v.ID); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("deleted session still present: %v", err)
		}
	})

	t.Run("challenges are single use and expire", func(t *testing.T) {
		u := register(t, s)
		c := store.Challenge{Nonce: randBytes(32), Purpose: store.PurposeDevice, UserID: u.ID, DeviceID: 1, ExpiresAt: now.Add(time.Minute)}
		if err := s.PutChallenge(ctx, c); err != nil {
			t.Fatal(err)
		}
		got, err := s.TakeChallenge(ctx, c.Nonce, now)
		if err != nil || got.UserID != u.ID || got.DeviceID != 1 || got.Purpose != store.PurposeDevice {
			t.Fatalf("take: %+v %v", got, err)
		}
		if _, err := s.TakeChallenge(ctx, c.Nonce, now); !errors.Is(err, store.ErrNotFound) {
			t.Fatal("challenge reused")
		}
		old := store.Challenge{Nonce: randBytes(32), Purpose: store.PurposePasskey, ExpiresAt: now.Add(-time.Second)}
		_ = s.PutChallenge(ctx, old)
		if _, err := s.TakeChallenge(ctx, old.Nonce, now); !errors.Is(err, store.ErrNotFound) {
			t.Fatal("expired challenge accepted")
		}
	})

	t.Run("register and re-register", func(t *testing.T) {
		phone := randBytes(32)
		first, err := s.Register(ctx, store.Registration{User: store.User{ID: ulid.New(), PhoneHash: phone}, IdentityKey: randBytes(32),
			Primary: store.Device{AuthKey: randBytes(32), RegistrationID: 1}})
		if err != nil {
			t.Fatal(err)
		}
		if _, err := s.AddDevice(ctx, store.Device{UserID: first.ID, AuthKey: randBytes(32), RegistrationID: 2}); err != nil {
			t.Fatal(err)
		}
		newIdentity := randBytes(32)
		again, err := s.Register(ctx, store.Registration{User: store.User{ID: ulid.New(), PhoneHash: phone}, IdentityKey: newIdentity,
			Primary: store.Device{AuthKey: randBytes(32), RegistrationID: 3}})
		if err != nil {
			t.Fatal(err)
		}
		if again.ID != first.ID {
			t.Fatal("re-registration changed the user id")
		}
		devs, _ := s.ListDevices(ctx, first.ID)
		if len(devs) != 1 || devs[0].DeviceID != 1 || devs[0].RegistrationID != 3 {
			t.Fatalf("devices after re-registration: %+v", devs)
		}
		if k, _ := s.IdentityKey(ctx, first.ID); !bytes.Equal(k, newIdentity) {
			t.Fatal("identity key not replaced")
		}
		if u, err := s.UserByPhoneHash(ctx, phone); err != nil || u.ID != first.ID {
			t.Fatal("lookup by phone")
		}
	})

	t.Run("passkey accounts", func(t *testing.T) {
		cred := randBytes(24)
		u, err := s.Register(ctx, store.Registration{User: store.User{ID: ulid.New(), PasskeyCredentialID: cred, PasskeyPublicKey: randBytes(91)},
			IdentityKey: randBytes(32), Primary: store.Device{AuthKey: randBytes(32), RegistrationID: 9}})
		if err != nil {
			t.Fatal(err)
		}
		if err := s.UpdatePasskeySignCount(ctx, u.ID, 7); err != nil {
			t.Fatal(err)
		}
		got, err := s.UserByPasskey(ctx, cred)
		if err != nil || got.ID != u.ID || got.PasskeySignCount != 7 {
			t.Fatalf("%+v %v", got, err)
		}
		if _, err := s.Register(ctx, store.Registration{User: store.User{ID: ulid.New()}, IdentityKey: randBytes(32),
			Primary: store.Device{AuthKey: randBytes(32), RegistrationID: 1}}); err == nil {
			t.Fatal("account without phone or passkey accepted")
		}
	})

	t.Run("companion device limit and removal", func(t *testing.T) {
		u := register(t, s)
		var wg sync.WaitGroup
		results := make(chan error, 8)
		for range 8 {
			wg.Add(1)
			go func() {
				defer wg.Done()
				_, err := s.AddDevice(ctx, store.Device{UserID: u.ID, AuthKey: randBytes(32), RegistrationID: 5})
				results <- err
			}()
		}
		wg.Wait()
		close(results)
		ok, limited := 0, 0
		for err := range results {
			switch {
			case err == nil:
				ok++
			case errors.Is(err, store.ErrDeviceLimit):
				limited++
			default:
				t.Fatal(err)
			}
		}
		if ok != 5 || limited != 3 {
			t.Fatalf("ok=%d limited=%d, want 5/3", ok, limited)
		}
		devs, _ := s.ListDevices(ctx, u.ID)
		if len(devs) != store.MaxDevices {
			t.Fatalf("%d devices", len(devs))
		}
		if err := s.RemoveDevice(ctx, u.ID, 3); err != nil {
			t.Fatal(err)
		}
		d, err := s.AddDevice(ctx, store.Device{UserID: u.ID, AuthKey: randBytes(32), RegistrationID: 5})
		if err != nil || d.DeviceID != 3 {
			t.Fatalf("freed slot not reused: %+v %v", d, err)
		}
		if err := s.RemoveDevice(ctx, u.ID, 3); err != nil {
			t.Fatal(err)
		}
		if _, err := s.GetDevice(ctx, u.ID, 3); !errors.Is(err, store.ErrNotFound) {
			t.Fatal("removed device still present")
		}
		if err := s.TouchDevice(ctx, u.ID, 1, now); err != nil {
			t.Fatal(err)
		}
		if _, err := s.AddDevice(ctx, store.Device{UserID: ulid.New(), AuthKey: randBytes(32), RegistrationID: 1}); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("device for unknown user: %v", err)
		}
	})
}

// Keys exercises store.KeyStore (needs an AccountStore on the same backend to create devices).
func Keys(t *testing.T, accounts store.AccountStore, keys store.KeyStore) {
	ctx := context.Background()
	u := register(t, accounts)

	if _, err := keys.TakeBundle(ctx, u.ID, 1); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("bundle without signed prekey: %v", err)
	}
	up := store.PreKeyUpload{
		SignedPreKey: &store.SignedPreKey{KeyID: 1, PublicKey: randBytes(32), Signature: randBytes(64)},
		LastResortPQ: &store.PQPreKey{KeyID: 1000, PublicKey: randBytes(1184), Signature: randBytes(64)},
	}
	for i := range 20 {
		up.OneTimePreKey = append(up.OneTimePreKey, store.OneTimePreKey{KeyID: uint32(100 + i), PublicKey: randBytes(32)})
	}
	for i := range 3 {
		up.PQPreKeys = append(up.PQPreKeys, store.PQPreKey{KeyID: uint32(500 + i), PublicKey: randBytes(1184), Signature: randBytes(64)})
	}
	if err := keys.PutPreKeys(ctx, u.ID, 1, up); err != nil {
		t.Fatal(err)
	}
	if c, _ := keys.PreKeyCounts(ctx, u.ID, 1); c.OneTime != 20 || c.PQ != 3 {
		t.Fatalf("counts %+v", c)
	}

	// 20 concurrent fetches must each get a distinct one-time key.
	var mu sync.Mutex
	seen := map[uint32]bool{}
	pqSeen := map[uint32]int{}
	var wg sync.WaitGroup
	for range 20 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			b, err := keys.TakeBundle(ctx, u.ID, 1)
			if err != nil {
				t.Error(err)
				return
			}
			mu.Lock()
			defer mu.Unlock()
			if b.OneTimePreKey == nil || seen[b.OneTimePreKey.KeyID] {
				t.Errorf("one-time key missing or reused: %+v", b.OneTimePreKey)
				return
			}
			seen[b.OneTimePreKey.KeyID] = true
			if b.PQPreKey == nil {
				t.Error("no PQ key")
				return
			}
			pqSeen[b.PQPreKey.KeyID]++
			if b.RegistrationID != 4242 || len(b.IdentityKey) != 32 || b.SignedPreKey.KeyID != 1 {
				t.Errorf("bundle fields %+v", b)
			}
		}()
	}
	wg.Wait()
	for id := uint32(500); id < 503; id++ {
		if pqSeen[id] != 1 {
			t.Fatalf("one-time PQ key %d handed out %d times", id, pqSeen[id])
		}
	}
	if pqSeen[1000] != 17 {
		t.Fatalf("last-resort PQ key handed out %d times, want 17", pqSeen[1000])
	}
	b, err := keys.TakeBundle(ctx, u.ID, 1)
	if err != nil || b.OneTimePreKey != nil || b.PQPreKey == nil || !b.PQPreKey.LastResort {
		t.Fatalf("exhausted bundle: %+v %v", b, err)
	}
	if c, _ := keys.PreKeyCounts(ctx, u.ID, 1); c.OneTime != 0 || c.PQ != 0 {
		t.Fatalf("counts after drain %+v", c)
	}
	// Rotating the signed prekey.
	_ = keys.PutPreKeys(ctx, u.ID, 1, store.PreKeyUpload{SignedPreKey: &store.SignedPreKey{KeyID: 2, PublicKey: randBytes(32), Signature: randBytes(64)}})
	if b, _ := keys.TakeBundle(ctx, u.ID, 1); b.SignedPreKey.KeyID != 2 {
		t.Fatalf("signed prekey not rotated: %d", b.SignedPreKey.KeyID)
	}
	if err := keys.PutPreKeys(ctx, u.ID, 6, up); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("upload for missing device: %v", err)
	}

	// The X25519 identity agreement key: absent until published, then served with every bundle, cleared by a
	// re-registration that does not carry one.
	if b.IdentityAgreement != nil {
		t.Fatalf("unpublished agreement key in bundle: %+v", b.IdentityAgreement)
	}
	a := store.IdentityAgreement{Key: randBytes(32), Signature: randBytes(64)}
	if err := accounts.SetIdentityAgreement(ctx, u.ID, a); err != nil {
		t.Fatal(err)
	}
	if err := accounts.SetIdentityAgreement(ctx, ulid.New(), a); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("agreement for unknown user: %v", err)
	}
	if b, err := keys.TakeBundle(ctx, u.ID, 1); err != nil || b.IdentityAgreement == nil ||
		!bytes.Equal(b.IdentityAgreement.Key, a.Key) || !bytes.Equal(b.IdentityAgreement.Signature, a.Signature) {
		t.Fatalf("bundle agreement %+v %v", b.IdentityAgreement, err)
	}
	withAgreement, err := accounts.Register(ctx, store.Registration{
		User: store.User{ID: ulid.New(), PhoneHash: randBytes(32)}, IdentityKey: randBytes(32), IdentityAgreement: &a,
		Primary: store.Device{AuthKey: randBytes(32), RegistrationID: 7},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := keys.PutPreKeys(ctx, withAgreement.ID, 1, store.PreKeyUpload{SignedPreKey: &store.SignedPreKey{KeyID: 1, PublicKey: randBytes(32), Signature: randBytes(64)}}); err != nil {
		t.Fatal(err)
	}
	if b, err := keys.TakeBundle(ctx, withAgreement.ID, 1); err != nil || b.IdentityAgreement == nil || !bytes.Equal(b.IdentityAgreement.Key, a.Key) {
		t.Fatalf("registered agreement %+v %v", b.IdentityAgreement, err)
	}
}

// PushEndpoints exercises store.AccountStore.SetPushEndpoint.
func PushEndpoints(t *testing.T, accounts store.AccountStore) {
	ctx := context.Background()
	u := register(t, accounts)
	e := &store.PushEndpoint{Kind: store.PushUnifiedPush, Address: "https://up.example/endpoint"}
	if err := accounts.SetPushEndpoint(ctx, u.ID, 1, e); err != nil {
		t.Fatal(err)
	}
	if d, err := accounts.GetDevice(ctx, u.ID, 1); err != nil || d.Push == nil || *d.Push != *e {
		t.Fatalf("stored %+v %v", d.Push, err)
	}
	if devs, _ := accounts.ListDevices(ctx, u.ID); len(devs) != 1 || devs[0].Push == nil {
		t.Fatalf("listed %+v", devs)
	}
	if err := accounts.SetPushEndpoint(ctx, u.ID, 1, nil); err != nil {
		t.Fatal(err)
	}
	if d, _ := accounts.GetDevice(ctx, u.ID, 1); d.Push != nil {
		t.Fatalf("not cleared: %+v", d.Push)
	}
	if err := accounts.SetPushEndpoint(ctx, u.ID, 5, e); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("missing device: %v", err)
	}
}

// Mailbox exercises store.MailboxStore.
func Mailbox(t *testing.T, accounts store.AccountStore, mb store.MailboxStore) {
	ctx := context.Background()
	now := time.Now()
	u := register(t, accounts)
	other := register(t, accounts)
	var ids []ulid.ID
	var envs []store.Envelope
	for i := range 5 {
		id := ulid.New()
		ids = append(ids, id)
		envs = append(envs, store.Envelope{UserID: u.ID, DeviceID: 1, MessageID: id, Payload: []byte{byte(i)}, ServerTS: now})
	}
	// A scheduled envelope, one for a device that does not exist, and one for another user.
	scheduled := ulid.New()
	envs = append(envs,
		store.Envelope{UserID: u.ID, DeviceID: 1, MessageID: scheduled, Payload: []byte("later"), ServerTS: now, DeliverAt: now.Add(time.Hour)},
		store.Envelope{UserID: u.ID, DeviceID: 5, MessageID: ulid.New(), Payload: []byte("nobody"), ServerTS: now},
		store.Envelope{UserID: other.ID, DeviceID: 1, MessageID: ulid.New(), Payload: []byte("other"), ServerTS: now},
	)
	if err := mb.Enqueue(ctx, envs); err != nil {
		t.Fatal(err)
	}
	// Duplicate enqueue is ignored.
	if err := mb.Enqueue(ctx, envs[:2]); err != nil {
		t.Fatal(err)
	}
	got, err := mb.Pending(ctx, u.ID, 1, 0, now, 100)
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 5 {
		t.Fatalf("pending %d, want 5", len(got))
	}
	for i, e := range got {
		if e.MessageID != ids[i] || e.Payload[0] != byte(i) {
			t.Fatalf("order/payload at %d", i)
		}
		if i > 0 && e.Seq <= got[i-1].Seq {
			t.Fatal("sequence not increasing")
		}
	}
	page, _ := mb.Pending(ctx, u.ID, 1, got[1].Seq, now, 2)
	if len(page) != 2 || page[0].MessageID != ids[2] {
		t.Fatalf("cursor paging: %+v", page)
	}
	later, _ := mb.Pending(ctx, u.ID, 1, 0, now.Add(2*time.Hour), 100)
	if len(later) != 6 || later[5].MessageID != scheduled {
		t.Fatalf("scheduled envelope not released: %d", len(later))
	}
	n, err := mb.Ack(ctx, u.ID, 1, append(append([]ulid.ID(nil), ids[:3]...), ulid.New()))
	if err != nil || n != 3 {
		t.Fatalf("ack %d %v", n, err)
	}
	rest, _ := mb.Pending(ctx, u.ID, 1, 0, now, 100)
	if len(rest) != 2 || rest[0].MessageID != ids[3] {
		t.Fatalf("after ack: %d", len(rest))
	}
	// Removing a device drops its mailbox.
	d, _ := accounts.AddDevice(ctx, store.Device{UserID: u.ID, AuthKey: randBytes(32), RegistrationID: 1})
	_ = mb.Enqueue(ctx, []store.Envelope{{UserID: u.ID, DeviceID: d.DeviceID, MessageID: ulid.New(), Payload: []byte("x"), ServerTS: now}})
	_ = accounts.RemoveDevice(ctx, u.ID, d.DeviceID)
	_, _ = accounts.AddDevice(ctx, store.Device{UserID: u.ID, AuthKey: randBytes(32), RegistrationID: 1})
	if left, _ := mb.Pending(ctx, u.ID, d.DeviceID, 0, now, 10); len(left) != 0 {
		t.Fatal("mailbox survived device removal")
	}
	// Phase 161: an envelope with its own expiry (a story) is delivered until then and never after.
	story := ulid.New()
	if err := mb.Enqueue(ctx, []store.Envelope{{
		UserID: other.ID, DeviceID: 1, MessageID: story, Payload: []byte("story"), ServerTS: now, ExpiresAt: now.Add(24 * time.Hour),
	}}); err != nil {
		t.Fatal(err)
	}
	if live, _ := mb.Pending(ctx, other.ID, 1, 0, now.Add(23*time.Hour), 10); !containsID(live, story) {
		t.Fatal("story dropped before its expiry")
	}
	if gone, _ := mb.Pending(ctx, other.ID, 1, 0, now.Add(25*time.Hour), 10); containsID(gone, story) {
		t.Fatal("expired story still delivered")
	}
}

func containsID(envs []store.Envelope, id ulid.ID) bool {
	for _, e := range envs {
		if e.MessageID == id {
			return true
		}
	}
	return false
}

// Media exercises store.MediaStore.
func Media(t *testing.T, accounts store.AccountStore, ms store.MediaStore) {
	ctx := context.Background()
	owner := register(t, accounts)
	now := time.Now().Truncate(time.Millisecond)
	m := store.MediaObject{ID: ulid.New(), OwnerID: owner.ID, TotalSize: 65536*2 + 10, ChunkSize: 65536, ChunkCount: 3,
		CreatedAt: now, ExpiresAt: now.Add(time.Hour)}
	if err := ms.CreateMedia(ctx, m); err != nil {
		t.Fatal(err)
	}
	if err := ms.CreateMedia(ctx, m); !errors.Is(err, store.ErrConflict) {
		t.Fatalf("duplicate create: %v", err)
	}
	if _, err := ms.GetMedia(ctx, ulid.New()); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("missing media: %v", err)
	}
	got, err := ms.GetMedia(ctx, m.ID)
	if err != nil || got.TotalSize != m.TotalSize || got.ChunkCount != 3 || got.OwnerID != owner.ID || !got.CompletedAt.IsZero() {
		t.Fatalf("get: %+v %v", got, err)
	}
	chunk := func(i, size int) store.MediaChunk {
		sum := make([]byte, 32)
		sum[0], sum[1] = byte(i), byte(size)
		return store.MediaChunk{MediaID: m.ID, Index: i, Size: size, SHA256: sum, ObjectKey: "media/" + m.ID.String() + "/" + string(rune('0'+i))}
	}
	if _, err := ms.PutChunk(ctx, chunk(3, 10), now); !errors.Is(err, store.ErrInvalidInput) {
		t.Fatalf("out-of-range chunk: %v", err)
	}
	if _, err := ms.PutChunk(ctx, store.MediaChunk{MediaID: ulid.New(), Index: 0, Size: 1, SHA256: make([]byte, 32), ObjectKey: "x"}, now); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("chunk for missing media: %v", err)
	}
	upd, err := ms.PutChunk(ctx, chunk(2, 10), now)
	if err != nil || upd.Received != 10 {
		t.Fatalf("chunk 2: %+v %v", upd, err)
	}
	// Idempotent replay with the same digest, conflict with a different one.
	if upd, err = ms.PutChunk(ctx, chunk(2, 10), now); err != nil || upd.Received != 10 {
		t.Fatalf("replay: %+v %v", upd, err)
	}
	bad := chunk(2, 10)
	bad.SHA256 = randBytes(32)
	if _, err := ms.PutChunk(ctx, bad, now); !errors.Is(err, store.ErrConflict) {
		t.Fatalf("digest conflict: %v", err)
	}
	if upd, err = ms.PutChunk(ctx, chunk(0, 65536), now); err != nil || !upd.CompletedAt.IsZero() {
		t.Fatalf("chunk 0: %+v %v", upd, err)
	}
	done := now.Add(time.Second)
	if upd, err = ms.PutChunk(ctx, chunk(1, 65536), done); err != nil || upd.Received != m.TotalSize || !upd.CompletedAt.Equal(done) {
		t.Fatalf("completion: %+v %v", upd, err)
	}
	cs, err := ms.Chunks(ctx, m.ID)
	if err != nil || len(cs) != 3 {
		t.Fatalf("chunks: %v %v", cs, err)
	}
	for i, c := range cs {
		if c.Index != i || !bytes.Equal(c.SHA256, chunk(i, c.Size).SHA256) || c.ObjectKey == "" {
			t.Fatalf("chunk %d: %+v", i, c)
		}
	}
	if _, err := ms.Chunks(ctx, ulid.New()); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("chunks of missing media: %v", err)
	}
	// Concurrent writers of distinct chunks all land exactly once.
	m2 := store.MediaObject{ID: ulid.New(), OwnerID: owner.ID, TotalSize: 65536 * 8, ChunkSize: 65536, ChunkCount: 8, CreatedAt: now, ExpiresAt: now.Add(time.Hour)}
	if err := ms.CreateMedia(ctx, m2); err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	for i := range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			c := chunk(i, 65536)
			c.MediaID = m2.ID
			if _, err := ms.PutChunk(ctx, c, now); err != nil {
				t.Error(err)
			}
		}()
	}
	wg.Wait()
	if got, _ := ms.GetMedia(ctx, m2.ID); got.Received != m2.TotalSize || got.CompletedAt.IsZero() {
		t.Fatalf("concurrent completion: %+v", got)
	}
	// Expired uploads are listed for the reaper; live ones are not.
	past := now.Add(-40 * 24 * time.Hour)
	stale := store.MediaObject{ID: ulid.NewGenerator(func() time.Time { return past }).Next(), OwnerID: owner.ID, TotalSize: 10,
		ChunkSize: 65536, ChunkCount: 1, CreatedAt: past, ExpiresAt: past.Add(30 * 24 * time.Hour)}
	if err := ms.CreateMedia(ctx, stale); err != nil {
		t.Fatal(err)
	}
	expired, err := ms.ExpiredMedia(ctx, now, now.Add(-30*24*time.Hour), 1000)
	if err != nil || !slices.Contains(expired, stale.ID) || slices.Contains(expired, m.ID) || slices.Contains(expired, m2.ID) {
		t.Fatalf("expired media: %v %v", expired, err)
	}
	if err := ms.DeleteMedia(ctx, stale.ID); err != nil {
		t.Fatal(err)
	}
	if err := ms.DeleteMedia(ctx, m.ID); err != nil {
		t.Fatal(err)
	}
	if err := ms.DeleteMedia(ctx, m.ID); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("double delete: %v", err)
	}
	if _, err := ms.Chunks(ctx, m.ID); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("chunks survived delete: %v", err)
	}
}

// AccountSecurity exercises the registration lock and added account passkeys.
func AccountSecurity(t *testing.T, s store.AccountStore) {
	ctx := context.Background()
	t.Run("registration lock survives re-registration", func(t *testing.T) {
		u := register(t, s)
		lock := randBytes(32)
		if err := s.SetRegistrationLock(ctx, u.ID, lock); err != nil {
			t.Fatal(err)
		}
		again, err := s.Register(ctx, store.Registration{User: store.User{ID: ulid.New(), PhoneHash: u.PhoneHash},
			IdentityKey: randBytes(32), Primary: store.Device{AuthKey: randBytes(32), RegistrationID: 3}})
		if err != nil || again.ID != u.ID {
			t.Fatalf("re-register %+v %v", again, err)
		}
		got, err := s.GetUser(ctx, u.ID)
		if err != nil || !bytes.Equal(got.RegistrationLock, lock) {
			t.Fatalf("lock lost: %+v %v", got, err)
		}
		if byPhone, _ := s.UserByPhoneHash(ctx, u.PhoneHash); !bytes.Equal(byPhone.RegistrationLock, lock) {
			t.Fatal("lock missing from phone lookup")
		}
		if err := s.SetRegistrationLock(ctx, u.ID, nil); err != nil {
			t.Fatal(err)
		}
		if got, _ := s.GetUser(ctx, u.ID); got.RegistrationLock != nil {
			t.Fatal("lock not cleared")
		}
		if err := s.SetRegistrationLock(ctx, ulid.New(), lock); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("unknown user: %v", err)
		}
		if _, err := s.GetUser(ctx, ulid.New()); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("unknown user lookup: %v", err)
		}
	})

	t.Run("account passkeys", func(t *testing.T) {
		u := register(t, s)
		other := register(t, s)
		first := store.AccountPasskey{UserID: u.ID, CredentialID: randBytes(20), PublicKey: randBytes(91), SignCount: 1,
			CreatedAt: time.Now().Add(-time.Minute).Truncate(time.Millisecond)}
		second := store.AccountPasskey{UserID: u.ID, CredentialID: randBytes(20), PublicKey: randBytes(91),
			CreatedAt: time.Now().Truncate(time.Millisecond)}
		for _, p := range []store.AccountPasskey{first, second} {
			if err := s.AddPasskey(ctx, p); err != nil {
				t.Fatal(err)
			}
		}
		if err := s.AddPasskey(ctx, store.AccountPasskey{UserID: other.ID, CredentialID: first.CredentialID, PublicKey: randBytes(91)}); !errors.Is(err, store.ErrConflict) {
			t.Fatalf("duplicate credential: %v", err)
		}
		if err := s.AddPasskey(ctx, store.AccountPasskey{UserID: ulid.New(), CredentialID: randBytes(20), PublicKey: randBytes(91)}); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("unknown user: %v", err)
		}
		cred := randBytes(24)
		if _, err := s.Register(ctx, store.Registration{User: store.User{ID: ulid.New(), PasskeyCredentialID: cred, PasskeyPublicKey: randBytes(91)},
			IdentityKey: randBytes(32), Primary: store.Device{AuthKey: randBytes(32), RegistrationID: 9}}); err != nil {
			t.Fatal(err)
		}
		if err := s.AddPasskey(ctx, store.AccountPasskey{UserID: u.ID, CredentialID: cred, PublicKey: randBytes(91)}); !errors.Is(err, store.ErrConflict) {
			t.Fatalf("registration passkey reused: %v", err)
		}
		list, err := s.ListPasskeys(ctx, u.ID)
		if err != nil || len(list) != 2 || !bytes.Equal(list[0].CredentialID, first.CredentialID) || !bytes.Equal(list[1].CredentialID, second.CredentialID) || list[0].LastUsedAt != nil {
			t.Fatalf("list %+v %v", list, err)
		}
		used := time.Now().Truncate(time.Millisecond)
		if err := s.TouchPasskey(ctx, u.ID, first.CredentialID, 5, used); err != nil {
			t.Fatal(err)
		}
		got, err := s.PasskeyByCredential(ctx, first.CredentialID)
		if err != nil || got.UserID != u.ID || got.SignCount != 5 || got.LastUsedAt == nil || !got.LastUsedAt.Equal(used) ||
			!bytes.Equal(got.PublicKey, first.PublicKey) {
			t.Fatalf("lookup %+v %v", got, err)
		}
		if err := s.TouchPasskey(ctx, other.ID, first.CredentialID, 6, used); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("cross-account touch: %v", err)
		}
		if err := s.RemovePasskey(ctx, other.ID, first.CredentialID); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("cross-account removal: %v", err)
		}
		if err := s.RemovePasskey(ctx, u.ID, first.CredentialID); err != nil {
			t.Fatal(err)
		}
		if _, err := s.PasskeyByCredential(ctx, first.CredentialID); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("removed passkey found: %v", err)
		}
		if list, _ := s.ListPasskeys(ctx, u.ID); len(list) != 1 {
			t.Fatalf("after removal %+v", list)
		}
	})
}

// Directory exercises store.DirectoryStore; s must also be the AccountStore that registered the users.
func Directory(t *testing.T, accounts store.AccountStore, s store.DirectoryStore) {
	ctx := context.Background()
	a, b := register(t, accounts), register(t, accounts)
	if name, err := s.Username(ctx, a.ID); err != nil || name != "" {
		t.Fatalf("fresh account username = %q, %v", name, err)
	}
	if err := s.SetUsername(ctx, a.ID, "ada_l"); err != nil {
		t.Fatal(err)
	}
	if id, err := s.UserByUsername(ctx, "ada_l"); err != nil || id != a.ID {
		t.Fatalf("lookup = %v, %v", id, err)
	}
	if err := s.SetUsername(ctx, b.ID, "ada_l"); !errors.Is(err, store.ErrConflict) {
		t.Fatalf("claiming a taken username: %v", err)
	}
	if err := s.SetUsername(ctx, a.ID, "ada_lovelace"); err != nil {
		t.Fatal(err)
	}
	if _, err := s.UserByUsername(ctx, "ada_l"); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("renamed username still resolves: %v", err)
	}
	if err := s.SetUsername(ctx, b.ID, "ada_l"); err != nil {
		t.Fatalf("released username cannot be claimed: %v", err)
	}
	if err := s.SetUsername(ctx, a.ID, ""); err != nil {
		t.Fatal(err)
	}
	if name, _ := s.Username(ctx, a.ID); name != "" {
		t.Fatalf("cleared username = %q", name)
	}
	if err := s.SetUsername(ctx, ulid.New(), "ghost_user"); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("unknown user: %v", err)
	}

	// Contact discovery index.
	tagA, tagB := randBytes(32), randBytes(32)
	if err := s.SetDiscovery(ctx, a.ID, 7, tagA); err != nil {
		t.Fatal(err)
	}
	if err := s.SetDiscovery(ctx, b.ID, 9, tagB); err != nil {
		t.Fatal(err)
	}
	got, err := s.DiscoveryEntries(ctx, []int{7, 8})
	if err != nil || len(got) != 1 || got[0].UserID != a.ID || got[0].Bucket != 7 || !bytes.Equal(got[0].Tag, tagA) {
		t.Fatalf("bucket 7 = %+v, %v", got, err)
	}
	// The number moved to account b: a's entry is replaced.
	if err := s.SetDiscovery(ctx, b.ID, 7, tagA); err != nil {
		t.Fatal(err)
	}
	got, _ = s.DiscoveryEntries(ctx, []int{7, 9})
	if len(got) != 1 || got[0].UserID != b.ID {
		t.Fatalf("after move = %+v", got)
	}
	if got, _ := s.DiscoveryEntries(ctx, nil); len(got) != 0 {
		t.Fatalf("no buckets = %+v", got)
	}
	if err := s.SetDiscovery(ctx, ulid.New(), 1, randBytes(32)); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("unknown user: %v", err)
	}
}

// Full is every store interface a deletion touches.
type Full interface {
	store.AccountStore
	store.KeyStore
	store.MailboxStore
	store.MediaStore
	store.DirectoryStore
}

// AccountDeletion checks that DeleteAccount removes everything an account owns, leaves other accounts alone,
// records the audit entry and lets the same phone register a fresh account afterwards.
func AccountDeletion(t *testing.T, s Full) {
	ctx := context.Background()
	now := time.Now().Truncate(time.Millisecond)
	victim, other := register(t, s), register(t, s)

	populate := func(u store.User, name string, tag []byte) (companion store.Device, media ulid.ID, nonce, cred []byte) {
		t.Helper()
		var err error
		if companion, err = s.AddDevice(ctx, store.Device{UserID: u.ID, AuthKey: randBytes(32), RegistrationID: 7}); err != nil {
			t.Fatal(err)
		}
		if err := s.SetPushEndpoint(ctx, u.ID, store.PrimaryDevice, &store.PushEndpoint{Kind: store.PushFCM, Address: "fcm-" + name}); err != nil {
			t.Fatal(err)
		}
		up := store.PreKeyUpload{
			SignedPreKey:  &store.SignedPreKey{KeyID: 1, PublicKey: randBytes(32), Signature: randBytes(64)},
			OneTimePreKey: []store.OneTimePreKey{{KeyID: 2, PublicKey: randBytes(32)}},
		}
		if err := s.PutPreKeys(ctx, u.ID, store.PrimaryDevice, up); err != nil {
			t.Fatal(err)
		}
		if err := s.Enqueue(ctx, []store.Envelope{{UserID: u.ID, DeviceID: store.PrimaryDevice, MessageID: ulid.New(), Payload: randBytes(40), ServerTS: now}}); err != nil {
			t.Fatal(err)
		}
		cred = randBytes(16)
		if err := s.AddPasskey(ctx, store.AccountPasskey{UserID: u.ID, CredentialID: cred, PublicKey: randBytes(65), CreatedAt: now}); err != nil {
			t.Fatal(err)
		}
		if err := s.SetUsername(ctx, u.ID, name); err != nil {
			t.Fatal(err)
		}
		if err := s.SetDiscovery(ctx, u.ID, 42, tag); err != nil {
			t.Fatal(err)
		}
		if err := s.PutHistoryChunk(ctx, u.ID, randBytes(16)[:16], 0, randBytes(10), now.Add(time.Hour)); err != nil {
			t.Fatal(err)
		}
		media = ulid.New()
		if err := s.CreateMedia(ctx, store.MediaObject{ID: media, OwnerID: u.ID, TotalSize: 10, ChunkSize: 65536, ChunkCount: 1, CreatedAt: now, ExpiresAt: now.Add(time.Hour)}); err != nil {
			t.Fatal(err)
		}
		if _, err := s.PutChunk(ctx, store.MediaChunk{MediaID: media, Index: 0, Size: 10, SHA256: randBytes(32), ObjectKey: "media/" + media.String() + "/0"}, now); err != nil {
			t.Fatal(err)
		}
		nonce = randBytes(32)
		if err := s.PutChallenge(ctx, store.Challenge{Nonce: nonce, Purpose: store.PurposeAccountDelete, UserID: u.ID, DeviceID: store.PrimaryDevice, ExpiresAt: now.Add(time.Hour)}); err != nil {
			t.Fatal(err)
		}
		return companion, media, nonce, cred
	}
	victimTag, otherTag := randBytes(32), randBytes(32)
	companion, media, nonce, cred := populate(victim, "victim_"+strings.ToLower(ulid.New().String()[18:]), victimTag)
	_, otherMedia, otherNonce, otherCred := populate(other, "other_"+strings.ToLower(ulid.New().String()[18:]), otherTag)

	if owned, err := s.MediaOwnedBy(ctx, victim.ID); err != nil || len(owned) != 1 || owned[0] != media {
		t.Fatalf("media owned before deletion: %v %v", owned, err)
	}
	if _, err := s.AccountDeletion(ctx, victim.ID); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("deletion record before deletion: %v", err)
	}
	record := store.AccountDeletion{UserID: victim.ID, Channel: store.DeletedInApp, DeletedAt: now}
	if err := s.DeleteAccount(ctx, record); err != nil {
		t.Fatal(err)
	}

	// Everything the victim owned is gone.
	if _, err := s.GetUser(ctx, victim.ID); !errors.Is(err, store.ErrNotFound) {
		t.Errorf("user survived: %v", err)
	}
	if _, err := s.UserByPhoneHash(ctx, victim.PhoneHash); !errors.Is(err, store.ErrNotFound) {
		t.Errorf("phone hash survived: %v", err)
	}
	for _, dev := range []uint8{store.PrimaryDevice, companion.DeviceID} {
		if _, err := s.GetDevice(ctx, victim.ID, dev); !errors.Is(err, store.ErrNotFound) {
			t.Errorf("device %d survived: %v", dev, err)
		}
		if c, err := s.PreKeyCounts(ctx, victim.ID, dev); err != nil || c.OneTime != 0 || c.PQ != 0 {
			t.Errorf("prekeys of device %d survived: %+v %v", dev, c, err)
		}
		if envs, err := s.Pending(ctx, victim.ID, dev, 0, now, 10); err != nil || len(envs) != 0 {
			t.Errorf("mailbox of device %d survived: %d %v", dev, len(envs), err)
		}
	}
	if devs, err := s.ListDevices(ctx, victim.ID); err != nil || len(devs) != 0 {
		t.Errorf("device list survived: %d %v", len(devs), err)
	}
	if _, err := s.IdentityKey(ctx, victim.ID); !errors.Is(err, store.ErrNotFound) {
		t.Errorf("identity key survived: %v", err)
	}
	if _, err := s.PasskeyByCredential(ctx, cred); !errors.Is(err, store.ErrNotFound) {
		t.Errorf("passkey survived: %v", err)
	}
	if _, err := s.Username(ctx, victim.ID); !errors.Is(err, store.ErrNotFound) {
		t.Errorf("username survived: %v", err)
	}
	if entries, err := s.DiscoveryEntries(ctx, []int{42}); err != nil {
		t.Fatal(err)
	} else {
		for _, e := range entries {
			if e.UserID == victim.ID || bytes.Equal(e.Tag, victimTag) {
				t.Error("discovery entry survived")
			}
		}
	}
	if _, err := s.GetMedia(ctx, media); !errors.Is(err, store.ErrNotFound) {
		t.Errorf("media row survived: %v", err)
	}
	if owned, err := s.MediaOwnedBy(ctx, victim.ID); err != nil || len(owned) != 0 {
		t.Errorf("owned media survived: %v %v", owned, err)
	}
	if _, err := s.TakeChallenge(ctx, nonce, now); !errors.Is(err, store.ErrNotFound) {
		t.Errorf("challenge survived: %v", err)
	}
	got, err := s.AccountDeletion(ctx, victim.ID)
	if err != nil || got.Channel != store.DeletedInApp || !got.DeletedAt.Equal(now) {
		t.Errorf("deletion record: %+v %v", got, err)
	}
	if err := s.DeleteAccount(ctx, record); !errors.Is(err, store.ErrNotFound) {
		t.Errorf("second delete: %v", err)
	}

	// The other account is untouched.
	if _, err := s.GetUser(ctx, other.ID); err != nil {
		t.Errorf("other user: %v", err)
	}
	if devs, err := s.ListDevices(ctx, other.ID); err != nil || len(devs) != 2 || devs[0].Push == nil {
		t.Errorf("other devices: %+v %v", devs, err)
	}
	if c, err := s.PreKeyCounts(ctx, other.ID, store.PrimaryDevice); err != nil || c.OneTime != 1 {
		t.Errorf("other prekeys: %+v %v", c, err)
	}
	if envs, err := s.Pending(ctx, other.ID, store.PrimaryDevice, 0, now, 10); err != nil || len(envs) != 1 {
		t.Errorf("other mailbox: %d %v", len(envs), err)
	}
	if _, err := s.PasskeyByCredential(ctx, otherCred); err != nil {
		t.Errorf("other passkey: %v", err)
	}
	if name, err := s.Username(ctx, other.ID); err != nil || name == "" {
		t.Errorf("other username: %q %v", name, err)
	}
	if _, err := s.GetMedia(ctx, otherMedia); err != nil {
		t.Errorf("other media: %v", err)
	}
	if c, err := s.TakeChallenge(ctx, otherNonce, now); err != nil || c.UserID != other.ID {
		t.Errorf("other challenge: %+v %v", c, err)
	}
	if _, err := s.AccountDeletion(ctx, other.ID); !errors.Is(err, store.ErrNotFound) {
		t.Errorf("other has a deletion record: %v", err)
	}

	// The phone can register a fresh account.
	fresh, err := s.Register(ctx, store.Registration{
		User:        store.User{ID: ulid.New(), PhoneHash: victim.PhoneHash},
		IdentityKey: randBytes(32),
		Primary:     store.Device{AuthKey: randBytes(32), RegistrationID: 99},
	})
	if err != nil || fresh.ID == victim.ID {
		t.Fatalf("re-registration: %+v %v", fresh, err)
	}
}
