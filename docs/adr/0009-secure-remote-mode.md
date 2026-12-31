# 0009: Secure every remote-mode channel with TLS 1.3 mutual authentication

- Status: Accepted
- Date: 2026-12-30
- Work items: `SEC-04` (enables `SEC-01`, unblocks `DEP-07`)
- Supersedes: [0005](0005-remote-security.md)
- Superseded by: none

## Context

Remote multi-user mode spans a database transport, a message bus, distributed locks, attachment transfer, authentication, authorization, and remote shutdown. The legacy implementation used plaintext database TCP paths, password material in JDBC URLs and properties, and custom password-derived AES for the message, lock, and attachment channels. [ADR 0005](0005-remote-security.md) recorded that the legacy implementation was not security-supported on untrusted networks and required `SEC-04` to choose between securing every channel and disabling or expressly restricting remote mode.

Disabling remote mode would remove a documented multi-user capability without replacing it. [ADR 0005](0005-remote-security.md) already rejected protecting only one port because the companion services remain part of the attack surface. The repository can therefore choose the first disposition from `SEC-04`: secure every channel with reviewed authenticated transport, explicit authorization, limits, and downgrade protection.

## Decision

Adopt secure remote mode as the only remote-mode implementation. Remove the legacy plaintext and password-derived transport paths and reject unsafe fallback.

- **No plaintext or weak TLS for remote traffic.** Every externally reachable channel requires TLS 1.3 mutual authentication using JDK JSSE. There is no plaintext or TLS 1.2 fallback.
- **Explicit trust and identity.** Server and client configurations name PKCS#12 key and trust stores with passwords supplied directly, from an environment variable, or from a password file. System trust stores are not consulted. Clients require `HTTPS` endpoint identification and both peers validate the full chain, validity period, leaf-is-not-CA, `keyUsage`, and `serverAuth`/`clientAuth` extended key usage.
- **Explicit authorization policy.** A server policy file maps certificate SHA-256 fingerprints to a principal and explicit capabilities (`DATA`, `BUS`, `LOCK`, `ATTACHMENT`, `SHUTDOWN`). Unknown certificates are denied; malformed policy input fails closed; capabilities are checked at handshake and again for each operation. Client configurations cannot specify server policy.
- **Fail-closed startup.** A server refuses remote startup without complete TLS and policy configuration. A client refuses remote connections without an explicit client configuration. The FX application accepts `--remoteSecurity <file>` and otherwise uses the configured default client configuration path for automatic remote reconnection. A remembered passwordless remote session never silently falls back to a local ledger when client security configuration is missing; it reports an actionable error without changing stored preferences or local files.
- **Versioned, strict protocol.** Each non-database channel performs a post-TLS `JGNASH-REMOTE/1` hello/welcome exchange assigning a random single-use session identifier, then exchanges `JGNASH-FRAME/1` envelopes with direction, channel, session, monotonic sequence, and opcode. Unsupported versions, replayed or out-of-order frames, wrong direction/channel/session, and direction-forbidden opcodes terminate the connection. TLS 1.3 standard resumption is permitted, 0-RTT is not enabled, and every connection and operation re-authenticates.
- **Database service.** Start the H2/HSQL backend internally on an ephemeral loopback port. Expose the configured external database port as a TLS 1.3 mutual-auth JDBC gateway requiring the `DATA` capability and throttling connection attempts by authenticated identity and IP independently of JDBC authentication outcome. Clients tunnel the database locally via a loopback-only, TLS-dialing client tunnel. Keep database passwords separate from URLs and logs.
- **Message bus.** Serve metadata only after authentication with server-only opcodes, validate message XML against disallowed DOCTYPE/external entities and bounded size, stamp authenticated origin session identifiers into broadcasts so clients ignore their own messages by session identity, and require the `SHUTDOWN` capability on top of `BUS` for remote shutdown. The server schedules acknowledgement work under a bounded permit pool and confirms the bounded flow-controlled `BUS_SHUTDOWN_ACK` write before broadcasting `BUS_SHUTTING_DOWN` or invoking the shutdown callback; a rejected, timed-out, or unconfirmed acknowledgement aborts that shutdown request without consuming the single-shutdown state so a later authorized request can retry. Outbound flow-controlled writes have a single terminal decision: a write still queued at its deadline is cancelled and released before it can reach the transport, while an already-submitted write whose deadline elapses closes the transport and waits up to a bounded settle interval for the real write outcome; only a successful write future reports `true`, so a delayed acknowledgement can never report `OK` after the server has abandoned the request.
- **Distributed locks.** Bind lock ownership to the authenticated session and client thread, reject cross-session unlocks, release a session's locks on disconnect, roll back or close on an undeliverable grant reply, bound pending acquisition requests and unlock work through separate bounded paths so unlocks progress while acquisitions are saturated, bound wait times, and share the lock registry with the server-side engine through an in-process lock manager instead of a self-connected TLS client. The production client retries a `BUSY` unlock a bounded number of times with capped exponential delay; a terminal unlock failure throws explicitly and invalidates the remote lock connection so the server releases that session's locks, while local lock state is always released.
- **Attachments.** Transfer in bounded chunks with server-issued transfer identifiers and declared sizes, write temporary files with create-new/no-follow semantics inside a validated real attachment root, finalize only by exact size match and atomic move, refuse traversal/symlinks/directories, serialize per-file uploads, bound concurrent transfers and deadlines, and use owner-only POSIX permissions where supported. Each session enforces a bounded outbound byte budget; downloads and production-client uploads flow-control chunk production so write completion bounds queued bytes under one bounded transfer deadline, and uploads stop promptly on cancellation or a terminal server response. Admission permits remain held until the final download frame write settles or the transfer times out. Storage finalization and cleanup run off the Netty event loop on a bounded cleanup executor with logical timeout/disconnect cancellation; physical cleanup capacity is reserved before opening a transfer and retained until close or move actually settles, so saturation rejects before opening a handle and rejected tasks are retained. Logical abort state is tracked separately from physical cleanup completion: when finalization fails, the cleanup slot and active file name remain held until the stalled close and temporary-file cleanup actually settle, even if timeout/disconnect cleanup observes the aborted state first. Shutdown drains per-session executors (including committed finalizers still inside the atomic move), then queued/deferred cleanup and temporary files; session executors deregister only on actual termination and remain tracked when a bounded drain deadline or interrupt leaves them unresolved, while staging temporary paths of live upload handles stay protected from both cleanup and startup sweeps across store instances. Closing a session discards its queued ordinary frame requests before shutting down its executor, so a stalled committed finalizer cannot keep queued delete/transfer work alive, while the running finalizer is still allowed to finish. Stalled storage I/O therefore cannot serialize unrelated sessions, lose handles, publish partial files, or delay timeout cancellation. The upload deadline ends at the commit boundary immediately before the atomic move: if cancellation wins before the boundary the temporary file is aborted and never published; once committed, permit and deadline are released and the move outcome determines `OK` or `ERROR`.
- **Shared limits, timeouts, and backoff.** Apply total, per-channel, per-IP, and unauthenticated-handshake caps before TLS, handshake and heartbeat timeouts, frame/message/attachment size bounds, per-IP failed-authentication exponential backoff with a consecutive-failure block, and database-attempt token-bucket throttling. Failed-authentication eligibility and failure-streak expiry are tracked separately in a bounded map: cooldown/block elapse does not reset the streak, while a quiet period (maximum of backoff maximum and block duration) or success resets it. The streak expiry is measured from the end of the current eligibility window (later of next allowed time and block end) plus the quiet period, so a capped backoff equal to the block duration retains consecutive failures across admitted retries until the quiet period after eligibility elapses; expired entries are removed on access and capped relative to the configured total connection limit with oldest-entry eviction while preserving active backoff and blocking.
- **Documented shared posture.** Describe the threat model, configuration, certificate workflow, migration, and residual risks in [`docs/security/remote-mode.md`](../security/remote-mode.md).

## Alternatives considered

### Bind remote mode to loopback and mark it unsupported

This is the second `SEC-04` disposition. It is safe but removes multi-user remote operation entirely. Because a complete secure design was implementable within the existing Java and Netty/JDBC stack with standard TLS 1.3, disabling the feature was not selected.

### Protect only the database channel with TLS

The legacy bus, lock, attachment, and shutdown channels would remain exposed with custom encryption and weaker authentication. Partial protection produces a misleading security boundary and was already rejected in ADR 0005.

### Keep password-derived AES for companion services

Application-level password-derived encryption does not provide peer authentication, replay protection, downgrade protection, or reviewed transport state. TLS 1.3 with certificates replaces it rather than layering on top of it.

### Use the system trust store or hostname-validation bypasses

Operators need explicit control over which certificates are trusted, and the server-side engine must not bypass client security to connect to itself. Explicit stores and an in-process server-side lock/attachment manager avoid both implicit trust and bypasses.

## Consequences

### Positive

- Every remote channel shares one reviewed transport, authentication, authorization, and limits posture.
- Legacy password-derived transport and plaintext database paths are removed rather than left as fallback options.
- Remote startup and client connection fail closed without complete security configuration.
- Remote shutdown is explicitly authorized and acknowledged.
- Automated integration coverage exercises invalid certificates, wrong passwords, replay, downgrade, truncation, oversized input, path traversal, and shutdown authorization.

### Negative

- Existing remote deployments must provision certificates, trust stores, configuration files, and an authorization policy, and upgrade clients and servers together.
- `DATA`-authorized clients remain database-admin equivalent for SQL/DDL/functions; operators must restrict that capability and run servers under a low-privilege OS account.
- Certificate revocation is operational (truststore/policy update and restart), not automated.
- Windows attachment directories require operator-configured ACLs because POSIX permissions are unavailable.

### Risks and mitigations

- Risk: misconfigured clients silently fall back to local data or plaintext.
  - Mitigation: fail-closed configuration loading, no plaintext or TLS 1.2 fallback, no client policy keys, no local fallback for a remembered passwordless remote session, and explicit UI/CLI errors when security configuration is absent.
- Risk: connection or authentication brute force exhausts server resources.
  - Mitigation: pre-TLS limits, handshake quota, timeout cleanup, bounded expiring per-IP backoff/blocking, and gateway database-attempt throttling.
- Risk: attachment path traversal, partial writes, unbounded queues, or stalled storage I/O corrupt files or exhaust memory/resources.
  - Mitigation: single-component filename validation, real-path containment, symlink/no-follow refusal, temporary files, exact size verification, atomic move, bounded outbound byte budget with flow-controlled download writes, bounded off-event-loop cleanup with logical timeout cancellation and a commit boundary immediately before publication.
- Risk: stale locks survive a disconnected client.
  - Mitigation: session-bound owner tokens, cancellation of pending acquisitions, and session-close lock release.
- Risk: local processes or other OS users on a client host can reach the loopback JDBC tunnel while it is open.
  - Mitigation: operators run remote clients only on trusted single-user hosts or isolate them with OS firewall or network-namespace controls; the database password remains independently required.

## Verification

- `RemoteSecurityConfigurationTest`: policy default deny and fail-closed parsing, configuration validation and redaction, loader rules, certificate validation, limits validation, protocol codec/handshake validation, and server refusal without configuration.
- `RemoteTransportSecurityTest`: TLS 1.3 mutual-auth success, TLS 1.2 and plaintext rejection, invalid/expired/wrong-EKU/untrusted/empty client certificates, wrong-host/untrusted/expired server certificates, explicit trust store, raw handshake verification.
- `RemoteProtocolEnforcementIntegrationTest`: version rejection, replay and sequence checks, direction/session/channel checks, server-only opcode injection, truncated/malformed/oversized/invalid-base64 frames, XXE/DOCTYPE and non-`Message` XML rejection, plaintext-before-TLS rejection, and idle-connection control checks.
- `RemoteBusSecurityIntegrationTest`: broadcast origin stamping, XML validation, metadata injection rejection, capability checks, denied and authorized shutdown acknowledgement/broadcast, facade behaviour.
- `MessageBusShutdownSecurityTest` and `NettyRemoteSessionFlowControlTest`: a rejected or unconfirmed shutdown acknowledgement does not broadcast or trigger shutdown and allows a later retry, a delayed acknowledgement blocks shutdown only until its bounded flow-controlled write confirms, a timed-out queued write is revoked before reaching the transport, and a submitted write held past its deadline closes the transport and never reports late success, whether the close fails or ignores the held promise.
- `RemoteLockSecurityIntegrationTest` and `LockRegistryTest`: cross-session unlock rejection, session-close cleanup, pending acquisition cancellation on disconnect, undeliverable grant reply rollback so another owner can acquire immediately, separate bounded unlock path progressing while acquisition permits are saturated (and a rejected unlock not releasing a held lock), production client retrying a transient `BUSY` unlock and explicitly invalidating its session on terminal failure so the server releases locks while local state is released, shared in-process registry, capability checks, malformed payload rejection, fairness and reentrancy.
- `RemoteJdbcGatewaySecurityIntegrationTest`: wrong database password failure, password absence from logs, loopback-only tunnel and actual bound sockets for internal H2/HSQLDB backends, H2 readiness against its actual bound loopback socket, service-stop unwinding and registry/socket rollback when startup fails after the listener opens, throttle burst/refill, attempt-permit release after connection setup, bounded relay backpressure in both directions, bind-failure rollback and restart, plaintext gateway rejection, clean tunnel close.
- `AttachmentSecurityIntegrationTest`: traversal/unsafe name rejection, owner-only permissions, atomic finalization and cleanup, finalization commit-gate rejection preventing publication after cancellation, concurrent serialization, symlink/directory refusal, bounded frame-queue read pausing, pre-HELLO and normal delegate-tracking cleanup, blocked upload-chunk write deadline isolation, stalled-finalization timeout arbitration that prevents publication and releases its permit, commit-boundary permit/deadline release while the atomic move is still stalled, stalled close/force cleanup bounded off the Netty event loop with pending-cleanup accounting while other sessions progress, failed finalization retaining its cleanup slot, file name, and open handle until stalled close/temp cleanup settles, shutdown waiting for a committed finalizer's in-progress atomic move before sweeping staging files, a drain deadline or interrupt leaving an unresolved committed finalizer tracked with its staging file protected from both cleanup and new-store startup sweeps until the move settles, disconnected sessions deregistering their executors only on actual termination, queued session requests discarded on close while a stalled finalizer completes, cleanup-capacity saturation rejecting before opening a handle and shutdown draining outstanding cleanup with closed handles and reusable names, slow-receiver download flow control that bounds queued outbound bytes and retains the transfer permit and registration until the final write settles, byte-exact 8 MiB production-client upload and download, early-disconnect and timeout cleanup, wire security, concurrency and timeout handling, capability denial.
- `RemoteLimiterAndThrottleTest`: connection caps, unauthenticated quota, pre-admission refusal accounting, per-IP backoff/blocking, sequential-failure escalation across admitted retries with cap enforcement and reset after success or quiet period, a capped backoff equal to the block duration retaining the failure streak across admitted retries until the quiet period after eligibility elapses, bounded expiring failure-tracking cleanup and eviction preserving active backoff/blocking, database throttle burst/refill/concurrency/isolation.
- `jgnash-fx` `BootEngineTaskTest`: a remembered passwordless remote session without client security configuration selects the remote target, fails with an actionable error, and leaves preferences and local ledger files untouched instead of silently opening the local ledger.
- `NettyRemoteSessionOrderingTest`: concurrent outbound sends preserve monotonic wire sequence order, and an in-loop send cannot overtake an off-loop send queued on the same held event loop.
- Existing `DistributedLockTest` and `FileTransferTest` exercise the secure lock database and attachment paths for H2 and HSQL databases.

## Revisit conditions

- A maintained standard protocol or application framework can replace the custom companion service protocol set.
- A certificate-revocation mechanism (for example OCSP, CRL, or short-lived certificate automation) is required for deployments.
- Remote deployments require group-based authorization or per-database role separation beyond certificate capabilities.
- The packaged-runtime cutover (`SEC-01`) or a stable release review changes remote-mode support scope.
