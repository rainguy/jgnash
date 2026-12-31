# Remote multi-user mode security

Status: implemented in the modernization line ([ADR 0009](../adr/0009-secure-remote-mode.md), superseding [ADR 0005](../adr/0005-remote-security.md))

This document describes the shared security posture for jGnash remote multi-user mode. It covers the database service, message bus, distributed locks, attachment transfer, authentication and authorization, and authenticated remote shutdown. The legacy password-derived transport and plaintext database paths are removed from the current remote implementation and are not accepted as a fallback.

## Threat model and controls

### Trust boundaries

| Component | Boundary | Assets and privileged operations | Primary controls |
|---|---|---|---|
| Database service | External TCP port (TLS 1.3 JDBC gateway) and loopback-only internal database backend | Financial data, SQL execution, database password | TLS 1.3 mutual authentication, `DATA` capability, endpoint validation, per-identity/IP connection-attempt throttle, loopback-only backend, bounded relay queue, certificate-identity relay fencing before lock release, admission-reserved bounded fail-closed fence teardown/callbacks |
| Message bus | External TCP port (TLS 1.3) | Change notifications, database metadata, shutdown requests | TLS 1.3 mutual authentication, `BUS` capability, server-only metadata opcodes, validated XML, authenticated origin broadcast, terminal-gated ordered session work, bounded listener handoff, `SHUTDOWN` capability for shutdown |
| Distributed locks | External TCP port (TLS 1.3) | Cross-client lock ownership and progress | TLS 1.3 mutual authentication, `LOCK` capability, session-bound owner tokens, bounded pending requests and waits, bounded active lock names, total entries, live/pending owners, and per-owner hold depth with idle reclamation, session-indexed stale-lock cleanup on disconnect, shutdown-routed session fencing, granting-generation unlock pinning, exactly-once generation resource reaping, disconnect-aborted stalled handshakes, connection-generation invalidation with a database-tunnel fence, server asynchronous certificate-identity JDBC relay and backend-session barrier fence before lock release, fail-closed lock retention when the fence is unconfirmed |
| Attachment transfer | External TCP port (TLS 1.3) and server attachment directory | User files, filesystem integrity, disk space, memory | TLS 1.3 mutual authentication, `ATTACHMENT` capability, path-safe store, symlink refusal, atomic finalization, bounded sizes/concurrency/timeouts, bounded outbound byte budget and flow-controlled downloads, bounded off-event-loop cleanup and worker permits, shared per-root permit runtime across restarts with idle runtime eviction and serialized/coalesced staging sweeps, portable ASCII namespace and private staging directory with durable journaled migration, always case-folded cross-store upload/delete target reservation, bounded client frame queue with read pause/resume, owner-only permissions where supported |
| Authentication and authorization | Every external connection | Identities and capabilities | Explicit PKCS#12 identity and trust stores, strict certificate validation, explicit fingerprint policy, default deny, per-operation authorization |
| Remote shutdown | Message bus channel | Server lifecycle | Authenticated `BUS`/`SHUTDOWN` capability, explicit acknowledgement (`OK`/`DENIED`) confirmed by bounded flow-controlled write before broadcast/shutdown, unconfirmed or denied requests aborting without consuming shutdown state, an `INDETERMINATE` acknowledgement fencing the session without broadcast/shutdown, and a single terminal write decision so a late acknowledgement never reports `OK` |
| Replay, downgrade, tampering, truncation, brute force | All channels | Session integrity and availability | TLS 1.3 only, no plaintext/TLS 1.2 fallback, versioned protocol envelope, monotonic sequence checks, direction/channel/session/opcode checks, frame and payload bounds, connection limits, unauthenticated handshake quota, failed-authentication backoff, database attempt throttle |

### Shared security posture

- Every externally reachable service requires TLS 1.3 mutual authentication. There is no plaintext or TLS 1.2 fallback.
- Server startup fails closed unless a complete server TLS and authorization policy configuration is supplied. Client remote connections fail closed unless an explicit client identity and trust configuration is available. A client configuration must not contain a server authorization policy.
- Authentication uses the configured PKCS#12 key and trust stores only. System trust stores are not consulted.
- Authorization is an explicit fingerprint policy with capabilities `DATA`, `BUS`, `LOCK`, `ATTACHMENT`, and `SHUTDOWN`. Unknown certificates are denied. Capabilities are checked at handshake and again for each operation.
- Protocol version negotiation is strict: `JGNASH-REMOTE/1` and `JGNASH-FRAME/1` only. Unsupported versions, malformed frames, replayed or out-of-order sequences, wrong directions/channels/sessions, and direction-forbidden opcodes terminate the connection.
- All services share connection limits, unauthenticated handshake quotas, frame/message bounds, handshake/heartbeat timeouts, and per-IP failed-authentication exponential backoff. Failed-authentication tracking is bounded and removes expired entries; eligibility (next allowed retry or block end) and the failure streak expire separately, with the streak ending only a quiet period after eligibility ends so capped cooldowns do not reset consecutive failures. Active backoff and blocking are preserved. Database connection attempts also have a gateway-side token-bucket throttle independent of JDBC authentication outcome.
- Secrets are not logged. Database passwords are supplied separately from JDBC URLs and are not included in configuration `toString()` output or diagnostics.

## TLS and certificate validation

- Provider: JDK JSSE.
- Protocol: `TLSv1.3` only, explicitly set on both client and server engines/sockets.
- Key and trust stores: explicit PKCS#12 files with passwords supplied directly, from an environment variable, or from a password file.
- Client endpoint identification: `HTTPS` endpoint identification is mandatory, in addition to explicit certificate validation.
- Certificate validation on both peers:
  - certificate chain must validate against the configured trust store;
  - certificate must be within its validity period;
  - leaf certificate must be an end-entity certificate (not a CA);
  - `keyUsage` must allow digital signature;
  - extended key usage must contain `serverAuth` for servers and `clientAuth` for clients.
- Every connection, including TLS 1.3 resumed sessions, performs a fresh protocol hello/welcome, receives a new random single-use session identifier, starts sequence numbering at one, and rechecks the peer certificate against the current authorization policy.
- Standard JSSE TLS 1.3 session resumption is permitted. Early data (0-RTT) is not enabled or supported. Do not interpret `SSLSessionContext` cache size/timeouts as a way to disable resumption; the security properties above do not depend on disabling standard resumption.
- Certificate revocation is not implemented in this version. Rotate compromised certificates by updating the trust store and/or authorization policy and restarting the affected services.

## Protocol

### Handshake and envelope

After the TLS handshake, each non-database channel performs:

1. Client hello: `JGNASH-REMOTE/1 HELLO <channel> <nonce>`
2. Server welcome: `JGNASH-REMOTE/1 WELCOME <sessionId> <serverNonce>`

The server assigns a random 128-bit `sessionId` as 32 lowercase hexadecimal characters. Subsequent frames use:

```text
JGNASH-FRAME/1 <C|S> <channel> <sessionId> <sequence> <opcode> <base64-payload>
```

- Direction is `C` for client frames and `S` for server frames; each peer rejects the opposite direction.
- Channel must match the connection (`BUS`, `LOCK`, or `ATTACHMENT`).
- Session identifier must match the server-assigned session identifier for that connection.
- Sequence is a strictly increasing 64-bit positive integer. A repeated or lower sequence terminates the connection.
- Opcodes are validated against the direction and channel allowlist.
- Payload and frame sizes are bounded by configured limits.
- The frame decoder rejects truncated, malformed, oversized, and invalid-base64 frames.

### Message bus

- `BUS_DATABASE` and `BUS_TYPE` are server-only metadata opcodes sent after session establishment. Clients cannot inject them.
- `BUS_MESSAGE` payload must be valid UTF-8 and valid bounded message XML. A bounded, entity-safe SAX parser validates a strict positional schema (`Message` root with exactly `channel`, `event`, `source` as a canonical UUID, and `properties` containing typed, duplicate-free `property key/type/uuid` empty elements), disallows DOCTYPE/external entities/XInclude/DTD expansion, and enforces depth, element, field-length, property-count, and byte limits before any object resolution. It enforces an explicit allowlist of remote data-refresh channel/event pairs with their exact required property sets, including both `BUDGET` and `ACCOUNT` for `BUDGET_GOAL_UPDATE`; `SYSTEM` and local-only lifecycle events (including `*_FAILED` events) are rejected.
- Remote messages are encoded and decoded by a narrowly typed codec that emits and consumes only the strict schema above and resolves each property through the expected stored-object class and UUID in the receiving engine; generic XML/class-name deserialization (XStream) is not used for remote messages. Clients apply the same allowlist and strict decode before dispatch and filter non-remote events out of outbound messages; unknown or unavailable objects fail closed.
- The server stamps the authenticated origin session id into broadcasts: `BUS_MESSAGE` payload is `<originSessionId> <messageXml>`. Clients ignore their own messages by comparing the server-stamped origin session id with their own session identifier, not by trusting client-supplied XML fields.
- Server broadcast validation/propagation and client ingress parsing each run off the Netty event loop on a dedicated single-worker executor with a bounded queue (256 pending messages, abort policy). Server per-session work is terminal-gated and preserves arrival order: queued messages and shutdown requests are discarded after a protocol failure or overload, and shutdown acknowledgement and side effects run only after earlier queued messages from that session. Queue saturation invokes an explicit overload path that closes the session without recording a failed-authentication event, so load shedding cannot charge shared IP authentication backoff. The server notifies local listeners with the validated XML only after strict schema validation; network-origin client dispatch uses a bounded listener handoff queue (256) whose saturation reports overload to the session. Local and remote event dispatch share one unbounded single-worker FIFO dispatcher, so local events run asynchronously off the producer thread and never overtake earlier queued events, while remote admission is separately capped at 256 pending events and rejects beyond that cap. Server per-session bus state is retained by queued tasks and removed from the live session map when the session closes, so a late failure after close cannot reinsert a permanent terminated entry.
- `BUS_SHUTDOWN` requires the `SHUTDOWN` capability (in addition to `BUS` for the channel) and is answered with `BUS_SHUTDOWN_ACK` carrying `OK` or `DENIED`. A `BUS`-only identity is denied. Acknowledgement work is bounded by a server-wide permit pool sized to the total connection limit. The acknowledgement is written with the session's bounded flow-controlled send and confirmed before the server broadcasts `BUS_SHUTTING_DOWN` with an empty payload and invokes the shutdown callback. If the acknowledgement cannot be queued, is rejected, or times out, no broadcast or shutdown occurs and the server remains available for a later authorized request; the request does not consume the single-shutdown state. Outbound flow-controlled writes return `COMMITTED`, `ABORTED`, or `INDETERMINATE`: a write still queued when its deadline elapses is cancelled and aborted and releases its reservation before it can reach the transport; an already-submitted write whose deadline elapses requests transport close and resolves only when the actual write future settles (a late success during graceful close is reported as committed after its bytes are forwarded to the peer) or the transport is fully closed with the write still unresolved (aborted). Terminal close waiting is bounded: if graceful close fails or does not settle while the channel remains active, termination escalates to a normal Netty close initiated on the event loop, which completes close futures, fails pending writes, and fires `channelInactive` so admission reservations and delegates are released. If the bounded terminal wait expires while the transport is still active and the submitted write is unresolved, the send returns `INDETERMINATE` without releasing its outbound reservation or claiming delivery/abort; `ABORTED` is reported only for confirmed cancellation before submission, write failure, or confirmed transport closure/failure. Caller interruption settles the in-flight write through the same decision and preserves the interrupt. Only a confirmed successful write future reports `COMMITTED`, so a delayed acknowledgement cannot report `OK` after abandonment, and an `INDETERMINATE` acknowledgement fences the session without broadcasting shutdown or invoking the shutdown callback.

### Distributed locks

- `LOCK` payload: `requestId action lockIdBase64Url threadId READ|WRITE`.
- `LOCK_RESULT` payload: `requestId OK|TIMEOUT|BUSY|ERROR`.
- Lock identifiers are bounded and reject control characters. Thread identifiers must match `[0-9]{1,20}`.
- Ownership is bound to the authenticated session: owner token is `<sessionId>:<threadId>`. Another session cannot unlock it.
- If a lock result cannot be written (for example the session's outbound queue is full), an undeliverable `OK` grant is rolled back immediately and the session is closed so it cannot retain an unknown lock; disconnect cleanup releases any remaining session locks.
- Closing a session releases all locks owned by that session.
- Pending lock acquisitions and pending unlock operations each have their own bounded permit pool. Waiting lock requests use bounded timeouts; unlock requests do not consume an acquisition permit and can progress when the acquisition bound is saturated, while an unlock rejected for saturation returns `BUSY` without releasing the held lock.
- The lock registry bounds active lock names per session (`maxLockEntriesPerSession`), total lock entries (`maxLockEntriesTotal`), live and pending owner tokens per session (`maxLockOwnersPerSession`) and overall (`maxLockOwnersTotal`), and held plus pending hold depth per owner (`maxLockHoldsPerOwner`), returning `BUSY` when a bound would be exceeded. State transitions use one global registry lock with per-lock condition waits, so registration, cancellation, grant, release, and cleanup are atomic. Rejected or cancelled acquisitions remove their reserved name/owner/hold entries and reclaim empty session state; a session closed while a request is pending rejects that request and forcefully wakes waiters, which clean up without leaving empty state. Ownership is indexed by session and owner, so idle entries are reclaimed by reference count and session-close release visits only that session's bounded locks and owners, signalling only locks whose ownership actually changed (verified by instrumentation so idle disconnects cannot trigger a global wake scan). The server verifies cancellation after a grant becomes ready and releases the grant immediately if the session closed in the meantime.
- The production client retries a `BUSY` unlock a bounded number of times (8 attempts, 10 ms doubling capped at 250 ms), pinned to the exact connection generation that granted the lock. A terminal non-`OK` unlock result throws explicitly and invalidates the remote lock connection so the server releases that session's locks on disconnect; local lock state is released via `finally`.
- The production client represents each TCP/TLS lock connection as a distinct generation; pending requests, reply completion, close notifications, and invalidation are bound to the generation that issued the request. Connections are idempotent while active, explicit disconnect/reconnect retires the old generation, a connect attempt registers its pending generation before the handshake and is serialized with other connect attempts, a manager lifecycle epoch advances on disconnect so a handshake stalled during disconnect can never install a live generation, the transport exposes an in-progress channel so disconnect aborts a stalled TLS/hello handshake immediately, a retired connection refuses to reset its closed state so a pending generation disconnected before transport startup never opens a transport, and a stale generation's close callback cannot fail pending requests or invalidate the replacement connection. Each generation's channel and Netty event loop group are reaped at most once, including on unexpected close, off any Netty event loop; local lock holds record the granting generation so unlock and `BUSY` retry frames stay pinned to that generation even if a replacement connection has been installed. The production client distinguishes deterministic server rejections from indeterminate acquisition outcomes (interrupt, timeout, or local error before a server reply): an indeterminate acquisition invalidates only its exact connection generation so pending requests are cancelled and any server-side grant is released, while deterministic rejections leave the connection usable.
- Invalidating the active lock generation runs the registered invalidation fence before closing the lock transport, so database operations relying on the server-side locks cannot continue after the server cancels or releases those locks; unexpected close also runs the fence before reaping generation resources. The fence runs at most once per generation. On the server, closing a lock session invokes an asynchronous certificate-identity fence before releasing that session's locks: active JDBC gateway relay connections authenticated as the same certificate identity are terminated and confirmed through a backend-session barrier, relay registration for that identity is rejected while the fence is active or retained, and only the confirmation callback releases the session's locks. If the fence fails or times out, the locks are retained fail-closed instead of released. Server shutdown closes the channels and routes every session still in the live map through the same idempotent close/fence path, so a close future completing before `channelInactive` cannot release locks without backend confirmation. `JpaNetworkServer` wires this fence to the JDBC gateway.
- The server-side engine uses an in-process lock manager over the same lock registry instead of opening a TLS client connection to itself. It does not require a client certificate or hostname-validation bypass.

### Attachment transfer

- Uploads are requested by `ATTACH_UPLOAD_BEGIN` with a validated single-component file name, declared size, and request id. The server returns a server-issued transfer id (`ATTACH_UPLOAD_READY`).
- Chunks reference the transfer id and are bounded; data is written to a temporary file created with create-new/no-follow semantics inside the private `.jgnash-staging` subdirectory of the real attachment root.
- Finalization (`ATTACH_UPLOAD_END`) succeeds only when the received size exactly matches the declared size and the maximum configured size is respected. The file is published with an atomic move; temporary files are removed on mismatch, error, timeout, or disconnect without touching an existing target.
- Downloads are streamed in bounded chunks to a client temp file created owner-only in the client cache, with exact size verification before atomic publication.
- The Netty session enforces a finite outbound byte budget derived from limits (`max(maxFrameBytes * 2, 128 KiB)`). Regular sends fail with a security error when the budget is full; attachment downloads and production-client uploads send one flow-controlled frame at a time and wait for write completion (polling cancellation/deadline at most every 100 ms) before producing the next chunk, under one bounded transfer deadline. Uploads stop sending on cancellation or a terminal server response. The transfer admission permit and download registration remain held until the final download frame write settles or the transfer times out.
- Upload cancellation and completion are logically decoupled from slow storage I/O. Deadlines/timeouts, disconnect handling, session close, and permit release never wait for file force/close/move or temporary-file deletion; those run on a bounded cleanup executor (2 threads, queue depth 64) off the Netty event loop. Physical cleanup capacity (threads plus queue depth) is reserved before opening a transfer and retained until close or move actually settles; saturation rejects with BUSY before opening a handle. Upload and delete targets are reserved across store instances using an always ASCII case-folded target identity (NFC-normalized absolute path, lowercased regardless of host filesystem case sensitivity) from `openUpload` or delete start until the handle physically finishes or cleans up: reservation is atomic for both upload and delete (deletion holds it across existence checks and unlink), so a duplicate upload, a case-equivalent alias, or a delete racing an upload handles or publishes under the same name is refused, and a restarted store cannot overwrite a newer upload after a stalled finalizer. Temporary upload files live under the private `.jgnash-staging` directory inside the real root (created/validated as a real owner-only directory and never addressable as an attachment name); staging temporary paths are reserved across instances before file creation and protected from cleanup/startup sweeps. Logical abort state is tracked separately from physical cleanup completion: if finalization fails, the cleanup slot, active file name, and open handle remain held until the close and temporary-file cleanup finish even when timeout/disconnect cleanup observes the aborted state first. Accepted tasks are tracked; unexpected queue rejections retain the task for an asynchronous shutdown drain. Shutdown drains per-session executors (including committed finalizers still inside the atomic move) under one absolute session-drain deadline, then waits for cleanup executor termination only up to the same bounded drain timeout; on timeout or interrupt, unresolved cleanup continues asynchronously instead of being abandoned or run inline on the stopping thread. Cleanup executor submission and deferred-cleanup handoff are serialized with shutdown under one lock so shutdown cannot strand deferred work. Cleanup submitted when the cleanup executor is null or shutting down, and deferred cleanup drained at shutdown, runs on a shared out-of-band daemon cached pool (virtual-thread fallback) while remaining accounted in pending cleanup accounting. Shutdown schedules the staging temporary-file sweep asynchronously off the stopping thread while retaining the root runtime's active accounting until the sweep completes, evicting an idle runtime only afterward; the per-root runtime is acquired before any startup sweep, a same-root restart while a prior shutdown sweep is still running skips the duplicate startup sweep, and shutdown sweep requests arriving during an active sweep are coalesced into a single serialized repeated pass with sweep holds accounted until completion, so stalled sweeps cannot overlap across restarts or block a restart on the same filesystem; the final permit release for a root also evicts its idle per-root runtime using the runtime's stored root key, so a restarted server with a different capacity can initialize once prior work settles. Live per-session attachment executors are bounded by worker permits sized to the total connection limit and released only on actual termination; a new session requiring a permit when the pool is exhausted follows the overload path instead of charging an authentication failure. Attachment worker, transfer, and cleanup permit pools are held in a per-root runtime shared across server restarts of the same attachment root: a restarted server with the same capacity adopts the live runtime so old workers/cleanup tasks keep accounting against their original permits, a different capacity is rejected while prior work is still live, and permit release targets the captured runtime rather than new server fields. Old cleanup completions therefore cannot return their permit to a replacement pool. Session executors deregister only on actual termination and remain tracked when the single absolute drain deadline (30 s by default) or interrupt leaves them unresolved; staging temporary paths of live upload handles are also protected globally from cleanup and new-store startup sweeps until the handle physically settles. Closing a session discards its queued ordinary frame requests before shutting down its executor, while the running finalizer is still allowed to finish. Stalled storage I/O therefore cannot block unrelated sessions, lose open handles, sweep a committed staging file mid-move, keep queued work alive on a closed session, or delay timeout cancellation. Download frame writes use the terminal flow-controlled result; an `INDETERMINATE` result closes the session and aborts the transfer. The attachment client bounds its single-worker frame queue to 64 frames with read pause at 48 pending and resume at 16, reports overload and fences the session on rejection, and gates queued frames on a terminal flag so queued work is discarded after close, protocol failure, or overload. Client `onClosed`/failure cleanup completes pending futures and marks downloads cancelled immediately without synchronizing on a state monitor that may be held by disk I/O, cancels deadlines, and schedules channel close and temporary-file deletion on a dedicated cleanup executor (with virtual-thread fallback); download handlers enforce an atomic download lifecycle (`OPEN`, `COMMITTED`, `CANCELLED`) under the state lock, must transition `OPEN` to `COMMITTED` before the atomic cache-file move, and roll back on move failure; `onClosed`/failure cancellation and the scheduled download deadline use the monitor-independent `OPEN`-to-`CANCELLED` transition and complete the future immediately, while caller cancellation first arbitrates that same `OPEN`-to-`CANCELLED` transition before changing the returned future and rejects cancellation once `COMMITTED` has won so the caller receives the actual move outcome, so a cache file can never be published after the download was reported cancelled; chunk handlers recheck cancellation before updating received counts, a public lookup delegates cancellation to the underlying download lifecycle and binds its completion asynchronously to the download future instead of blocking a worker, so the commit outcome is returned once the commit boundary has been won instead of applying a shorter timeout and accessor interruption cannot replace it with a premature null; lookup startup failures settle the public future exceptionally, scheduler rejection during a concurrent disconnect settles the future and removes the partially registered download state, a disconnect while a committed cache move is unresolved delivers the actual move outcome, client shutdown lets a serial worker finish a committed move instead of interrupting it, and manager cache cleanup is deferred until every active lookup (including an unresolved committed move) settles, so a committed cache publication is never reported as failed or cancelled while an OPEN download still fails promptly when disk I/O stalls. Delivered cache results inside the disposable cache directory are moved into a separately owned per-delivery handoff directory before the lookup completes (registered for JVM-exit deletion), so later cache replacement content at the same pathname, modification-time changes, or missing filesystem metadata support cannot modify or delete the delivered file, while disconnect cleanup deletes all remaining cache entries and temporary files.
- The upload deadline ends at the commit boundary immediately before the atomic move. If timeout or disconnect wins before that boundary, the temporary file is aborted and never published. Once committed, the deadline and admission permit are released and the atomic move outcome determines `OK` or `ERROR`.
- Delete accepts only a plain file name and refuses directories and symbolic links.
- Server-side storage validates file names as a single path component in a portable ASCII namespace: only letters, digits, `.`, `_`, `-`, and interior spaces are allowed; non-ASCII, leading dot/space/`~`, dot segments, trailing dot/space, both slash directions, absolute paths, drive/colon, NUL/control characters, Windows reserved device names (base before the first dot, trailing dots/spaces stripped), and the staging directory name are rejected. It verifies lexical and real-path containment; refuses symbolic links and non-regular files; serializes uploads per file name; and serializes access under a real root directory. Startup on an existing ledger migrates legacy nonconforming attachment references before listeners are exposed: each legacy file is renamed deterministically to a sanitized portable ASCII name with a 12-character SHA-256 suffix. Preflight validates every mapping entry (including every journal row, which must name a non-portable source and its deterministic portable target) plus unresolved collisions, case/normalization aliases, symlinks, non-regular entries, and missing sources before changing anything, and compares the resolved source identity of every mapping against all stored attachment references (including portable and alias references) so a legacy alias such as `./receipt.pdf` sharing a file with a portable `receipt.pdf` is rejected before any rename instead of stranding a stored reference. A migration destination already referenced by another transaction is rejected unless the persisted journal and file state validate recovery as a whole: every destination reference has a journaled mapping, every journaled mapping has its migrated target reference stored, no stored reference still uses a migrated legacy name, and every journaled source is absent with its target present. Migration persists the staging directory entry and an fsynced journal (`.jgnash-migration-journal` in the private staging directory, with directory fsync after rename) before atomic moves, persists the attachment directory renames before committing references, verifies targets, commits all transaction reference replacements as one batch with a known outcome through checked scans and a batch reference update that traverses the checked atomic write path itself, rejects a closed store before mutating or writing, and propagates scan/update/rollback failures, confirms the committed database updates through a checked durability barrier (HSQLDB `CHECKPOINT` followed by checked direct fsync of exact `<base>.<suffix>` database artifact names only, ignoring unrelated files sharing the prefix, rejecting incomplete checkpoint transient artifacts such as `.script.new`/`.properties.new`, and requiring the `.script` artifact, plus directory fsync because HSQLDB's own writer logs and swallows force failures, H2 `CHECKPOINT SYNC`, and XStream checked atomic temp write/replace with file and directory fsync that rejects a closed store before writing and distinguishes pre-publication failures (rolled back in memory) from post-publication directory-sync failures (published references kept consistent in memory while still failing closed), so delayed-log-sync databases have flushed the commit and a failed flush propagates), verifies stored references, and deletes the journal last with a final directory fsync; if a filesystem or database cannot confirm durability, migration fails closed and retains the journal rather than claiming crash recovery. A crash, interrupt, or failure after the journal is written retains the journal and resumes on the next start from the observed file/reference state; malformed, non-deterministic, already-portable, or mismatched journals and failed reference scans fail closed without changing files or references.
- POSIX systems use owner-only (`0700` directories, including the staging directory, and `0600` files) permissions. On Windows, operators must apply equivalent restrictive ACLs to the attachment directory and its parent.
- Concurrent transfers and transfer lifetimes are bounded with permits and deadlines; upload timeouts schedule temporary-file cleanup and release permits without blocking on storage I/O.

### Database service

- The H2/HSQL backend is started internally on an ephemeral loopback port bound to `127.0.0.1`. H2 is started without `-tcpAllowOthers`; HSQL is configured with server address `127.0.0.1`.
- The externally configured database port is a TLS 1.3 mutual-auth JDBC gateway requiring the `DATA` capability. It relays bytes to the loopback-only backend with bounded pending buffering.
- Clients connect through a loopback-only local tunnel bound to `127.0.0.1` with an ephemeral port. The tunnel requires the configured client TLS identity and trust store and relays to the TLS JDBC gateway. The tunnel is closed when the engine is closed.
- No plaintext remote database URL or password-in-URL path is used. The client URL addresses the local loopback tunnel; the configured database password is still required end-to-end by the database.
- Gateway-side database attempt throttling uses a per-certificate-identity/IP token bucket with a bounded number of concurrent in-progress attempts and exponential rejection backoff. It is independent of whether JDBC authentication succeeds.
- Certificate-identity fencing coalesces overlapping fence requests, terminates active JDBC relays authenticated as a closed lock session's identity, and awaits confirmation that each backend session has actually terminated through a backend-session barrier (H2 `TcpServer`/`TcpServerThread` or HSQL `serverConnSet` state) before unregistering relays and confirming the fence; new relay registration for that identity is rejected while a fence is active or retained, and timeout or barrier failure keeps the fence marker and reports failure fail-closed so stale SQL work cannot reach the backend after locks are released. Fence teardown and callback retention run on a bounded scheduled state machine with separate bounds on admitted relays/outstanding teardown reservations (64) and retained callbacks (64); relay admission reserves its teardown slot through confirmed cleanup, so ordinary close pressure from other relays cannot permanently fence an already-admitted identity, and new relay registration is rejected when capacity is exhausted. Fence scheduling and gateway shutdown use dedicated scheduler/lifecycle locks rather than the gateway monitor, and the full start and stop transitions are serialized under the lifecycle lock across Netty drain, fence scheduler shutdown, relay registry/fence clearing, and teardown-reservation reset so an overlapping restart cannot bind or admit relays into a generation that the old stop would then erase; teardown workers use only the fence scheduler and identity-fence locks, so a relay closing while shutdown starts cannot deadlock worker-group termination. Gateway shutdown, interruption, or a terminal barrier failure ends barrier polling without confirming the fence, fails pending callbacks fail-closed, and retains a permanently failed identity marker; fence scheduling, reservations, and state mutations are scoped to a gateway generation so a stale generation's barrier completion or failure cannot poison a restarted gateway's fence registry, teardown reservation check/acquire/release is atomic under the identity-fence lock so a stale generation cannot consume a restarted generation's reservation, and shutdown advances the generation and clears stale teardown reservations so a restarted gateway starts cleanly. Connections rejected before relay registration are not treated as registered relay terminations.
- The gateway records protocol/TLS failures with the same shared connection limiter and backoff state.

## Limits, timeouts, and backoff

Defaults are defined by `RemoteLimits` and can be overridden in configuration files with `limits.<name>=<value>`.

| Limit | Default |
|---|---|
| Total connections | 128 |
| Connections per channel | 64 |
| Connections per IP | 64 |
| Unauthenticated handshakes | 16 |
| Handshake timeout | 10,000 ms |
| Heartbeat interval / timeout | 15,000 ms / 45,000 ms |
| Maximum frame bytes | 65,536 |
| Maximum message/payload bytes | 32,768 |
| Maximum attachment size | 67,108,864 bytes (64 MiB) |
| Maximum attachment path bytes | 4,096 |
| Concurrent attachment transfers | 4 |
| Attachment transfer timeout | 120,000 ms |
| Attachment outbound queue byte budget | `max(maxFrameBytes * 2, 128 KiB)` per session |
| Attachment cleanup executor | 2 threads, queue depth 64; capacity reserved per open transfer; shutdown serializes cleanup submission/deferral with shutdown, isolates out-of-band continuation, and runs the staging sweep asynchronously while retaining runtime accounting until completion |
| Attachment client pending frames | 64 (read pause at 48, resume at 16) |
| Attachment session workers | bounded by total connection limit; drained together under one absolute 30 s session-drain deadline |
| Failed-auth backoff base / maximum | 250 ms / 30,000 ms |
| Failed-auth block threshold / duration | 8 consecutive failures / 60,000 ms |
| Failure-streak quiet period (after backoff/block eligibility ends) | `max(failedAuthBackoffMaxMillis, failedAuthBlockDurationMillis)` |
| Tracked failed-auth IP entries | `clamp(maxConnectionsTotal * 8, 256, 4096)`, expired entries removed on access |
| Database attempt burst | 24 |
| Database attempt refill | 1,000 ms |
| Concurrent database attempts | 16 |
| Database attempt backoff base / maximum | 500 ms / 30,000 ms |
| Admitted JDBC relays (teardown slot reserved admission through confirmation) / retained fence callbacks | 64 / 64 |
| Pending lock requests | 64 |
| Lock wait seconds | 90 |
| Active lock names per session | 256 |
| Total active lock entries | 4,096 |
| Lock owner tokens per session / overall | 256 / 4,096 |
| Lock hold depth per owner (held plus pending) | 256 |

The default database throttle burst comfortably covers HikariCP startup (`minimumIdle=5`, `maximumPoolSize=10`) while bounding brute-force and connection storms.

## Configuration

Remote security is configured with two properties files. Relative paths are resolved against the configuration file's directory.

### Server configuration

```properties
role=server
keyStore=server.p12
keyStorePasswordEnv=JGNASH_SERVER_KEYSTORE_PASSWORD
trustStore=trust.p12
trustStorePasswordEnv=JGNASH_SERVER_TRUSTSTORE_PASSWORD
policy=remote-policy.txt
# optional limit overrides
limits.maxConnectionsTotal=128
limits.maxMessageBytes=32768
limits.maxAttachmentBytes=67108864
```

The server requires a policy file. Without a complete server TLS and policy configuration the server refuses to start remote mode.

### Client configuration

```properties
role=client
keyStore=client.p12
keyStorePasswordEnv=JGNASH_CLIENT_KEYSTORE_PASSWORD
trustStore=trust.p12
trustStorePasswordEnv=JGNASH_CLIENT_TRUSTSTORE_PASSWORD
```

A client configuration must not specify `policy`. Without a client configuration (explicit `--remoteSecurity <file>`, default `~/.jgnash/remote-client.properties`, or system property `jgnash.remote.clientConfig`), remote connections are refused with an actionable error. Local files continue to work.

Each password must come from exactly one of `*Password`, `*PasswordEnv`, or `*PasswordFile`. Environment variables and owner-readable password files are preferred over direct password values.

### Authorization policy

```text
# <sha256 hex of DER certificate> <principal> <capability>[,<capability>...]
4f0c...64hex... operator DATA,BUS,LOCK,ATTACHMENT,SHUTDOWN
91ab...64hex... backup DATA,BUS,LOCK,ATTACHMENT
7d22...64hex... shutdown BUS,SHUTDOWN
```

- Default deny for any certificate not listed.
- Malformed lines, unknown capabilities, duplicate fingerprints, and duplicate principals fail closed at load time.
- `SHUTDOWN` must be combined with `BUS` for shutdown identities.
- Use lowercase or uppercase 64-character SHA-256 hex; odd characters or wrong lengths are rejected.

### Certificate example with keytool

Generate a private CA, server certificate (with matching SAN and `serverAuth`), client certificate (with `clientAuth`), and trust store. Use strong passwords from your secret store.

```bash
# CA
keytool -genkeypair -alias jgnash-ca -keyalg RSA -keysize 3072 -sigalg SHA256withRSA \
  -validity 3650 -dname "CN=jGnash Remote CA" \
  -ext bc=ca:true -ext ku:c=keyCertSign,cRLSign \
  -keystore ca.p12 -storetype PKCS12 -storepass "$JGNASH_CA_PASSWORD"
keytool -exportcert -alias jgnash-ca -rfc -file ca.crt \
  -keystore ca.p12 -storepass "$JGNASH_CA_PASSWORD"

# Server identity
keytool -genkeypair -alias server -keyalg RSA -keysize 3072 -sigalg SHA256withRSA \
  -validity 825 -dname "CN=jgnash.example" \
  -keystore server.p12 -storetype PKCS12 -storepass "$JGNASH_SERVER_PASSWORD"
keytool -certreq -alias server -file server.csr \
  -keystore server.p12 -storepass "$JGNASH_SERVER_PASSWORD"
keytool -gencert -alias jgnash-ca -infile server.csr -outfile server.crt -validity 825 \
  -ext bc=ca:false -ext ku:c=digitalSignature -ext eku=serverAuth \
  -ext san=dns:jgnash.example,ip:192.0.2.10 \
  -keystore ca.p12 -storepass "$JGNASH_CA_PASSWORD"
keytool -importcert -alias jgnash-ca -file ca.crt \
  -keystore server.p12 -storepass "$JGNASH_SERVER_PASSWORD" -noprompt
keytool -importcert -alias server -file server.crt \
  -keystore server.p12 -storepass "$JGNASH_SERVER_PASSWORD" -noprompt

# Client identity
keytool -genkeypair -alias client -keyalg RSA -keysize 3072 -sigalg SHA256withRSA \
  -validity 825 -dname "CN=operator" \
  -keystore client.p12 -storetype PKCS12 -storepass "$JGNASH_CLIENT_PASSWORD"
keytool -certreq -alias client -file client.csr \
  -keystore client.p12 -storepass "$JGNASH_CLIENT_PASSWORD"
keytool -gencert -alias jgnash-ca -infile client.csr -outfile client.crt -validity 825 \
  -ext bc=ca:false -ext ku:c=digitalSignature -ext eku=clientAuth \
  -keystore ca.p12 -storepass "$JGNASH_CA_PASSWORD"
keytool -importcert -alias jgnash-ca -file ca.crt \
  -keystore client.p12 -storepass "$JGNASH_CLIENT_PASSWORD" -noprompt
keytool -importcert -alias client -file client.crt \
  -keystore client.p12 -storepass "$JGNASH_CLIENT_PASSWORD" -noprompt

# Trust store used by both endpoints
keytool -importcert -alias jgnash-ca -file ca.crt -keystore trust.p12 \
  -storetype PKCS12 -storepass "$JGNASH_TRUST_PASSWORD" -noprompt
```

The server certificate SAN must contain the host name or IP address clients use to connect. Compute a policy fingerprint from the signed certificate:

```bash
openssl x509 -in client.crt -outform DER | sha256sum | cut -d' ' -f1
```

(use `shasum -a 256` where `sha256sum` is unavailable).

### CLI and UI behavior

- Server: pass `--server` with `--remoteSecurity <server-config>`; a server started without a server security configuration reports an error and exits.
- Client: pass `--remoteSecurity <client-config>` or provide the default client configuration. If the last remembered session was a passwordless remote server and client security configuration is missing, jGnash keeps the remote target, reports an actionable configuration error, and does not open a local ledger or overwrite stored preferences. Local files continue to work when explicitly chosen.
- Shutdown: remote shutdown uses the configured client identity and requires `BUS` and `SHUTDOWN`; an unauthorized or unacknowledged request displays an error.

## Migration and compatibility

- Existing remote deployments must provision certificates, trust stores, and an explicit authorization policy. The previous password-encrypted lock, attachment, and message bus transport is not accepted.
- Remote database passwords remain required for the database itself and are separate from certificate identities.
- There is no downgrade or plaintext compatibility mode. Old remote clients and servers are incompatible with the secure protocol and must be upgraded together.
- The removed password-encryption lock path (`EncryptedDistributedLockTest` and its APIs) is superseded by the secure TLS tests.

## Residual risks and operational requirements

- **A `DATA`-authorized client is database-admin equivalent.** Through the JDBC gateway the client can issue SQL, DDL, or database functions executed under the server process's OS identity. The H2 database-name alias only restricts database naming, not SQL features. Grant `DATA` only to fully trusted clients, and run the server under a dedicated low-privilege OS account with least filesystem and network privileges.
- **Local loopback JDBC tunnel.** A client creates a temporary loopback-only listener that relays using the configured client TLS identity. Loopback TCP does not enforce OS user identity: any local process or OS user on the client host that can reach the ephemeral loopback port can use the tunnel while it is open. Run remote clients only on trusted single-user hosts or isolate them with OS firewall/network-namespace controls, and keep the database password distinct and required for the database where possible. The tunnel is closed when the engine closes.
- **File permissions on non-POSIX systems.** Owner-only attachment permissions are enforced on POSIX filesystems. Windows deployments must configure restrictive directory ACLs because POSIX permission views are unavailable there.
- **No certificate revocation protocol.** Compromise recovery requires truststore/policy update and restart; certificate lifetimes and operational rotation procedures must account for this.
- **TLS resumption and caching.** Standard JSSE resumption is allowed; security state is per connection and per operation, and 0-RTT is not supported. Session cache settings are not treated as a security control.
- **Network exposure.** TLS 1.3 mutual authentication and policy enforcement are the primary controls; operators should still use network firewalling and least-privilege host configuration as defense in depth.
- **Attachment disk usage.** Attachment size, path length, concurrency, and transfer deadlines are bounded, but operators must monitor free disk space and filesystem quotas.

## Verification

Automated coverage includes:

- `RemoteSecurityConfigurationTest` — policy default deny, malformed policy failure, configuration validation/redaction, loader validation, certificate validation cases, limits validation, protocol codec/handshake validation.
- `RemoteTransportSecurityTest` — TLS 1.3 mTLS success, TLS 1.2 rejection, plaintext protocol rejection, invalid/expired/wrong-EKU/untrusted/empty client certificate rejection, wrong-host/untrusted/expired server certificate rejection, explicit trust store and raw handshake verification.
- `RemoteProtocolEnforcementIntegrationTest` — protocol version rejection, replayed frames/sequences, wrong direction/session/channel, server-only opcode injection, truncated/malformed/oversized/invalid-base64 frames, XXE/DOCTYPE and non-`Message` XML rejection, plaintext-before-TLS rejection.
- `RemoteBusSecurityIntegrationTest`, `RemoteMessagePolicyTest`, `RemoteMessageCodecTest`, `RemoteMessageDispatchIntegrationTest` — server-authenticated broadcast origin, strict positional schema validation and typed UUID references, XStream-free encode/decode round trips for `TAG` and `BUDGET_GOAL_UPDATE` (`BUDGET`+`ACCOUNT`), rejection of malformed/unknown/mistyped/oversized/deep/unavailable messages, real producer-to-peer dispatch of engine-emitted `TAG_ADD` and `BUDGET_GOAL_UPDATE` notifications through the TLS bus server and production client, client inability to inject metadata, capability checks, denied and authorized shutdown acknowledgement/broadcast, message bus facade metadata and authenticated shutdown, explicit remote channel/event allowlist with exact required property sets, rejection of `SYSTEM` and disallowed-property messages on XML and runtime paths, outbound filtering of local-only events.
- `MessageBusShutdownSecurityTest`, `NettyRemoteSessionFlowControlTest` — rejected or unconfirmed shutdown acknowledgement does not broadcast or trigger shutdown and allows retry, a delayed acknowledgement blocks shutdown until its bounded flow-controlled write completes, a timed-out queued write is revoked before reaching the transport, a submitted write held past its deadline closes the transport, an unresolved write after transport close aborts and releases its outbound reservation, a late successful write during graceful close forwards its bytes to the peer before reporting committed, a close request that never settles falls back to a bounded forced transport close, caller interruption during the original write wait settles the in-flight write while preserving the interrupt, local events stay FIFO and off the producer thread while remote handoff is saturated, a stalled event loop with an unresolved submitted write reports `INDETERMINATE` and releases its outbound reservation when the resumed channel tears down, and a late bus failure after session close does not reinsert terminated state.
- `RemoteLockSecurityIntegrationTest` — cross-session unlock rejection, session-bound ownership, session-close cleanup, undeliverable grant rollback, separate bounded unlock path progressing while acquisitions are saturated and rejected unlock leaving the lock held, production client retrying transient `BUSY` unlocks and explicitly invalidating its session on terminal unlock failure so server locks are released, interrupted acquisition invalidating its session and releasing server locks, bounded remote lock names/entries/owners/holds with idle reclamation, idempotent lock-manager connect keeping one generation, stale generation close not invalidating the replacement connection, invalidation fence firing once on unexpected active-generation close, an unconfirmed or failed server identity fence retaining closed-session locks while confirmation releases them, server shutdown routing remaining sessions through the identity fence while an in-process waiter times out until confirmation, disconnect during a stalled TLS/hello handshake aborting and preventing generation installation, disconnect between pending generation registration and transport startup refusing to open a transport or create a server session, shared in-process lock registry, capability denial, malformed lock payload rejection.
- `RemoteJdbcGatewaySecurityIntegrationTest` — wrong database password fails remote client boot, password never appears in captured logs, loopback-only client tunnel, database attempt throttle burst rejection and refill recovery, plaintext gateway rejection, a live uncommitted H2 transaction rolled back before fence confirmation, coalesced fence callbacks withheld until a backend-session barrier confirms termination while the retained fence marker rejects new relays, gateway shutdown failing an unconfirmed fence without confirmation and ending barrier polling, terminal barrier failure ending the fence worker without confirmation while retaining the marker, relay teardown and gateway shutdown completing without the gateway monitor, overlapping gateway restart serialized with full stop teardown so the new relay registry survives and a fence terminates its live relay, stale-generation barrier failure after restart not fencing the restarted gateway and not consuming restarted teardown reservations so a fresh relay connects and its fence confirms, admission-time teardown reservation surviving full close capacity without permanently fencing the identity, bounded pending relay termination and retained callback capacities rejecting excess work, clean tunnel close.
- `AttachmentSecurityIntegrationTest` — path traversal and unsafe filename rejection, owner-only permissions, atomic size-matched finalization and temp cleanup, commit-gate rejection, commit-boundary permit/deadline release during a stalled atomic move, stalled force/close cleanup isolated off the event loop with bounded accounting, failed finalization retaining cleanup capacity/name/open handle until close settles, shutdown waiting for a committed finalizer's stalled atomic move before sweeping staging files, drain deadline and interrupt leaving an unresolved committed finalizer tracked with its staging file protected from cleanup and new-store startup sweeps until the move settles, cross-store upload target reservation refusing duplicate upload or delete until the old handle settles, case-insensitive and Unicode-normalization alias reservation, deletion holding its target reservation across unlink against concurrent uploads, shared per-root worker/transfer/cleanup runtime across server restarts with capacity-mismatch rejection while old work is live, worker overload not charging authentication backoff, staging temp protection before handle construction, disconnected sessions deregistering executors on actual termination, queued session requests discarded on close while a stalled finalizer completes, cleanup saturation rejecting before open and shutdown draining handles/temps with same-name reuse, worker permits bounding live session executors after socket disconnect and failing a new session when exhausted, one absolute session-drain deadline bounding multiple blocked finalizers, slow-receiver download byte budget and permit/registration lifetime until final write settlement, shutdown serializing cleanup submission/deferral so deferred cleanup runs out of band, asynchronous staging sweep retaining root-runtime accounting until completion, same-root restart skipping a duplicate sweep while the original staging sweep is stalled and coalescing the second shutdown sweep request, public lookup cancellation delegating to the open download lifecycle and being rejected after commit won while returning the move outcome, scheduler-shutdown rejection settling the public lookup and removing partial download state, lookup startup failure completing the public future exceptionally, manager disconnect during an unresolved committed lookup deferring cache cleanup and returning a separately owned handoff result while keeping it readable for caller handoff, disconnect cleanup deleting replacement cache content at a previously delivered pathname while preserving the delivered handoff across cache replacement and modification-time changes, byte-exact 8 MiB production-client upload/download, concurrent upload serialization, symlink/directory refusal, wire upload/download/delete, traversal/oversize/mismatch/refusal handling, bounded concurrency, timeout cleanup, capability denial.
- `AttachmentMigrationSecurityTest` — upgraded H2 ledger with legacy nonconforming attachment names migrates files and every stored transaction reference deterministically to portable ASCII names with a stable SHA-256 suffix, a repeated run is a no-op, a name collision or missing legacy file fails closed without changing files or references, an interrupted migration with a journal resumes after a partial move, malformed journals and failed reference scans fail closed, journal recovery rejecting already-portable sources and non-deterministic targets before any rename, legacy/portable resolved-identity alias collision rejection before any rename or journal write, rejection of a migration destination already referenced by another transaction and recovery with already-committed target references, rejection of mixed legacy/migrated references, of migrated references while another journaled file has not moved, and of a journal row without its matching migrated reference, a failed database durability barrier retaining the journal until recovery confirms durability, HSQLDB migration passing the durability barrier and a closed database rejecting it fail-closed, XStream failed durable flush retaining the journal and closed XStream stores rejecting both the barrier and a batch reference update without mutating or rewriting, XStream post-publication directory-sync failure keeping published references in memory consistent with the published ledger, and a failed batch reference update rolls back all references.
- `JpaAttachmentDurabilityBarrierTest` — an HSQLDB direct file flush failure during migration retains the journal and recovery succeeds once the flush barrier is restored, a healthy HSQLDB barrier ignores unrelated files sharing the database prefix instead of rejecting them, and incomplete checkpoint transient artifacts (`.script.new`) or a log-only layout without a `.script` artifact reject the barrier.
- `AttachmentTransferClientSecurityTest` — bounded client frame queue pausing reads at 48 queued frames, resuming at 16, rejecting overload and discarding queued frames after close, `onClosed` completing download futures and scheduling cleanup promptly off a blocked state monitor, disconnect during a stalled finalizer cancelling the `OPEN`-to-`COMMITTED` transition so no cache file is published after the download is reported failed, an expired deadline cancelling a stalled finalizer without disconnecting or publishing a cache file, caller cancellation of a stalled finalizer winning lifecycle arbitration without publishing, and cancellation rejected after commit won returning the move outcome.
- `RemoteLimiterAndThrottleTest`, `RemoteLockSecurityIntegrationTest`, and `LockRegistryTest` — connection caps, unauthenticated quota, pre-admission refusal accounting, per-IP backoff/blocking with sequential escalation, cap enforcement, reset after success/quiet period, capped backoff equal to block duration retaining the streak across admitted retries until the post-eligibility quiet period, bounded expiring tracking and eviction, undeliverable grant rollback, separate bounded unlock progress, database throttle burst/refill/concurrency/isolation, lock fairness/reentrancy/session release, bounded active lock names, total entries, live/pending owners per session and overall, held/pending holds per owner with idle reclamation, closed-session cleanup removing all retained state, cancelled acquisition cleanup, many readers of one lock bounded, interrupted acquisition session invalidation and connection-generation fencing.
- `jgnash-fx` `BootEngineTaskTest` — remembered passwordless remote session without client security configuration selects remote, surfaces an actionable error, and leaves preferences and local ledger untouched.
- Existing `DistributedLockTest` and `FileTransferTest` now exercise secure TLS lock and remote database/attachment paths for H2 and HSQL databases.
