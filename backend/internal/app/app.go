// Package app assembles the gateway from configuration: stores, services and the HTTP routing table.
package app

import (
	"context"
	"log/slog"
	"net/http"
	"time"

	"github.com/redis/go-redis/v9"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/backup"
	"github.com/aether/backend/internal/calls"
	"github.com/aether/backend/internal/codec"
	"github.com/aether/backend/internal/config"
	"github.com/aether/backend/internal/directory"
	"github.com/aether/backend/internal/httpx"
	"github.com/aether/backend/internal/linkpreview"
	"github.com/aether/backend/internal/media"
	"github.com/aether/backend/internal/relay"
	"github.com/aether/backend/internal/server"
	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/store/memory"
	"github.com/aether/backend/internal/store/postgres"
	"github.com/aether/backend/migrations"
)

// Stores groups every persistence dependency.
type Stores struct {
	Accounts store.AccountStore
	Keys     store.KeyStore
	Mailbox  store.MailboxStore
	Media    store.MediaStore
	// Directory holds @usernames and contact-discovery hashes.
	Directory store.DirectoryStore
	// Blobs holds media chunk bytes (MinIO/S3, or memory in development).
	Blobs media.BlobStore
	// Bus is the realtime fan-out; nil means an in-process bus (single replica).
	Bus relay.Bus
	// Redis, when configured, also backs the shared group-call room registry.
	Redis *redis.Client
}

// App is a fully wired gateway.
type App struct {
	Handler http.Handler
	Auth    *auth.Service
	Relay   *relay.Relay
	Media   *media.Service
	Calls   *calls.Service
	Checks  []server.Check
	closers []func()
}

// Close releases every resource opened by New.
func (a *App) Close() {
	for i := len(a.closers) - 1; i >= 0; i-- {
		a.closers[i]()
	}
}

// OpenStores connects PostgreSQL (migrating it) when configured, else returns in-memory stores.
func OpenStores(ctx context.Context, cfg *config.Config, logger *slog.Logger) (Stores, []server.Check, func(), error) {
	if cfg.DatabaseURL == "" {
		logger.Warn("AETHER_DATABASE_URL not set: using in-memory stores (data is lost on restart)")
		m := memory.New()
		st := Stores{Accounts: m, Keys: m, Mailbox: m, Media: m, Directory: m}
		blobChecks, err := openBlobs(ctx, cfg, &st, logger)
		if err != nil {
			return Stores{}, nil, nil, err
		}
		checks, closeBus := openBus(cfg, &st, logger)
		return st, append(blobChecks, checks...), closeBus, nil
	}
	pool, err := postgres.Open(ctx, cfg.DatabaseURL)
	if err != nil {
		return Stores{}, nil, nil, err
	}
	ms, err := postgres.LoadMigrations(migrations.FS)
	if err != nil {
		pool.Close()
		return Stores{}, nil, nil, err
	}
	applied, err := postgres.Migrate(ctx, pool, ms)
	if err != nil {
		pool.Close()
		return Stores{}, nil, nil, err
	}
	logger.Info("database migrated", "applied", applied)
	pg := postgres.New(pool)
	st := Stores{Accounts: pg, Keys: pg, Mailbox: pg, Media: pg, Directory: pg}
	blobChecks, err := openBlobs(ctx, cfg, &st, logger)
	if err != nil {
		pool.Close()
		return Stores{}, nil, nil, err
	}
	busChecks, closeBus := openBus(cfg, &st, logger)
	checks := append([]server.Check{{Name: "postgres", Ping: pool.Ping}}, blobChecks...)
	checks = append(checks, busChecks...)
	return st, checks, func() { closeBus(); pool.Close() }, nil
}

// openBlobs attaches MinIO/S3 chunk storage when AETHER_S3_ENDPOINT is set.
func openBlobs(ctx context.Context, cfg *config.Config, st *Stores, logger *slog.Logger) ([]server.Check, error) {
	if cfg.S3Endpoint == "" {
		logger.Warn("AETHER_S3_ENDPOINT not set: media chunks are kept in memory")
		st.Blobs = media.NewMemoryBlobs()
		return nil, nil
	}
	b, err := media.NewMinIOBlobs(ctx, media.MinIOConfig{
		Endpoint: cfg.S3Endpoint, AccessKey: cfg.S3AccessKey, SecretKey: cfg.S3SecretKey, Bucket: cfg.S3Bucket, UseSSL: cfg.S3UseSSL,
	})
	if err != nil {
		return nil, err
	}
	st.Blobs = b
	return []server.Check{{Name: "minio", Ping: b.Ping}}, nil
}

// openBus attaches Redis Streams fan-out when AETHER_REDIS_ADDR is set.
func openBus(cfg *config.Config, st *Stores, logger *slog.Logger) ([]server.Check, func()) {
	if cfg.RedisAddr == "" {
		logger.Warn("AETHER_REDIS_ADDR not set: using the in-process relay bus (single replica only)")
		return nil, func() {}
	}
	rdb := redis.NewClient(&redis.Options{Addr: cfg.RedisAddr, Password: cfg.RedisPassword})
	st.Bus = relay.NewRedisBus(rdb)
	st.Redis = rdb
	ping := func(ctx context.Context) error { return rdb.Ping(ctx).Err() }
	return []server.Check{{Name: "redis", Ping: ping}}, func() { _ = rdb.Close() }
}

// New wires services and routes on top of stores.
func New(cfg *config.Config, st Stores, checks []server.Check, sender auth.OTPSender) (*App, error) {
	a := &App{Checks: checks}
	wireCodec, err := codec.New()
	if err != nil {
		return nil, err
	}
	var discovery *directory.OPRFKey
	var index auth.DiscoveryIndex
	if st.Directory != nil {
		key, err := directory.NewOPRFKey(cfg.PhonePepper)
		if err != nil {
			return nil, err
		}
		discovery = &key
		index = directory.Index{Key: key, Store: st.Directory}
	}
	a.Auth = auth.NewService(auth.Config{
		Accounts:  st.Accounts,
		Keys:      st.Keys,
		Tokens:    auth.NewTokens(cfg.JWTSigningKey, cfg.JWTIssuer, cfg.AccessTTL, nil),
		Phones:    auth.NewPhoneHasher(cfg.PhonePepper),
		DevOTP:    cfg.DevOTP,
		Sender:    sender,
		RP:        auth.RelyingParty{ID: cfg.WebAuthnRPID, Origins: cfg.WebAuthnOrigins},
		Discovery: index,
	})
	mux := http.NewServeMux()
	health := server.HealthHandler(checks)
	mux.Handle("GET /healthz", health)
	mux.Handle("GET /readyz", health)
	apps := make([]server.AndroidApp, 0, len(cfg.AndroidPackages))
	for _, pkg := range cfg.AndroidPackages {
		apps = append(apps, server.AndroidApp{Package: pkg, CertSHA256: cfg.AndroidCertSHA256})
	}
	assetLinks, err := server.AssetLinksHandler(apps)
	if err != nil {
		return nil, err
	}
	mux.Handle("GET /.well-known/assetlinks.json", assetLinks)
	a.Auth.Routes(mux)

	bus := st.Bus
	if bus == nil {
		bus = relay.NewMemoryBus()
	}
	a.Relay = relay.New(relay.Config{
		Accounts: st.Accounts,
		Mailbox:  st.Mailbox,
		Bus:      bus,
		Codec:    wireCodec,
		Bundles:  a.Auth.FetchBundle,
	})
	a.closers = append(a.closers, a.Relay.Close)
	a.Relay.Routes(mux, a.Auth.Middleware)

	blobs := st.Blobs
	if blobs == nil {
		blobs = media.NewMemoryBlobs()
	}
	a.Media = &media.Service{
		Store:     st.Media,
		Blobs:     blobs,
		Signer:    media.NewSigner(cfg.URLSigningKey, cfg.MediaURLTTL, nil),
		PublicURL: cfg.PublicURL,
	}
	a.Media.Routes(mux, a.Auth.Middleware)
	// Expired uploads are never served again; their chunk bytes and rows go hourly.
	reapCtx, stopReap := context.WithCancel(context.Background())
	go a.Media.ReapPeriodically(reapCtx, time.Hour)
	a.closers = append(a.closers, stopReap)

	turn := &calls.TURN{Secret: []byte(cfg.TURNSecret), URIs: cfg.TURNURIs, TTL: cfg.TURNTTL}
	var rooms calls.RoomRegistry = calls.NewMemoryRooms()
	if st.Redis != nil {
		rooms = calls.NewRedisRooms(st.Redis)
	}
	a.Calls = &calls.Service{TURN: turn, Broker: &calls.Broker{
		Rooms: rooms, URL: cfg.LiveKitURL, APIKey: cfg.LiveKitAPIKey, APISecret: cfg.LiveKitAPISecret,
		TokenTTL: 6 * time.Hour, RoomTTL: 24 * time.Hour,
	}}
	a.Calls.Routes(mux, a.Auth.Middleware)
	signaler := &calls.Signaler{Accounts: st.Accounts, Router: a.Relay, TURN: turn}
	a.Relay.SetCallHandler(signaler.Handle)
	(&linkpreview.Service{Client: linkpreview.NewClient()}).Routes(mux, a.Auth.Middleware)
	if st.Directory != nil {
		(&directory.Service{Store: st.Directory, OPRF: discovery}).Routes(mux, a.Auth.Middleware)
	}
	purgers := []auth.AccountPurger{a.Media}
	if objects, ok := blobs.(backup.Objects); ok {
		backups := &backup.Service{Objects: objects}
		backups.Routes(mux, a.Auth.Middleware)
		purgers = append(purgers, backups)
	}
	// Account deletion (G18) erases backups and uploaded media, then ends the account's live relay sessions.
	a.Auth.SetDeletionHooks(a.Relay, purgers...)
	a.Handler = httpx.RejectDotSegments(mux)
	return a, nil
}

// OTPSender returns the configured SMS webhook sender, or nil.
func OTPSender(cfg *config.Config) auth.OTPSender {
	if cfg.OTPWebhookURL == "" {
		return nil
	}
	return auth.WebhookSender{URL: cfg.OTPWebhookURL, Secret: cfg.OTPWebhookSecret}
}
