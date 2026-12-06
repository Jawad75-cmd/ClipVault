# Trusted-device mesh and direct synchronization — current handoff

This historical filename refers to **mesh schema version 1**, not to the transport version. Both Windows and Android sources implement **Wire V2**. Wire V1 peers must upgrade; no weaker fallback is negotiated. Source of truth: `PeerSyncService*.cs`, Android `peer/PeerSyncManager.kt` / `WireV2.kt`, and the [exact wire contract](../../docs/superpowers/wire-v2-contract.md).

## Direct trust and discovery

Pair A with B and B with C. Authenticated manifests can introduce A and C, which save the advertised invitations and connect directly when reachable. Introductions delegate trust to other mesh members. No cloud account, cloud synchronization, backend or Internet relay/NAT traversal is part of this implementation. A live introducer is unnecessary after valid discovery. An offline peer requires a later connection/event or explicit retry; do not promise periodic history retries.

Text, Pictures and Files have independent synchronized controls. Local enabling of Text asks for consent on the originating device. Applying an authenticated trusted control updates the receiving device without a second local consent prompt or an echo revision. Pairing media does not force text sharing.

## Identity and stored capabilities

- Persist a random 32-byte stable device identity as 64 uppercase hex characters. Names, addresses and inbound AES keys are not identities.
- Invitations use `clipvault://pair?host=IP&port=PORT&key=BASE64URL&device=DEVICE_ID`. The 32-byte AES key is a secret pairing capability; never log it.
- A capability rotation retains identity. Explicit reset/re-enrollment can issue a fresh identity. Invitations without a valid device field use the SHA-256 fingerprint of the decoded key as their legacy identity; that parsing compatibility does not enable Wire V1 transport.
- Reject duplicate invitation query names. Discover only accepted LAN IPv4/loopback addresses, ignore self/retired/removed invitations, and deduplicate by identity and key.
- Store Windows settings with DPAPI and Android settings using the existing protected storage. Preserve endpoint freshness, source labels, departure records and key retirement state across restart.

## Wire V2 integrity and compatibility

TCP client and server exchange `CVP2` plus fresh 32-byte challenges. HMAC-SHA-256 derives separate direction keys from the pairing capability and both challenges. Each AES-GCM frame authenticates both challenges, direction and monotonic frame sequence. Binary chunk AAD additionally includes item UUID and byte offset. Reordered, duplicated, omitted, spliced or modified frames cannot be accepted as the intended stream.

A binary item header includes `PayloadSha256`, the SHA-256 of the exact wire bytes. For folders this hashes the ZIP bytes. It is **separate from `ContentHash`**, whose existing text/snapshot/source identity semantics continue to support deduplication and metadata-only reuse. Ordinary binary transfers, including empty binaries, require the wire digest. Text, deletion and metadata-only updates carry no binary body.

The receiver drains/hashes the declared body, rejects invalid chunk sizes or digest mismatches, and imports only verified staging data. Temporary data is cleaned on failure/cancellation while a valid prior snapshot is retained. Import still rechecks local modification clocks, tombstones and erase cutoffs in its final transaction. Folder ZIPs retain empty and nested empty directories; extraction retains path and size protections.

For each complete non-metadata-only binary, the receiver sends authenticated `payload-ok` with the matching item ID and digest after verification and import-or-stale/filtered discard. The sender validates this response before marking upload complete. This acknowledgement certifies verified wire delivery; it does not claim that a newer local item was overwritten or that a paused/filtered item was retained. No acknowledgement is sent for a partial or invalid payload.

A wrong/missing `CVP2` signature is rejected with an update requirement. Existing invitation formats and mesh field compatibility do not authorize an old frame codec. Upgrade both peers together.

## Manifest schema and limits

JSON field names remain case-sensitive PascalCase. `ReturnLink`, `DeviceName`, content controls and `Items` retain their meaning. Ordinary incoming sync requires a valid reciprocal invitation identifying a saved trusted device; explicit new pairing uses the explicit pairing path. Missing/invalid `ReturnLink` is rejected before metadata or a current invitation is disclosed.

Mesh schema fields are `MeshVersion: 1`, `MeshPeers` (`Link`, `Name`, `UpdatedAtUtc`), `MeshRevoked` (historic mesh-wide revoked identities) and `MeshRetired` (retired key fingerprints). Windows advertises up to 128 descriptors including itself, stores up to 127 discovered remote members, and bounds revocation/retirement sets at 4096. Validate enclosing authenticated data before merging; malformed or oversized announcements are rejected. Ignore stale endpoints and timestamps more than five minutes in the future. A peer without mesh fields can still use compatible direct Wire V2; it receives no inferred unsupported mesh behavior.

## Bilateral unpairing, reset and active sessions

**Remove one device ends only the selected relationship.** If A unpairs B, A and B remove each other while B–C and A–C relationships remain intact. Do not implement this UI action by broadcasting a mesh-wide ban or rotating every unrelated device. Keep existing compatibility handling for historical `MeshRevoked` announcements separate from the bilateral departure path.

Before removing a peer, persist an authenticated departure notice and the delivery information needed to contact it. Rotate the local inbound capability, remember the ended relationship, and reject stale gossip/invitations. Match acknowledgements to their notice IDs and remove only the acknowledged notice. Windows retries this saved control queue every 20 seconds while notices remain; this is not an idle history-sync scheduler. A fresh explicit pairing with a fresh valid invitation remains possible; delayed departures must not undo a newer explicit pairing.

Track incoming sockets from acceptance, including sessions waiting for their first authenticated manifest. Unpair invalidates the inbound authorization epoch and closes pending sockets before a replacement invitation becomes visible. Outgoing connections must also be tracked before connect/handshake/snapshot preparation; selected-peer cancellation and a final epoch/current-pairing check prevent a suspended outgoing task from revealing the newly rotated invitation after unpair. Authorized transfers keep fixed per-session keys; never switch frame keys midstream.

Unpair All persists departures, clears local relationships and rotates local identity/key. Recipients remove the departing device and retain their unrelated relationships and local history. Unpairing does not erase already received data. Erase All Stored Content is a separate authenticated operation with a durable cutoff and the peers paired when it was confirmed.

## Resource bounds and event-driven history sync

Handshake deadlines are 5 seconds incoming and 10 seconds outgoing. Windows authenticated sessions have a three-hour session deadline; Android switches authenticated socket reads to its long three-hour timeout. Android admits at most four pending handshakes and eight total inbound sockets/workers with a bounded executor; reservations are released on every exit and shutdown/unpair closes pending sockets.

Committed local history changes advance durable pending revisions and request debounced sync. Import/read/maintenance paths must not advance that local journal or trigger an echo. Preserve pending revisions on network failure/restart and acknowledge only revisions covered by successful synchronization. Do not add a periodic clipboard-sync timer or a SQLite file watcher. Membership/control events and explicit user retry can request additional attempts.

Per-peer/item/direction reservations prevent duplicate binary work from overlapping stale manifests while allowing different destinations concurrently. Release failures/cancellations for retry. Metadata-only reorder can reuse a matching existing payload, and a fresh same-version sync can repair a missing payload.

## Verification and remaining device work

Implemented local behavior is covered by executable Windows frame/digest/ACK/cancellation/unpair checks, isolated real TCP MeshChecks, and Kotlin wire/admission/archive checks. Windows regression fixtures also cover local mutation/import safeguards and paged UI behavior. Tests use separate storage and invitations; builds alone do not demonstrate transport or device results.

Still required when the permitted Samsung SM-G770F becomes reachable: actual Windows ↔ Android Wire V2 transfer in both directions, large and empty files, archive tree round-trip, protocol-mismatch UI, unpair/re-pair across restart, idle admission recovery and slow authenticated transfer. Device/lifecycle/performance observations must be reported separately from local fixture results. Do not use the Galaxy S25 / SM-S931B or production pairings/history for these checks.
