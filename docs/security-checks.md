# Security checks

## Pull request dependency review

The **Gradle dependency snapshot** workflow resolves the locked, verified Gradle
graphs on Java 21. It builds the PR head with a read-only token. The **Publish
Gradle dependency snapshot** workflow uses a separate job with write access to
submit the JSON to GitHub's dependency graph. It derives the destination commit
and ref from GitHub's run and pull request metadata. This job works for fork and
Dependabot pull requests and runs without a source checkout or Gradle cache.

**Dependency review** waits for the submitted snapshots and blocks new high or
critical advisories in runtime dependencies and dependencies of unknown scope.
Inspect the full review, including findings below the automatic threshold. Use
the committed locks and verification metadata when preparing a dependency PR
so both snapshots reflect the dependencies Gradle can actually resolve.

The dependency graph and Actions must be enabled on the repository. The
**Gradle dependency snapshot** workflow can be run on `master` to refresh the
base snapshot. Repository settings also enable secret scanning and push
protection. Fork maintainers can check these settings under **Settings →
Advanced Security**.

## JVM advisories and Java analysis

**Security checks** runs OSV-Scanner over the committed Gradle lockfiles and
uploads `jvm-osv.json` as **jvm-dependency-advisories**. It reports existing
findings alongside new ones. A scanner execution error fails the job. CodeQL
builds the Java and Kotlin sources and submits analysis results to **Security →
Code scanning**. Both checks run on pull requests, default-branch pushes, 3.x
release-tag pushes, and the nightly schedule alongside the CI matrix; the two
workflows have separate schedules and need not run at the same cron time.
Ordinary events use CodeQL's default query suite and the existing
`/language:java-kotlin` Code Scanning category. Scheduled runs use the supported
`queries: security-extended` selection and a distinct
`/language:java-kotlin:security-extended` category, so default runs do not
overwrite extended-only results. Run **Security checks** manually with **Run
extended nightly CodeQL security analysis** enabled (`extended_security=true`)
to exercise that nightly mode on demand. Scheduled and manually extended CodeQL
runs disable the Gradle cache. A security reviewer checks the OSV, dependency
review, and CodeQL results before approving a dependency change or a release.

Block a change or release when a finding is exploitable in the shipped
application. Keep the associated analysis private as described in
[the security policy](../SECURITY.md). When the affected code is unreachable or
a compatible fix is unavailable, document the rationale, evidence, and
mitigation in a time-bounded exception. Keep confirmed exploitable findings
blocking until the fix or mitigation is verified.

For OSV, record an exception for a specific advisory in
[`.github/security/osv-scanner.toml`](../.github/security/osv-scanner.toml). Each
entry uses `[[IgnoredVulns]]` with an advisory `id`, an unquoted ISO date
`ignoreUntil`, and a `reason` in the form
`Owner: maintainer | Rationale: specific reason | Evidence: review reference`.
CI rejects broad overrides, incomplete exceptions, and expired exceptions.
For GitHub-native alerts, record the same fields in the alert or restricted
review record and reopen it by the expiry date. Assign the named owner to
recheck the fix and remove the exception.

## Release inventory

Run **Security checks** manually on the candidate commit to obtain the
release inventory artifact (**legacy-release-with-sbom**). The job builds a
fresh Windows launcher from the locked Cargo graph (no prebuilt launcher binary
is tracked), builds the three per-platform distribution ZIPs with the Gradle
distribution tasks, and verifies each archive. Tagged 3.x releases run the same
job. Publish each matching `jgnash-<version>-<target>-bin.zip` with its
`.zip.sha256` and `.cdx.json` together for Linux x64, Windows x64, and macOS
Apple Silicon. Each SBOM metadata component contains the archive SHA-256. Every
bundled JAR is matched by exact relative path and byte hash to its Gradle
artifact: `lib/<name>.jar` entries must equal the expected runtime JAR set,
`plugins/mt940-<version>.jar` must be the only plugin entry, and each archive
must contain exactly its target platform's seven versioned JavaFX 21 classifier
JARs with no foreign, misplaced, extra, or case-variant JARs. Archive paths are
validated with Windows-aware rules (backslashes, drive prefixes, absolute
paths and dot segments are rejected). Both consumers detect duplicate paths and
file/descendant conflicts using case-folded, Unicode-normalized components
before any extraction, while preserving the stored names for diagnostics and
inventory. The verifiers also reject runtime bootloader content, mismatched
start-script classpaths, missing documents, plugins, launchers, non-executable
Unix launchers, and a Windows launcher whose hash differs from the fresh Cargo
build. Both packaged formats perform an offline first-run smoke through the
packaged application entry point and launcher with network access denied,
confirming the actual application window, menu bar, tab view, status bar, and
bundled plugin start. The Windows SBOM also lists the rebuilt launcher and its
resolved Windows runtime crates. The transitional ZIPs require a host Java 21
runtime; the packaged native images bundle their runtime and remain unsigned
previews until `PKG-03`. No JavaFX binaries or other executable JARs are
downloaded at runtime.

For a published release, record the inventory run and hashes of all nine assets
in the execution ledger; re-download and verify the published assets before closing
the work item. Distinguish smoke of the exact release ZIP from smoke of a separate
host build at the same commit. See [3.7.8 release verification](../MODERNIZATION_PLAN.md#sec-01-release-verification).

References for [Gradle dependency submission](https://github.com/gradle/actions/blob/v6/docs/dependency-submission.md),
[GitHub dependency review](https://github.com/actions/dependency-review-action),
[CodeQL advanced setup](https://docs.github.com/en/code-security/how-tos/find-and-fix-code-vulnerabilities/configure-code-scanning/configuring-advanced-setup-for-code-scanning),
[CodeQL workflow configuration options](https://docs.github.com/en/code-security/reference/code-scanning/workflow-configuration-options),
and [OSV-Scanner](https://google.github.io/osv-scanner/usage/scan-source).
