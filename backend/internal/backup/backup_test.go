package backup

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/aether/backend/internal/auth"
	"github.com/aether/backend/internal/httpx"
	"github.com/aether/backend/internal/media"
	"github.com/aether/backend/internal/ulid"
)

// fakeAuthn authenticates "Bearer <ulid>" as that user (device 1).
func fakeAuthn(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		id, err := ulid.Parse(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer "))
		if err != nil {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		next.ServeHTTP(w, r.WithContext(auth.WithPrincipal(r.Context(), auth.Principal{UserID: id, DeviceID: 1})))
	})
}

type client struct {
	t    *testing.T
	srv  *httptest.Server
	user string
}

func (c client) do(method, path string, body []byte) (int, []byte) {
	c.t.Helper()
	req, _ := http.NewRequest(method, c.srv.URL+path, bytes.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+c.user)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		c.t.Fatal(err)
	}
	defer res.Body.Close()
	b, _ := io.ReadAll(res.Body)
	return res.StatusCode, b
}

func setup(t *testing.T) (client, client, *media.MemoryBlobs) {
	blobs := media.NewMemoryBlobs()
	mux := http.NewServeMux()
	(&Service{Objects: blobs}).Routes(mux, fakeAuthn)
	srv := httptest.NewServer(httpx.RejectDotSegments(mux))
	t.Cleanup(srv.Close)
	return client{t, srv, ulid.New().String()}, client{t, srv, ulid.New().String()}, blobs
}

func TestPutGetHeadListAreIsolatedPerAccount(t *testing.T) {
	alice, bob, blobs := setup(t)
	chunk := bytes.Repeat([]byte{7}, 3<<20)
	if code, _ := alice.do("PUT", "/v1/backup/objects/chunk/ab12", chunk); code != 204 {
		t.Fatalf("put: %d", code)
	}
	if code, _ := alice.do("PUT", "/v1/backup/objects/manifest/ff00", []byte("sealed")); code != 204 {
		t.Fatalf("put manifest: %d", code)
	}
	if code, body := alice.do("GET", "/v1/backup/objects/chunk/ab12", nil); code != 200 || !bytes.Equal(body, chunk) {
		t.Fatalf("get: %d len=%d", code, len(body))
	}
	if code, _ := alice.do("HEAD", "/v1/backup/objects/chunk/ab12", nil); code != 200 {
		t.Fatalf("head existing: %d", code)
	}
	if code, _ := alice.do("HEAD", "/v1/backup/objects/chunk/0000", nil); code != 404 {
		t.Fatalf("head missing: %d", code)
	}
	code, body := alice.do("GET", "/v1/backup/list?prefix=chunk/", nil)
	var listed listResponse
	if code != 200 || json.Unmarshal(body, &listed) != nil || len(listed.Names) != 1 || listed.Names[0] != "chunk/ab12" {
		t.Fatalf("list: %d %s", code, body)
	}
	if code, _ := bob.do("GET", "/v1/backup/objects/chunk/ab12", nil); code != 404 {
		t.Fatalf("other account read alice's chunk: %d", code)
	}
	code, body = bob.do("GET", "/v1/backup/list?prefix=", nil)
	if code != 200 || strings.TrimSpace(string(body)) != `{"names":[]}` {
		t.Fatalf("bob's listing leaked: %s", body)
	}
	if blobs.Len() != 2 {
		t.Fatalf("stored %d objects", blobs.Len())
	}
}

func TestRejectsBadNamesOversizeAndAnonymous(t *testing.T) {
	alice, _, _ := setup(t)
	for _, name := range []string{"chunk/../x", "Chunk/AB", "chunk/a b", "chunk/"} {
		if code, _ := alice.do("PUT", "/v1/backup/objects/"+name, []byte("x")); code != 400 && code != 404 {
			t.Fatalf("name %q accepted: %d", name, code)
		}
	}
	if code, _ := alice.do("PUT", "/v1/backup/objects/chunk/big", make([]byte, MaxObjectSize+1)); code != 413 {
		t.Fatalf("oversize: %d", code)
	}
	anon := client{alice.t, alice.srv, "nobody"}
	if code, _ := anon.do("GET", "/v1/backup/list", nil); code != 401 {
		t.Fatalf("anonymous list: %d", code)
	}
}

// Account deletion erases the whole backup namespace of the account, in batches, and nothing else.
func TestPurgeAccountErasesOnlyThatNamespace(t *testing.T) {
	alice, bob, blobs := setup(t)
	for i := range purgeBatch + 5 {
		name := fmt.Sprintf("/v1/backup/objects/chunk/%04x", i)
		if code, _ := alice.do("PUT", name, []byte{1}); code != 204 {
			t.Fatalf("put %d: %d", i, code)
		}
	}
	if code, _ := bob.do("PUT", "/v1/backup/objects/manifest/aa", []byte("sealed")); code != 204 {
		t.Fatal("bob put")
	}
	owner, err := ulid.Parse(alice.user)
	if err != nil {
		t.Fatal(err)
	}
	n, err := (&Service{Objects: blobs}).PurgeAccount(t.Context(), owner)
	if err != nil || n != purgeBatch+5 {
		t.Fatalf("purged %d, %v", n, err)
	}
	if code, body := alice.do("GET", "/v1/backup/list", nil); code != 200 || !strings.Contains(string(body), `"names":[]`) {
		t.Fatalf("alice list after purge: %d %s", code, body)
	}
	if code, body := bob.do("GET", "/v1/backup/objects/manifest/aa", nil); code != 200 || string(body) != "sealed" {
		t.Fatalf("bob's backup damaged: %d", code)
	}
}

// Deleting an object is per account and idempotent, so clients can retire old backup generations.
func TestDeleteRemovesOnlyTheCallersObject(t *testing.T) {
	alice, bob, blobs := setup(t)
	for _, c := range []client{alice, bob} {
		if code, _ := c.do("PUT", "/v1/backup/objects/chunk/ab12", []byte("x")); code != 204 {
			t.Fatalf("put: %d", code)
		}
	}
	for i := 0; i < 2; i++ {
		if code, _ := alice.do("DELETE", "/v1/backup/objects/chunk/ab12", nil); code != 204 {
			t.Fatalf("delete %d: %d", i, code)
		}
	}
	if code, _ := alice.do("HEAD", "/v1/backup/objects/chunk/ab12", nil); code != 404 {
		t.Fatalf("alice's object survived: %d", code)
	}
	if code, _ := bob.do("HEAD", "/v1/backup/objects/chunk/ab12", nil); code != 200 {
		t.Fatalf("bob's object deleted: %d", code)
	}
	if code, _ := alice.do("DELETE", "/v1/backup/objects/Chunk/AB", nil); code != 400 {
		t.Fatalf("bad name: %d", code)
	}
	anon := client{alice.t, alice.srv, "nobody"}
	if code, _ := anon.do("DELETE", "/v1/backup/objects/chunk/ab12", nil); code != 401 {
		t.Fatalf("anonymous delete: %d", code)
	}
	if blobs.Len() != 1 {
		t.Fatalf("stored %d objects", blobs.Len())
	}
}
