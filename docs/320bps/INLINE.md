# Small object retrieval

The range fetcher offers `Aether-Object: inline-v1` on the existing authenticated URL request for a single chunk of 1–1024 ciphertext bytes. Rust checks completion and serves the signed GET internally with no forwarded request headers. A successful inline response echoes the mode, carries octet-stream bytes and forbids caching by HTTP intermediaries. Android requires exactly the expected ciphertext length before the ordinary authenticated decryption and cache path. It never treats those bytes as a signed URL.

The offer reveals the small-size class to the gateway, which already holds the object's length. Combining requests changes traffic timing and does not conceal object access. The gateway sees ciphertext. Neither credentials nor signed links belong in traces.

Older gateways can ignore the offer. Omitting it or disabling the inline branch on Rust restores the original JSON grant and separate ranged GET. Existing clients and larger files continue to use signed URLs. This is a transport experiment. Playback after process death and delivery under impairment require separate evidence.

## Encrypted message copy

In warm run 52266590315, the receiver observed the document at 27.652 s. Its two new connections failed during setup. Even a single HTTP exchange depends on TLS completing.

MediaAttachment field 18 can carry the exact encrypted chunk already uploaded for one experimental document of up to 1008 plaintext bytes. The cap includes a 16-byte tag. No second encryption or key generation occurs. This increases the size of the sealed message and gives a recipient who has the envelope the ciphertext even if the server subsequently expires the media. The ordinary upload and remote pointer remain required. Older clients ignore the field. Albums and view-once messages are excluded.

Each direction keeps at most 16 temporary copies by attachment ID and remote ULID in memory with no media keys. Eviction or process death before a completed download leaves the HTTP path. A copy is tried only by the explicit file downloader. It must authenticate with the regular chunk reader and pass the pointer digest before the file is published. Invalid copies fall back to the remote object. Reopening a completed file and restarting during transfer are separate tests.
