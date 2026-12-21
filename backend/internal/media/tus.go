package media

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/httpx"
	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/ulid"
)

const (
	// ChunkSize is the fixed upload/storage chunk (one tus PATCH carries exactly one chunk).
	ChunkSize = 64 << 10
	// MaxUploadSize caps one media object (2 GiB of ciphertext).
	MaxUploadSize = 2 << 30
	// Retention of uploaded media.
	Retention = 30 * 24 * time.Hour

	TusVersion     = "1.0.0"
	TusExtensions  = "creation,checksum,termination,expiration"
	offsetOctets   = "application/offset+octet-stream"
	statusChecksum = 460 // tus checksum extension: Checksum Mismatch
)

// Service serves the media endpoints.
type Service struct {
	Store     store.MediaStore
	Blobs     BlobStore
	Signer    *Signer
	PublicURL string
	Now       func() time.Time
	Logger    *slog.Logger
}

func (s *Service) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

func (s *Service) log() *slog.Logger {
	if s.Logger != nil {
		return s.Logger
	}
	return slog.Default()
}

// Routes registers:
//
//	OPTIONS /v1/media/uploads              tus discovery
//	POST    /v1/media/uploads              tus creation (Upload-Length)
//	HEAD    /v1/media/uploads/{id}         tus offset
//	PATCH   /v1/media/uploads/{id}         one 64 KiB chunk, Upload-Checksum: sha256 <b64>
//	DELETE  /v1/media/uploads/{id}         tus termination
//	POST    /v1/media/{id}/url             mint an ephemeral signed download URL
//	GET     /v1/media/{id}?exp=&sig=       download (Range supported; also HEAD)
func (s *Service) Routes(mux *http.ServeMux, authn func(http.Handler) http.Handler) {
	mux.HandleFunc("OPTIONS /v1/media/uploads", s.options)
	mux.HandleFunc("OPTIONS /v1/media/uploads/{id}", s.options)
	mux.Handle("POST /v1/media/uploads", authn(http.HandlerFunc(s.create)))
	mux.Handle("HEAD /v1/media/uploads/{id}", authn(http.HandlerFunc(s.head)))
	mux.Handle("PATCH /v1/media/uploads/{id}", authn(http.HandlerFunc(s.patch)))
	mux.Handle("DELETE /v1/media/uploads/{id}", authn(http.HandlerFunc(s.terminate)))
	mux.Handle("POST /v1/media/{id}/url", authn(http.HandlerFunc(s.signURL)))
	mux.HandleFunc("GET /v1/media/{id}", s.download)
}

func tusHeaders(w http.ResponseWriter) {
	w.Header().Set("Tus-Resumable", TusVersion)
	w.Header().Set("Cache-Control", "no-store")
}

func tusError(w http.ResponseWriter, status int, code, msg string) {
	tusHeaders(w)
	httpx.WriteError(w, status, code, msg)
}

// checkTus enforces the Tus-Resumable request header (412 Precondition Failed otherwise).
func checkTus(w http.ResponseWriter, r *http.Request) bool {
	if r.Header.Get("Tus-Resumable") != TusVersion {
		w.Header().Set("Tus-Version", TusVersion)
		tusError(w, http.StatusPreconditionFailed, "tus_version", "Tus-Resumable: 1.0.0 required")
		return false
	}
	return true
}

func (s *Service) options(w http.ResponseWriter, _ *http.Request) {
	tusHeaders(w)
	h := w.Header()
	h.Set("Tus-Version", TusVersion)
	h.Set("Tus-Extension", TusExtensions)
	h.Set("Tus-Max-Size", strconv.FormatInt(MaxUploadSize, 10))
	h.Set("Tus-Checksum-Algorithm", "sha256")
	h.Set("Aether-Chunk-Size", strconv.Itoa(ChunkSize))
	w.WriteHeader(http.StatusNoContent)
}

func (s *Service) create(w http.ResponseWriter, r *http.Request) {
	if !checkTus(w, r) {
		return
	}
	p, _ := auth.PrincipalFrom(r.Context())
	if r.Header.Get("Upload-Defer-Length") != "" {
		tusError(w, http.StatusBadRequest, "defer_unsupported", "Upload-Length is required")
		return
	}
	size, err := strconv.ParseInt(r.Header.Get("Upload-Length"), 10, 64)
	if err != nil || size <= 0 {
		tusError(w, http.StatusBadRequest, "bad_length", "Upload-Length must be a positive integer")
		return
	}
	if size > MaxUploadSize {
		tusError(w, http.StatusRequestEntityTooLarge, "too_large", "Upload-Length exceeds Tus-Max-Size")
		return
	}
	now := s.now()
	m := store.MediaObject{
		ID: ulid.New(), OwnerID: p.UserID, TotalSize: size, ChunkSize: ChunkSize,
		ChunkCount: int((size + ChunkSize - 1) / ChunkSize), CreatedAt: now, ExpiresAt: now.Add(Retention),
	}
	if err := s.Store.CreateMedia(r.Context(), m); err != nil {
		s.log().Warn("media create failed", "err", err)
		tusError(w, http.StatusInternalServerError, "internal", "internal error")
		return
	}
	tusHeaders(w)
	w.Header().Set("Location", s.PublicURL+"/v1/media/uploads/"+m.ID.String())
	w.Header().Set("Upload-Expires", m.ExpiresAt.UTC().Format(http.TimeFormat))
	w.Header().Set("Upload-Offset", "0")
	w.WriteHeader(http.StatusCreated)
}

// owned loads an upload owned by the caller, writing the error response on failure.
func (s *Service) owned(w http.ResponseWriter, r *http.Request) (store.MediaObject, bool) {
	id, err := ulid.Parse(r.PathValue("id"))
	if err != nil {
		tusError(w, http.StatusNotFound, "not_found", "no such upload")
		return store.MediaObject{}, false
	}
	m, err := s.Store.GetMedia(r.Context(), id)
	p, _ := auth.PrincipalFrom(r.Context())
	if err != nil || m.OwnerID != p.UserID {
		// Another user's upload is indistinguishable from a missing one.
		tusError(w, http.StatusNotFound, "not_found", "no such upload")
		return store.MediaObject{}, false
	}
	if s.now().After(m.ExpiresAt) {
		tusError(w, http.StatusGone, "expired", "upload expired")
		return store.MediaObject{}, false
	}
	return m, true
}

func uploadHeaders(w http.ResponseWriter, m store.MediaObject) {
	tusHeaders(w)
	w.Header().Set("Upload-Offset", strconv.FormatInt(m.Received, 10))
	w.Header().Set("Upload-Length", strconv.FormatInt(m.TotalSize, 10))
	w.Header().Set("Upload-Expires", m.ExpiresAt.UTC().Format(http.TimeFormat))
}

func (s *Service) head(w http.ResponseWriter, r *http.Request) {
	if !checkTus(w, r) {
		return
	}
	m, ok := s.owned(w, r)
	if !ok {
		return
	}
	uploadHeaders(w, m)
	w.WriteHeader(http.StatusOK)
}

// parseChecksum reads "Upload-Checksum: sha256 <base64>".
func parseChecksum(h string) ([]byte, bool) {
	alg, val, ok := strings.Cut(strings.TrimSpace(h), " ")
	if !ok || !strings.EqualFold(alg, "sha256") {
		return nil, false
	}
	sum, err := base64.StdEncoding.DecodeString(strings.TrimSpace(val))
	if err != nil || len(sum) != sha256.Size {
		return nil, false
	}
	return sum, true
}

func (s *Service) patch(w http.ResponseWriter, r *http.Request) {
	if !checkTus(w, r) {
		return
	}
	if ct, _, _ := strings.Cut(r.Header.Get("Content-Type"), ";"); strings.TrimSpace(ct) != offsetOctets {
		tusError(w, http.StatusUnsupportedMediaType, "content_type", "Content-Type must be "+offsetOctets)
		return
	}
	m, ok := s.owned(w, r)
	if !ok {
		return
	}
	offset, err := strconv.ParseInt(r.Header.Get("Upload-Offset"), 10, 64)
	if err != nil || offset < 0 {
		tusError(w, http.StatusBadRequest, "bad_offset", "Upload-Offset required")
		return
	}
	if offset != m.Received {
		uploadHeaders(w, m)
		httpx.WriteError(w, http.StatusConflict, "offset_mismatch", "Upload-Offset does not match the stored offset")
		return
	}
	if !m.CompletedAt.IsZero() {
		uploadHeaders(w, m)
		httpx.WriteError(w, http.StatusConflict, "complete", "upload already complete")
		return
	}
	want, ok := parseChecksum(r.Header.Get("Upload-Checksum"))
	if !ok {
		tusError(w, http.StatusBadRequest, "checksum_required", "Upload-Checksum: sha256 <base64> required for every chunk")
		return
	}
	expected := min(int64(ChunkSize), m.TotalSize-offset)
	body, err := io.ReadAll(io.LimitReader(r.Body, ChunkSize+1))
	if err != nil {
		tusError(w, http.StatusBadRequest, "read", "could not read chunk")
		return
	}
	if int64(len(body)) != expected {
		tusError(w, http.StatusBadRequest, "chunk_size", "each PATCH carries exactly one chunk of "+strconv.FormatInt(expected, 10)+" bytes")
		return
	}
	sum := sha256.Sum256(body)
	if !bytes.Equal(sum[:], want) {
		tusError(w, statusChecksum, "checksum_mismatch", "chunk SHA-256 does not match Upload-Checksum")
		return
	}
	idx := int(offset / ChunkSize)
	key := "media/" + m.ID.String() + "/" + strconv.Itoa(idx)
	if err := s.Blobs.Put(r.Context(), key, body); err != nil {
		s.log().Warn("chunk put failed", "err", err)
		tusError(w, http.StatusServiceUnavailable, "storage", "chunk storage unavailable")
		return
	}
	updated, err := s.Store.PutChunk(r.Context(), store.MediaChunk{MediaID: m.ID, Index: idx, Size: len(body), SHA256: sum[:], ObjectKey: key}, s.now())
	switch {
	case errors.Is(err, store.ErrConflict):
		tusError(w, http.StatusConflict, "chunk_conflict", "chunk already stored with a different digest")
		return
	case err != nil:
		s.log().Warn("chunk record failed", "err", err)
		tusError(w, http.StatusInternalServerError, "internal", "internal error")
		return
	}
	uploadHeaders(w, updated)
	w.WriteHeader(http.StatusNoContent)
}

func (s *Service) terminate(w http.ResponseWriter, r *http.Request) {
	if !checkTus(w, r) {
		return
	}
	m, ok := s.owned(w, r)
	if !ok {
		return
	}
	chunks, err := s.Store.Chunks(r.Context(), m.ID)
	if err != nil && !errors.Is(err, store.ErrNotFound) {
		tusError(w, http.StatusInternalServerError, "internal", "internal error")
		return
	}
	keys := make([]string, 0, len(chunks))
	for _, c := range chunks {
		keys = append(keys, c.ObjectKey)
	}
	if err := s.Blobs.Delete(r.Context(), keys); err != nil {
		tusError(w, http.StatusServiceUnavailable, "storage", "chunk storage unavailable")
		return
	}
	if err := s.Store.DeleteMedia(r.Context(), m.ID); err != nil && !errors.Is(err, store.ErrNotFound) {
		tusError(w, http.StatusInternalServerError, "internal", "internal error")
		return
	}
	tusHeaders(w)
	w.WriteHeader(http.StatusNoContent)
}

type signedURL struct {
	URL       string `json:"url"`
	ExpiresAt int64  `json:"expires_at"`
}

// signURL mints an ephemeral download URL. Any authenticated device may request one: media ids are
// unguessable 128-bit ULIDs shared only inside end-to-end encrypted messages, and the bytes are ciphertext.
func (s *Service) signURL(w http.ResponseWriter, r *http.Request) {
	id, err := ulid.Parse(r.PathValue("id"))
	if err != nil {
		httpx.WriteError(w, http.StatusNotFound, "not_found", "no such media")
		return
	}
	m, err := s.Store.GetMedia(r.Context(), id)
	if err != nil || s.now().After(m.ExpiresAt) {
		httpx.WriteError(w, http.StatusNotFound, "not_found", "no such media")
		return
	}
	if m.CompletedAt.IsZero() {
		httpx.WriteError(w, http.StatusConflict, "incomplete", "upload not complete")
		return
	}
	q, exp := s.Signer.Sign(id)
	httpx.WriteJSON(w, http.StatusOK, signedURL{URL: s.PublicURL + "/v1/media/" + id.String() + "?" + q, ExpiresAt: exp.Unix()})
}

func (s *Service) download(w http.ResponseWriter, r *http.Request) {
	id, err := ulid.Parse(r.PathValue("id"))
	if err != nil {
		httpx.WriteError(w, http.StatusNotFound, "not_found", "no such media")
		return
	}
	q := r.URL.Query()
	switch err := s.Signer.Verify(id, q.Get("exp"), q.Get("sig")); {
	case errors.Is(err, ErrURLExpired):
		httpx.WriteError(w, http.StatusGone, "expired", "download URL expired")
		return
	case err != nil:
		httpx.WriteError(w, http.StatusForbidden, "bad_signature", "invalid download URL")
		return
	}
	m, err := s.Store.GetMedia(r.Context(), id)
	if err != nil || s.now().After(m.ExpiresAt) {
		httpx.WriteError(w, http.StatusNotFound, "not_found", "no such media")
		return
	}
	if m.CompletedAt.IsZero() {
		httpx.WriteError(w, http.StatusConflict, "incomplete", "upload not complete")
		return
	}
	chunks, err := s.Store.Chunks(r.Context(), id)
	if err != nil {
		httpx.WriteError(w, http.StatusInternalServerError, "internal", "internal error")
		return
	}
	rd, err := newObjectReader(r.Context(), s.Blobs, m, chunks)
	if err != nil {
		s.log().Warn("media object inconsistent", "err", err)
		httpx.WriteError(w, http.StatusInternalServerError, "internal", "internal error")
		return
	}
	manifest := manifestDigest(chunks)
	h := w.Header()
	h.Set("Content-Type", "application/octet-stream")
	h.Set("ETag", `"`+hex.EncodeToString(manifest[:16])+`"`)
	h.Set("Aether-Chunk-Size", strconv.Itoa(ChunkSize))
	h.Set("Aether-Chunk-Manifest-SHA256", base64.StdEncoding.EncodeToString(manifest))
	h.Set("Cache-Control", "private, max-age=0, no-transform")
	http.ServeContent(w, r, "", m.CompletedAt, rd)
}

// PurgeAccount deletes every media object user uploaded, chunk bytes first (account deletion). It returns the
// number of chunk objects removed.
func (s *Service) PurgeAccount(ctx context.Context, user ulid.ID) (int, error) {
	ids, err := s.Store.MediaOwnedBy(ctx, user)
	if err != nil {
		return 0, err
	}
	total := 0
	for _, id := range ids {
		n, err := s.removeUpload(ctx, id)
		total += n
		if err != nil {
			return total, err
		}
	}
	return total, nil
}

// ReapExpired deletes up to limit expired uploads, chunk bytes first, and returns how many went. An expired upload
// is never served again (410), so without this its bytes would stay in the bucket for good.
func (s *Service) ReapExpired(ctx context.Context, limit int) (int, error) {
	now := s.now()
	ids, err := s.Store.ExpiredMedia(ctx, now, now.Add(-Retention), limit)
	if err != nil {
		return 0, err
	}
	for _, id := range ids {
		if _, err := s.removeUpload(ctx, id); err != nil {
			return 0, err
		}
	}
	return len(ids), nil
}

// ReapPeriodically runs ReapExpired every interval, in batches until nothing expired is left, until ctx ends.
func (s *Service) ReapPeriodically(ctx context.Context, interval time.Duration) {
	t := time.NewTicker(interval)
	defer t.Stop()
	for {
		total := 0
		for {
			n, err := s.ReapExpired(ctx, reapBatch)
			total += n
			if err != nil {
				s.log().Warn("media: expired uploads not removed", "err", err)
				break
			}
			if n < reapBatch {
				break
			}
		}
		if total > 0 {
			s.log().Info("media: removed expired uploads", "uploads", total)
		}
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

const reapBatch = 256

// removeUpload deletes one upload's chunk bytes, then its rows; it returns the number of chunk objects removed.
func (s *Service) removeUpload(ctx context.Context, id ulid.ID) (int, error) {
	chunks, err := s.Store.Chunks(ctx, id)
	if err != nil && !errors.Is(err, store.ErrNotFound) {
		return 0, err
	}
	keys := make([]string, 0, len(chunks))
	for _, c := range chunks {
		keys = append(keys, c.ObjectKey)
	}
	if err := s.Blobs.Delete(ctx, keys); err != nil {
		return 0, err
	}
	if err := s.Store.DeleteMedia(ctx, id); err != nil && !errors.Is(err, store.ErrNotFound) {
		return len(keys), err
	}
	return len(keys), nil
}

var _ auth.AccountPurger = (*Service)(nil)
