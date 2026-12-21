package media_test

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/media"
	"github.com/aether/backend/internal/store"
	"github.com/aether/backend/internal/store/memory"
	"github.com/aether/backend/internal/ulid"
)

func randBytes(n int) []byte {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return b
}

type fixture struct {
	t       *testing.T
	srv     *httptest.Server
	mem     *memory.Store
	tokens  *auth.Tokens
	clock   *time.Time
	signKey []byte
	media   *media.Service
}

func newFixture(t *testing.T, blobs media.BlobStore) *fixture {
	t.Helper()
	mem := memory.New()
	_, sk, _ := ed25519.GenerateKey(nil)
	now := time.Now()
	f := &fixture{t: t, mem: mem, tokens: auth.NewTokens(sk, "t", time.Hour, nil), clock: &now, signKey: randBytes(32)}
	clock := func() time.Time { return *f.clock }
	svc := auth.NewService(auth.Config{Accounts: mem, Keys: mem, Tokens: f.tokens})
	mux := http.NewServeMux()
	ms := &media.Service{Store: mem, Blobs: blobs, Signer: media.NewSigner(f.signKey, 15*time.Minute, clock), Now: clock}
	ms.Routes(mux, svc.Middleware)
	f.media = ms
	f.srv = httptest.NewServer(mux)
	ms.PublicURL = f.srv.URL
	t.Cleanup(f.srv.Close)
	return f
}

func (f *fixture) user() string {
	f.t.Helper()
	key := randBytes(32)
	u, err := f.mem.Register(context.Background(), store.Registration{
		User: store.User{ID: ulid.New(), PhoneHash: randBytes(32)}, IdentityKey: randBytes(32),
		Primary: store.Device{AuthKey: key, RegistrationID: 1}})
	if err != nil {
		f.t.Fatal(err)
	}
	tok, _, err := f.tokens.Issue(auth.Principal{UserID: u.ID, DeviceID: 1}, auth.KeyFingerprint(key))
	if err != nil {
		f.t.Fatal(err)
	}
	return tok
}

func (f *fixture) do(method, url, token string, body []byte, hdr map[string]string) *http.Response {
	f.t.Helper()
	req, err := http.NewRequest(method, url, bytes.NewReader(body))
	if err != nil {
		f.t.Fatal(err)
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		f.t.Fatal(err)
	}
	f.t.Cleanup(func() { resp.Body.Close() })
	return resp
}

func tus(extra map[string]string) map[string]string {
	h := map[string]string{"Tus-Resumable": "1.0.0"}
	for k, v := range extra {
		h[k] = v
	}
	return h
}

func checksum(b []byte) string {
	s := sha256.Sum256(b)
	return "sha256 " + base64.StdEncoding.EncodeToString(s[:])
}

func (f *fixture) create(token string, size int) string {
	f.t.Helper()
	resp := f.do(http.MethodPost, f.srv.URL+"/v1/media/uploads", token, nil, tus(map[string]string{"Upload-Length": strconv.Itoa(size)}))
	if resp.StatusCode != http.StatusCreated || resp.Header.Get("Upload-Expires") == "" {
		f.t.Fatalf("create: %d", resp.StatusCode)
	}
	return resp.Header.Get("Location")
}

func (f *fixture) patch(token, loc string, offset int, chunk []byte, sum string) *http.Response {
	f.t.Helper()
	return f.do(http.MethodPatch, loc, token, chunk, tus(map[string]string{
		"Content-Type": "application/offset+octet-stream", "Upload-Offset": strconv.Itoa(offset), "Upload-Checksum": sum}))
}

func (f *fixture) offset(token, loc string) int {
	f.t.Helper()
	resp := f.do(http.MethodHead, loc, token, nil, tus(nil))
	if resp.StatusCode != http.StatusOK {
		f.t.Fatalf("HEAD %d", resp.StatusCode)
	}
	n, _ := strconv.Atoi(resp.Header.Get("Upload-Offset"))
	return n
}

func (f *fixture) upload(token, loc string, data []byte) {
	f.t.Helper()
	for off := f.offset(token, loc); off < len(data); {
		end := min(off+media.ChunkSize, len(data))
		resp := f.patch(token, loc, off, data[off:end], checksum(data[off:end]))
		if resp.StatusCode != http.StatusNoContent {
			body, _ := io.ReadAll(resp.Body)
			f.t.Fatalf("PATCH at %d: %d %s", off, resp.StatusCode, body)
		}
		off, _ = strconv.Atoi(resp.Header.Get("Upload-Offset"))
	}
}

func (f *fixture) signedURL(token, loc string) string {
	f.t.Helper()
	id := loc[strings.LastIndex(loc, "/")+1:]
	resp := f.do(http.MethodPost, f.srv.URL+"/v1/media/"+id+"/url", token, nil, nil)
	if resp.StatusCode != http.StatusOK {
		f.t.Fatalf("sign: %d", resp.StatusCode)
	}
	var out struct {
		URL       string `json:"url"`
		ExpiresAt int64  `json:"expires_at"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		f.t.Fatal(err)
	}
	if out.ExpiresAt <= f.clock.Unix() {
		f.t.Fatal("URL already expired")
	}
	return out.URL
}

func TestTusDiscovery(t *testing.T) {
	f := newFixture(t, media.NewMemoryBlobs())
	resp := f.do(http.MethodOptions, f.srv.URL+"/v1/media/uploads", "", nil, nil)
	if resp.StatusCode != http.StatusNoContent || resp.Header.Get("Tus-Version") != "1.0.0" ||
		!strings.Contains(resp.Header.Get("Tus-Extension"), "checksum") || resp.Header.Get("Tus-Checksum-Algorithm") != "sha256" ||
		resp.Header.Get("Aether-Chunk-Size") != "65536" {
		t.Fatalf("OPTIONS %d %v", resp.StatusCode, resp.Header)
	}
}

func runResumableFlow(t *testing.T, blobs media.BlobStore) {
	f := newFixture(t, blobs)
	alice, bob := f.user(), f.user()
	data := randBytes(3*media.ChunkSize + 1234)
	loc := f.create(alice, len(data))

	// First chunk, then an "interrupted" client resumes from HEAD.
	if r := f.patch(alice, loc, 0, data[:media.ChunkSize], checksum(data[:media.ChunkSize])); r.StatusCode != http.StatusNoContent || r.Header.Get("Upload-Offset") != "65536" {
		t.Fatalf("first chunk %d", r.StatusCode)
	}
	if got := f.offset(alice, loc); got != media.ChunkSize {
		t.Fatalf("offset %d", got)
	}
	// The download URL is refused until the upload completes.
	id := loc[strings.LastIndex(loc, "/")+1:]
	if r := f.do(http.MethodPost, f.srv.URL+"/v1/media/"+id+"/url", bob, nil, nil); r.StatusCode != http.StatusConflict {
		t.Fatalf("incomplete sign %d", r.StatusCode)
	}
	f.upload(alice, loc, data)

	url := f.signedURL(bob, loc) // recipients mint their own URLs
	resp := f.do(http.MethodGet, url, "", nil, nil)
	got, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != http.StatusOK || !bytes.Equal(got, data) || resp.Header.Get("Accept-Ranges") != "bytes" {
		t.Fatalf("download %d len %d", resp.StatusCode, len(got))
	}
	h := sha256.New()
	for off := 0; off < len(data); off += media.ChunkSize {
		s := sha256.Sum256(data[off:min(off+media.ChunkSize, len(data))])
		h.Write(s[:])
	}
	if resp.Header.Get("Aether-Chunk-Manifest-SHA256") != base64.StdEncoding.EncodeToString(h.Sum(nil)) {
		t.Fatal("manifest digest mismatch")
	}
	etag := resp.Header.Get("ETag")

	// Ranges across chunk boundaries, suffix ranges, and conditional requests.
	for _, rg := range [][2]int{{0, 9}, {65530, 65545}, {media.ChunkSize * 2, len(data) - 1}, {len(data) - 100, len(data) - 1}} {
		r := f.do(http.MethodGet, url, "", nil, map[string]string{"Range": fmt.Sprintf("bytes=%d-%d", rg[0], rg[1])})
		part, _ := io.ReadAll(r.Body)
		if r.StatusCode != http.StatusPartialContent || !bytes.Equal(part, data[rg[0]:rg[1]+1]) ||
			r.Header.Get("Content-Range") != fmt.Sprintf("bytes %d-%d/%d", rg[0], rg[1], len(data)) {
			t.Fatalf("range %v: %d len %d", rg, r.StatusCode, len(part))
		}
	}
	r := f.do(http.MethodGet, url, "", nil, map[string]string{"Range": "bytes=-50"})
	if part, _ := io.ReadAll(r.Body); r.StatusCode != http.StatusPartialContent || !bytes.Equal(part, data[len(data)-50:]) {
		t.Fatalf("suffix range %d", r.StatusCode)
	}
	if r := f.do(http.MethodGet, url, "", nil, map[string]string{"Range": fmt.Sprintf("bytes=%d-", len(data)+10)}); r.StatusCode != http.StatusRequestedRangeNotSatisfiable {
		t.Fatalf("unsatisfiable range %d", r.StatusCode)
	}
	if r := f.do(http.MethodGet, url, "", nil, map[string]string{"If-None-Match": etag}); r.StatusCode != http.StatusNotModified {
		t.Fatalf("conditional %d", r.StatusCode)
	}
	if r := f.do(http.MethodHead, url, "", nil, nil); r.StatusCode != http.StatusOK || r.Header.Get("Content-Length") != strconv.Itoa(len(data)) {
		t.Fatalf("HEAD download %d", r.StatusCode)
	}

	// Signature and expiry enforcement.
	tampered := strings.Replace(url, "sig=", "sig=A", 1)
	if r := f.do(http.MethodGet, tampered, "", nil, nil); r.StatusCode != http.StatusForbidden {
		t.Fatalf("tampered %d", r.StatusCode)
	}
	other := f.create(alice, 10)
	otherID := other[strings.LastIndex(other, "/")+1:]
	if r := f.do(http.MethodGet, strings.Replace(url, id, otherID, 1), "", nil, nil); r.StatusCode != http.StatusForbidden {
		t.Fatalf("signature reused for another id: %d", r.StatusCode)
	}
	*f.clock = f.clock.Add(16 * time.Minute)
	if r := f.do(http.MethodGet, url, "", nil, nil); r.StatusCode != http.StatusGone {
		t.Fatalf("expired URL %d", r.StatusCode)
	}

	// Termination removes chunk objects.
	if r := f.do(http.MethodDelete, loc, bob, nil, tus(nil)); r.StatusCode != http.StatusNotFound {
		t.Fatalf("foreign delete %d", r.StatusCode)
	}
	if r := f.do(http.MethodDelete, loc, alice, nil, tus(nil)); r.StatusCode != http.StatusNoContent {
		t.Fatalf("delete %d", r.StatusCode)
	}
	if r := f.do(http.MethodHead, loc, alice, nil, tus(nil)); r.StatusCode != http.StatusNotFound {
		t.Fatalf("HEAD after delete %d", r.StatusCode)
	}
	for i := range 4 {
		if _, err := blobs.Get(context.Background(), "media/"+id+"/"+strconv.Itoa(i)); err == nil {
			t.Fatalf("chunk %d survived termination", i)
		}
	}
}

func TestResumableUploadAndRangedDownload(t *testing.T) { runResumableFlow(t, media.NewMemoryBlobs()) }

func TestUploadRejections(t *testing.T) {
	blobs := media.NewMemoryBlobs()
	f := newFixture(t, blobs)
	alice, bob := f.user(), f.user()
	chunk := randBytes(media.ChunkSize)
	loc := f.create(alice, 2*media.ChunkSize)

	cases := []struct {
		name   string
		resp   *http.Response
		status int
	}{
		{"no auth", f.do(http.MethodPost, f.srv.URL+"/v1/media/uploads", "", nil, tus(map[string]string{"Upload-Length": "10"})), http.StatusUnauthorized},
		{"no tus header", f.do(http.MethodPost, f.srv.URL+"/v1/media/uploads", alice, nil, map[string]string{"Upload-Length": "10"}), http.StatusPreconditionFailed},
		{"zero length", f.do(http.MethodPost, f.srv.URL+"/v1/media/uploads", alice, nil, tus(map[string]string{"Upload-Length": "0"})), http.StatusBadRequest},
		{"deferred length", f.do(http.MethodPost, f.srv.URL+"/v1/media/uploads", alice, nil, tus(map[string]string{"Upload-Defer-Length": "1"})), http.StatusBadRequest},
		{"too large", f.do(http.MethodPost, f.srv.URL+"/v1/media/uploads", alice, nil, tus(map[string]string{"Upload-Length": strconv.Itoa(media.MaxUploadSize + 1)})), http.StatusRequestEntityTooLarge},
		{"checksum mismatch", f.patch(alice, loc, 0, chunk, checksum(randBytes(8))), 460},
		{"missing checksum", f.patch(alice, loc, 0, chunk, ""), http.StatusBadRequest},
		{"md5 checksum", f.patch(alice, loc, 0, chunk, "md5 AAAA"), http.StatusBadRequest},
		{"wrong offset", f.patch(alice, loc, media.ChunkSize, chunk, checksum(chunk)), http.StatusConflict},
		{"short chunk", f.patch(alice, loc, 0, chunk[:100], checksum(chunk[:100])), http.StatusBadRequest},
		{"oversized chunk", f.patch(alice, loc, 0, append(chunk, 1), checksum(append(chunk, 1))), http.StatusBadRequest},
		{"foreign upload", f.patch(bob, loc, 0, chunk, checksum(chunk)), http.StatusNotFound},
		{"bad id", f.patch(alice, f.srv.URL+"/v1/media/uploads/nope", 0, chunk, checksum(chunk)), http.StatusNotFound},
		{"content type", f.do(http.MethodPatch, loc, alice, chunk, tus(map[string]string{"Upload-Offset": "0", "Upload-Checksum": checksum(chunk)})), http.StatusUnsupportedMediaType},
		{"unsigned download", f.do(http.MethodGet, f.srv.URL+"/v1/media/"+ulid.New().String(), "", nil, nil), http.StatusForbidden},
	}
	for _, c := range cases {
		if c.resp.StatusCode != c.status {
			t.Errorf("%s: %d want %d", c.name, c.resp.StatusCode, c.status)
		}
	}
	if blobs.Len() != 0 {
		t.Fatalf("rejected chunks were stored: %d", blobs.Len())
	}
	// Completed uploads accept no more data.
	small := f.create(alice, 5)
	f.upload(alice, small, []byte("hello"))
	if r := f.patch(alice, small, 5, []byte("x"), checksum([]byte("x"))); r.StatusCode != http.StatusConflict {
		t.Fatalf("patch after completion %d", r.StatusCode)
	}
	// Expired uploads are gone.
	*f.clock = f.clock.Add(media.Retention + time.Hour)
	if r := f.do(http.MethodHead, small, alice, nil, tus(nil)); r.StatusCode != http.StatusGone {
		t.Fatalf("expired upload %d", r.StatusCode)
	}
}

func TestSignerConstantTimeVerify(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	s := media.NewSigner([]byte("k"), time.Minute, func() time.Time { return now })
	id := ulid.New()
	q, exp := s.Sign(id)
	parts := strings.Split(q, "&")
	expStr, sig := strings.TrimPrefix(parts[0], "exp="), strings.TrimPrefix(parts[1], "sig=")
	if err := s.Verify(id, expStr, sig); err != nil || exp.Unix() != now.Add(time.Minute).Unix() {
		t.Fatal(err)
	}
	if err := s.Verify(id, strconv.FormatInt(exp.Unix()+3600, 10), sig); err != media.ErrURLSignature {
		t.Fatal("extended expiry accepted")
	}
	if err := media.NewSigner([]byte("other"), time.Minute, nil).Verify(id, expStr, sig); err != media.ErrURLSignature {
		t.Fatal("foreign key accepted")
	}
}

func TestIntegrationMinIOBlobs(t *testing.T) {
	if os.Getenv("AETHER_IT") != "1" {
		t.Skip("set AETHER_IT=1 with `docker compose up -d minio minio-init` to run MinIO integration tests")
	}
	env := func(k, def string) string {
		if v := os.Getenv(k); v != "" {
			return v
		}
		return def
	}
	ctx := context.Background()
	blobs, err := media.NewMinIOBlobs(ctx, media.MinIOConfig{
		Endpoint:  env("AETHER_S3_ENDPOINT", "localhost:9000"),
		AccessKey: env("AETHER_S3_ACCESS_KEY", "aether"),
		SecretKey: env("AETHER_S3_SECRET_KEY", "aether-dev-secret"),
		Bucket:    env("AETHER_S3_BUCKET", "aether-media"),
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := blobs.Ping(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := blobs.Get(ctx, "media/does-not-exist/0"); err != media.ErrBlobNotFound {
		t.Fatalf("missing object: %v", err)
	}
	runResumableFlow(t, blobs)
}

// Account deletion erases the chunk bytes and rows of every upload of the account, and nothing else.
func TestPurgeAccountDeletesOnlyTheOwnersUploads(t *testing.T) {
	blobs := media.NewMemoryBlobs()
	f := newFixture(t, blobs)
	alice, bob := f.user(), f.user()
	data := randBytes(media.ChunkSize + 100)
	first, second, kept := f.create(alice, len(data)), f.create(alice, 10), f.create(bob, len(data))
	f.upload(alice, first, data)
	f.upload(alice, second, data[:10])
	f.upload(bob, kept, data)
	if blobs.Len() != 5 {
		t.Fatalf("stored chunks %d", blobs.Len())
	}
	owner, _, err := f.tokens.Verify(alice)
	if err != nil {
		t.Fatal(err)
	}
	n, err := f.media.PurgeAccount(context.Background(), owner.UserID)
	if err != nil || n != 3 {
		t.Fatalf("purged %d, %v", n, err)
	}
	if blobs.Len() != 2 {
		t.Fatalf("chunks left %d, want bob's 2", blobs.Len())
	}
	if ids, err := f.mem.MediaOwnedBy(context.Background(), owner.UserID); err != nil || len(ids) != 0 {
		t.Fatalf("rows left %v %v", ids, err)
	}
	if f.offset(bob, kept) != len(data) {
		t.Fatal("bob's upload damaged")
	}
	if n, err := f.media.PurgeAccount(context.Background(), owner.UserID); err != nil || n != 0 {
		t.Fatalf("second purge %d, %v", n, err)
	}
}

// Expired uploads leave the blob store and the database; live ones stay.
func TestReapExpiredRemovesOnlyExpiredUploads(t *testing.T) {
	blobs := media.NewMemoryBlobs()
	f := newFixture(t, blobs)
	alice := f.user()
	data := randBytes(media.ChunkSize + 100)
	old := f.create(alice, len(data))
	f.upload(alice, old, data)
	*f.clock = f.clock.Add(20 * 24 * time.Hour)
	recent := f.create(alice, 10)
	f.upload(alice, recent, data[:10])
	ctx := context.Background()
	if n, err := f.media.ReapExpired(ctx, 16); err != nil || n != 0 {
		t.Fatalf("nothing has expired yet: %d, %v", n, err)
	}
	*f.clock = f.clock.Add(11 * 24 * time.Hour)
	if n, err := f.media.ReapExpired(ctx, 16); err != nil || n != 1 {
		t.Fatalf("reaped %d, %v", n, err)
	}
	if blobs.Len() != 1 {
		t.Fatalf("chunks left %d, want the recent upload's 1", blobs.Len())
	}
	if f.offset(alice, recent) != 10 {
		t.Fatal("the recent upload was damaged")
	}
	if n, err := f.media.ReapExpired(ctx, 16); err != nil || n != 0 {
		t.Fatalf("second pass %d, %v", n, err)
	}
}
