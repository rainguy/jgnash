## Scope

- Work item ID:
- Primary change category:
- Why this change is isolated:

## What changed

-

## Why

-

## Compatibility

- [ ] No data-format or schema change
- [ ] Data-format/schema impact and migration are described below
- [ ] No plugin API change
- [ ] Plugin API impact is described below
- [ ] Supported OS, architecture, Java, and JavaFX impact is described

## Data safety

- [ ] Not applicable
- [ ] Synthetic legacy fixtures tested
- [ ] Backup creation and verification tested
- [ ] Migration rollback/restore tested
- [ ] Source file remains unchanged on failure or cancellation
- [ ] Accounting and attachment invariants verified

Never attach real financial files to a pull request.

## Security

- [ ] No new network, file, plugin, attachment, or deserialization surface
- [ ] Threat/security impact reviewed
- [ ] Logs and diagnostics checked for credentials and financial data
- [ ] Dependency and static-security reports reviewed
- [ ] Dependency changes include reviewed lockfile and SHA-256 verification-metadata updates, including JavaFX platform variants
- [ ] Any suppression includes rationale, owner, and expiry

## Verification

- [ ] `./gradlew test`
- [ ] `./gradlew integrationTest` when available/relevant
- [ ] `./gradlew migrationTest` when available/relevant
- [ ] `./gradlew uiTest` when available/relevant
- [ ] `./gradlew compatibilityTest` when available/relevant
- [ ] `./gradlew check --warning-mode fail` (complete lane gate) when supported by the current milestone
- [ ] Platform/package checks listed below

Commands and results:

```text

```

## Rollback

- Code revert procedure:
- Data recovery procedure, if applicable:

## Documentation and decisions

- [ ] README/support policy updated when behavior or support changed
- [ ] ADR added or updated for a consequential decision
- [ ] User manual and release notes updated when user-visible behavior changed
- [ ] `MODERNIZATION_PLAN.md` status and implementation commit will be updated after merge/commit
