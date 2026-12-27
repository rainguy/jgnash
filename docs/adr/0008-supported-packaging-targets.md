# 0008: Set the supported native packaging targets

- Status: Accepted
- Date: 2026-12-27
- Work items: `PKG-01`, `DEP-08`, `SEC-01`
- Supersedes: the Intel macOS target in the August 2026 support matrix
- Superseded by: none

## Context

[ADR 0003](0003-platform-packaging.md) calls for native application images. The project removed its Intel macOS runner and required status check in [PR #18](https://github.com/rainguy/jgnash/pull/18). The maintainer has retired Intel macOS support.

## Decision

- Build and validate native images for Linux x64, Windows x64, and macOS Apple Silicon.
- Apply JavaFX smoke tests and offline first-launch acceptance to these three targets.
- Limit new native macOS builds and release assets to Apple Silicon. Use the same target list for signing and notarization decisions.

## Alternatives considered

Keeping Intel macOS in the release matrix would require a separate native runner and recurring verification. The maintainer chose to retire that target.

## Consequences

- Routine hosted CI covers the three packaging targets.
- Users moving from an Intel Mac can bring their data to a supported computer through the [backup, migration, and recovery process](../support-policy.md#data-format-support).

## Verification

- Check platform identifiers in the native packaging jobs and the published asset list.
- Verify offline startup and the smoke checks in the [support policy](../support-policy.md#operating-system-and-architecture-support) on each target before claiming support.

## Revisit conditions

Revisit the matrix when the maintainer approves an additional target and its native build and test coverage.
