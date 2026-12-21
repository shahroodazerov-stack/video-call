// Package memory is an in-process implementation of every store interface, used by unit tests and by a
// gateway started without AETHER_DATABASE_URL. It mirrors the PostgreSQL semantics (atomic prekey
// consumption, cascading deletes, idempotent enqueue) and is safe for concurrent use.
package memory

import (
	"bytes"
	"context"
	"fmt"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/ulid"
)

type devKey struct {
	user ulid.ID
	dev  uint8
}

type mailKey struct {
	devKey
	msg ulid.ID
}

type keyState struct {
	signed     *store.SignedPreKey
	oneTime    []store.OneTimePreKey
	pq         []store.PQPreKey
	lastResort *store.PQPreKey
}

// Store implements store.AccountStore, store.KeyStore, store.MailboxStore and store.MediaStore.
type Store struct {
	mu            sync.Mutex
	users         map[ulid.ID]store.User
	identity      map[ulid.ID][]byte
	agreement     map[ulid.ID]store.IdentityAgreement
	passkeys      map[string]store.AccountPasskey
	devices       map[devKey]store.Device
	verifications map[ulid.ID]store.VerificationSession
	challenges    map[string]store.Challenge
	keys          map[devKey]*keyState
	mailbox       map[mailKey]store.Envelope
	seq           int64
	media         map[ulid.ID]store.MediaObject
	chunks        map[ulid.ID]map[int]store.MediaChunk
	usernames     map[ulid.ID]string
	usernameOwner map[string]ulid.ID
	discovery     map[ulid.ID]store.DiscoveryEntry
	provisioning  map[string]provisioning
	history       map[string]provisioning
	deletions     map[ulid.ID]store.AccountDeletion
}

type provisioning struct {
	envelope  []byte
	expiresAt time.Time
}

var (
	_ store.AccountStore   = (*Store)(nil)
	_ store.KeyStore       = (*Store)(nil)
	_ store.MailboxStore   = (*Store)(nil)
	_ store.MediaStore     = (*Store)(nil)
	_ store.DirectoryStore = (*Store)(nil)
)

// New returns an empty store.
func New() *Store {
	return &Store{
		users:         map[ulid.ID]store.User{},
		identity:      map[ulid.ID][]byte{},
		agreement:     map[ulid.ID]store.IdentityAgreement{},
		passkeys:      map[string]store.AccountPasskey{},
		devices:       map[devKey]store.Device{},
		verifications: map[ulid.ID]store.VerificationSession{},
		challenges:    map[string]store.Challenge{},
		keys:          map[devKey]*keyState{},
		mailbox:       map[mailKey]store.Envelope{},
		media:         map[ulid.ID]store.MediaObject{},
		chunks:        map[ulid.ID]map[int]store.MediaChunk{},
		usernames:     map[ulid.ID]string{},
		usernameOwner: map[string]ulid.ID{},
		discovery:     map[ulid.ID]store.DiscoveryEntry{},
		provisioning:  map[string]provisioning{},
		history:       map[string]provisioning{},
		deletions:     map[ulid.ID]store.AccountDeletion{},
	}
}

func clone(b []byte) []byte {
	if b == nil {
		return nil
	}
	return append([]byte(nil), b...)
}

// --- AccountStore ---

func (s *Store) CreateVerification(_ context.Context, v store.VerificationSession) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.verifications[v.ID]; ok {
		return store.ErrConflict
	}
	v.PhoneHash, v.CodeHash = clone(v.PhoneHash), clone(v.CodeHash)
	s.verifications[v.ID] = v
	return nil
}

func (s *Store) GetVerification(_ context.Context, id ulid.ID) (store.VerificationSession, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	v, ok := s.verifications[id]
	if !ok {
		return v, store.ErrNotFound
	}
	return v, nil
}

func (s *Store) BumpVerificationAttempts(_ context.Context, id ulid.ID) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	v, ok := s.verifications[id]
	if !ok {
		return 0, store.ErrNotFound
	}
	v.Attempts++
	s.verifications[id] = v
	return v.Attempts, nil
}

func (s *Store) DeleteVerification(_ context.Context, id ulid.ID) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.verifications, id)
	return nil
}

func (s *Store) PutChallenge(_ context.Context, c store.Challenge) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	k := string(c.Nonce)
	if _, ok := s.challenges[k]; ok {
		return store.ErrConflict
	}
	c.Nonce = clone(c.Nonce)
	s.challenges[k] = c
	return nil
}

func (s *Store) TakeChallenge(_ context.Context, nonce []byte, now time.Time) (store.Challenge, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	c, ok := s.challenges[string(nonce)]
	if !ok {
		return c, store.ErrNotFound
	}
	delete(s.challenges, string(nonce))
	if !now.Before(c.ExpiresAt) {
		return store.Challenge{}, store.ErrNotFound
	}
	return c, nil
}

func (s *Store) findExisting(u store.User) (store.User, bool) {
	for _, existing := range s.users {
		if u.PhoneHash != nil && bytes.Equal(existing.PhoneHash, u.PhoneHash) {
			return existing, true
		}
		if u.PasskeyCredentialID != nil && bytes.Equal(existing.PasskeyCredentialID, u.PasskeyCredentialID) {
			return existing, true
		}
	}
	return store.User{}, false
}

func (s *Store) removeDeviceLocked(k devKey) {
	delete(s.devices, k)
	delete(s.keys, k)
	for mk := range s.mailbox {
		if mk.devKey == k {
			delete(s.mailbox, mk)
		}
	}
}

func (s *Store) Register(_ context.Context, r store.Registration) (store.User, error) {
	if r.User.PhoneHash == nil && r.User.PasskeyCredentialID == nil {
		return store.User{}, store.ErrInvalidInput
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	u := r.User
	u.PhoneHash, u.PasskeyCredentialID, u.PasskeyPublicKey = clone(u.PhoneHash), clone(u.PasskeyCredentialID), clone(u.PasskeyPublicKey)
	u.RegistrationLock = nil
	if existing, ok := s.findExisting(u); ok {
		u.ID = existing.ID
		u.CreatedAt = existing.CreatedAt
		u.RegistrationLock = existing.RegistrationLock
		if u.PhoneHash == nil {
			u.PhoneHash = existing.PhoneHash
		}
		if u.PasskeyCredentialID == nil {
			u.PasskeyCredentialID, u.PasskeyPublicKey, u.PasskeySignCount = existing.PasskeyCredentialID, existing.PasskeyPublicKey, existing.PasskeySignCount
		}
		for k := range s.devices {
			if k.user == u.ID {
				s.removeDeviceLocked(k)
			}
		}
	} else if _, taken := s.users[u.ID]; taken {
		return store.User{}, store.ErrConflict
	}
	s.users[u.ID] = u
	s.identity[u.ID] = clone(r.IdentityKey)
	if a := r.IdentityAgreement; a != nil {
		s.agreement[u.ID] = store.IdentityAgreement{Key: clone(a.Key), Signature: clone(a.Signature)}
	} else {
		delete(s.agreement, u.ID)
	}
	d := r.Primary
	d.UserID, d.DeviceID = u.ID, store.PrimaryDevice
	d.AuthKey, d.EncryptedName = clone(d.AuthKey), clone(d.EncryptedName)
	s.devices[devKey{u.ID, store.PrimaryDevice}] = d
	return u, nil
}

func (s *Store) UserByPhoneHash(_ context.Context, h []byte) (store.User, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if u, ok := s.findExisting(store.User{PhoneHash: h}); ok {
		return u, nil
	}
	return store.User{}, store.ErrNotFound
}

func (s *Store) UserByPasskey(_ context.Context, cred []byte) (store.User, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if u, ok := s.findExisting(store.User{PasskeyCredentialID: cred}); ok {
		return u, nil
	}
	return store.User{}, store.ErrNotFound
}

func (s *Store) UpdatePasskeySignCount(_ context.Context, id ulid.ID, count uint32) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	u, ok := s.users[id]
	if !ok {
		return store.ErrNotFound
	}
	u.PasskeySignCount = count
	s.users[id] = u
	return nil
}

func (s *Store) GetUser(_ context.Context, id ulid.ID) (store.User, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	u, ok := s.users[id]
	if !ok {
		return store.User{}, store.ErrNotFound
	}
	return u, nil
}

func (s *Store) SetRegistrationLock(_ context.Context, id ulid.ID, lockHash []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	u, ok := s.users[id]
	if !ok {
		return store.ErrNotFound
	}
	u.RegistrationLock = clone(lockHash)
	s.users[id] = u
	return nil
}

func clonePasskey(p store.AccountPasskey) store.AccountPasskey {
	p.CredentialID, p.PublicKey = clone(p.CredentialID), clone(p.PublicKey)
	if p.LastUsedAt != nil {
		at := *p.LastUsedAt
		p.LastUsedAt = &at
	}
	return p
}

func (s *Store) AddPasskey(_ context.Context, p store.AccountPasskey) error {
	if len(p.CredentialID) == 0 || len(p.PublicKey) == 0 {
		return store.ErrInvalidInput
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.users[p.UserID]; !ok {
		return store.ErrNotFound
	}
	if _, taken := s.passkeys[string(p.CredentialID)]; taken {
		return store.ErrConflict
	}
	if _, taken := s.findExisting(store.User{PasskeyCredentialID: p.CredentialID}); taken {
		return store.ErrConflict
	}
	if p.CreatedAt.IsZero() {
		p.CreatedAt = time.Now()
	}
	s.passkeys[string(p.CredentialID)] = clonePasskey(p)
	return nil
}

func (s *Store) ListPasskeys(_ context.Context, id ulid.ID) ([]store.AccountPasskey, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []store.AccountPasskey
	for _, p := range s.passkeys {
		if p.UserID == id {
			out = append(out, clonePasskey(p))
		}
	}
	sort.Slice(out, func(i, j int) bool {
		if !out[i].CreatedAt.Equal(out[j].CreatedAt) {
			return out[i].CreatedAt.Before(out[j].CreatedAt)
		}
		return bytes.Compare(out[i].CredentialID, out[j].CredentialID) < 0
	})
	return out, nil
}

func (s *Store) PasskeyByCredential(_ context.Context, cred []byte) (store.AccountPasskey, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	p, ok := s.passkeys[string(cred)]
	if !ok {
		return store.AccountPasskey{}, store.ErrNotFound
	}
	return clonePasskey(p), nil
}

func (s *Store) TouchPasskey(_ context.Context, id ulid.ID, cred []byte, count uint32, at time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	p, ok := s.passkeys[string(cred)]
	if !ok || p.UserID != id {
		return store.ErrNotFound
	}
	p.SignCount, p.LastUsedAt = count, &at
	s.passkeys[string(cred)] = p
	return nil
}

func (s *Store) RemovePasskey(_ context.Context, id ulid.ID, cred []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	p, ok := s.passkeys[string(cred)]
	if !ok || p.UserID != id {
		return store.ErrNotFound
	}
	delete(s.passkeys, string(cred))
	return nil
}

func (s *Store) SetIdentityAgreement(_ context.Context, id ulid.ID, a store.IdentityAgreement) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.identity[id]; !ok {
		return store.ErrNotFound
	}
	s.agreement[id] = store.IdentityAgreement{Key: clone(a.Key), Signature: clone(a.Signature)}
	return nil
}

func (s *Store) IdentityKey(_ context.Context, id ulid.ID) ([]byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	k, ok := s.identity[id]
	if !ok {
		return nil, store.ErrNotFound
	}
	return clone(k), nil
}

func (s *Store) GetDevice(_ context.Context, id ulid.ID, dev uint8) (store.Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	d, ok := s.devices[devKey{id, dev}]
	if !ok {
		return d, store.ErrNotFound
	}
	return d, nil
}

func (s *Store) ListDevices(_ context.Context, id ulid.ID) ([]store.Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []store.Device
	for k, d := range s.devices {
		if k.user == id {
			out = append(out, d)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].DeviceID < out[j].DeviceID })
	return out, nil
}

func (s *Store) AddDevice(_ context.Context, d store.Device) (store.Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.users[d.UserID]; !ok {
		return store.Device{}, store.ErrNotFound
	}
	for id := uint8(2); id <= store.MaxDevices; id++ {
		k := devKey{d.UserID, id}
		if _, taken := s.devices[k]; !taken {
			d.DeviceID = id
			d.AuthKey, d.EncryptedName = clone(d.AuthKey), clone(d.EncryptedName)
			s.devices[k] = d
			return d, nil
		}
	}
	return store.Device{}, store.ErrDeviceLimit
}

func (s *Store) RemoveDevice(_ context.Context, id ulid.ID, dev uint8) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	k := devKey{id, dev}
	if _, ok := s.devices[k]; !ok {
		return store.ErrNotFound
	}
	s.removeDeviceLocked(k)
	return nil
}

func (s *Store) SetPushEndpoint(_ context.Context, id ulid.ID, dev uint8, e *store.PushEndpoint) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	k := devKey{id, dev}
	d, ok := s.devices[k]
	if !ok {
		return store.ErrNotFound
	}
	if e != nil {
		c := *e
		d.Push = &c
	} else {
		d.Push = nil
	}
	s.devices[k] = d
	return nil
}

func (s *Store) TouchDevice(_ context.Context, id ulid.ID, dev uint8, at time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	k := devKey{id, dev}
	d, ok := s.devices[k]
	if !ok {
		return store.ErrNotFound
	}
	d.LastSeenAt = at
	s.devices[k] = d
	return nil
}

// --- KeyStore ---

func (s *Store) PutPreKeys(_ context.Context, id ulid.ID, dev uint8, up store.PreKeyUpload) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	k := devKey{id, dev}
	if _, ok := s.devices[k]; !ok {
		return store.ErrNotFound
	}
	ks := s.keys[k]
	if ks == nil {
		ks = &keyState{}
		s.keys[k] = ks
	}
	if up.SignedPreKey != nil {
		sp := *up.SignedPreKey
		ks.signed = &sp
	}
	for _, otk := range up.OneTimePreKey {
		ks.oneTime = slices.DeleteFunc(ks.oneTime, func(e store.OneTimePreKey) bool { return e.KeyID == otk.KeyID })
		ks.oneTime = append(ks.oneTime, otk)
	}
	for _, pq := range up.PQPreKeys {
		ks.pq = slices.DeleteFunc(ks.pq, func(e store.PQPreKey) bool { return e.KeyID == pq.KeyID })
		pq.LastResort = false
		ks.pq = append(ks.pq, pq)
	}
	// Consumption order matches PostgreSQL: lowest key id first.
	slices.SortFunc(ks.oneTime, func(a, b store.OneTimePreKey) int { return int(a.KeyID) - int(b.KeyID) })
	slices.SortFunc(ks.pq, func(a, b store.PQPreKey) int { return int(a.KeyID) - int(b.KeyID) })
	if up.LastResortPQ != nil {
		lr := *up.LastResortPQ
		lr.LastResort = true
		ks.lastResort = &lr
	}
	return nil
}

func (s *Store) TakeBundle(_ context.Context, id ulid.ID, dev uint8) (store.Bundle, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	k := devKey{id, dev}
	d, ok := s.devices[k]
	ks := s.keys[k]
	if !ok || ks == nil || ks.signed == nil {
		return store.Bundle{}, store.ErrNotFound
	}
	b := store.Bundle{UserID: id, DeviceID: dev, RegistrationID: d.RegistrationID, IdentityKey: clone(s.identity[id]), SignedPreKey: *ks.signed}
	if a, ok := s.agreement[id]; ok {
		b.IdentityAgreement = &store.IdentityAgreement{Key: clone(a.Key), Signature: clone(a.Signature)}
	}
	if len(ks.oneTime) > 0 {
		otk := ks.oneTime[0]
		ks.oneTime = ks.oneTime[1:]
		b.OneTimePreKey = &otk
	}
	if len(ks.pq) > 0 {
		pq := ks.pq[0]
		ks.pq = ks.pq[1:]
		b.PQPreKey = &pq
	} else if ks.lastResort != nil {
		lr := *ks.lastResort
		b.PQPreKey = &lr
	}
	return b, nil
}

func (s *Store) PreKeyCounts(_ context.Context, id ulid.ID, dev uint8) (store.PreKeyCounts, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	ks := s.keys[devKey{id, dev}]
	if ks == nil {
		return store.PreKeyCounts{}, nil
	}
	return store.PreKeyCounts{OneTime: len(ks.oneTime), PQ: len(ks.pq)}, nil
}

// --- MailboxStore ---

func (s *Store) Enqueue(_ context.Context, envs []store.Envelope) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, e := range envs {
		k := mailKey{devKey{e.UserID, e.DeviceID}, e.MessageID}
		if _, ok := s.devices[k.devKey]; !ok {
			continue // device vanished: nothing to deliver to
		}
		if _, dup := s.mailbox[k]; dup {
			continue
		}
		s.seq++
		e.Seq = s.seq
		e.Payload = clone(e.Payload)
		s.mailbox[k] = e
	}
	return nil
}

func (s *Store) Pending(_ context.Context, id ulid.ID, dev uint8, afterSeq int64, now time.Time, limit int) ([]store.Envelope, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []store.Envelope
	for k, e := range s.mailbox {
		if !e.ExpiresAt.IsZero() && !e.ExpiresAt.After(now) {
			delete(s.mailbox, k) // expired story: gone for good, like the Postgres purge
			continue
		}
		if k.user == id && k.dev == dev && e.Seq > afterSeq && (e.DeliverAt.IsZero() || !e.DeliverAt.After(now)) {
			out = append(out, e)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Seq < out[j].Seq })
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

func (s *Store) Ack(_ context.Context, id ulid.ID, dev uint8, ids []ulid.ID) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := 0
	for _, m := range ids {
		k := mailKey{devKey{id, dev}, m}
		if _, ok := s.mailbox[k]; ok {
			delete(s.mailbox, k)
			n++
		}
	}
	return n, nil
}

// --- MediaStore ---

func (s *Store) CreateMedia(_ context.Context, m store.MediaObject) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.media[m.ID]; ok {
		return store.ErrConflict
	}
	s.media[m.ID] = m
	s.chunks[m.ID] = map[int]store.MediaChunk{}
	return nil
}

func (s *Store) GetMedia(_ context.Context, id ulid.ID) (store.MediaObject, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m, ok := s.media[id]
	if !ok {
		return m, store.ErrNotFound
	}
	return m, nil
}

func (s *Store) PutChunk(_ context.Context, c store.MediaChunk, now time.Time) (store.MediaObject, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m, ok := s.media[c.MediaID]
	if !ok {
		return m, store.ErrNotFound
	}
	if c.Index < 0 || c.Index >= m.ChunkCount {
		return m, store.ErrInvalidInput
	}
	if prev, ok := s.chunks[c.MediaID][c.Index]; ok {
		if !bytes.Equal(prev.SHA256, c.SHA256) {
			return m, store.ErrConflict
		}
		return m, nil
	}
	c.SHA256 = clone(c.SHA256)
	s.chunks[c.MediaID][c.Index] = c
	m.Received += int64(c.Size)
	if len(s.chunks[c.MediaID]) == m.ChunkCount && m.CompletedAt.IsZero() {
		m.CompletedAt = now
	}
	s.media[c.MediaID] = m
	return m, nil
}

func (s *Store) Chunks(_ context.Context, id ulid.ID) ([]store.MediaChunk, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	cs, ok := s.chunks[id]
	if !ok {
		return nil, store.ErrNotFound
	}
	out := make([]store.MediaChunk, 0, len(cs))
	for _, c := range cs {
		out = append(out, c)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Index < out[j].Index })
	return out, nil
}

func (s *Store) DeleteMedia(_ context.Context, id ulid.ID) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.media[id]; !ok {
		return store.ErrNotFound
	}
	delete(s.media, id)
	delete(s.chunks, id)
	return nil
}

func (s *Store) SetUsername(_ context.Context, id ulid.ID, username string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.users[id]; !ok {
		return store.ErrNotFound
	}
	if username != "" {
		if owner, taken := s.usernameOwner[username]; taken && owner != id {
			return store.ErrConflict
		}
	}
	if old, ok := s.usernames[id]; ok {
		delete(s.usernameOwner, old)
		delete(s.usernames, id)
	}
	if username != "" {
		s.usernames[id] = username
		s.usernameOwner[username] = id
	}
	return nil
}

func (s *Store) Username(_ context.Context, id ulid.ID) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.users[id]; !ok {
		return "", store.ErrNotFound
	}
	return s.usernames[id], nil
}

func (s *Store) UserByUsername(_ context.Context, username string) (ulid.ID, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	id, ok := s.usernameOwner[username]
	if !ok {
		return ulid.ID{}, store.ErrNotFound
	}
	return id, nil
}

func (s *Store) SetDiscovery(_ context.Context, id ulid.ID, bucket int, tag []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.users[id]; !ok {
		return store.ErrNotFound
	}
	for other, e := range s.discovery {
		if other != id && bytes.Equal(e.Tag, tag) {
			delete(s.discovery, other)
		}
	}
	s.discovery[id] = store.DiscoveryEntry{UserID: id, Bucket: bucket, Tag: append([]byte(nil), tag...)}
	return nil
}

func (s *Store) DiscoveryEntries(_ context.Context, buckets []int) ([]store.DiscoveryEntry, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	want := make(map[int]bool, len(buckets))
	for _, b := range buckets {
		want[b] = true
	}
	var out []store.DiscoveryEntry
	for _, e := range s.discovery {
		if want[e.Bucket] {
			out = append(out, store.DiscoveryEntry{UserID: e.UserID, Bucket: e.Bucket, Tag: append([]byte(nil), e.Tag...)})
		}
	}
	sort.Slice(out, func(i, j int) bool { return bytes.Compare(out[i].UserID[:], out[j].UserID[:]) < 0 })
	return out, nil
}

func (s *Store) PutProvisioning(_ context.Context, id, envelope []byte, expiresAt time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.provisioning[string(id)]; ok {
		return store.ErrConflict
	}
	s.provisioning[string(id)] = provisioning{clone(envelope), expiresAt}
	return nil
}

func (s *Store) TakeProvisioning(_ context.Context, id []byte, now time.Time) ([]byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	p, ok := s.provisioning[string(id)]
	if !ok {
		return nil, store.ErrNotFound
	}
	delete(s.provisioning, string(id))
	if !now.Before(p.expiresAt) {
		return nil, store.ErrNotFound
	}
	return p.envelope, nil
}

func historyKey(user ulid.ID, transfer []byte, index int) string {
	return fmt.Sprintf("%s/%x/%d", user, transfer, index)
}

func (s *Store) PutHistoryChunk(_ context.Context, user ulid.ID, transfer []byte, index int, data []byte, expiresAt time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.history[historyKey(user, transfer, index)] = provisioning{clone(data), expiresAt}
	return nil
}

func (s *Store) GetHistoryChunk(_ context.Context, user ulid.ID, transfer []byte, index int, now time.Time) ([]byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	c, ok := s.history[historyKey(user, transfer, index)]
	if !ok || !now.Before(c.expiresAt) {
		return nil, store.ErrNotFound
	}
	return clone(c.envelope), nil
}

func (s *Store) DeleteHistory(_ context.Context, user ulid.ID, transfer []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prefix := fmt.Sprintf("%s/%x/", user, transfer)
	for k := range s.history {
		if strings.HasPrefix(k, prefix) {
			delete(s.history, k)
		}
	}
	return nil
}

// --- Account deletion ---

func (s *Store) DeleteAccount(_ context.Context, d store.AccountDeletion) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	id := d.UserID
	if _, ok := s.users[id]; !ok {
		return store.ErrNotFound
	}
	delete(s.users, id)
	delete(s.identity, id)
	delete(s.agreement, id)
	for k, p := range s.passkeys {
		if p.UserID == id {
			delete(s.passkeys, k)
		}
	}
	for k := range s.devices {
		if k.user == id {
			s.removeDeviceLocked(k)
		}
	}
	for k, c := range s.challenges {
		if c.UserID == id {
			delete(s.challenges, k)
		}
	}
	for mid, m := range s.media {
		if m.OwnerID == id {
			delete(s.media, mid)
			delete(s.chunks, mid)
		}
	}
	if name, ok := s.usernames[id]; ok {
		delete(s.usernameOwner, name)
		delete(s.usernames, id)
	}
	delete(s.discovery, id)
	prefix := id.String() + "/"
	for k := range s.history {
		if strings.HasPrefix(k, prefix) {
			delete(s.history, k)
		}
	}
	s.deletions[id] = d
	return nil
}

func (s *Store) AccountDeletion(_ context.Context, id ulid.ID) (store.AccountDeletion, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	d, ok := s.deletions[id]
	if !ok {
		return store.AccountDeletion{}, store.ErrNotFound
	}
	return d, nil
}

func (s *Store) ExpiredMedia(_ context.Context, now, createdBefore time.Time, limit int) ([]ulid.ID, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []ulid.ID
	for id, m := range s.media {
		if m.CreatedAt.Before(createdBefore) && m.ExpiresAt.Before(now) {
			out = append(out, id)
		}
	}
	slices.SortFunc(out, func(a, b ulid.ID) int { return bytes.Compare(a[:], b[:]) })
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

func (s *Store) MediaOwnedBy(_ context.Context, owner ulid.ID) ([]ulid.ID, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []ulid.ID
	for id, m := range s.media {
		if m.OwnerID == owner {
			out = append(out, id)
		}
	}
	slices.SortFunc(out, func(a, b ulid.ID) int { return bytes.Compare(a[:], b[:]) })
	return out, nil
}
