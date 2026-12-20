// Package backup serves the encrypted-backup blob store used by the Android BackupEngine: opaque, client-encrypted
// objects (content-addressed chunks and sealed manifests) in a per-account namespace. The server never sees
// plaintext or keys; it only stores, lists and returns ciphertext.
//
//	PUT  /v1/backup/objects/{name...}   store (idempotent; ≤ MaxObjectSize)
//	GET  /v1/backup/objects/{name...}   fetch
//	HEAD /v1/backup/objects/{name...}   existence (chunk de-duplication)
//	GET  /v1/backup/list?prefix=...     names under a prefix, sorted
//	DELETE /v1/backup/objects/{name...} remove (idempotent; clients retire old backup generations)
//
// The whole namespace is erased when the account is deleted (PurgeAccount).
package backup

import (
	"context"
	"errors"
	"io"
	"net/http"
	"regexp"
	"strings"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/httpx"
	"github.com/aether/backend/internal/media"
	"github.com/aether/backend/internal/ulid"
)

const (
	// MaxObjectSize bounds one object: a 4 MiB content-defined chunk plus AEAD overhead, or a sealed manifest.
	MaxObjectSize = 5 << 20
	// MaxList bounds one listing.
	MaxList = 100_000
)

// Objects is the storage the service needs (implemented by media.MemoryBlobs and media.MinIOBlobs).
type Objects interface {
	Put(ctx context.Context, key string, data []byte) error
	GetUpTo(ctx context.Context, key string, max int64) ([]byte, error)
	Exists(ctx context.Context, key string) (bool, error)
	List(ctx context.Context, prefix string, limit int) ([]string, error)
	Delete(ctx context.Context, keys []string) error
}

// Compile-time proof that both production blob stores can back the service.
var (
	_ Objects = (*media.MemoryBlobs)(nil)
	_ Objects = (*media.MinIOBlobs)(nil)
)

// Service implements the backup endpoints.
type Service struct {
	Objects Objects
}

var validName = regexp.MustCompile(`^[a-z0-9]+(/[A-Za-z0-9._-]+)*$`)

// Routes registers the endpoints behind authn.
func (s *Service) Routes(mux *http.ServeMux, authn func(http.Handler) http.Handler) {
	mux.Handle("PUT /v1/backup/objects/{name...}", authn(http.HandlerFunc(s.put)))
	mux.Handle("HEAD /v1/backup/objects/{name...}", authn(http.HandlerFunc(s.head)))
	mux.Handle("GET /v1/backup/objects/{name...}", authn(http.HandlerFunc(s.get)))
	mux.Handle("DELETE /v1/backup/objects/{name...}", authn(http.HandlerFunc(s.remove)))
	mux.Handle("GET /v1/backup/list", authn(http.HandlerFunc(s.list)))
}

// Namespace is the object-key prefix holding every backup object of user.
func Namespace(user ulid.ID) string { return "backup/" + user.String() + "/" }

func namespace(r *http.Request) (string, bool) {
	p, ok := auth.PrincipalFrom(r.Context())
	if !ok {
		return "", false
	}
	return Namespace(p.UserID), true
}

// purgeBatch bounds one list/delete round of PurgeAccount.
const purgeBatch = 1000

// PurgeAccount deletes every backup object of user (account deletion) and returns how many it removed.
func (s *Service) PurgeAccount(ctx context.Context, user ulid.ID) (int, error) {
	prefix, total := Namespace(user), 0
	for {
		keys, err := s.Objects.List(ctx, prefix, purgeBatch)
		if err != nil || len(keys) == 0 {
			return total, err
		}
		if err := s.Objects.Delete(ctx, keys); err != nil {
			return total, err
		}
		total += len(keys)
	}
}

var _ auth.AccountPurger = (*Service)(nil)

func objectKey(w http.ResponseWriter, r *http.Request) (string, bool) {
	ns, ok := namespace(r)
	if !ok {
		httpx.WriteError(w, http.StatusUnauthorized, "unauthorized", "authentication required")
		return "", false
	}
	name := r.PathValue("name")
	if len(name) > 256 || !validName.MatchString(name) || strings.Contains(name, "..") {
		httpx.WriteError(w, http.StatusBadRequest, "invalid", "invalid object name")
		return "", false
	}
	return ns + name, true
}

func (s *Service) put(w http.ResponseWriter, r *http.Request) {
	key, ok := objectKey(w, r)
	if !ok {
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, MaxObjectSize))
	if err != nil {
		httpx.WriteError(w, http.StatusRequestEntityTooLarge, "too_large", "object exceeds the size limit")
		return
	}
	if err := s.Objects.Put(r.Context(), key, body); err != nil {
		httpx.WriteError(w, http.StatusInternalServerError, "internal", "store object")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Service) head(w http.ResponseWriter, r *http.Request) {
	key, ok := objectKey(w, r)
	if !ok {
		return
	}
	exists, err := s.Objects.Exists(r.Context(), key)
	switch {
	case err != nil:
		w.WriteHeader(http.StatusInternalServerError)
	case !exists:
		w.WriteHeader(http.StatusNotFound)
	default:
		w.WriteHeader(http.StatusOK)
	}
}

func (s *Service) get(w http.ResponseWriter, r *http.Request) {
	key, ok := objectKey(w, r)
	if !ok {
		return
	}
	b, err := s.Objects.GetUpTo(r.Context(), key, MaxObjectSize)
	if errors.Is(err, media.ErrBlobNotFound) {
		httpx.WriteError(w, http.StatusNotFound, "not_found", "not found")
		return
	}
	if err != nil {
		httpx.WriteError(w, http.StatusInternalServerError, "internal", "read object")
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(b)
}

// remove deletes one object; a missing object is 204 too, so a retried delete is harmless.
func (s *Service) remove(w http.ResponseWriter, r *http.Request) {
	key, ok := objectKey(w, r)
	if !ok {
		return
	}
	if err := s.Objects.Delete(r.Context(), []string{key}); err != nil {
		httpx.WriteError(w, http.StatusInternalServerError, "internal", "delete object")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

type listResponse struct {
	Names []string `json:"names"`
}

func (s *Service) list(w http.ResponseWriter, r *http.Request) {
	ns, ok := namespace(r)
	if !ok {
		httpx.WriteError(w, http.StatusUnauthorized, "unauthorized", "authentication required")
		return
	}
	prefix := r.URL.Query().Get("prefix")
	if strings.Contains(prefix, "..") || len(prefix) > 256 {
		httpx.WriteError(w, http.StatusBadRequest, "invalid", "invalid prefix")
		return
	}
	keys, err := s.Objects.List(r.Context(), ns+prefix, MaxList)
	if err != nil {
		httpx.WriteError(w, http.StatusInternalServerError, "internal", "list objects")
		return
	}
	out := listResponse{Names: make([]string, 0, len(keys))}
	for _, k := range keys {
		out.Names = append(out.Names, strings.TrimPrefix(k, ns))
	}
	httpx.WriteJSON(w, http.StatusOK, out)
}
