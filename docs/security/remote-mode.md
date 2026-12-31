# Remote multi-user mode security

Status: implemented in the modernization line ([ADR 0009](../adr/0009-secure-remote-mode.md), superseding [ADR 0005](../adr/0005-remote-security.md))

This document describes the shared security posture for jGnash remote multi-user mode. It covers the database service, message bus, distributed locks, attachment transfer, authentication and authorization, and authenticated remote shutdown. The legacy password-derived transport and plaintext database paths are removed from the current remote implementation and are not accepted as a fallback.

## Threat model and controls

### Trust boundaries

| Component | Boundary | Assets and privileged operations | Primary controls |
|---|---|---|---|
| Database service | External TCP port (TLS 1.3 JDBC gateway) and loopback-only internal database backend | Financial data, SQL execution, database password | TLS 1.3 mutual authentication, `DATA` capability, endpoint validation, per-identity/IP connection-attempt throttle, loopback-only backend, bounded relay queue |
| Message bus | External TCP port (TLS 1.3) | Change notifications, database metadata, shutdown requests | TLS 1.3 mutual authentication, `BUS` capability, server-only metadata opcodes, validated XML, authenticated origin broadcast, `SHUTDOWN` capability for shutdown |
| Distributed locks | External TCP port (TLS 1.3) | Cross-client lock ownership and progress | TLS 1.3 mutual authentication, `LOCK` capability, session-bound owner tokens, bounded pending requests and waits, bounded active lock names and total entries with idle reclamation, stale-lock cleanup on disconnect |
| Attachment transfer | External TCP port (TLS 1.3) and server attachment directory | User files, filesystem integrity, disk space, memory | TLS 1.3 mutual authentication, `ATTACHMENT` capability, path-safe store, symlink refusal, atomic finalization, bounded sizes/concurrency/timeouts, bounded outbound byte budget and flow-controlled downloads, bounded off-event-loop cleanup and worker permits, cross-store upload target reservation, owner-only permissions where supported |
| Authentication and authorization | Every external connection | Identities and capabilities | Explicit PKCS#12 identity and trust stores, strict certificate validation, explicit fingerprint policy, default deny, per-operation authorization |
| Remote shutdown | Message bus channel | Server lifecycle | Authenticated `BUS`/`SHUTDOWN` capability, explicit acknowledgement (`OK`/`DENIED`) confirmed by bounded flow-controlled write before broadcast/shutdown, unconfirmed or denied requests aborting without consuming shutdown state, and a single terminal write decision so a late acknowledgement never reports `OK` |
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
- `BUS_MESSAGE` payload must be valid UTF-8 and valid bounded message XML. The XML validator disallows DOCTYPE/external entities, XInclude, and DTD expansion, requires a `Message` root, and enforces an explicit allowlist of remote data-refresh channel/event pairs with their exact required property sets; `SYSTEM` and local-only lifecycle events (including `*_FAILED` events) are rejected. Clients apply the same allowlist to deserialized channel/event/properties before dispatch and filter non-remote events out of outbound messages.
- The server stamps the authenticated origin session id into broadcasts: `BUS_MESSAGE` payload is `<originSessionId> <messageXml>`. Clients ignore their own messages by comparing the server-stamped origin session id with their own session identifier, not by trusting client-supplied XML fields.
- The server notifies local listeners with the validated XML only. Remote message parsing occurs on a dedicated single-thread executor with bounded queue.
- `BUS_SHUTDOWN` requires the `SHUTDOWN` capability (in addition to `BUS` for the channel) and is answered with `BUS_SHUTDOWN_ACK` carrying `OK` or `DENIED`. A `BUS`-only identity is denied. Acknowledgement work is bounded by a server-wide permit pool sized to the total connection limit. The acknowledgement is written with the session's bounded flow-controlled send and confirmed before the server broadcasts `BUS_SHUTTING_DOWN` with an empty payload and invokes the shutdown callback. If the acknowledgement cannot be queued, is rejected, or times out, no broadcast or shutdown occurs and the server remains available for a later authorized request; the request does not consume the single-shutdown state. Outbound flow-controlled writes have one terminal decision: a write still queued when its deadline elapses is cancelled and releases its reservation before it can reach the transport, while an already-submitted write whose deadline elapses requests transport close and resolves only when the actual write future settles (a late success during graceful close is reported as committed) or the transport is fully closed with the write still unresolved (reported as aborted); caller interruption settles the in-flight write the same way and preserves the interrupt. Only a successful write future reports `true`, so a delayed acknowledgement cannot report `OK` after abandonment.

### Distributed locks

- `LOCK` payload: `requestId action lockIdBase64Url threadId READ|WRITE`.
- `LOCK_RESULT` payload: `requestId OK|TIMEOUT|BUSY|ERROR`.
- Lock identifiers are bounded and reject control characters. Thread identifiers must match `[0-9]{1,20}`.
- Ownership is bound to the authenticated session: owner token is `<sessionId>:<threadId>`. Another session cannot unlock it.
- If a lock result cannot be written (for example the session's outbound queue is full), an undeliverable `OK` grant is rolled back immediately and the session is closed so it cannot retain an unknown lock; disconnect cleanup releases any remaining session locks.
- Closing a session releases all locks owned by that session.
- Pending lock acquisitions and pending unlock operations each have their own bounded permit pool. Waiting lock requests use bounded timeouts; unlock requests do not consume an acquisition permit and can progress when the acquisition bound is saturated, while an unlock rejected for saturation returns `BUSY` without releasing the held lock.
- The lock registry bounds active lock names per session (`maxLockEntriesPerSession`) and total lock entries (`maxLockEntriesTotal`), returning `BUSY` when a bound would be exceeded. Idle entries are reclaimed by reference count, pending acquisitions count toward the session and total bounds until they settle, and session-close release scans only that session's bounded names.
- The production client retries a `BUSY` unlock a bounded number of times (8 attempts, 10 ms doubling capped at 250 ms). A terminal non-`OK` unlock result throws explicitly and invalidates the remote lock connection so the server releases that session's locks on disconnect; local lock state is released via `finally`.
- The production client distinguishes deterministic server rejections from indeterminate acquisition outcomes (interrupt, timeout, or local error before a server reply). An indeterminate acquisition invalidates the remote lock connection so pending requests are cancelled and any server-side grant is released; deterministic rejections leave the connection usable.
- The server-side engine uses an in-process lock manager over the same lock registry instead of opening a TLS client connection to itself. It does not require a client certificate or hostname-validation bypass.

### Attachment transfer

- Uploads are requested by `ATTACH_UPLOAD_BEGIN` with a validated single-component file name, declared size, and request id. The server returns a server-issued transfer id (`ATTACH_UPLOAD_READY`).
- Chunks reference the transfer id and are bounded; data is written to a temporary file created with create-new/no-follow semantics inside the real attachment root.
- Finalization (`ATTACH_UPLOAD_END`) succeeds only when the received size exactly matches the declared size and the maximum configured size is respected. The file is published with an atomic move; temporary files are removed on mismatch, error, timeout, or disconnect without touching an existing target.
- Downloads are streamed in bounded chunks to a client temp file created owner-only in the client cache, with exact size verification before atomic publication.
- The Netty session enforces a finite outbound byte budget derived from limits (`max(maxFrameBytes * 2, 128 KiB)`). Regular sends fail with a security error when the budget is full; attachment downloads and production-client uploads send one flow-controlled frame at a time and wait for write completion (polling cancellation/deadline at most every 100 ms) before producing the next chunk, under one bounded transfer deadline. Uploads stop sending on cancellation or a terminal server response. The transfer admission permit and download registration remain held until the final download frame write settles or the transfer times out.
- Upload cancellation and completion are logically decoupled from slow storage I/O. Deadlines/timeouts, disconnect handling, session close, and permit release never wait for file force/close/move or temporary-file deletion; those run on a bounded cleanup executor (2 threads, queue depth 64) off the Netty event loop. Physical cleanup capacity (threads plus queue depth) is reserved before opening a transfer and retained until close or move actually settles; saturation rejects with BUSY before opening a handle. Upload target names are reserved across store instances (normalized path) from `openUpload` until the handle physically finishes or cleans up: a duplicate upload target or a delete of a reserved target is refused, so a restarted store cannot overwrite a newer upload after a stalled finalizer, and staging temporary paths are reserved across instances before file creation and protected from cleanup/startup sweeps. Logical abort state is tracked separately from physical cleanup completion: if finalization fails, the cleanup slot, active file name, and open handle remain held until the close and temporary-file cleanup finish even when timeout/disconnect cleanup observes the aborted state first. Accepted tasks are tracked, unexpected queue rejections retain the task for shutdown drain, and shutdown drains per-session executors (including committed finalizers still inside the atomic move) under one absolute session-drain deadline, then all queued/abandoned and deferred cleanup, before sweeping temporary files. Live per-session attachment executors are bounded by worker permits sized to the total connection limit and released only on actual termination; a new session fails protocol when permits are exhausted. Session executors deregister only on actual termination and remain tracked when the single absolute drain deadline (30 s by default) or interrupt leaves them unresolved; staging temporary paths of live upload handles are also protected globally from cleanup and new-store startup sweeps until the handle physically settles. Closing a session discards its queued ordinary frame requests before shutting down its executor, while the running finalizer is still allowed to finish. Stalled storage I/O therefore cannot block unrelated sessions, lose open handles, sweep a committed staging file mid-move, keep queued work alive on a closed session, or delay timeout cancellation.
- The upload deadline ends at the commit boundary immediately before the atomic move. If timeout or disconnect wins before that boundary, the temporary file is aborted and never published. Once committed, the deadline and admission permit are released and the atomic move outcome determines `OK` or `ERROR`.
- Delete accepts only a plain file name and refuses directories and symbolic links.
- Server-side storage validates file names as a single path component, rejects both slash directions, absolute paths, drive/colon, NUL/control characters, `..`, and reserved temporary prefixes; verifies lexical and real-path containment; refuses symbolic links and non-regular files; serializes uploads per file name; and serializes access under a real root directory.
- POSIX systems use owner-only (`0700` directories and `0600` files) permissions. On Windows, operators must apply equivalent restrictive ACLs to the attachment directory and its parent.
- Concurrent transfers and transfer lifetimes are bounded with permits and deadlines; upload timeouts schedule temporary-file cleanup and release permits without blocking on storage I/O.

### Database service

- The H2/HSQL backend is started internally on an ephemeral loopback port bound to `127.0.0.1`. H2 is started without `-tcpAllowOthers`; HSQL is configured with server address `127.0.0.1`.
- The externally configured database port is a TLS 1.3 mutual-auth JDBC gateway requiring the `DATA` capability. It relays bytes to the loopback-only backend with bounded pending buffering.
- Clients connect through a loopback-only local tunnel bound to `127.0.0.1` with an ephemeral port. The tunnel requires the configured client TLS identity and trust store and relays to the TLS JDBC gateway. The tunnel is closed when the engine is closed.
- No plaintext remote database URL or password-in-URL path is used. The client URL addresses the local loopback tunnel; the configured database password is still required end-to-end by the database.
- Gateway-side database attempt throttling uses a per-certificate-identity/IP token bucket with a bounded number of concurrent in-progress attempts and exponential rejection backoff. It is independent of whether JDBC authentication succeeds.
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
| Attachment cleanup executor | 2 threads, queue depth 64; cleanup capacity reserved per open transfer and drained on shutdown |
| Attachment session workers | bounded by total connection limit; drained together under one absolute 30 s session-drain deadline |
| Failed-auth backoff base / maximum | 250 ms / 30,000 ms |
| Failed-auth block threshold / duration | 8 consecutive failures / 60,000 ms |
| Failure-streak quiet period (after backoff/block eligibility ends) | `max(failedAuthBackoffMaxMillis, failedAuthBlockDurationMillis)` |
| Tracked failed-auth IP entries | `clamp(maxConnectionsTotal * 8, 256, 4096)`, expired entries removed on access |
| Database attempt burst | 24 |
| Database attempt refill | 1,000 ms |
| Concurrent database attempts | 16 |
| Database attempt backoff base / maximum | 500 ms / 30,000 ms |
| Pending lock requests | 64 |
| Lock wait seconds | 90 |
| Active lock names per session | 256 |
| Total active lock entries | 4,096 |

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
- `RemoteBusSecurityIntegrationTest`, `RemoteMessagePolicyTest` — server-authenticated broadcast origin, XML validation, client inability to inject metadata, capability checks, denied and authorized shutdown acknowledgement/broadcast, message bus facade metadata and authenticated shutdown, explicit remote channel/event allowlist with exact required property sets, rejection of `SYSTEM` and disallowed-property messages on XML and runtime paths, outbound filtering of local-only events.
- `MessageBusShutdownSecurityTest`, `NettyRemoteSessionFlowControlTest` — rejected or unconfirmed shutdown acknowledgement does not broadcast or trigger shutdown and allows retry, a delayed acknowledgement blocks shutdown until its bounded flow-controlled write completes, a timed-out queued write is revoked before reaching the transport, a submitted write held past its deadline closes the transport, an unresolved write after transport close aborts, a late successful write during graceful close reports committed only on real write success, and caller interruption settles the in-flight write while preserving the interrupt.
- `RemoteLockSecurityIntegrationTest` — cross-session unlock rejection, session-bound ownership, session-close cleanup, undeliverable grant rollback, separate bounded unlock path progressing while acquisitions are saturated and rejected unlock leaving the lock held, production client retrying transient `BUSY` unlocks and explicitly invalidating its session on terminal unlock failure so server locks are released, interrupted acquisition invalidating its session and releasing server locks, bounded remote lock names/entries with idle reclamation, shared in-process lock registry, capability denial, malformed lock payload rejection.
- `RemoteJdbcGatewaySecurityIntegrationTest` — wrong database password fails remote client boot, password never appears in captured logs, loopback-only client tunnel, database attempt throttle burst rejection and refill recovery, plaintext gateway rejection, clean tunnel close.
- `AttachmentSecurityIntegrationTest` — path traversal and unsafe filename rejection, owner-only permissions, atomic size-matched finalization and temp cleanup, commit-gate rejection, commit-boundary permit/deadline release during a stalled atomic move, stalled force/close cleanup isolated off the event loop with bounded accounting, failed finalization retaining cleanup capacity/name/open handle until close settles, shutdown waiting for a committed finalizer's stalled atomic move before sweeping staging files, drain deadline and interrupt leaving an unresolved committed finalizer tracked with its staging file protected from cleanup and new-store startup sweeps until the move settles, cross-store upload target reservation refusing duplicate upload or delete until the old handle settles, staging temp protection before handle construction, disconnected sessions deregistering executors on actual termination, queued session requests discarded on close while a stalled finalizer completes, cleanup saturation rejecting before open and shutdown draining handles/temps with same-name reuse, worker permits bounding live session executors after socket disconnect and failing a new session when exhausted, one absolute session-drain deadline bounding multiple blocked finalizers, slow-receiver download byte budget and permit/registration lifetime until final write settlement, byte-exact 8 MiB production-client upload/download, concurrent upload serialization, symlink/directory refusal, wire upload/download/delete, traversal/oversize/mismatch/refusal handling, bounded concurrency, timeout cleanup, capability denial.
- `RemoteLimiterAndThrottleTest`, `RemoteLockSecurityIntegrationTest`, and `LockRegistryTest` — connection caps, unauthenticated quota, pre-admission refusal accounting, per-IP backoff/blocking with sequential escalation, cap enforcement, reset after success/quiet period, capped backoff equal to block duration retaining the streak across admitted retries until the post-eligibility quiet period, bounded expiring tracking and eviction, undeliverable grant rollback, separate bounded unlock progress, database throttle burst/refill/concurrency/isolation, lock fairness/reentrancy/session release, bounded active lock names and total entries with idle reclamation, pending acquisition accounting, interrupted acquisition session invalidation.
- `jgnash-fx` `BootEngineTaskTest` — remembered passwordless remote session without client security configuration selects remote, surfaces an actionable error, and leaves preferences and local ledger untouched.
- Existing `DistributedLockTest` and `FileTransferTest` now exercise secure TLS lock and remote database/attachment paths for H2 and HSQL databases.
