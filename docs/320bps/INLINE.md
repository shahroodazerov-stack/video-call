# Small object retrieval

The range fetcher offers `Aether-Object: inline-v1` on the existing authenticated URL request for a single chunk of 1–1024 ciphertext bytes. Rust checks completion and serves the signed GET internally with no forwarded request headers. A successful inline response echoes the mode, carries octet-stream bytes and forbids caching by HTTP intermediaries. Android requires exactly the expected ciphertext length before the ordinary authenticated decryption and cache path. It never treats those bytes as a signed URL.

The offer reveals the small-size class to the gateway, which already holds the object's length. Combining requests changes traffic timing and does not conceal object access. The gateway sees ciphertext. Neither credentials nor signed links belong in traces.

Older gateways can ignore the offer. Omitting it or disabling the inline branch on Rust restores the original JSON grant and separate ranged GET. Existing clients and larger files continue to use signed URLs. This is a transport experiment. Playback after process death and delivery under impairment require separate evidence.
