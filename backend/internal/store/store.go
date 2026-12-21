// Package store defines the gateway's persistence interfaces. Implementations: store/memory (tests and
// single-process development) and store/postgres (PostgreSQL 16). A conformance suite in store/storetest runs
// against both.
package store

import (
	"context"
	"errors"
	"time"

	"github.com/aether/backend/internal/ulid"
)

var (
	ErrNotFound     = errors.New("store: not found")
	ErrConflict     = errors.New("store: conflict")
	ErrDeviceLimit  = errors.New("store: companion device limit reached")
	ErrIdentityKey  = errors.New("store: identity key mismatch")
	ErrInvalidInput = errors.New("store: invalid input")
)

// MaxDevices is the primary device plus five companions.
const MaxDevices = 6

// PrimaryDevice is the device id of the registering (primary) device.
const PrimaryDevice uint8 = 1

type User struct {
	ID                  ulid.ID
	PhoneHash           []byte // nil for passkey-only accounts
	PasskeyCredentialID []byte
	PasskeyPublicKey    []byte // PKIX DER
	PasskeySignCount    uint32
	// RegistrationLock is SHA-256 of the client's Two-Step Verification token; nil when no lock is set. Phone
	// re-registration of a locked account must present the token. Register preserves it.
	RegistrationLock []byte
	CreatedAt        time.Time
}

// AccountPasskey is a WebAuthn credential added to an existing account (beyond the registration passkey kept on
// User). Any of them can recover the account onto a new primary device. Labels stay on the client.
type AccountPasskey struct {
	UserID       ulid.ID
	CredentialID []byte
	PublicKey    []byte // PKIX DER
	SignCount    uint32
	CreatedAt    time.Time
	LastUsedAt   *time.Time
}

type Device struct {
	UserID         ulid.ID
	DeviceID       uint8
	AuthKey        []byte // Ed25519 public key
	RegistrationID uint32
	EncryptedName  []byte
	CreatedAt      time.Time
	LastSeenAt     time.Time
	// Push is the device's wake-up address, nil when it relies on its persistent connection only.
	Push *PushEndpoint
}

// PushKind names a push transport.
type PushKind string

const (
	PushFCM         PushKind = "fcm"
	PushUnifiedPush PushKind = "unifiedpush"
)

// PushEndpoint is an FCM registration token or a UnifiedPush endpoint URL. Pushes never carry content.
type PushEndpoint struct {
	Kind    PushKind
	Address string
}

type VerificationSession struct {
	ID        ulid.ID
	PhoneHash []byte
	CodeHash  []byte
	Attempts  int
	ExpiresAt time.Time
	// DiscoveryBucket/DiscoveryTag are the number's contact-discovery entry, published on successful registration;
	// DiscoveryTag is nil when discovery is disabled.
	DiscoveryBucket int
	DiscoveryTag    []byte
}

type ChallengePurpose string

const (
	PurposeDevice  ChallengePurpose = "device"
	PurposePasskey ChallengePurpose = "passkey"
	// PurposePasskeyAdd is a creation challenge for adding a passkey to the authenticated account (UserID).
	PurposePasskeyAdd ChallengePurpose = "passkey-add"
	// PurposeLink is a one-time device-link code minted by the primary (UserID) for one companion (Phase 164).
	PurposeLink ChallengePurpose = "link"
	// PurposeAccountDelete is a single-use challenge the primary device (UserID/DeviceID) signs to delete the account.
	PurposeAccountDelete ChallengePurpose = "account-delete"
)

// DeletionChannel records where an account deletion was requested.
type DeletionChannel uint8

const (
	// DeletedInApp: the primary device signed a fresh deletion challenge.
	DeletedInApp DeletionChannel = 1
	// DeletedOnWeb: the phone number was re-verified with a one-time code on the web deletion page.
	DeletedOnWeb DeletionChannel = 2
)

// AccountDeletion is the audit record kept after an account is deleted: the random account id, the channel and
// the time. Nothing else about the account survives.
type AccountDeletion struct {
	UserID    ulid.ID
	Channel   DeletionChannel
	DeletedAt time.Time
}

type Challenge struct {
	Nonce     []byte // 32 bytes
	Purpose   ChallengePurpose
	UserID    ulid.ID // device: the authenticating user; passkey registration: the pre-allocated user id
	DeviceID  uint8
	ExpiresAt time.Time
}

// Registration describes a (re-)registration of an account's primary device. Re-registering an existing
// account replaces its identity key and removes every device (with their keys and mailboxes).
type Registration struct {
	User        User
	IdentityKey []byte
	// IdentityAgreement is the account's X25519 identity agreement key (optional at registration; it can be
	// published later with a prekey upload). Re-registration replaces (or clears) it with the identity key.
	IdentityAgreement *IdentityAgreement
	Primary           Device
}

// IdentityAgreement is the X25519 half of a client identity (PQXDH DH1/DH2), bound to the Ed25519 identity key
// by Signature = Ed25519(identity, 0x05 || Key).
type IdentityAgreement struct {
	Key       []byte // 32 bytes
	Signature []byte // 64 bytes
}

// AccountStore holds users, devices, identity keys and short-lived auth state.
type AccountStore interface {
	CreateVerification(ctx context.Context, s VerificationSession) error
	GetVerification(ctx context.Context, id ulid.ID) (VerificationSession, error)
	// BumpVerificationAttempts increments and returns the attempt counter.
	BumpVerificationAttempts(ctx context.Context, id ulid.ID) (int, error)
	DeleteVerification(ctx context.Context, id ulid.ID) error

	PutChallenge(ctx context.Context, c Challenge) error
	// TakeChallenge atomically removes and returns an unexpired challenge (single use).
	TakeChallenge(ctx context.Context, nonce []byte, now time.Time) (Challenge, error)

	// Register creates the account, or resets an existing one with the same phone hash / passkey credential.
	// It returns the stored user (whose ID is the existing one on re-registration).
	Register(ctx context.Context, r Registration) (User, error)
	UserByPhoneHash(ctx context.Context, phoneHash []byte) (User, error)
	UserByPasskey(ctx context.Context, credentialID []byte) (User, error)
	UpdatePasskeySignCount(ctx context.Context, userID ulid.ID, count uint32) error
	GetUser(ctx context.Context, userID ulid.ID) (User, error)
	// SetRegistrationLock stores (or with nil clears) the registration-lock hash (ErrNotFound for unknown users).
	SetRegistrationLock(ctx context.Context, userID ulid.ID, lockHash []byte) error

	// AddPasskey stores an additional account passkey; ErrConflict when the credential id is already registered
	// (as an account passkey or as any user's registration passkey), ErrNotFound for unknown users.
	AddPasskey(ctx context.Context, p AccountPasskey) error
	// ListPasskeys returns the account's added passkeys, oldest first.
	ListPasskeys(ctx context.Context, userID ulid.ID) ([]AccountPasskey, error)
	PasskeyByCredential(ctx context.Context, credentialID []byte) (AccountPasskey, error)
	// TouchPasskey records a successful assertion (new signature counter and use time).
	TouchPasskey(ctx context.Context, userID ulid.ID, credentialID []byte, signCount uint32, at time.Time) error
	RemovePasskey(ctx context.Context, userID ulid.ID, credentialID []byte) error
	IdentityKey(ctx context.Context, userID ulid.ID) ([]byte, error)
	// SetIdentityAgreement publishes the account's X25519 identity agreement key (ErrNotFound without an identity).
	SetIdentityAgreement(ctx context.Context, userID ulid.ID, a IdentityAgreement) error

	GetDevice(ctx context.Context, userID ulid.ID, deviceID uint8) (Device, error)
	ListDevices(ctx context.Context, userID ulid.ID) ([]Device, error)
	// AddDevice assigns the lowest free companion id (2..6) atomically; ErrDeviceLimit when all are taken.
	AddDevice(ctx context.Context, d Device) (Device, error)
	RemoveDevice(ctx context.Context, userID ulid.ID, deviceID uint8) error
	TouchDevice(ctx context.Context, userID ulid.ID, deviceID uint8, at time.Time) error
	// SetPushEndpoint stores (or with nil clears) the device's push wake-up address.
	SetPushEndpoint(ctx context.Context, userID ulid.ID, deviceID uint8, endpoint *PushEndpoint) error

	// PutProvisioning parks the primary's sealed provisioning envelope for a linking companion (Phase 164);
	// ErrConflict when one is already waiting under id.
	PutProvisioning(ctx context.Context, id, envelope []byte, expiresAt time.Time) error
	// TakeProvisioning atomically removes and returns an unexpired envelope (single use); ErrNotFound otherwise.
	TakeProvisioning(ctx context.Context, id []byte, now time.Time) ([]byte, error)

	// PutHistoryChunk stores one sealed history-transfer chunk between two devices of userID (Phase 165);
	// index -1 is the transfer manifest. Re-putting the same index replaces it.
	PutHistoryChunk(ctx context.Context, userID ulid.ID, transfer []byte, index int, data []byte, expiresAt time.Time) error
	// GetHistoryChunk returns an unexpired chunk; ErrNotFound when it is absent.
	GetHistoryChunk(ctx context.Context, userID ulid.ID, transfer []byte, index int, now time.Time) ([]byte, error)
	// DeleteHistory removes every chunk of a transfer.
	DeleteHistory(ctx context.Context, userID ulid.ID, transfer []byte) error

	// DeleteAccount removes the user and everything owned by it in one transaction (devices with their keys,
	// mailboxes and push endpoints, identity, passkeys, username, discovery entry, history chunks, media rows,
	// pending challenges) and records d as the deletion audit entry. ErrNotFound when the user does not exist.
	DeleteAccount(ctx context.Context, d AccountDeletion) error
	// AccountDeletion returns the audit entry of a deleted account; ErrNotFound when it was never deleted.
	AccountDeletion(ctx context.Context, userID ulid.ID) (AccountDeletion, error)
}

type SignedPreKey struct {
	KeyID     uint32
	PublicKey []byte
	Signature []byte
}

type OneTimePreKey struct {
	KeyID     uint32
	PublicKey []byte
}

type PQPreKey struct {
	KeyID      uint32
	PublicKey  []byte
	Signature  []byte
	LastResort bool
}

// PreKeyUpload replaces the signed prekey / last-resort key (when set) and appends one-time keys.
type PreKeyUpload struct {
	SignedPreKey  *SignedPreKey
	OneTimePreKey []OneTimePreKey
	PQPreKeys     []PQPreKey
	LastResortPQ  *PQPreKey
}

// Bundle is everything an initiator needs for PQXDH with one device.
type Bundle struct {
	UserID         ulid.ID
	DeviceID       uint8
	RegistrationID uint32
	IdentityKey    []byte
	// IdentityAgreement is nil when the account never published its X25519 identity key.
	IdentityAgreement *IdentityAgreement
	SignedPreKey      SignedPreKey
	OneTimePreKey     *OneTimePreKey // nil when exhausted
	PQPreKey          *PQPreKey      // a one-time PQ key, else the last-resort key
}

type PreKeyCounts struct {
	OneTime int
	PQ      int // one-time PQ keys, excluding the last-resort key
}

// KeyStore holds PQXDH prekeys.
type KeyStore interface {
	PutPreKeys(ctx context.Context, userID ulid.ID, deviceID uint8, up PreKeyUpload) error
	// TakeBundle consumes one one-time prekey and one one-time PQ prekey atomically.
	TakeBundle(ctx context.Context, userID ulid.ID, deviceID uint8) (Bundle, error)
	PreKeyCounts(ctx context.Context, userID ulid.ID, deviceID uint8) (PreKeyCounts, error)
}

// Envelope is an opaque, end-to-end encrypted message queued for one device.
type Envelope struct {
	UserID    ulid.ID
	DeviceID  uint8
	MessageID ulid.ID
	// Seq is the server-assigned, per-store monotonically increasing arrival sequence (set by Enqueue).
	Seq       int64
	Payload   []byte // serialized EncryptedMessage (ciphertext inside)
	ServerTS  time.Time
	DeliverAt time.Time // zero = immediately
	// ExpiresAt drops the envelope undelivered once passed (Phase 161 stories); zero = the 30-day mailbox default.
	ExpiresAt time.Time
}

// MailboxStore persists envelopes for offline devices until acknowledged.
type MailboxStore interface {
	// Enqueue stores envelopes; duplicates (same device + message id) are ignored.
	Enqueue(ctx context.Context, envs []Envelope) error
	// Pending returns up to limit deliverable, unexpired envelopes with Seq > afterSeq, in arrival order, for one device.
	Pending(ctx context.Context, userID ulid.ID, deviceID uint8, afterSeq int64, now time.Time, limit int) ([]Envelope, error)
	// Ack deletes acknowledged envelopes and returns how many existed.
	Ack(ctx context.Context, userID ulid.ID, deviceID uint8, messageIDs []ulid.ID) (int, error)
}

type MediaObject struct {
	ID          ulid.ID
	OwnerID     ulid.ID
	TotalSize   int64
	ChunkSize   int
	ChunkCount  int
	Received    int64
	CompletedAt time.Time
	CreatedAt   time.Time
	ExpiresAt   time.Time
}

type MediaChunk struct {
	MediaID   ulid.ID
	Index     int
	Size      int
	SHA256    []byte
	ObjectKey string
}

// MediaStore tracks resumable uploads and their chunks (bytes live in the BlobStore).
type MediaStore interface {
	CreateMedia(ctx context.Context, m MediaObject) error
	GetMedia(ctx context.Context, id ulid.ID) (MediaObject, error)
	// PutChunk records a chunk (idempotent for an identical digest; ErrConflict for a different one) and
	// returns the updated object (received bytes, completion).
	PutChunk(ctx context.Context, c MediaChunk, now time.Time) (MediaObject, error)
	Chunks(ctx context.Context, id ulid.ID) ([]MediaChunk, error)
	DeleteMedia(ctx context.Context, id ulid.ID) error
	// MediaOwnedBy lists the ids of every media object uploaded by owner.
	MediaOwnedBy(ctx context.Context, owner ulid.ID) ([]ulid.ID, error)
	// ExpiredMedia lists up to limit ids of uploads whose ExpiresAt is before now, oldest first. Media ids begin
	// with their creation time, so only ids created before createdBefore are read.
	ExpiredMedia(ctx context.Context, now, createdBefore time.Time, limit int) ([]ulid.ID, error)
}

// DirectoryStore is the public account directory: optional @usernames, so people can connect without sharing phone
// numbers (Phase 083/084).
type DirectoryStore interface {
	// SetUsername claims username (already normalized) for the account, replacing its previous one; "" releases it.
	// ErrConflict when another account holds it, ErrNotFound for unknown users.
	SetUsername(ctx context.Context, userID ulid.ID, username string) error
	// Username returns the account's username, "" when it has none.
	Username(ctx context.Context, userID ulid.ID) (string, error)
	// UserByUsername resolves a normalized username (ErrNotFound when unclaimed).
	UserByUsername(ctx context.Context, username string) (ulid.ID, error)
	// SetDiscovery records the account's contact-discovery bucket and OPRF tag (never the number), replacing any
	// previous entry and any other account's entry with the same tag (the number moved). ErrNotFound for unknown users.
	SetDiscovery(ctx context.Context, userID ulid.ID, bucket int, tag []byte) error
	// DiscoveryEntries returns every entry in the given buckets.
	DiscoveryEntries(ctx context.Context, buckets []int) ([]DiscoveryEntry, error)
}

// DiscoveryEntry is one registered number in the contact-discovery index.
type DiscoveryEntry struct {
	UserID ulid.ID
	Bucket int
	Tag    []byte
}
