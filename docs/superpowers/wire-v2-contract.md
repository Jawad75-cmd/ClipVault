# Wire V2 exact interoperability contract (implemented local contract)
No V1 fallback. Pairing links/keys remain unchanged; transport peers must both upgrade.
TCP client writes ASCII CVP2 (4 bytes) + random client nonce (32). Server reads/requires CVP2 then client nonce, responds CVP2 + random server nonce (32). Invalid/missing signature yields clear protocol-2/update error, no metadata/invitations.
master = HMAC-SHA256(pairingKey, ASCII("ClipVault-Wire-v2\0") || clientNonce || serverNonce).
client->server key = HMAC-SHA256(master, ASCII("client-to-server")); reverse key uses ASCII("server-to-client").
Per direction, unsigned frame sequence starts 0 and increments ONLY after successful encrypt/decrypt. Nonce = 4 zero bytes || uint64-big-endian(sequence), transmitted and checked exactly.
AAD = ASCII("CVP2") || clientNonce || serverNonce || directionByte (0 client->server,1 reverse) || uint64-big-endian(sequence) || UTF8(context).
Frames retain int32-big-endian length + nonce(12) + tag(16) + ciphertext. Max total payload frame = 4 MiB.
Control JSON context = empty string. Binary chunk context = lowercase UUID-D item ID + ":" + decimal byte offset, first offset zero. Global sequence also binds chunk order to item headers and done records. CHUNK=49152; MaxBinary=5GiB.
Item JSON adds PayloadSha256 = 64 hex SHA256 of exact wire payload bytes (ZIP bytes for Folder), distinct from ContentHash. Binary, non-deleted/non-purged, !MetadataOnly packets REQUIRE that hash, including Length=0; receiver hashes/drains all bytes and verifies before import/completion. MetadataOnly and text/deletion carry Length=0. Partial temp data is always removed, old snapshot retained. No completion report on verification failure.
Handshake read deadline = 5s incoming, 10s outgoing; Windows authenticated session deadline is 3h; Android authenticated socket read timeout is 3h. Android admits at most 4 pending handshakes and 8 total inbound workers/sockets, using a bounded executor. Reservations released in every path; stop/unpair closes pending sockets too.

Binary receivers send an authenticated control JSON Type=payload-ok, Item={Id}, PayloadSha256 after digest verification/import-or-stale-discard. This includes empty binaries and validated skipped payloads. Sender MUST read and validate that ACK before marking upload completed. No ACK for metadata-only, text, or deletion.


Authorization and scheduling: incoming sockets are tracked from accept; ordinary manifests require a valid trusted ReturnLink. Outgoing sockets are tracked before connect/handshake/snapshot, selected-peer unpair cancels them, and authorization epoch/current pairing are rechecked before creating/sending a manifest/current invitation. Bilateral unpair preserves unrelated relationships; the saved departure queue is distinct from mesh-wide revocation fields. Automatic history synchronization remains event-driven from committed local revisions; import/read/maintenance do not generate echo work. A departure-only retry timer is not periodic history synchronization.

Verification status: isolated C# and Kotlin checks, real local TCP peers and physical Windows ↔ SM-G770F round trips passed. The phone run compared file SHA-256 and folder trees, including empty files/directories and Arabic paths, and verified inbound recovery and a valid authenticated payload paused 6.2 seconds. S25/SM-S931B was excluded. See the dated verification report for scope and remaining limits.
