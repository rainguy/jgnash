# jGnash Modernization Plan

Status: in progress

Prepared: 2026-08-07

Scope: the complete jGnash repository, including Java modules, JavaFX application, persistence formats, plugins, tests, CI, packaging, documentation, and the Rust launcher

## Start here

**Current milestone:** [M4, maintained non-persistence dependencies](#6-delivery-structure), after this tracking PR merges. **M3 exit evidence:** [PKG-01](#pkg-01-produce-platform-specific-application-images) shipped in 3.7.6, [SEC-04](#sec-04-secure-or-temporarily-restrict-remote-multi-user-mode) in 3.7.7, and [SEC-01](#sec-01-remove-runtime-javafx-downloads) in [Release 3.7.8](https://github.com/rainguy/jgnash/releases/tag/3.7.8). The next dependency-ready item is [DEP-01](#dep-01-define-dependency-upgrade-lanes).

| State reviewed on 2027-01-01 (UTC) | Evidence |
|---|---|
| **Build and safety net are in place.** M0 and M1 are complete. Java 21, Gradle 8.14.3, strict dependency locks and checksums, and reproducible archives are in use. | [Build guide](docs/building.md) · [Dependency policy](docs/dependency-policy.md) |
| **Latest release is 3.7.8.** Three platform ZIPs replace the combined distribution and include only their target JavaFX libraries. Matching checksums and CycloneDX SBOMs are published. The local Java 21 gate discovered 580 Gradle tests including two expected network skips, plus 61 Python verifier tests. | [Release 3.7.8](https://github.com/rainguy/jgnash/releases/tag/3.7.8) · [SEC-01 release verification](#sec-01-release-verification) |
| **The full push matrix passed on the 3.7.8 release commit.** Ubuntu x64, Windows x64, macOS Apple Silicon, and wrapper validation passed. OSV and CodeQL also passed on the same commit; the OSV report was byte-identical to 3.7.7 and retains four advisories on the unchanged H2 1.4.200 pin. | [Full merge CI 53083072505](https://github.com/rainguy/jgnash/actions/runs/53083072505) · [Merge Security inventory 53083094890](https://github.com/rainguy/jgnash/actions/runs/53083094890) · [Gradle snapshot 53083072540](https://github.com/rainguy/jgnash/actions/runs/53083072540) |
| **Dependency security updates are shipped.** The runtime updates to Bouncy Castle 1.85, Log4j API 2.25.5, and HSQLDB 2.7.1 merged after 3.7.4 and are released in 3.7.5. AssertJ 3.27.7 is test-only. The HSQLDB upgrade is partial progress on `DATA-08`. | [Bouncy Castle PR](https://github.com/rainguy/jgnash/pull/19) · [Log4j API PR](https://github.com/rainguy/jgnash/pull/20) · [HSQLDB PR](https://github.com/rainguy/jgnash/pull/22) · [AssertJ PR](https://github.com/rainguy/jgnash/pull/21) |
| **Packaging is ready for the dependency lanes.** `PKG-01` native images remain unsigned previews until `PKG-03`. `SEC-01` removes the runtime downloader and first-launch restart contract. The legacy fixture catalog already exercises all five storage families; further reader and migration checks are tracked separately. | [Supported targets](docs/support-policy.md#operating-system-and-architecture-support) · [SEC-01 release verification](#sec-01-release-verification) · [Fixture catalog](jgnash-tests/src/test/resources/jgnash/engine/fixtures/README.md) |

To pick up work, open [the implementation order](#20-implementation-order-and-migration-entry-checks), check the item's [prerequisites](#19-work-item-index-and-prerequisites), and read its acceptance criteria. Use the [validation commands](#26-local-validation-commands) and [point release policy](#211-point-release-policy) before recording acceptance in the [execution ledger](#execution-tracking).

### Instructions for the next agent

1. Start from current `origin/master`. Check open pull requests, the latest full CI run, and the latest release. Take one work item through validation and review before opening the next implementation PR. Merge only after the required checks pass. Record blocked work here so the backlog stays visible without an open PR for every proposal.
2. [PKG-01](#pkg-01-produce-platform-specific-application-images) is complete and released in 3.7.6. Unsigned native images bundle the Java runtime, host JavaFX natives, application, plugins, and documentation for Linux x64, Windows x64, and macOS Apple Silicon. [Packaging ADR](docs/adr/0003-platform-packaging.md) · [Supported targets](docs/adr/0008-supported-packaging-targets.md) · [Build commands](docs/building.md#native-application-images)
3. [SEC-04](#sec-04-secure-or-temporarily-restrict-remote-multi-user-mode) is complete in 3.7.7; see [ADR 0009](docs/adr/0009-secure-remote-mode.md). [SEC-01](#sec-01-remove-runtime-javafx-downloads) is released in 3.7.8. Start M4 by closing [DEP-01](#dep-01-define-dependency-upgrade-lanes): document the dependency-upgrade lanes and required acceptance evidence before advancing the partial entries in the ledger.

#### Platform and CI follow-up verification

The follow-ups retire Intel macOS JavaFX dependencies, add Windows timeout diagnostics, and correct cross-module coverage aggregation. Verification ran on `e9de8daf5`. The fresh-cache hosted matrix passed with all three platform checks and wrapper validation. The Windows-built legacy ZIP contained 80 files and matched both its checksum and the ZIP hash recorded in the SBOM. The application manifest listed Apple Silicon as the only macOS JavaFX target. At that verification point, native images remained the next `PKG-01` deliverable; they are now complete in 3.7.6. [Verified commit](https://github.com/rainguy/jgnash/commit/e9de8daf5d50283543d6a71d72e21e9c089c0d4e) · [Fresh-cache matrix](https://github.com/rainguy/jgnash/actions/runs/52136509414) · [Release inventory](https://github.com/rainguy/jgnash/actions/runs/52136509338)

#### Dependency follow-ups

The test-only Awaitility 4.4.1 update is on `master` with refreshed locks and verification metadata. The replacement passed required checks and its Java 21 test discovery matched the 382-test baseline, including the JavaFX lane. The first post-merge macOS job was cancelled before runner assignment. The subsequent full push matrix passed with Awaitility 4.4.1. [Merged PR #26](https://github.com/rainguy/jgnash/pull/26) · [PR checks](https://github.com/rainguy/jgnash/actions/runs/52025232020) · [First post-merge run](https://github.com/rainguy/jgnash/actions/runs/52026224252) · [Passing full matrix](https://github.com/rainguy/jgnash/actions/runs/52029691788)

Use these entries to resume the work when its prerequisites are met. Recheck the appropriate version and any current advisories when starting a replacement. For Gradle updates, refresh and review the affected locks and verification metadata, then run strict dependency resolution and the required CI checks. [Dependency update procedure](docs/dependency-policy.md#updating-dependencies)

| Proposal | Outstanding work |
|---|---|
| Commons Lang 3.22.0 | Gradle verification failed. Revisit in `DEP-03` after `TEST-03` and validate the affected utility and import/export behavior. [PR #5](https://github.com/rainguy/jgnash/pull/5) |
| JavaFX 21.0.13.1 | The catalog-only proposals failed required CI. Revisit in `DEP-08` with the `PKG-01` images, native startup checks, and visual/accessibility review. Keep the JavaFX modules and classifiers aligned. [PR #4](https://github.com/rainguy/jgnash/pull/4) · [PR #32](https://github.com/rainguy/jgnash/pull/32) |
| JUnit 6.1.3 | A major upgrade from 5.14.4; the catalog-only proposal failed required CI. Re-evaluate as a separate test-library upgrade with Java 21 and Gradle 8.14 compatibility checks, refreshed locks and verification metadata, and the full test gate. Keep the BOM aligned in both builds. [PR #33](https://github.com/rainguy/jgnash/pull/33) |
| Log4j API 2.26.1 | The catalog-only proposal failed required CI with a strict lock conflict against 2.25.5. Re-evaluate with refreshed locks and verification metadata, either with `DEP-04` logging normalization or as a reviewed isolated runtime floor update; compare upstream checksums and keep the report-core override aligned. [PR #34](https://github.com/rainguy/jgnash/pull/34) |
| Gradle Actions v6.5.0+ | Dependabot proposed an unreleased `main` commit (`1c69ac8`) rather than the tagged v6.5.0 release (`e8fca55`). That release resolves `org.gradle:github-dependency-graph-gradle-plugin` 1.5.1, which is absent from verification metadata and failed the PR #31 dependency snapshot. Evaluate the stable release with reviewed verification metadata and a passing snapshot, and pin both Actions to full commit SHAs matching their version comments. [PR #30](https://github.com/rainguy/jgnash/pull/30) · [PR #31](https://github.com/rainguy/jgnash/pull/31) |
| H2 2.2.220 | The catalog-only proposal conflicted with the 1.4.200 lock. Keep the destination engine upgrade in `DATA-11` after `DATA-05` and `DATA-06`. Require `TEST-08` against the candidate and rehearse restore before accepting the upgrade. [PR #11](https://github.com/rainguy/jgnash/pull/11) |
| Rust `msgbox` 0.7.0 | The required Windows job failed. Revisit during `PKG-02` only if the legacy launcher needs the update before retirement. Validate the locked build and launcher startup on Windows. [PR #3](https://github.com/rainguy/jgnash/pull/3) |

## 1. Purpose

This document is the reusable implementation plan for modernizing jGnash. It is intended to be usable as:

- a roadmap for maintainers;
- a source for GitHub issues and milestones;
- a review checklist for modernization pull requests;
- a record of sequencing and compatibility constraints;
- a safety plan for user financial data and network-facing features;
- a definition of done for a modernized release.

The plan deliberately separates build recovery, dependency upgrades, persistence migration, security work, architecture work, and user-facing changes. These areas should not be combined into one large pull request.

## Execution tracking

This document is the authoritative execution ledger. Record each completed work item's implementation commit, acceptance evidence, and completion date, along with its verified point release or its CI/documentation-only exemption. An item that requires a release can be recorded as **Accepted, release pending** after acceptance checks pass and until its binary-backed release is published and verified. Earlier completion entries retain their historical status. Work items absent from the ledger are pending.

| Work item | Status | Implementation commit | Completed | Notes |
|---|---|---|---|---|
| `BASE-01` | Complete | [`4c4707d56`](https://github.com/rainguy/jgnash/commit/4c4707d56) | 2026-08-07 | Added the active support policy and linked it from the README. |
| `BASE-02` | Complete | [`4c4707d56`](https://github.com/rainguy/jgnash/commit/4c4707d56) | 2026-08-07 | Added the ADR process, template, index, and seven initial accepted decisions. |
| `BASE-03` | Complete | [`5c7038746`](https://github.com/rainguy/jgnash/commit/5c7038746) | 2026-08-07 | Archived the verified Temurin 11 environment, 345-test result set, nine runtime dependency reports, dependency-update snapshot, and successful legacy distribution fingerprint. |
| `BASE-04` | Complete | [`499c7d06a`](https://github.com/rainguy/jgnash/commit/499c7d06a) | 2026-08-07 | Added 10 valid and five truncated synthetic fixtures spanning all five persistence stores, the three SQL password variants, reviewed semantic summaries, payload hashes with full manifest coverage, and documented generation/provenance. The 20-test catalog suite passes on both Java 21 and the recorded Java 11 baseline; the full Java 21 suite passes with 365 tests and two skips. |
| `BASE-05` | Complete | [`4c4707d56`](https://github.com/rainguy/jgnash/commit/4c4707d56) | 2026-08-07 | Added the modernization pull-request scope, compatibility, data-safety, security, validation, rollback, and documentation checklist. |
| `BUILD-01` | Complete | [`211c8d16e`](https://github.com/rainguy/jgnash/commit/211c8d16e) (Gradle 7 bridge), [`f49a0aaba`](https://github.com/rainguy/jgnash/commit/f49a0aaba) (Gradle 8 target) | 2026-08-07 | Completed the isolated 6.8.2 → 7.6.6 → 8.14.3 path with official wrapper checksums, fatal deprecation gates, public Gradle APIs, explicit JUnit launchers, and successful legacy distribution builds. |
| `BUILD-02` | Complete | [`a85f599c9`](https://github.com/rainguy/jgnash/commit/a85f599c9) | 2026-08-08 | Declared Java 21 toolchains and release bytecode, documented discovery, and fixed Java 21 Nashorn, PDF locale-spacing, and Javadoc compatibility. Local toolchain and bytecode proofs pass; [hosted run 31290582782](https://github.com/rainguy/jgnash/actions/runs/31290582782) validates clean Temurin 21 builds on Ubuntu, Windows, macOS Intel, and macOS Apple Silicon. |
| `BUILD-03` | Complete | [`f0f07d2b0`](https://github.com/rainguy/jgnash/commit/f0f07d2b0) | 2026-08-08 | Added an included `build-logic` convention plugin for Java 21, compilation, Javadoc, JUnit Platform, shared test dependencies, concise test logging, reproducible archives, coordinates, and manifest metadata. All modules apply it explicitly; its warning-clean TestKit functional test is wired into `check`. The full suite and legacy distribution build pass. |
| `BUILD-04` | Complete | [`b16130cf2`](https://github.com/rainguy/jgnash/commit/b16130cf2) | 2026-08-08 | Moved every production library and external plugin version to `gradle/libs.versions.toml`, documented compatibility pins, shared the catalog with `build-logic`, converted JavaFX platform classifiers to catalog variants, and removed `gradle.properties`. Updated the dependency-report plugin to its current stable ID and version; catalog-aware update reporting, a clean full check, and the legacy distribution build pass with fatal Gradle deprecation handling. |
| `BUILD-05` | Complete | [`2661273bc`](https://github.com/rainguy/jgnash/commit/2661273bc) | 2026-11-15 | Both builds centralize library resolution in settings with Maven Central and `FAIL_ON_PROJECT_REPOS`; plugin resolution explicitly uses the Gradle Plugin Portal. Removed normal Maven Local resolution; neither build uses JCenter or offers a local-publication opt-in. Six functional cases exercise both production settings files, reject module repositories, and reject an artifact planted in Maven Local. The clean Java 21 gate passes with 373 discovered tests and two expected local network skips; [run 43727471281](https://github.com/rainguy/jgnash/actions/runs/43727471281) passes on Ubuntu x64, Windows x64, macOS Intel, macOS Apple Silicon, and wrapper validation. |
| `BUILD-06` | Complete | [`58a5110eb`](https://github.com/rainguy/jgnash/commit/58a5110eb), [`45f68ed86`](https://github.com/rainguy/jgnash/commit/45f68ed86) | 2026-11-15 | Added strict locks across all 12 projects and SHA-256 verification of artifacts/metadata, including plugins, standalone build logic, and all 28 supported JavaFX native JARs. [Baseline review and discovery evidence](docs/baselines/build-06-2026-11-15/README.md) record unchanged resolved versions, three integrity regression cases, and a fresh-cache Java 21 gate with 376 tests and two expected skips. Weekly/manual CI disables cache restoration; [run 43732630158](https://github.com/rainguy/jgnash/actions/runs/43732630158) passes all four platforms, standalone resolution, and wrapper validation. One Ubuntu core-suite timeout required a single fresh-runner retry; its undetermined cause and successful local repeat are recorded in the baseline. |
| `BUILD-07` | Complete | [`bc61c2898`](https://github.com/rainguy/jgnash/commit/bc61c2898) | 2026-11-30 | Removed build-host metadata from generated resources and tracked the release ZIP as a Gradle task output. Two clean builds per target match SHA-256 for 10 module JARs and the unsigned distribution ZIP and TAR. The local Java 21 gate discovered 376 tests with two expected network skips. The hosted test matrix passes on all four targets, and Gradle wrapper validation passed. [Build instructions](docs/building.md#reproducible-archives) · [Hosted run](https://github.com/rainguy/jgnash/actions/runs/46419829335) |
| `CI-01` | Complete | [`0df7d686b`](https://github.com/rainguy/jgnash/commit/0df7d686b), [`2bef88df2`](https://github.com/rainguy/jgnash/commit/2bef88df2), [`73ec99a11`](https://github.com/rainguy/jgnash/commit/73ec99a11), [`ec5ce8c51`](https://github.com/rainguy/jgnash/commit/ec5ce8c51), [`d58232890`](https://github.com/rainguy/jgnash/commit/d58232890) | 2026-08-08 | Replaced duplicated workflows with one least-privilege, concurrency-controlled matrix for pushes, pull requests, and manual runs. Actions use reviewed full SHAs, failed tests upload reports, fixture behavior is deterministic across hosts, and [run 31290582782](https://github.com/rainguy/jgnash/actions/runs/31290582782) passes on all four required OS/architecture targets. |
| `CI-02` | Complete | [`0df7d686b`](https://github.com/rainguy/jgnash/commit/0df7d686b) | 2026-08-08 | Replaced obsolete wrapper validation with the maintained Gradle action pinned to a reviewed full SHA. It runs for pull requests, pushes, and manual dispatch; [run 31290582782](https://github.com/rainguy/jgnash/actions/runs/31290582782) passed wrapper validation. |
| `CI-03` | Complete | [`3283a7098`](https://github.com/rainguy/jgnash/commit/3283a70984a3474ee522aa407271b715d8f3c99d) | 2026-12-25 | Split tests into fast, integration, migration, UI, and compatibility lanes while preserving every existing test. Implementation and documentation merged in [PR #15](https://github.com/rainguy/jgnash/pull/15). [Pull request matrix](https://github.com/rainguy/jgnash/actions/runs/51857819022) and [pull request security checks](https://github.com/rainguy/jgnash/actions/runs/51857819024) passed, including the 20 legacy fixture tests in required Linux pull request coverage. The exact-commit Java 21 clean gate discovered 382 invocations with all 380 prior identities and both expected Yahoo network skips preserved plus two focused TestKit cases, and Javadocs, distribution, strict dependency resolution, and locked runtime dependency reporting passed. [Fresh-cache full matrix](https://github.com/rainguy/jgnash/actions/runs/51859180555) passed all four platforms and wrapper validation on the exact commit. [Extended security and Windows ZIP/SBOM run](https://github.com/rainguy/jgnash/actions/runs/51859180636) passed. [Release 3.7.4](https://github.com/rainguy/jgnash/releases/tag/3.7.4) published the legacy ZIP, matching SHA-256, and CycloneDX 1.6 SBOM, and a fresh download of all three assets matched the candidate byte for byte. Validated SHA-256 `9180c5d32fc98753e694722fcedf3b3f2077b4b0e31deec505cfe2bb8916db54`, schema, all 80 ZIP files including 70 JARs, and six inventoried Windows Rust runtime crates. [Discovery evidence](docs/baselines/ci-03-2026-12-25/README.md) |
| `CI-04` | Complete | [`ab6b98ab7`](https://github.com/rainguy/jgnash/commit/ab6b98ab7), [`df34f23f9`](https://github.com/rainguy/jgnash/commit/df34f23f9), [`10d0c7b72`](https://github.com/rainguy/jgnash/commit/10d0c7b72) | 2026-12-18 | Dependabot checks Gradle libraries, the wrapper, Actions, and Cargo weekly. Its first runs opened six proposals at the configured limits, detected the Gradle wrapper patch, and grouped all seven JavaFX modules under one catalog version. Strict Gradle locking blocked the catalog-only proposals. The local Java 21 gate discovered 376 tests with two expected network skips, including 20 passing legacy fixture tests. The four platforms in use at acceptance and wrapper validation passed, including a locked Rust build on Windows. The current `master` ruleset requires the three active platform checks, wrapper validation, and dependency review. [Hosted acceptance](https://github.com/rainguy/jgnash/actions/runs/50427704657) · [Required checks](https://github.com/rainguy/jgnash/rules/29957811) |
| `CI-05` | Complete | [`bc346e57f`](https://github.com/rainguy/jgnash/commit/bc346e57f) | 2026-12-25 | CI/documentation-only exemption. Hosted publication accepted the [default-branch](https://github.com/rainguy/jgnash/actions/runs/51787070936) and [pull request](https://github.com/rainguy/jgnash/actions/runs/51787129837) Gradle snapshots. [Verification PR #13](https://github.com/rainguy/jgnash/pull/13) showed Awaitility 4.3.0 removed and 4.4.0 added. Dependency review is [required on master](https://github.com/rainguy/jgnash/rules/29957811), and secret scanning and push protection are enabled. [Hosted security checks](https://github.com/rainguy/jgnash/actions/runs/51783852066) produced the CodeQL and OSV reports and a CycloneDX 1.6 SBOM. Verified the downloaded ZIP checksum and all 80 ZIP files, including 70 JARs, plus six inventoried Rust runtime crates. The local Java 21 gate discovered 380 tests with two expected network skips. The [four-platform matrix and wrapper validation](https://github.com/rainguy/jgnash/actions/runs/51783851952) passed. [Security check policy](docs/security-checks.md) |
| `CI-06` | Complete | [`dd4cecb58`](https://github.com/rainguy/jgnash/commit/dd4cecb582a686b90c1334a317a586df2597a15e) | 2026-12-26 | JaCoCo 0.8.13 applied in the shared convention plugin; separate per-lane execution data for all five lanes is merged into module HTML/XML/CSV reports, including `jgnash-tests` data for cross-module coverage of `jgnash-core`. Reporting is informational with no thresholds. Local Java 21 clean gate: 382 tests, 2 expected network skips (test=101 [build-logic 12, jgnash-fx 1, jgnash-tests 83, mt940 5], integrationTest=256 [2 skipped], migrationTest=20, uiTest=1, compatibilityTest=4). Hosted `coverage-reports` artifact verified: artifact ID 17936120807 in [run 52008734775](https://github.com/rainguy/jgnash/actions/runs/52008734775), with `jgnash-core` XML counters 23142 covered instructions / 17002 missed and 5428/4026 lines, and HTML plus XML present for 9 production modules. Full hosted CI matrix with wrapper validation passed on the release commit ([run 52014457731](https://github.com/rainguy/jgnash/actions/runs/52014457731)). [Release 3.7.5](https://github.com/rainguy/jgnash/releases/tag/3.7.5) published with SHA-256 `292d1419d2d9a82245326d61f39086c4576a5a413652714820af8ae465dbd8b1`, and the published ZIP, checksum, and SBOM matched the [tagged CI inventory](https://github.com/rainguy/jgnash/actions/runs/52015534912) byte for byte. This point release also carried the post-3.7.4 runtime dependency security updates into a verified release. |
| `DATA-08` | Partially implemented | [`a17dc4b1f`](https://github.com/rainguy/jgnash/commit/a17dc4b1f) | — | Updated HSQLDB from 2.5.1 to 2.7.1 with refreshed locks and verification metadata. PR #22 records a passing local Java 21 gate, including migration, integration, and compatibility lanes. The full hosted matrix passed on merge commit `0f2091f06`. Pending acceptance covers explicit schema migrations, the `TEST-08` candidate gate, embedded and remote behavior, shutdown and companion files, and the format support decision. [PR #22](https://github.com/rainguy/jgnash/pull/22) · [Merge CI](https://github.com/rainguy/jgnash/actions/runs/51990237684) |
| `DEP-01` | Partially implemented | [`58a5110eb`](https://github.com/rainguy/jgnash/commit/58a5110eb), [`ab6b98ab7`](https://github.com/rainguy/jgnash/commit/ab6b98ab7) | — | The dependency policy already covers lock and checksum updates, PR checks, and separate review for high-risk changes. The four upgrade lanes and their required evidence still need to be documented. [Dependency policy](docs/dependency-policy.md) |
| `DEP-02` | Complete | [`f31311aec`](https://github.com/rainguy/jgnash/commit/f31311aec), [`2afe86e00`](https://github.com/rainguy/jgnash/commit/2afe86e00) | 2026-11-12 | Completed the Java 21-compatible test-library lane with an explicit JUnit BOM in both builds and replacement of junit-extensions with built-in `@TempDir`. The clean Java 21 gate preserves all 367 discovered tests, with two expected local network skips; the expanded TestKit test verifies resolved versions and two isolated parameterized invocations. [Dependency trees and per-suite discovery evidence](docs/baselines/dep-02-2026-11-12/README.md) are archived; [run 43351870768](https://github.com/rainguy/jgnash/actions/runs/43351870768) passes on Ubuntu x64, Windows x64, macOS Intel, macOS Apple Silicon, and wrapper validation. |
| `DEP-03` | Partially implemented | [`f31311aec`](https://github.com/rainguy/jgnash/commit/f31311aec) | — | Updated Picocli, Nashorn, and Apache Commons Lang, CSV, Collections, and Text. Compilation and the complete suite pass; focused CSV behavior fixtures and dependency-removal review remain open. |
| `DEP-05` | Partially implemented | [`f31311aec`](https://github.com/rainguy/jgnash/commit/f31311aec) | — | Updated POI to 5.5.1 and PDFBox on the compatible 2.0 line to 2.0.37. Existing spreadsheet semantic and PDF raster tests pass; representative office-application validation and the separate PDFBox 3 migration remain open. |
| `DEP-06` | Partially implemented | [`f31311aec`](https://github.com/rainguy/jgnash/commit/f31311aec) | — | Updated XStream and xstream-hibernate to 1.4.21. The data-format catalog and complete suite pass without fixture changes; explicit permission and malicious-input acceptance remain open. |
| `DEP-07` | Partially implemented | [`f31311aec`](https://github.com/rainguy/jgnash/commit/f31311aec) | — | Updated Netty to stable 4.1.137.Final and passed distributed-lock, encrypted-lock, and file-transfer tests. Backpressure and the later remote-security suite remain open. |
| `DEP-08` | Partially implemented | [`f31311aec`](https://github.com/rainguy/jgnash/commit/f31311aec) | — | Updated JavaFX to 21.0.12 and aligned TestFX/Monocle. The hosted build matrix is green, and JavaFX tests run headless where supported. Packaged native startup and smoke tests on the three supported targets, plus visual/accessibility review, remain open. [Test lanes](docs/building.md#test-lanes) · [Supported targets](docs/support-policy.md#operating-system-and-architecture-support) |
| `PKG-01` | Complete | [`6aa566e87`](https://github.com/rainguy/jgnash/commit/6aa566e87), [`756d4db47`](https://github.com/rainguy/jgnash/commit/756d4db47), [`8a44db237`](https://github.com/rainguy/jgnash/commit/8a44db237) (merged in [PR #35](https://github.com/rainguy/jgnash/pull/35); release commit [`f04c2fce4`](https://github.com/rainguy/jgnash/commit/f04c2fce46a6c9041a7e785e1437197463c86ce9)) | 2026-12-30 | Added host-specific unsigned `jpackage` app images for Linux x64, Windows x64, and macOS Apple Silicon with bundled Java 21 runtime, host JavaFX 21.0.12 classifier JARs and natives, application JARs, `mt940` plugin, license, and docs. Added native verifier with launcher classpath/config checks, exact plugin manifest validation, bundled-launcher/runtime payload probe, isolated JVM home/cache, and task input tracking for `jpackage`/`jlink`/runtime metadata/JDK `jmods`; added hosted native-image matrix and `mac-aarch64` bootloader classifier. Local Java 21 gate: 391 Gradle tests (2 expected skips) plus 14 Python verifier tests; Javadocs, strict dependency resolution, locked runtime dependency reporting, and `:jgnash-fx:distZip` passed. Hosted PR matrix [run 52783443630](https://github.com/rainguy/jgnash/actions/runs/52783443630) and release-commit CI [run 52786381198](https://github.com/rainguy/jgnash/actions/runs/52786381198) passed all targets and wrapper validation. [Release 3.7.6](https://github.com/rainguy/jgnash/releases/tag/3.7.6) published the legacy ZIP, checksum, and CycloneDX 1.6 SBOM; fresh download matched tagged inventory [run 52794349112](https://github.com/rainguy/jgnash/actions/runs/52794349112) with ZIP SHA-256 `f94178396a68db8c8ac655f389028a65de64b9c21a7d93544793a2e1116dad88`. Native images remain unsigned previews; signing is `PKG-03` and the packaged-runtime cutover awaits `SEC-01`. |
| `SEC-01` | Complete | [`b009f74ed`](https://github.com/rainguy/jgnash/commit/b009f74ed6263114f0cff5aca5746e8261acf25a) (merged in [PR #43](https://github.com/rainguy/jgnash/pull/43); release commit [`009846efc`](https://github.com/rainguy/jgnash/commit/009846efc9180b9d3d57c3637237f456f9eb3b28)) | 2027-01-01 | Removed runtime JavaFX downloads and restart handling; shipped three verified platform ZIPs with SHA-256 and CycloneDX 1.6 SBOMs. Independent round 5 [approved the exact PR head](https://github.com/rainguy/jgnash/pull/43#issuecomment-8272192554), hosted matrix and Security passed on the release commit, and all nine [Release 3.7.8](https://github.com/rainguy/jgnash/releases/tag/3.7.8) assets were downloaded and verified. See [release verification](#sec-01-release-verification) for hashes and target-smoke evidence limits. |
| `SEC-04` | Complete | [`101ac8dab`](https://github.com/rainguy/jgnash/commit/101ac8dab702a4e0c405656e2642b93050397598), [`cbfc1aa60`](https://github.com/rainguy/jgnash/commit/cbfc1aa606dc2ce15ab169e68f12b0883caa37a9), [`a2ea84b0d`](https://github.com/rainguy/jgnash/commit/a2ea84b0d0e0aaa018d4c84b53ed41beb53f1004), [`52d77c45f`](https://github.com/rainguy/jgnash/commit/52d77c45fb329f4d578ba0a42090ae9783714061) (merged in [PR #38](https://github.com/rainguy/jgnash/pull/38), [PR #39](https://github.com/rainguy/jgnash/pull/39), [PR #40](https://github.com/rainguy/jgnash/pull/40), and [PR #41](https://github.com/rainguy/jgnash/pull/41); release commit [`b23c108db`](https://github.com/rainguy/jgnash/commit/b23c108dbcd5fdef4afecf1a6d0e2e3f1d7bffbc)) | 2026-12-31 | Implemented and documented the ADR 0009 secure remote-mode disposition in [`docs/security/remote-mode.md`](docs/security/remote-mode.md): TLS 1.3 mutual authentication and explicit certificate-fingerprint capability policy; fail-closed startup; pre-TLS limits, backoff, throttling, and timeouts; strict versioned framing and bounded typed message codec; loopback internal H2/HSQLDB backend behind a TLS JDBC gateway with generation-scoped loopback client tunnel; certificate-identity relay fencing with backend-session barrier before unlock; bounded lock ownership/session cleanup; portable ASCII attachment namespace with journaled durable migration, atomic staging, reserved targets, flow-controlled transfers, and open/committed/cancelled download handoff lifecycle; checked durability barriers (HSQLDB `CHECKPOINT` and direct file/directory fsync, H2 `CHECKPOINT SYNC`, XStream checked atomic replace and directory fsync, shared `DirectoryDurability`) and synchronous HSQLDB catalog shutdown on server cleanup; authenticated shutdown; and remote-mode integration/regression coverage. Independent review by `chatgpt_codex/gpt-6.2-sol` approved PR #38, PR #39, PR #40, and PR #41. Local Java 21 gate: 577 Gradle tests (2 expected network skips) plus 14 Python verifier tests. Tagged release commit passed full hosted CI matrix [run 53044343850](https://github.com/rainguy/jgnash/actions/runs/53044343850) (after rerunning the transient macOS attachment-streaming failure) and Security checks [run 53044343842](https://github.com/rainguy/jgnash/actions/runs/53044343842). [Release 3.7.7](https://github.com/rainguy/jgnash/releases/tag/3.7.7) published the legacy ZIP, checksum, and CycloneDX 1.6 SBOM; fresh download verified ZIP SHA-256 `53761c749f55d2f8669077d1970f6d0ba75ea3f7d5a97e88d022072c6398e803` against both checksum and SBOM. |
| `SEC-02` | Complete | [`4fbf96c0d`](https://github.com/rainguy/jgnash/commit/4fbf96c0d) | 2026-12-21 | Scoped JPA settings to each connection, separated credentials from JDBC URLs, and sanitized log, system information, and exception output. Four focused canary tests and all 20 legacy fixture tests passed. The clean Java 21 gate discovered 380 tests with two expected network skips. [Release commit CI](https://github.com/rainguy/jgnash/actions/runs/50802660421) passed on all four platforms with wrapper validation. [3.7.3](https://github.com/rainguy/jgnash/releases/tag/3.7.3) was downloaded from GitHub and its published ZIP checksum verified. |
| `SEC-07` | Complete | [`4c4707d56`](https://github.com/rainguy/jgnash/commit/4c4707d56) | 2026-08-07 | Added private reporting routes, response targets, disclosure rules, and the current remote-mode warning. |
| `TEST-05` | Partially implemented | [`499c7d06a`](https://github.com/rainguy/jgnash/commit/499c7d06a) | — | Required Linux CI reads valid fixture copies against reviewed summaries, checks the payload manifest, verifies truncated-file detection, and exercises wrong passwords. Add reader-level rejection checks for the truncated fixtures and compare source hashes before and after each reader attempt. [Fixture catalog](jgnash-tests/src/test/resources/jgnash/engine/fixtures/README.md) |

## 2. Historical repository baseline

The following observations were verified from the repository on 2026-08-07.

### 2.1 Project shape

- The repository contains approximately 92,000 lines of Java in 516 Java source files.
- The Gradle build contains these Java subprojects:
  - `jgnash-bayes`
  - `jgnash-resources`
  - `jgnash-core`
  - `jgnash-convert`
  - `jgnash-plugin`
  - `jgnash-fx`
  - `jgnash-report-core`
  - `jgnash-fx-test-plugin`
  - `mt940`
  - `jgnash-tests`
- The repository also contains:
  - a Rust launcher under `rust-launcher`;
  - Rhino example scripts under `rhino-scripts`;
  - a LaTeX user manual under `jgnash-manual`;
  - GitHub Actions workflows for Linux, macOS, Windows, and wrapper validation.
- The separation between the UI-independent modules and `jgnash-fx` is a useful foundation and should be preserved.
- There are no `module-info.java` files. Several jars only declare `Automatic-Module-Name`.

### 2.2 Build and runtime baseline

- The wrapper pins Gradle 6.8.2 in `gradle/wrapper/gradle-wrapper.properties`.
- The documented runtime baseline is Java 11.
- The build does not define a Java toolchain or `--release` target.
- Consequently, produced bytecode and API usage depend on whichever JDK happens to run Gradle.
- A verification run using Java 21 failed in `:jgnash-bayes:compileJava` before tests ran:
  - Gradle 6.8.2 attempted internal access to `com.sun.tools.javac.code.Symbol$TypeSymbol`;
  - Java 21 rejected that access with `IllegalAccessError`;
  - Gradle also reported that deprecated build features make the build incompatible with Gradle 7.
- The root build still declares `jcenter()` and `mavenLocal()` in addition to Maven Central.
- Version values are spread across `gradle.properties` and individual build scripts.
- The resource build embeds the current date, build JVM, and operating system into artifacts, preventing reproducible output.

### 2.3 Dependency baseline

The dependency versions are predominantly from 2020-2021. Important examples include:

- JavaFX 15.0.1;
- Hibernate ORM 5.4.28.Final and `javax.persistence`;
- H2 1.4.200;
- HSQLDB 2.5.1;
- XStream 1.4.15;
- Netty 4.1.59.Final;
- SLF4J 1.8.0-beta4;
- JUnit 5.7.1;
- TestFX 4.0.16-alpha and an old Monocle build;
- Apache POI 5.0.0;
- PDFBox 2.0.22.

The repository's dependency-update task reports newer releases for nearly every managed dependency. That report also proposes alpha, beta, early-access, and incompatible major versions, so it must be treated as discovery output, not as an automatic upgrade prescription.

### 2.4 Persistence baseline

- `jgnash-core` supports several durable formats:
  - binary XStream;
  - XML XStream;
  - old H2 page-store files identified as H2 1.3;
  - H2 MVStore files identified as H2 1.4;
  - HSQLDB files.
- Approximately 49 source files import `javax.persistence`.
- `persistence.xml` uses the Java Persistence 2.0 namespace.
- Hibernate schema handling uses `hibernate.hbm2ddl.auto=update`.
- The code contains explicit compatibility behavior for old H2 storage formats.
- The shared `EngineTest` contract is exercised by multiple storage implementations. This is a strong starting point for storage migration testing.
- Existing user files are financial records. Preserving the ability to open, back up, validate, and recover those records is the highest compatibility requirement in this plan.

### 2.5 Test baseline

- The repository has 47 Java test source files and about 173 JUnit test methods.
- Core engine behavior has substantial reusable contract coverage through `EngineTest`.
- There is no configured coverage report or coverage threshold.
- There is no explicit split between unit, integration, migration, network, and UI test suites.
- Several tests use wall-clock time, random values, or `Thread.sleep`, which can cause slow or nondeterministic CI.
- `jgnash-fx` contains 227 production Java files but only two files under `src/test`; one is primarily an interactive JavaFX control demonstration rather than an automated test.
- Test logging prints started and passed events plus standard streams, creating noisy CI output.

### 2.6 CI and release baseline

- The CI workflows use mutable `@master` references for several actions.
- The Linux, macOS, and Windows workflows are mostly duplicated.
- Normal CI is triggered on `push`, while only wrapper validation explicitly runs on pull requests.
- CI installs Java 11 and does not test a supported JDK matrix.
- The wrapper validation action and workflow versions are old.
- There is no visible dependency review, static analysis, SBOM generation, artifact provenance, or automated release pipeline.
- Packaging manually assembles cross-platform JavaFX jars, renames zip output in `doLast`, and includes a prebuilt Rust Windows executable.
- The application may download platform-specific JavaFX jars on first launch and then request a restart.
- The README still describes obsolete platform instructions, AdoptOpenJDK links, Travis CI, Java 12-14 testing, and manual AppleScript installation.

### 2.7 Security-sensitive baseline

The following items require security treatment, not only general refactoring:

- `BootLoader` downloads executable JavaFX jars at runtime and verifies them using an MD5 file downloaded from the same location.
- `EncryptionManager`:
  - derives a key by applying unsalted SHA-256 directly to the password;
  - requests provider-default `AES`, normally resulting in ECB mode;
  - does not authenticate ciphertext;
  - converts `char[]` passwords to immutable `String` values;
  - does not fully clear temporary password material.
- H2 remote access explicitly uses TCP while the SSL path is commented out.
- Database passwords are appended to JDBC URLs.
- One remote HSQLDB URL containing a password is logged.
- JPA configuration starts from `System.getProperties()` and then adds database configuration and credentials to that shared object.
- Proxy passwords are stored directly in Java Preferences.
- Remote database, message bus, lock, and attachment services need a single documented threat model and transport-security design.

These observations do not by themselves prove exploitation. They do justify treating remote access and credential handling as a priority audit and remediation workstream.

## 3. Modernization goals

### 3.1 Required outcomes

- A clean checkout builds and tests reproducibly with one documented command.
- The build runs on a maintained Gradle version and uses a declared Java toolchain.
- CI validates pull requests on Linux, macOS, and Windows.
- Shipped applications include a suitable runtime and all JavaFX components; first launch does not download executable dependencies.
- Dependencies are on maintained release lines or have documented exceptions.
- Existing supported jGnash data files can be migrated without silent data loss.
- Every destructive or format-changing migration creates a verified backup first.
- Storage schema changes are explicit, versioned, testable, and recoverable.
- Remote access is either secured with standard authenticated transport security or disabled by default until it is secure.
- Passwords and secrets do not appear in logs, URLs, global properties, generated reports, or ordinary preferences.
- CI produces useful test, coverage, dependency, and security reports.
- Release artifacts are platform-specific, checksummed, and generated by CI from a tagged commit.
- Documentation describes current supported platforms, data migration, backup behavior, and recovery steps.

### 3.2 Desired outcomes

- Core services can be tested without global singletons.
- UI controllers depend on narrow application services instead of calling `EngineFactory` throughout the UI.
- Storage implementations are selected through an explicit provider registry rather than reflective enum construction.
- Dependency declarations and common build behavior are centralized.
- Logging is structured enough to diagnose failures without leaking user data.
- Automated tests cover migration fixtures and high-value JavaFX workflows.
- The plugin API has an explicit compatibility/versioning policy.
- Contributors can understand the architecture from concise repository documentation.

### 3.3 Non-goals for the first modernization release

- Rewriting the application in another language.
- Replacing JavaFX with a web or mobile UI.
- Replacing every static factory in one change.
- Introducing a large dependency-injection framework solely to remove singletons.
- Removing old data formats before a tested migration path exists.
- Redesigning accounting behavior while infrastructure is changing.
- Combining UI redesign with the persistence migration.
- Enabling preview Java features in production.
- Selecting early-access, alpha, or beta dependencies without a written reason.

## 4. Guiding principles

- Protect user data before improving developer convenience.
- Establish a green baseline before broad refactoring.
- Change one major compatibility axis at a time.
- Keep upgrade pull requests small enough to bisect.
- Add characterization tests before changing legacy behavior.
- Treat file-format compatibility as a public API.
- Prefer standard JDK security and packaging capabilities over custom implementations.
- Prefer immutable, explicit configuration over process-global state.
- Prefer maintained release lines over the numerically newest artifact.
- Keep production and migration code observable, but never log secrets or full financial records.
- Make rollback possible at every storage and release milestone.
- Record consequential decisions as short architecture decision records under `docs/adr/`.

## 5. Proposed target baseline

Accepted ADRs define the Java 21, Gradle bridge, and packaging baselines. Record any later change to those decisions in a superseding ADR.

### 5.1 First supported modernization baseline

- Java language/runtime baseline: Java 21.
- Gradle bridge target: latest stable Gradle 8.14 patch release.
- Gradle final target: a supported Gradle 9 release after plugin and script compatibility is proven. See [BUILD-09](#build-09-adopt-gradle-9) for the packaging prerequisite.
- JavaFX bridge target: JavaFX 21 release line.
- Packaging: platform-specific `jpackage` installers/images containing a trimmed or complete runtime.
- Persistence namespace: Jakarta Persistence.
- Hibernate: a maintained Hibernate line selected after the migration fixture suite passes; do not jump directly from 5.4 without an intermediate compatibility step.
- Test framework: a maintained JUnit Jupiter release compatible with the chosen Gradle and Java baseline.
- CI runtime: Java 21. The timing of a Java 25 compatibility lane is an [open decision](#29-open-decisions-requiring-maintainer-approval).

### 5.2 Why use bridge targets

- Java 21 is a stable modernization target and is sufficient to remove the current Gradle/JDK build failure.
- Moving build tooling, Java language level, JavaFX, Hibernate, database engines, and packaging simultaneously would make failures difficult to isolate.
- Gradle 8.5 and later can run on Java 21; an 8.14 patch release provides a practical bridge before adopting Gradle 9.
- Matching Java and JavaFX major lines first reduces JavaFX compatibility variables.
- A later Java 25/JavaFX 25 move can be evaluated once storage migration and packaging are stable.

## 6. Delivery structure

Each milestone closes when its required work items are complete and the exit evidence is recorded in the ledger. M0 through M2 are complete. M3 closes and M4 becomes active when this post-release tracking PR merges. Use the [work-item index](#19-work-item-index-and-prerequisites) for prerequisites, which can come from a later milestone.

| Milestone | Required items and exit evidence |
|---|---|
| `M0` Baseline and safety net | `BASE-01` through `BASE-05`. Preserve the archived legacy build and reviewed data fixtures. |
| `M1` Build restored on Java 21 | `BUILD-01` through `BUILD-04`. Verify the Java 21 toolchain, bytecode target, and clean build. |
| `M2` Modern CI and dependency hygiene | `BUILD-05` through `BUILD-07`, `CI-01` through `CI-06`, `DEP-02`, and the early `SEC-02` fix. Verify the required hosted matrix, reproducible archives, separately runnable test lanes, and published security and coverage reports. |
| `M3` Security-critical packaging and credential fixes | **Complete on merge of this tracking PR.** `PKG-01`, `SEC-01`, and `SEC-04` are released and verified, with `SEC-02` already complete. Offline startup was verified on all three supported targets; see [SEC-01 release verification](#sec-01-release-verification) for the exact-byte scope. |
| `M4` Maintained non-persistence dependencies | `DEP-01` and `DEP-03` through `DEP-08`, including any prerequisites from the test and migration work. Record the domain-specific acceptance evidence for each upgrade. |
| `M5` Persistence migration tooling | `DATA-01` through `DATA-05`, `DATA-10`, `TEST-05`, and `TEST-08`. Demonstrate read-only inspection, verified backup and restore, conversion, and end-to-end verification on an existing supported destination engine. |
| `M6` Jakarta Persistence and maintained databases | `DATA-06` through `DATA-09` and `DATA-11`. Run the migration suite against every candidate engine and verify explicit schema upgrades and the support policy for each legacy format. |
| `M7` Service boundaries and testability | `ARCH-01` through `ARCH-04`, `ARCH-07`, `ARCH-08`, and `TEST-07`. Verify the legacy and versioned plugin contracts and document module boundaries. |
| `M8` JavaFX quality and accessibility | `TEST-06` and `UI-01` through `UI-04`. Verify the packaged UI flows and accessibility checklist. |
| `M9` Modern release candidate | `PKG-02` through `PKG-04`, `SEC-05`, `SEC-06`, `DOC-01`, `DOC-02`, `DOC-04`, and `DOC-05`. Meet the stable release gates in §21 and rehearse publishing and recovery. Complete `SEC-03` if the selected remote-mode design still needs application-level message encryption. |
| `M10` Post-modernization cleanup | Track [Gradle 9](#build-09-adopt-gradle-9), compiler/API checks, JPMS reassessment, quality work, and other follow-ups by work-item ID. Close when each remaining item is completed or explicitly deferred with a rationale. |

Each issue uses its work-item ID and follows the point release policy in §21, including items completed ahead of their milestone.

## 7. Phase 0: baseline and governance

### BASE-01: Record the support policy

Status: **Complete** — implementation commit [`4c4707d56`](https://github.com/rainguy/jgnash/commit/4c4707d56)

- Add `docs/support-policy.md`.
- Define:
  - supported Java runtime;
  - supported operating-system versions and architectures;
  - supported data-file formats;
  - supported import/export formats;
  - plugin compatibility guarantees;
  - how long old releases receive security/data-migration fixes.
- Explicitly state whether remote multi-user mode is supported during modernization.
- Acceptance criteria:
  - policy is reviewed before removing any compatibility path;
  - README links to it;
  - release checklist refers to it.

### BASE-02: Add architecture decision records

Status: **Complete** — implementation commit [`4c4707d56`](https://github.com/rainguy/jgnash/commit/4c4707d56)

- Create `docs/adr/README.md` with a lightweight ADR template.
- Create initial ADRs for:
  - Java 21 baseline;
  - Gradle bridge and final targets;
  - JavaFX packaging strategy;
  - persistence migration strategy;
  - remote-access security disposition;
  - JPMS adoption or deferral;
  - plugin compatibility policy.
- Every ADR must include context, decision, alternatives, consequences, and rollback/revisit conditions.

### BASE-03: Capture a legacy build baseline

Status: **Complete** — implementation commit [`5c7038746`](https://github.com/rainguy/jgnash/commit/5c7038746)

- Provision a reproducible Java 11 environment solely for the legacy baseline.
- Run and archive:
  - `./gradlew clean test`;
  - module-level test reports;
  - dependency tree for every runtime module;
  - `dependencyUpdates` output;
  - a distribution build if it currently works.
- Record expected failures separately from new regressions.
- Do not weaken tests merely to obtain a green baseline.
- Acceptance criteria:
  - legacy baseline results are attached to the milestone or stored as CI artifacts;
  - the exact JDK vendor/version and operating system are recorded;
  - no production sources change in this issue.

### BASE-04: Build a data-format fixture catalog

Status: **Complete** — implementation commit [`499c7d06a`](https://github.com/rainguy/jgnash/commit/499c7d06a)

- Inventory every supported extension and on-disk variant.
- Include fixtures for:
  - XML XStream;
  - binary XStream;
  - H2 page store;
  - H2 MVStore;
  - HSQLDB;
  - password-protected variants;
  - attachments;
  - multiple currencies;
  - investments, splits, reminders, budgets, tags, and reconciled transactions;
  - empty and minimal files;
  - deliberately corrupt/truncated files.
- Use synthetic or rigorously anonymized data only.
- For each valid fixture, store a machine-readable expected summary:
  - account count and hierarchy;
  - commodity/security count;
  - transaction and transaction-entry counts;
  - debit/credit totals by currency;
  - earliest/latest dates;
  - reminder/budget/tag counts;
  - attachment names, sizes, and hashes;
  - file-format version.
- Decide whether large or sensitive fixtures belong in Git LFS or a protected test-data store.
- Acceptance criteria:
  - all fixtures can be opened by the legacy release;
  - expected summaries are independently generated and reviewed;
  - fixture licenses/provenance are documented.

### BASE-05: Define modernization pull-request rules

Status: **Complete** — implementation commit [`4c4707d56`](https://github.com/rainguy/jgnash/commit/4c4707d56)

- Require each modernization PR to include:
  - one primary change category;
  - compatibility impact;
  - data-format impact;
  - security impact;
  - tests executed;
  - rollback plan;
  - documentation impact.
- Do not combine dependency major upgrades unless they are inseparable.
- Require before/after dependency trees for dependency changes.
- Require migration fixtures for persistence changes.
- Require screenshots only for visible JavaFX changes.

## 8. Phase 1: restore and modernize the build

### BUILD-01: Upgrade Gradle in controlled hops

Status: **Complete** — Gradle 7 bridge commit [`211c8d16e`](https://github.com/rainguy/jgnash/commit/211c8d16e); Gradle 8.14.3 target commit [`f49a0aaba`](https://github.com/rainguy/jgnash/commit/f49a0aaba)

- Perform wrapper upgrades in isolated commits or PRs:
  1. Gradle 6.8.2 to the latest 7.6 patch using Java 11;
  2. resolve all Gradle 7 deprecations;
  3. Gradle 7.6 to the selected Gradle 8.14 patch;
  4. resolve all Gradle 8 warnings;
  5. defer Gradle 9 until obsolete plugins and packaging tasks are replaced.
- Update wrapper distribution checksums.
- Regenerate wrapper scripts and jar using the wrapper task; do not download an arbitrary wrapper jar manually.
- Run `./gradlew help --warning-mode all` after each hop.
- Remove use of Gradle internal APIs such as `org.gradle.internal.jvm.Jvm` and `org.gradle.internal.os.OperatingSystem`.
- Replace deprecated properties such as `mainClassName` and `buildDir` access with supported APIs.
- Acceptance criteria:
  - `./gradlew --version` runs on Java 21;
  - `./gradlew help --warning-mode fail` succeeds on the bridge target;
  - wrapper validation succeeds;
  - no unrelated dependency major upgrades are included.

### BUILD-02: Declare Java toolchains and bytecode target

Status: **Complete** — implementation commit [`a85f599c9`](https://github.com/rainguy/jgnash/commit/a85f599c9); clean hosted acceptance on Ubuntu, Windows, macOS Intel, and macOS Apple Silicon in [run 31290582782](https://github.com/rainguy/jgnash/actions/runs/31290582782).

- Add a Java toolchain convention for Java 21 to every Java project.
- Set `options.release` to 21 for all `JavaCompile` tasks.
- Make source encoding explicit as UTF-8.
- Make Javadoc encoding explicit as UTF-8.
- Configure test JVMs through the toolchain, not `JAVA_HOME` assumptions.
- Fail early with a useful message if a required toolchain is unavailable.
- Acceptance criteria:
  - build output is Java 21 bytecode regardless of the launcher JDK;
  - CI proves the build can run from a clean machine;
  - README documents the toolchain behavior.

### BUILD-03: Centralize build conventions

Status: **Complete** — implementation commit [`f0f07d2b0`](https://github.com/rainguy/jgnash/commit/f0f07d2b0)

- Create an included `build-logic` build or convention plugins.
- Centralize:
  - Java toolchain;
  - compiler options;
  - JUnit Platform configuration;
  - test logging;
  - reproducible archive settings;
  - static-analysis configuration;
  - group/version conventions;
  - common manifest metadata.
- Remove repeated JUnit/TestFX/Awaitility declarations where a test fixture or convention is appropriate.
- Keep module-specific dependencies in module build files.
- Acceptance criteria:
  - subproject build files become declarative;
  - behavior is covered by at least one build-logic functional test;
  - module boundaries remain unchanged in this issue.

### BUILD-04: Introduce a version catalog

Status: **Complete** — implementation commit [`b16130cf2`](https://github.com/rainguy/jgnash/commit/b16130cf2)

- Move library and plugin versions to `gradle/libs.versions.toml`.
- Use bundles only where the dependency set is genuinely cohesive.
- Distinguish stable from pre-release dependencies.
- Add comments or documentation for pinned exceptions.
- Remove obsolete version properties from `gradle.properties`.
- Acceptance criteria:
  - a dependency version has one source of truth;
  - no alpha/beta/EA upgrade is selected accidentally;
  - dependency update tooling understands the catalog.

### BUILD-05: Make repositories deterministic

Status: **Complete** — implementation commit [`2661273bc`](https://github.com/rainguy/jgnash/commit/2661273bc); six repository-policy functional cases and the clean Java 21 gate pass locally, with all four hosted platforms and wrapper validation passing in [run 43727471281](https://github.com/rainguy/jgnash/actions/runs/43727471281).

- Move repository declarations to dependency resolution management in `settings.gradle.kts`.
- Remove `jcenter()`.
- Remove `mavenLocal()` from normal builds.
- If local publication is needed for plugin development, enable it only via an explicit property and never in CI.
- Set repository mode to reject module-level repository declarations.
- Add content filters if a non-Central repository becomes necessary.
- Acceptance criteria:
  - a clean build resolves from an explicit allowlist of repositories;
  - CI cannot silently use artifacts from a developer's local Maven cache.

### BUILD-06: Enable dependency locking and verification

Status: **Complete** — implementation commits [`58a5110eb`](https://github.com/rainguy/jgnash/commit/58a5110eb) and [`45f68ed86`](https://github.com/rainguy/jgnash/commit/45f68ed86). Strict lock/checksum rejection cases, the fresh-cache local Java 21 gate, and all hosted platforms pass in [run 43732630158](https://github.com/rainguy/jgnash/actions/runs/43732630158). The [baseline](docs/baselines/build-06-2026-11-15/README.md) records the initial Ubuntu core-test timeout, one successful fresh-cache retry, and a passing local core-suite repeat with the CI timezone.

- Enable dependency locking for resolvable configurations.
- Generate and review lock state.
- Enable Gradle dependency verification with SHA-256 checksums.
- Document the approved process for refreshing locks and verification metadata.
- Ensure platform-specific JavaFX artifacts are represented correctly.
- Acceptance criteria:
  - unexpected artifact changes fail the build;
  - dependency update PRs include intentional lock/metadata changes;
  - CI starts from a clean dependency cache at least in a scheduled job.

### BUILD-07: Make artifacts reproducible

Status: **Complete**. On Apple Silicon, the first attempt could not acquire a runner and the second encountered a Hibernate `ConcurrentModificationException` in `JpaH2EngineTest.testTags`. The focused test passed locally. The third hosted attempt passed the full test gate and archive comparison on the same commit. [Hosted attempts](https://github.com/rainguy/jgnash/actions/runs/46419829335)

- Remove wall-clock `Date()` expansion from normal resources.
- Do not embed the build operating system or launcher JVM unless explicitly requested.
- If build metadata is needed, derive it from:
  - project version;
  - source revision;
  - optional `SOURCE_DATE_EPOCH`.
- Configure stable file order and normalized timestamps for archives.
- Compare hashes from two clean builds in CI.
- Acceptance criteria:
  - two clean builds of the same revision on the same target produce identical unsigned archives;
  - signing/notarization is treated as a later non-reproducible envelope.

### BUILD-08: Add compiler and API checks

- Initially enable useful warnings without failing the build.
- Establish and burn down a warning baseline.
- Later enable failure for newly introduced warnings.
- Evaluate:
  - `-Xlint:all` with documented exclusions;
  - forbidden API checks for insecure/deprecated APIs;
  - API compatibility checks for `jgnash-plugin` and intentionally public core APIs.
- Do not mix mass warning cleanup with behavioral changes.

### BUILD-09: Adopt Gradle 9

- Replace obsolete packaging plugins and scripts before evaluating Gradle 9. Verify which legacy packaging paths remain after the packaged-runtime cutover. [Gradle upgrade ADR](docs/adr/0002-gradle-upgrade-path.md)
- Upgrade the wrapper in a separate work item and verify its distribution checksum. Check the included build, plugins, dependency locks, and verification metadata on Java 21.
- Close after wrapper validation, the full hosted test matrix, and the current distribution build pass. Compare test discovery with the Gradle 8 baseline and explain any changes.

## 9. Phase 2: CI, dependency automation, and quality gates

### CI-01: Replace duplicated CI with a matrix workflow

Status: **Complete** — primary implementation commit [`0df7d686b`](https://github.com/rainguy/jgnash/commit/0df7d686b), with cross-platform reliability hardening through [`d58232890`](https://github.com/rainguy/jgnash/commit/d58232890); all required jobs pass in [run 31290582782](https://github.com/rainguy/jgnash/actions/runs/31290582782).

The original CI acceptance also covered macOS Intel. PR #18 removed the Intel runner from routine CI and the `master` ruleset. The packaging and support matrix now uses the same three platform targets as hosted CI. [PR #18](https://github.com/rainguy/jgnash/pull/18) · [Required checks](https://github.com/rainguy/jgnash/rules/29957811) · [Supported targets](docs/adr/0008-supported-packaging-targets.md)

- Run the primary CI workflow on:
  - Ubuntu x64;
  - Windows x64;
  - macOS Apple Silicon.
- Trigger on:
  - pull requests;
  - pushes to protected branches;
  - manual dispatch.
- Use concurrency cancellation for superseded branch builds.
- Grant the workflow minimal permissions.
- Upload test reports on failure.
- Use the official Gradle setup action for caching instead of a hand-built mutable cache step.
- Pin actions to reviewed full commit SHAs and annotate the corresponding release tag in comments.
- Acceptance criteria:
  - all required platforms run on pull requests;
  - one workflow controls the common build logic;
  - platform-specific failures remain independently visible.

### CI-02: Modernize wrapper validation

Status: **Complete** — implementation commit [`0df7d686b`](https://github.com/rainguy/jgnash/commit/0df7d686b); wrapper validation passes in [run 31290582782](https://github.com/rainguy/jgnash/actions/runs/31290582782).

- Replace the obsolete wrapper validation action with the maintained Gradle action.
- Pin it to a reviewed commit SHA.
- Validate wrapper changes on every pull request.
- Prevent merging a wrapper jar or distribution URL change without validation.

### CI-03: Split fast and slow test lanes

Status: **Complete**. Five independently runnable lanes preserve all 380 prior test identities and add two focused lane-contract cases, and the 20 legacy fixture tests remain in required Linux pull request coverage. Implementation and documentation merged in [PR #15](https://github.com/rainguy/jgnash/pull/15), and [release 3.7.4](https://github.com/rainguy/jgnash/releases/tag/3.7.4) was verified against the candidate build. [Discovery evidence](docs/baselines/ci-03-2026-12-25/README.md)

- Define Gradle suites or tagged tasks:
  - `test`: fast unit tests;
  - `integrationTest`: persistence and network tests;
  - `migrationTest`: old-file migration fixtures;
  - `uiTest`: automated JavaFX tests;
  - `compatibilityTest`: selected runtime/database compatibility checks.
- Pull-request requirements:
  - fast tests on every platform;
  - integration and migration tests at least on Linux;
  - UI smoke tests on relevant platform runners.
- Nightly requirements:
  - complete platform matrix;
  - clean dependency cache;
  - all fixtures;
  - extended security/dependency analysis.
- Acceptance criteria: the new suites run independently, every existing test is accounted for, and legacy fixture checks stay in the required PR jobs during the split. Compare discovery counts before and after and document any differences.

### CI-04: Add dependency update automation

Status: **Complete**. The fork is opted in to Dependabot version updates. Required Linux pull request jobs cover the current legacy data-format suite in Gradle `check`, with the complete matrix retained on pushes to master and tags. [Dependency update policy](docs/dependency-policy.md#dependabot-updates)

- Configure Renovate or Dependabot for:
  - Gradle dependencies;
  - Gradle wrapper;
  - GitHub Actions;
  - Rust Cargo dependencies.
- Group only compatible patch/minor updates.
- Keep JavaFX platform artifacts aligned.
- Do not auto-merge persistence engine, serialization, crypto, Netty, JavaFX, PDFBox, or POI major updates.
- Require the normal CI and migration suite before merging.
- Schedule updates to avoid flooding maintainers.

### CI-05: Add dependency and static security checks

Status: **Complete**. [Security checks](docs/security-checks.md) describes dependency review, CodeQL, OSV triage and exceptions, and the legacy release SBOM.

- Submit resolved Gradle dependencies to GitHub and enable dependency review on pull requests. Verify that a known Gradle dependency change appears in a PR review.
- Add a JVM dependency vulnerability scanner with a documented suppression policy.
- Add CodeQL or an equivalent maintained Java analysis workflow.
- Add secret scanning and push protection where repository settings permit.
- Generate a CycloneDX or SPDX SBOM for release artifacts.
- Treat findings as:
  - blocking when exploitable in the shipped application;
  - time-bounded exceptions when not reachable or when no compatible fix exists.
- Every suppression must include owner, rationale, evidence, and expiry date.
- Verify that the JVM and Java analysis reports are produced in hosted CI and that the release SBOM accounts for the components in the shipped distribution.

### CI-06: Add coverage reporting

The 3.7.5 baseline merged each module’s own lanes with `jgnash-tests` execution data. The coverage follow-up collects every application test module’s execution data and matches it to the classes in each report. A TestKit regression case verifies the contribution from a separate project’s UI lane. The clean local Java 21 gate preserved the previous 382 tests and added that case, for 383 invocations with two expected network skips. Reanalyzing the same local execution data with the old and new aggregation increased covered lines from 5,425 to 5,447 in `jgnash-core` and from 777 to 781 in `jgnash-convert`. The hosted artifact contains HTML, XML, and CSV for nine modules, with 5,448 covered lines in `jgnash-core` and 781 in `jgnash-convert`. [Regression case](build-logic/src/test/kotlin/jgnash/buildlogic/TestLaneFunctionalTest.kt) · [Hosted coverage artifact](https://github.com/rainguy/jgnash/actions/runs/52136509414/artifacts/17987208207)

- Measure coverage on Java 21 using JaCoCo or another maintained tool and the five existing test lanes. Keep their execution data separate and combine it for module-level reports. Include tests in `jgnash-tests` that exercise production code in other modules such as `jgnash-core`.
- Publish HTML and XML coverage reports from a complete hosted Linux test run. Document how to generate them locally and where to download them in Actions.
- Accept the baseline when the clean Java 21 gate still discovers the same tests, or all discovery differences are explained, and the hosted artifact contains usable module reports. Confirm that `jgnash-core` shows coverage contributed by the cross-module tests. Record known skips, the included lanes, and the hosted run in the ledger.
- Start with reporting only. Once a baseline exists, consider changed-line coverage and thresholds for critical packages, including:
  - transaction invariants;
  - import parsing;
  - storage migration;
  - encryption compatibility;
  - backup/restore;
  - remote authentication and authorization.

## 10. Phase 3: improve the test safety net

### TEST-01: Stabilize time-dependent tests

- Introduce `Clock` or a small `TimeProvider` at domain boundaries.
- Replace production `LocalDate.now()` calls where deterministic behavior matters.
- Use a fixed clock in tests.
- Add explicit tests around:
  - month/year boundaries;
  - leap days;
  - daylight-saving transitions where local time is used;
  - locale changes;
  - reminder recurrence boundaries.

### TEST-02: Remove sleep-based synchronization

- Replace arbitrary `Thread.sleep` calls with:
  - Awaitility conditions;
  - latches/barriers;
  - futures with timeouts;
  - explicit event acknowledgements.
- Apply strict upper timeouts so genuine deadlocks fail promptly.
- Make random seeds fixed and printed on failure.
- Acceptance criteria:
  - repeated test execution has no intermittent failures over a documented run count;
  - test duration decreases or stays bounded.

### TEST-03: Convert the engine contract to parameterized tests where practical

- Preserve the valuable shared engine behavior suite.
- Evaluate JUnit test templates or parameterized providers for storage backends.
- Keep backend-specific tests separate.
- Make cleanup resilient when setup fails.
- Use `@TempDir` rather than manually named files where possible.
- Do not run incompatible old and new H2 engines in the same JVM if classpath conflicts exist; use forked processes when necessary.

### TEST-04: Add accounting invariant/property tests

- Add generated tests for:
  - balanced debit/credit entries;
  - split transaction totals;
  - currency conversion round trips within defined precision;
  - reconciliation status transitions;
  - investment buy/sell/split/dividend sequences;
  - serialization round trips.
- Record the seed for every failure.
- Keep generated ranges realistic and bounded.

### TEST-05: Characterize legacy storage with golden fixtures

- Extend `DataFormatFixtureCatalogTest` in the `migrationTest` lane. Keep the existing temporary-copy reads against reviewed accounting summaries and add checks that the existing readers reject truncated fixtures.
- Compare source hashes before and after the reader attempts, including failure cases. Keep financial data out of diagnostics.
- Record coverage for all five storage families before changing legacy storage behavior. `TEST-08` exercises the migration tools against the same expectations.

### TEST-06: Establish a practical JavaFX test pyramid

- Extract presentation logic from large controllers into testable view models/services.
- Unit test formatting, validation, command enablement, and transformations without launching JavaFX.
- Keep a small TestFX suite for high-value flows:
  - create/open/close a file;
  - add/edit/delete a transaction;
  - reconcile an account;
  - import a representative file;
  - create a backup;
  - verify migration prompt behavior.
- Maintain a manual visual control gallery, but do not count it as an automated test.
- Add accessibility checks where tooling permits.

### TEST-07: Test plugin compatibility

- Establish the compatibility harness against the existing legacy contract documented in ADR 0007, including version `2.25` behavior.
- Load legacy test plugins from packaged application images.
- Cover:
  - valid plugin activation;
  - incompatible API version;
  - missing dependency;
  - malformed manifest;
  - plugin exception isolation;
  - duplicate plugin identifiers.

### TEST-08: Verify end-to-end migration with golden fixtures

- Exercise read-only inspection, verified backup, conversion, destination reopen, post-migration verification, interchange round trip, and restore using the reviewed `TEST-05` expectations.
- Establish the suite on a currently supported destination engine. Rerun it against each candidate engine and schema before merging an upgrade.
- Compare source and backup hashes and verify accounting totals, references, and attachments. Cover corrupt input, conversion failure, and cancellation while preserving the source and verified backup.
- Verify actionable diagnostics without exposing financial data or credentials.

## 11. Phase 4: security-critical work

### SEC-01: Remove runtime JavaFX downloads

Status: **Complete** — [Release 3.7.8](https://github.com/rainguy/jgnash/releases/tag/3.7.8). The distribution no longer downloads JavaFX or requires a first-launch restart. Three transitional ZIPs carry the app and their own target JavaFX libraries; the Windows launcher is built from locked Cargo sources. Native application images remain unsigned previews.

[PR #43](https://github.com/rainguy/jgnash/pull/43) records the four change-request rounds and their fixes. The independent [round-5 review](https://github.com/rainguy/jgnash/pull/43#issuecomment-8272192554) approved exact head `b009f74ed6263114f0cff5aca5746e8261acf25a`. The verified merge/release commit has the same tree (`f68c30e402553eada4761c93ed1cca066894cd63`). See [release verification](#sec-01-release-verification) for the candidate and fresh-download checks.

- Replace first-run dependency download with platform-specific packaged images.
- Remove `BootLoader` download and MD5 verification behavior.
- Remove the restart-on-first-launch contract.
- Ensure artifacts are resolved and verified at build time.
- If a transitional zip remains, include all target-platform JavaFX dependencies in that zip and publish separate zips per platform.
- Acceptance criteria:
  - application starts offline on a clean supported system;
  - no executable jar is downloaded at runtime;
  - packaged contents are covered by release checksums/SBOM.

#### SEC-01 release verification

- Annotated tag `3.7.8` (tag object `91a5de0d5325bd2591696cd42c255e498b2f60ce`) points at verified merge/release commit [`009846efc9180b9d3d57c3637237f456f9eb3b28`](https://github.com/rainguy/jgnash/commit/009846efc9180b9d3d57c3637237f456f9eb3b28). Published: [Release 3.7.8](https://github.com/rainguy/jgnash/releases/tag/3.7.8). This ledger PR records existing evidence only and does not create a new release.
- Local clean Java 21 gate: 580 Gradle tests, two expected network skips, no failures or errors; 61 Python verifier tests. Native-image and platform ZIP verification, Javadocs and locked runtime dependency reporting passed. [Full merge CI 53083072505](https://github.com/rainguy/jgnash/actions/runs/53083072505) passed every Test and Native image job plus wrapper validation (12/13/12 reproducible archives on Linux/Windows/macOS). [Merge Security inventory 53083094890](https://github.com/rainguy/jgnash/actions/runs/53083094890), [Gradle snapshot 53083072540](https://github.com/rainguy/jgnash/actions/runs/53083072540), [Snapshot publication 53083191797](https://github.com/rainguy/jgnash/actions/runs/53083191797), [Tag CI 53085011710](https://github.com/rainguy/jgnash/actions/runs/53085011710), and [Tag Security 53085011724](https://github.com/rainguy/jgnash/actions/runs/53085011724) passed on the release commit.
- The [Windows build inventory artifact 18379072155](https://github.com/rainguy/jgnash/actions/runs/53083094890/artifacts/18379072155) supplied all nine published assets. A fresh GitHub release download matched the candidate hashes byte for byte. Every ZIP passed CRC validation; each checksum sidecar and CycloneDX 1.6 archive digest matched its ZIP, each SBOM correctly inventoried all 88 physical ZIP files by SHA-256, and the Windows SBOM also listed six locked runtime crates. The inventory checked that the Windows ZIP contains the same fresh Cargo launcher `857981405e637f26b23cf48a3da1610a90eec028dfed1806871ef7cfba4802e7`.
- The exact Linux release ZIP passed the packaged Java 21 headless offline first run, including the application window, mt940 plugin, cache, the readable/unchanged Linux preferences sentinel, `--version`, and `--help`. Existing hosted Windows and macOS jobs passed offline first-run and CLI smoke on separately built host ZIPs and native images at the same release commit (see below). The Windows and macOS release ZIPs passed integrity/inventory checks but did not receive exact-byte runtime smoke: the current hosted workflows do not feed those candidates into host smoke and no matching standalone runner was available. The headless checks do not certify interactive desktop behavior.

| Separate hosted ZIP smoke (merge CI) | SHA-256 |
| --- | --- |
| `windows-x64` (not the published ZIP) | `a83973a68ae495e7d7c3eaf4752dbad854e055d5687d17e7f8cdc4efec506ae2` |
| `macos-aarch64` (not the published ZIP) | `a550b545f83254b58831e85498f12fc02c8fb2f4cc89ef3566fd5097098087f2` |

| Published asset | SHA-256 |
| --- | --- |
| `jgnash-3.7.8-linux-x64-bin.zip` | `93a3742d68b78665d9a0bd15378c83b6a26da0c117245385b27546e6f386c473` |
| `jgnash-3.7.8-linux-x64-bin.zip.sha256` | `820de82ed8388a00d2443793741a357adb4e475499ef603b3c1549a9009f0028` |
| `jgnash-3.7.8-linux-x64-bin.cdx.json` | `2667321ec4da689d9ac62625447db674cab2b8bf3537ecbc0d98ed775d7c50e7` |
| `jgnash-3.7.8-macos-aarch64-bin.zip` | `ac5720fafab5e350a60e1ab7446db54220d731f0b8d7565d8ebb8ac37005357c` |
| `jgnash-3.7.8-macos-aarch64-bin.zip.sha256` | `c5f393e1a9ea61db7c21a18c3819203858b63f02b275981684c2f3739807b645` |
| `jgnash-3.7.8-macos-aarch64-bin.cdx.json` | `ce042eca895d3446752c8ce15be1ea57e7b02770a39780f6db1adfa86571d975` |
| `jgnash-3.7.8-windows-x64-bin.zip` | `8b430e713e7f10081a2aecf6bc08bd69b4d8d56b8b5e7c511760f68d69ece48d` |
| `jgnash-3.7.8-windows-x64-bin.zip.sha256` | `b07c27979ed085a0c0aa50cf81720fb54c541d311ae1e5da6ad9303f82d37645` |
| `jgnash-3.7.8-windows-x64-bin.cdx.json` | `4721d874f9eb0cc2ce125feb0d8494d15888eb70658958908e019bc624ee5f43` |

### SEC-02: Stop leaking credentials through configuration and logs

Status: **Complete**. See the execution ledger for the acceptance evidence and verified 3.7.3 release.

- Replace `System.getProperties()` use in JPA configuration with a new dedicated `Properties` instance.
- Do not put credentials in JDBC URLs when a driver property is available.
- Remove or redact URL logging.
- Add a centralized redaction utility for known secret keys and URI user-info/query parameters.
- Add tests that capture logs and assert passwords/tokens are absent.
- Audit exception messages from database drivers before displaying them to users.
- Acceptance criteria:
  - a canary password never appears in logs, system properties, reports, or exception dialogs;
  - configuration objects have clear ownership and limited lifetime.

### SEC-03: Replace custom message encryption with versioned authenticated encryption

- First document every use of `EncryptionManager` and the exact wire/storage compatibility requirement.
- Define a versioned encrypted envelope containing at least:
  - format version;
  - KDF identifier and parameters;
  - random salt;
  - cipher identifier;
  - random nonce;
  - ciphertext and authentication tag.
- Use a standard password KDF supported by the project security policy:
  - Argon2id through a reviewed dependency, or
  - PBKDF2-HMAC-SHA-256/512 through the JDK if minimizing dependencies.
- Use AES-GCM with a unique nonce for each message, or use TLS and remove application-level transport encryption where redundant.
- Authenticate protocol metadata as additional authenticated data.
- Maintain legacy decryption only as long as needed to migrate existing data/protocol peers.
- Never re-encrypt with the legacy format.
- Clear mutable password/key buffers in `finally` blocks where possible.
- Do not promise erasure of immutable `String` objects; avoid creating them from secrets.
- Obtain an independent security review before enabling remote use.

### SEC-04: Secure or temporarily restrict remote multi-user mode

Status: **Complete** — implementation commits [`101ac8dab`](https://github.com/rainguy/jgnash/commit/101ac8dab702a4e0c405656e2642b93050397598), [`cbfc1aa60`](https://github.com/rainguy/jgnash/commit/cbfc1aa606dc2ce15ab169e68f12b0883caa37a9), [`a2ea84b0d`](https://github.com/rainguy/jgnash/commit/a2ea84b0d0e0aaa018d4c84b53ed41beb53f1004), [`52d77c45f`](https://github.com/rainguy/jgnash/commit/52d77c45fb329f4d578ba0a42090ae9783714061); [release 3.7.7](https://github.com/rainguy/jgnash/releases/tag/3.7.7) — decision recorded in [ADR 0009](docs/adr/0009-secure-remote-mode.md), with shared posture documented in [`docs/security/remote-mode.md`](docs/security/remote-mode.md). The 3.7.7 release replaces the legacy plaintext and password-derived transport with TLS 1.3 mutual authentication, an explicit certificate-fingerprint authorization policy, fail-closed configuration, pre-TLS connection limits, handshake/heartbeat timeouts, frame and attachment bounds, failed-authentication backoff, database-attempt throttling, a versioned strict protocol envelope with downgrade/replay rejection, a loopback-only internal database backend behind a TLS JDBC gateway and loopback client tunnel, an atomic path-safe attachment store with reserved bounded off-event-loop cleanup drained on shutdown, flow-controlled downloads and production-client uploads, and a commit-boundary deadline, and authenticated remote shutdown. Failed-authentication tracking is bounded with separate eligibility and streak expiry measured from the end of the current eligibility window, undeliverable lock grants are rolled back, unlock work uses a separate bounded path, the production lock client retries transient `BUSY` unlocks and invalidates its session on terminal failure, indeterminate lock acquisitions invalidate the session instead of stranding server locks, the lock registry bounds active names per session and total entries with idle reclamation, committed attachment finalizers are drained under one absolute session-drain deadline before shutdown sweeps staging files, live attachment session executors are bounded by worker permits, upload target names and staging temporary paths are reserved across store instances, unresolved executors stay tracked past a drain deadline or interrupt with staging files protected from cleanup/startup sweeps, closed sessions discard queued frame requests, physical cleanup capacity and names remain held through failed finalization until close/temp cleanup settles, message payloads are restricted to an explicit remote channel/event/property allowlist validated by a bounded strict positional SAX schema and a narrowly typed UUID codec replacing XStream generic decoding, with bounded server/client ingress queues and a non-authentication-failure overload path; lock ownership and hold depth are bounded per owner/session/overall with atomic registry cleanup, connection-generation-bound pending/invalidation and a once-only JDBC-tunnel fence, attachment upload/delete reservations use a filesystem-equivalent target identity with per-root permit accounting shared across restarts, shutdown acknowledgement is confirmed by a bounded flow-controlled write with `COMMITTED`/`ABORTED`/`INDETERMINATE` terminal outcomes, normal event-loop Netty terminal close completing channel-inactive teardown, stalled-event-loop indeterminate reporting that retains reservations, and session fencing on indeterminate acknowledgement before broadcast/callback, terminal-gated ordered server bus work with a bounded 256-event listener handoff, per-lock signalling, exactly-once retirement of lock connection generations with unlock/`BUSY` retries pinned to the granting generation, certificate-identity fencing of active JDBC relay sockets before lock release, a portable ASCII attachment namespace with a private non-addressable `.jgnash-staging` directory and always case-folded target identity, bounded server cleanup shutdown with out-of-band continuation and idle per-root runtime eviction, a bounded production attachment-client frame queue with read pause/resume and off-monitor close cleanup, and Open Last never silently falls back to a local ledger when client security configuration is missing. Round-11 review fixes add fail-closed asynchronous lock-session certificate fencing with backend-session barrier confirmation, refusal to install retired/disconnected lock generations, release of indeterminate flow-write reservations on confirmed transport teardown, deterministic migration of legacy nonconforming attachment names with rollback on collision/missing files before listeners are exposed, one unbounded FIFO message-bus dispatcher with asynchronous local events and bounded remote admission plus per-session state retained by queued work, shutdown-serialized attachment cleanup submission/deferral with an asynchronous accounted staging sweep, and an atomic attachment-client download lifecycle preventing cache publication after failure. Round-12 review fixes route lock-server shutdown through the idempotent asynchronous session fence, track lock-manager lifecycle epochs and in-progress transport channels so disconnect aborts stalled handshakes without installing a generation, replace JDBC identity-fence worker threads with a bounded scheduled teardown/callback state machine that fails closed without confirming on shutdown, interruption, or terminal barrier failure and rejects connections before relay registration from fence accounting, make legacy attachment migration journaled, preflight-validated, batch-atomic for references, resumable after crash or interrupt, and fail-closed on malformed journals or scan failures, serialize and coalesce same-root staging sweeps across restarts while skipping duplicate startup sweeps, and make attachment-client deadline and caller cancellation use the monitor-independent download transition while public lookup waits for a won commit outcome. Round-13 review fixes reserve JDBC relay teardown capacity at admission through confirmed cleanup and move fence scheduling/shutdown off the gateway monitor so teardown cannot deadlock worker-group shutdown, make client connection retirement irrevocable before transport startup, order legacy attachment migration with durable directory fsyncs and validate every journal row as a non-portable deterministic mapping, and make caller/public lookup cancellation arbitrate on the download lifecycle before changing futures while rejecting cancellation once commit wins. Round-14 review fixes serialize complete JDBC gateway start/stop lifecycle transitions so concurrent restarts cannot admit relays that an older stop then erases, add a checked database durability barrier (HSQLDB `CHECKPOINT`, H2 `CHECKPOINT SYNC`, XStream file and directory sync) before legacy attachment migration deletes its recovery journal, resolve legacy and portable attachment references to normalized file identities and reject alias collisions before renaming, settle public attachment lookup futures on download startup/scheduler failures and remove partial state, and bind public completion and cache cleanup to the committed transfer outcome across disconnect without interrupting committed moves. Round-15 review fixes scope JDBC gateway fence scheduling, reservations, and state mutations to the active lifecycle generation so a stale generation's barrier failure cannot poison a restarted gateway, add checked HSQLDB direct database file and directory fsync after `CHECKPOINT` with temporary-file detection and a failed-flush journal-retention test, replace XStream durability sync with a checked atomic temp write/replace that rejects closed stores before writing, reject migration destinations already referenced by another transaction unless the journal and file state prove consistent recovery after the move, and retain delivered in-cache attachment results through caller handoff across disconnect cleanup. Round-16 review fixes make gateway generation teardown reservation check/acquire/release atomic under the identity-fence lock so stale barrier completion cannot consume a restarted generation's reservation, sync only exact HSQLDB `<base>.<suffix>` artifact names while ignoring unrelated prefix-sharing files, route the XStream migration reference batch itself through the checked atomic write path with an open-store check before mutation or writing, and validate journal and stored references as a whole before accepting migrated destinations (rejecting mixed legacy/migrated references and unmoved journaled files). Round-17 review fixes reject incomplete HSQLDB checkpoint transient artifacts such as `.script.new`/`.properties.new` and require the `.script` artifact, distinguish XStream pre-publication failures (rolled back in memory) from post-publication directory-sync failures (published references kept consistent in memory while still failing closed), require a matching migrated target reference for every journaled row before accepting committed recovery, and move delivered cache results into a separately owned per-delivery handoff directory outside the disposable cache (registered for JVM-exit deletion) so cache replacement or metadata changes cannot affect the delivered file while disconnect cleanup removes all cache content. Round-18 review fixes hold the shared XStream commit lock across the entire attachment reference batch mutation, checked publication, and rollback so the periodic ordinary writer cannot persist interim references, reject migration journal rows that have neither a stored legacy nor migrated reference before pre-commit recovery, and copy delivered cache results into independently owned handoff directories outside the lookup future monitor so concurrent cache hits keep the source and each receive a readable copy, pending handoff copies defer cache cleanup while cancellation and disconnect never wait on storage I/O, canceled or closed lookups discard their handoff, and the handoff root is registered for JVM-exit deletion at construction before any child. Round-19 review fixes serialize the final XML and binary close commit under the same shared XStream commit lock so closing cannot persist a half-mutated batch, keep committed attachment downloads tracked while completion callbacks run so disconnect does not interrupt an in-flight handoff copy, and decide canceled handoff discard under the lookup monitor while unlinking outside it so stalled deletion does not block cancellation or disconnect. Round-20 review fixes reject delayed ordinary and durable XStream writes on closed containers under the shared commit lock so a writer delayed past close and reopen cannot overwrite a newer ledger, and shut down attachment lookup workers gracefully on manager disconnect so an already-completed download callback performs its committed handoff without interruption on any worker. Round-21 review fixes check the closed container before resetting the shared pending autosave counter so a delayed closed writer cannot suppress autosave on the reopened ledger, with XML and binary pending-count regression coverage. Round-22 hosted-CI fixes centralize directory durability forcing so Unix failures and force/close failures remain fail-closed while only the validated Windows NTFS open-time directory-channel failure is tolerated with mandatory file-content forcing, and make JDBC tunnel start/close serialize per generation while passing launch-local listeners to acceptors, waiting uninterruptibly for acceptor teardown so the local port stops accepting before any close caller returns, never letting concurrent closes close a replacement generation (verified with controlled teardown and close-capture ordering gates), and preventing restart from reusing a stale acceptor, plus an awaited session-assignment check in RemoteBusSecurityIntegrationTest to remove a hosted CI callback race. Post-merge hosted Windows validation exposed asynchronous HSQLDB `Server.stop()` leaving database files locked during JUnit temp cleanup; server cleanup now calls `Server.shutdownWithCatalogs(2)` to close file-backed catalogs in normal mode and stop the server synchronously, with shutdown-state/listener and catalog-lock-release regression assertions. The bind-failure startup regression was stabilized for slow and macOS-specific wildcard listener binding with bounded worker cleanup and a wildcard blocker. Independent review by `chatgpt_codex/gpt-6.2-sol` approved [PR #38](https://github.com/rainguy/jgnash/pull/38) (`101ac8dab`), [PR #39](https://github.com/rainguy/jgnash/pull/39) (`cbfc1aa60`), [PR #40](https://github.com/rainguy/jgnash/pull/40) (`a2ea84b0d`), and [PR #41](https://github.com/rainguy/jgnash/pull/41) (`52d77c45f`). Tagged release commit [`b23c108db`](https://github.com/rainguy/jgnash/commit/b23c108dbcd5fdef4afecf1a6d0e2e3f1d7bffbc) passed the full hosted CI matrix in [tag run 53044343850](https://github.com/rainguy/jgnash/actions/runs/53044343850) (after a rerun of a transient macOS attachment-streaming failure) and Security checks in [run 53044343842](https://github.com/rainguy/jgnash/actions/runs/53044343842). [Release 3.7.7](https://github.com/rainguy/jgnash/releases/tag/3.7.7) published the legacy ZIP, checksum, and CycloneDX 1.6 SBOM; fresh download verified ZIP SHA-256 `53761c749f55d2f8669077d1970f6d0ba75ea3f7d5a97e88d022072c6398e803` against both checksum and SBOM. Local Java 21 gate after round-16 review fixes: 561 Gradle tests (2 expected network skips) plus 14 Python verifier tests; after round-17 review fixes: 564 Gradle tests (2 expected network skips) plus 14 Python verifier tests; after round-18 review fixes: 568 Gradle tests (2 expected network skips) plus 14 Python verifier tests; after round-19 review fixes: 572 Gradle tests (2 expected network skips) plus 14 Python verifier tests; after round-20 review fixes: 574 Gradle tests (2 expected network skips) plus 14 Python verifier tests; after round-21 review fixes: 575 Gradle tests (2 expected network skips) plus 14 Python verifier tests; after round-22 hosted-CI fixes: 577 Gradle tests (2 expected network skips) plus 14 Python verifier tests. [Remote-mode security](docs/security/remote-mode.md) · [ADR 0009](docs/adr/0009-secure-remote-mode.md)

- Produce a threat model covering:
  - database service;
  - message bus;
  - distributed locks;
  - attachment transfer;
  - authentication;
  - remote shutdown;
  - replay, downgrade, tampering, and brute-force threats.
- Choose one disposition:
  1. secure every channel with TLS 1.3 and certificate validation, plus explicit authentication and authorization; or
  2. bind to loopback and mark remote mode unsupported until the secure design ships.
- Never treat password-derived AES alone as transport authentication.
- Add connection limits, authentication failure backoff, maximum message/file sizes, and protocol timeouts.
- Define protocol version negotiation and reject unsafe downgrade.
- Add integration tests using invalid certificates, wrong passwords, replayed messages, and truncated frames.
- Acceptance criteria:
  - no plaintext remote database connection is enabled by default;
  - remote shutdown requires authenticated authorization;
  - all channels share a documented security posture.

### SEC-05: Move proxy credentials out of ordinary Preferences

- Prefer operating-system credential storage through a small abstraction.
- If a portable secure store cannot be provided, do not persist the proxy password by default.
- Allow session-only credentials.
- Migrate or remove existing plaintext preference values after user confirmation.
- Ensure backups and preference exports do not include secrets.

### SEC-06: Harden deserialization and plugin loading

- Audit every XStream instance for an explicit minimum type allowlist.
- Treat imported files and network payloads as untrusted.
- Set maximum file, nesting, collection, string, and attachment sizes where libraries permit.
- Add malicious/oversized input tests.
- Audit plugin jar paths, symlink handling, manifest values, and classloader isolation.
- Consider signed plugins only if there is a sustainable trust and key-management model.

### SEC-07: Add a vulnerability disclosure process

Status: **Complete** — implementation commit [`4c4707d56`](https://github.com/rainguy/jgnash/commit/4c4707d56)

- Add `SECURITY.md` with:
  - supported versions;
  - private reporting route;
  - expected response window;
  - disclosure coordination policy;
  - data-corruption severity guidance.
- Do not put active vulnerability details into public issues before a fix is available.

## 12. Phase 5: non-persistence dependency upgrades

### DEP-01: Define dependency upgrade lanes

- Lane A: patch/minor upgrades expected to be source-compatible.
- Lane B: major upgrades with localized API changes.
- Lane C: data-format, rendering, networking, or security-sensitive upgrades.
- Lane D: build plugins and packaging tools.
- Require stronger tests and rollback detail for lanes C and D.

### DEP-02: Upgrade test libraries first

Status: **Complete** — initial upgrades in [`f31311aec`](https://github.com/rainguy/jgnash/commit/f31311aec), completed by [`2afe86e00`](https://github.com/rainguy/jgnash/commit/2afe86e00). [Acceptance evidence](docs/baselines/dep-02-2026-11-12/README.md) records unchanged discovery counts and before/after dependency trees; [hosted run 43351870768](https://github.com/rainguy/jgnash/actions/runs/43351870768) passes the full required matrix and wrapper validation.

- Upgrade JUnit Jupiter, Awaitility, TestFX, and Monocle to versions compatible with Java 21/JavaFX 21.
- Remove `junit-extensions` if its used features now exist in JUnit or a maintained alternative.
- Use the JUnit BOM to keep components aligned.
- Confirm test discovery counts before and after the upgrade.
- Do not accept a lower test count without an explanation.

### DEP-03: Upgrade low-risk utility libraries

- Upgrade Picocli and Apache Commons libraries in small groups.
- Review release notes for behavior changes in CSV parsing, escaping, locale handling, and string interpolation.
- Add focused import/export tests before Commons CSV changes.
- Remove dependencies whose used functionality is now in the JDK.

### DEP-04: Normalize logging

- Choose one application logging facade and backend strategy.
- A practical option is SLF4J 2.x with the JUL bridge or a single lightweight backend, but avoid bridge loops.
- Route third-party logs consistently.
- Add rolling file behavior and user-accessible diagnostics.
- Redact secrets and financial payloads.
- Remove the old beta SLF4J line.

### DEP-05: Upgrade document libraries separately

- Upgrade Apache POI in its own PR.
- Verify spreadsheet output with semantic assertions and representative office applications.
- Upgrade PDFBox 2 to 3 in a separate PR.
- Verify:
  - page count;
  - text extraction;
  - fonts;
  - images;
  - pagination;
  - paper sizes;
  - locale-specific numbers.
- Keep golden rendering comparisons tolerant of non-semantic metadata differences.

### DEP-06: Upgrade XStream with compatibility tests

- Upgrade to a maintained XStream release before broader persistence changes.
- Confirm explicit type permissions.
- Run every XML and binary fixture through round-trip and malicious-input tests.
- Do not rewrite user files merely because the library version changes.

### DEP-07: Upgrade Netty without selecting an alpha major

- Stay on a maintained stable Netty 4.1 release unless a protocol redesign explicitly adopts a later stable major.
- Prefer a Netty BOM if multiple Netty modules are introduced.
- Test framing, maximum payloads, disconnects, timeouts, and backpressure.
- Run the remote security suite before and after.

### DEP-08: Upgrade JavaFX

- Validate the existing JavaFX 21 pin with the native images from `PKG-01`. Exercise Linux x64, Windows x64, and macOS Apple Silicon independently.
- Check CSS, FXML, WebView, media behavior, and native platform classifiers. Review any compatibility fixes separately from a JavaFX major upgrade.
- Add visual smoke tests for major screens.
- Record native accessibility and input-method issues separately from functional regressions.

## 13. Phase 6: persistence and data migration

This is the highest-risk technical phase. No database engine or ORM major upgrade should merge until the migration fixture catalog and backup rules are in place.

### DATA-01: Define the canonical interchange/backup format

- Decide whether the existing compressed XML export is sufficient as the long-term migration bridge.
- Document:
  - schema/version marker;
  - encoding;
  - ordering guarantees;
  - numeric precision and scale;
  - date/time semantics;
  - attachment representation;
  - checksum strategy;
  - forward/backward compatibility behavior.
- If XStream XML remains the interchange format, lock it down with a narrow model and explicit compatibility tests.
- Consider a purpose-built, versioned export format if XStream object graphs are too coupled to implementation classes.

### DATA-02: Add read-only preflight inspection

- Before migration, inspect without modifying:
  - detected format;
  - format version;
  - encryption/password validity;
  - file completeness;
  - required companion files;
  - available disk space;
  - write permissions for backup destination.
- Return a structured preflight result to the UI and CLI.
- Never invoke ORM automatic schema update during preflight.

### DATA-03: Implement verified backup-before-migrate

- Copy every primary and companion file to a versioned backup directory.
- Flush/close the legacy engine before copying.
- Calculate SHA-256 checksums for source and backup.
- Reopen or otherwise validate the backup with the legacy reader when practical.
- Write a manifest containing source format/version, application version, timestamp, and checksums.
- Never overwrite an existing backup.
- Abort migration if backup verification fails.

### DATA-04: Create a standalone migration command

- Add a CLI that can run without the JavaFX UI.
- Suggested interface:
  - `jgnash migrate inspect <source>`
  - `jgnash migrate backup <source> --destination <dir>`
  - `jgnash migrate convert <source> --destination <file>`
  - `jgnash migrate verify <source> <destination>`
  - `jgnash migrate restore <backup-manifest>`
- Support dry-run and machine-readable JSON output.
- Return stable exit codes.
- Never delete the source automatically.
- Make the UI call this service rather than duplicate migration behavior.

### DATA-05: Isolate legacy H2 readers

- H2 1.x and modern H2 file formats may not be directly compatible.
- Do not place incompatible H2 versions on one application classpath.
- Evaluate a forked legacy-reader process that:
  - runs the old compatible H2 engine;
  - opens the copied legacy database;
  - exports canonical interchange data;
  - exits;
  - never listens on a network interface.
- Import the canonical output into an existing supported destination for M5. Verify the modern H2 destination separately in `DATA-11`.
- Package the legacy reader only for the supported migration window.
- Test migration from both page-store and MVStore fixture generations.

### DATA-06: Replace implicit schema updates with explicit migrations

- Set normal ORM behavior to schema validation, not `update`.
- Introduce explicit versioned migrations using Flyway, Liquibase, or a small reviewed internal mechanism.
- Every migration must be:
  - deterministic;
  - transactional where the database supports it;
  - idempotence-aware;
  - covered by forward migration tests;
  - paired with recovery instructions.
- Record schema version separately from application/file-format version.
- Do not rely on Hibernate to infer production schema changes.

### DATA-07: Stage the Hibernate/Jakarta migration

- Require the engine-upgrade entry checks in §20. Before merging, run `TEST-08` with the candidate destination engine and schema and rehearse restore.
- Suggested sequence:
  1. update Hibernate 5.4 to the final compatible 5.x bridge line;
  2. remove use of the obsolete `hibernate-entitymanager` artifact where supported;
  3. make queries and mappings pass all deprecation checks;
  4. transform `javax.persistence` imports/settings/XML namespaces to `jakarta.persistence`;
  5. move to a maintained Hibernate release selected for the Java baseline;
  6. resolve query, type, sequence, dialect, and schema behavior changes;
  7. compare generated schema and SQL against reviewed expectations.
- Use official migration guides for every skipped major/minor line.
- Do not perform namespace replacement without compiling and testing each module.
- Acceptance criteria:
  - every migration fixture opens and balances;
  - no automatic schema mutation occurs on ordinary open;
  - database queries have no deprecated API warnings targeted for removal.

### DATA-08: Upgrade HSQLDB independently

- Apply the same §20 entry checks and `TEST-08` candidate acceptance as for other engine upgrades.
- Upgrade HSQLDB in a separate work item from H2 and Hibernate where possible.
- Test embedded and remote modes independently.
- Verify shutdown/flush semantics and companion-file handling.
- Decide whether HSQLDB remains a supported creation format or becomes migration-only.

### DATA-09: Rationalize supported storage formats

- After migration telemetry and user feedback, classify each format as:
  - preferred for new files;
  - supported read/write;
  - migration-only read;
  - removed after a documented date.
- Prefer one durable primary format for new files.
- Keep export formats independent of the primary implementation.
- Never remove a reader until supported releases can migrate the known installed base.

### DATA-10: Add post-migration verification and user report

- Verify counts, balances, references, attachments, and schema version.
- Present a concise migration report with:
  - source/target paths;
  - backup location;
  - source/target versions;
  - validation result;
  - warnings;
  - recovery command.
- Store the report beside the backup without credentials or transaction descriptions.

### DATA-11: Upgrade the H2 destination engine

- Select a maintained H2 version after the migration suite passes on the existing stack and explicit schema migrations are in place. Review compatibility with the Hibernate version in use.
- Keep the H2 page-store and MVStore sources readable through the isolated `DATA-05` reader. Convert to a distinct destination using the verified migration workflow.
- Run `TEST-08` against the candidate H2 engine with both legacy H2 fixture generations. Verify destination reopen, accounting totals, attachments, and recovery from the verified backup. Record source and backup hash checks and the applicable storage support policy.

## 14. Phase 7: packaging and release engineering

### PKG-01: Produce platform-specific application images

Status: **Complete** — implementation commits [`6aa566e87`](https://github.com/rainguy/jgnash/commit/6aa566e87), [`756d4db47`](https://github.com/rainguy/jgnash/commit/756d4db47), [`8a44db237`](https://github.com/rainguy/jgnash/commit/8a44db237); [release 3.7.6](https://github.com/rainguy/jgnash/releases/tag/3.7.6).

- Build the first unsigned images using the existing JavaFX 21 pin. Use these images to validate `DEP-08` and provide the starting point for the `SEC-01` offline startup gate.
- Use `jpackage` for Linux x64, Windows x64, and macOS Apple Silicon. [Supported targets](docs/adr/0008-supported-packaging-targets.md)
- Bundle:
  - Java runtime;
  - JavaFX native modules;
  - application jars;
  - plugins shipped by the project;
  - licenses;
  - manual/documentation.
- Do not ship all operating-system classifiers in one archive.
- Decide whether to use a custom `jlink` runtime after measuring size and module complexity.
- Full JPMS modularization is optional for the first packaged release.

### PKG-02: Retire the Rust launcher

- Once packaged images launch reliably, remove runtime Java discovery and the Rust launcher from normal distributions.
- Before removal, preserve any launcher behavior still required as packaging configuration or Java startup logic.
- Specifically test:
  - paths with spaces/non-ASCII characters;
  - command-line argument preservation;
  - file associations;
  - second-instance behavior;
  - exit codes;
  - application data directories.
- Remove the checked-in prebuilt executable after the replacement ships.

### PKG-03: Add signing and notarization

- Windows: sign executables/installers with a protected code-signing identity.
- macOS: sign, harden runtime as required, notarize, and staple.
- Linux: publish checksums and package signatures; evaluate native package formats based on maintainer capacity.
- Keep signing credentials outside pull-request workflows.
- Use protected release environments and least-privilege tokens.

### PKG-04: Automate tagged releases

- Build candidates in CI from the exact release commit before creating a tag. Run the full clean test matrix, build each platform artifact on its native runner, generate SBOMs, sign/notarize, and emit checksums and provenance for the final assets.
- Record the source commit and artifacts. Tag the verified commit, validate the tag and version, and publish those same artifacts through the draft release and human approval workflow. Download the published assets and verify their checksums.
- Keep signing credentials and publication permissions in the protected release environment.

### PKG-05: Define application data locations

- Use standard per-user application directories on each OS.
- Separate:
  - user financial files;
  - preferences;
  - caches;
  - logs;
  - downloaded market data;
  - plugins;
  - backups.
- Document portable mode explicitly if retained.
- Never write dependencies into the installation directory at runtime.

## 15. Phase 8: architecture and maintainability

### ARCH-01: Introduce an explicit application context

- Create a small composition root at application startup.
- Own long-lived services such as:
  - engine/session service;
  - message/event service;
  - preferences service;
  - network client factory;
  - clock;
  - executor/scheduler;
  - migration service;
  - plugin registry.
- Pass narrow interfaces to controllers/services.
- Do not introduce a framework until constructor-based composition is proven insufficient.

### ARCH-02: Reduce direct `EngineFactory` access from JavaFX

- There are hundreds of references to `EngineFactory`, `MessageBus`, or Preferences across core/UI code.
- Migrate feature by feature:
  1. define a narrow use-case interface;
  2. implement it using the existing engine;
  3. inject it into the controller/view model;
  4. add headless tests;
  5. remove the direct global lookup.
- Prioritize transaction entry, file open/close, imports, security price updates, and reconciliation.

### ARCH-03: Replace reflective storage enum construction

- Replace `DataStoreType` holding implementation classes and invoking reflection with an explicit `DataStoreProvider` registry.
- Provider metadata should include:
  - stable identifier;
  - display name;
  - supported extensions/magic;
  - read/write/migration capability;
  - remote support;
  - provider version.
- Built-in providers may be registered directly.
- External providers may use `ServiceLoader` if the plugin security model permits.

### ARCH-04: Clarify module APIs

- Review each project dependency as `api`, `implementation`, `compileOnly`, or `runtimeOnly`.
- Avoid exposing Hibernate as a public API unless consumers truly require it.
- Add package/API compatibility checks for intended plugin APIs.
- Move test fixtures into a dedicated test-fixtures module when shared.
- Document allowed dependency direction.
- Prevent cycles through an architecture test or build rule.

### ARCH-05: Decide on JPMS explicitly

- Evaluate JPMS only after packaging and dependency upgrades are stable.
- If adopted:
  - add `module-info.java` one leaf module at a time;
  - minimize `opens` to JavaFX FXML and Hibernate needs;
  - test plugin loading and reflection;
  - use `jdeps` in CI.
- If deferred:
  - retain only useful `Automatic-Module-Name` declarations;
  - document why classpath packaging is intentional.

### ARCH-06: Modernize HTTP access

- Replace ad hoc `URLConnection`/`HttpURLConnection` code with a shared JDK `HttpClient` abstraction where practical.
- Centralize:
  - connect/request timeouts;
  - proxy/authentication;
  - redirects;
  - user agent;
  - TLS policy;
  - cancellation;
  - rate limiting/retry rules;
  - response-size limits.
- Inject the client into market/currency services.
- Use local mock HTTP servers in tests; do not depend on live providers.

### ARCH-07: Version the plugin contract

- Use the `TEST-07` legacy harness as the compatibility baseline. Extend it to verify the new contract and the agreed legacy compatibility policy on packaged images before acceptance.
- Replace the hard-coded plugin manifest version convention with a documented API compatibility value.
- Define lifecycle, threading, error isolation, and resource ownership.
- Provide a small plugin SDK/test harness.
- Decide whether plugins can access internal engine objects or only stable service interfaces.
- Reject incompatible plugins with a clear message before activation.

### ARCH-08: Establish concurrency ownership

- Inventory manually created threads, executors, JavaFX tasks, server loops, and blocking event calls.
- Give every executor an owner and shutdown path.
- Use bounded pools/queues for untrusted or remote work.
- Add uncaught-exception handling.
- Avoid busy-wait loops; use synchronization primitives or asynchronous completion.
- Add shutdown tests that detect lingering non-daemon threads.

## 16. Phase 9: code quality and observability

### QUAL-01: Add formatting with a ratchet

- Choose a Java formatter and Kotlin DSL formatting strategy.
- Avoid a repository-wide formatting commit mixed with logic.
- Options:
  - one isolated mechanical formatting commit; or
  - format only changed files until coverage is complete.
- Enforce formatting in CI after the initial application.

### QUAL-02: Add static analysis gradually

- Evaluate SpotBugs, Error Prone, NullAway, Checkstyle, or PMD based on JavaFX/Gradle compatibility and maintenance status.
- Start with high-confidence correctness/security rules.
- Create a baseline for existing findings.
- New findings fail CI; baseline findings are burned down separately.
- Do not suppress findings without a local explanation.

### QUAL-03: Standardize nullability and exceptions

- Replace custom null annotations with a maintained annotation standard if tooling benefits justify it.
- Prefer explicit result/error types for expected open/import/migration failures.
- Do not return `null` after logging when the caller cannot distinguish failure causes.
- Preserve user-actionable context without exposing secrets.
- Define exception boundaries at UI, plugin, network, and persistence layers.

### QUAL-04: Adopt modern Java features selectively

- After Java 21 is established, consider:
  - records for immutable DTOs/results;
  - sealed interfaces for closed result hierarchies;
  - pattern matching for clearer dispatch;
  - switch expressions;
  - text blocks for fixtures/SQL;
  - try-with-resources and immutable collection factories.
- Do not mechanically convert persistent entities to records.
- Keep modernization behavior-neutral and covered by tests.

### QUAL-05: Improve diagnostics

- Add a diagnostics export that includes:
  - application version/revision;
  - Java/JavaFX versions;
  - OS/architecture;
  - enabled plugin identifiers/versions;
  - non-secret configuration;
  - recent sanitized logs.
- Exclude:
  - passwords/tokens;
  - full paths if privacy-sensitive;
  - account/transaction/payee/memo contents;
  - raw imported financial files.
- Use correlation IDs for migration and remote-session logs.

## 17. Phase 10: JavaFX UX and accessibility

### UI-01: Establish a UI compatibility checklist

- Verify each major view at standard and high-DPI scaling.
- Verify keyboard-only navigation.
- Verify focus order and visible focus.
- Verify screen-reader names/roles for primary controls.
- Verify light/dark or theme variants if supported.
- Verify long translations and right-to-left layout where applicable.
- Verify locale-specific dates, decimals, currencies, and negative values.

### UI-02: Separate view models from controls

- Start with controllers that have complex validation or direct engine access.
- Move business decisions and data loading to injected services/view models.
- Keep JavaFX thread updates explicit.
- Cancel background tasks when views close.
- Test view-model behavior without JavaFX startup.

### UI-03: Modernize long-running task feedback

- Provide progress and cancellation for:
  - file opening;
  - backup/migration;
  - imports;
  - report generation;
  - price/currency updates.
- Never leave files half-migrated on cancellation.
- Show recovery paths for failures.
- Avoid modal stack-trace dialogs; offer a concise message plus sanitized details.

### UI-04: Improve migration UX

- Clearly distinguish open, backup, migrate, verify, and restore.
- Show the source file will remain untouched.
- Require explicit destination selection if migration produces a new file.
- Show backup location and verification status before continuing.
- Never imply success until post-migration invariants pass.

## 18. Phase 11: documentation and contributor experience

### DOC-01: Make one README the source of truth

- The current README still recommends Java 11 in its user-facing instructions. Use the Java 21 build guide and support policy as the sources for the updated version and platform requirements.
- Choose Markdown or AsciiDoc as the maintained source.
- Generate alternate HTML/PDF forms in the build if they are still needed.
- Remove contradictory hand-maintained copies.
- Update:
  - Java requirement;
  - supported OS/architectures;
  - build commands;
  - package installation;
  - migration/backup behavior;
  - current CI badges;
  - support links.

### DOC-02: Add contributor documentation

- Add `CONTRIBUTING.md` covering:
  - prerequisites;
  - build/test commands;
  - module map;
  - style/formatting;
  - test suite selection;
  - fixture privacy rules;
  - dependency update rules;
  - PR checklist.
- Add commands that work on a clean checkout.

### DOC-03: Document architecture

- Add `docs/architecture.md` with:
  - module dependency diagram;
  - application startup/composition;
  - engine and storage abstractions;
  - message flow;
  - plugin loading;
  - network services;
  - backup and migration flow;
  - security boundaries.
- Link relevant ADRs.

### DOC-04: Add release and recovery runbooks

- Release runbook:
  - version/tagging;
  - full test matrix;
  - signing/notarization;
  - artifact/SBOM/checksum verification;
  - publication;
  - rollback/yank procedure.
- Data recovery runbook:
  - locate backups;
  - verify manifest/checksums;
  - restore to a new path;
  - open with compatible version;
  - collect sanitized diagnostics.

### DOC-05: Refresh the user manual

- Replace obsolete Java installation and AppleScript instructions.
- Add platform installer instructions.
- Add backup/migration screenshots after UI stabilizes.
- Document remote-mode security and support status accurately.
- Regenerate the checked-in PDF only through a documented reproducible process, or publish it as a release artifact instead.

## 19. Work-item index and prerequisites

Use the ID to find the work item's definition and acceptance criteria above. This index includes completed items so prerequisites stay readable. See the [execution ledger](#execution-tracking) for status. Sizes are relative and assume one experienced maintainer.

| ID | Work item | Size | Risk | Depends on |
|---|---|---:|---:|---|
| BASE-01 | Support policy | S | Low | None |
| BASE-02 | Initial ADR set | M | Low | BASE-01 |
| BASE-03 | Legacy build baseline | M | Medium | None |
| BASE-04 | Data fixture catalog | XL | High | BASE-01 |
| BASE-05 | Modernization PR template/rules | S | Low | None |
| BUILD-01 | Gradle 7 then 8 bridge | L | High | BASE-03 |
| BUILD-02 | Java 21 toolchain and release target | M | Medium | BUILD-01 |
| BUILD-03 | Convention plugins/build logic | L | Medium | BUILD-01 |
| BUILD-04 | Version catalog | M | Low | BUILD-01 |
| BUILD-05 | Repository cleanup | S | Medium | BUILD-01 |
| BUILD-06 | Locking and dependency verification | M | Medium | BUILD-04, BUILD-05 |
| BUILD-07 | Reproducible outputs | M | Medium | BUILD-03 |
| BUILD-08 | Compiler/API checks | M | Medium | BUILD-02 |
| BUILD-09 | Gradle 9 adoption | L | High | BUILD-01, PKG-02 |
| CI-01 | Cross-platform matrix CI | M | Medium | BUILD-01, BUILD-02 |
| CI-02 | Wrapper validation | S | Low | BUILD-01 |
| CI-03 | Test suite separation | L | Medium | BUILD-03 |
| CI-04 | Dependency automation | S | Medium | BUILD-04, CI-01 |
| CI-05 | Security/dependency analysis | M | Medium | CI-01 |
| CI-06 | Coverage reporting | M | Low | CI-03 |
| TEST-01 | Inject controllable time | L | Medium | BUILD-02 |
| TEST-02 | Remove sleep/random flakes | M | Medium | BUILD-01 |
| TEST-03 | Engine contract modernization | L | High | BASE-04, CI-03 |
| TEST-04 | Accounting property tests | L | High | TEST-03 |
| TEST-05 | Legacy storage characterization | M | Critical | BASE-04 |
| TEST-06 | JavaFX test pyramid | XL | Medium | DEP-02, DEP-08 |
| TEST-07 | Legacy plugin compatibility harness | L | Medium | PKG-01 |
| TEST-08 | End-to-end migration golden suite | XL | Critical | TEST-05, DATA-05, DATA-10 |
| SEC-01 | Remove runtime JavaFX download | L | Critical | PKG-01, CI-05, SEC-04 |
| SEC-02 | Remove credential leakage | M | Critical | BUILD-01 |
| SEC-03 | Versioned authenticated encryption | XL | Critical | BASE-04, SEC-04 decision |
| SEC-04 | Secure/restrict remote mode | XL | Critical | BASE-02, SEC-02 |
| SEC-05 | Proxy credential storage | M | High | ARCH-01 |
| SEC-06 | Deserialization/plugin hardening | L | Critical | DEP-06, ARCH-07 |
| SEC-07 | Security policy | S | Low | BASE-01 |
| DEP-01 | Dependency upgrade lanes | S | Low | BUILD-04 |
| DEP-02 | Test dependency upgrades | M | Medium | BUILD-04 |
| DEP-03 | Utility dependency upgrades | M | Medium | TEST-03 |
| DEP-04 | Logging normalization | M | High | SEC-02 |
| DEP-05 | POI and PDFBox upgrades | L | High | TEST-03 |
| DEP-06 | XStream upgrade | L | Critical | BASE-04, TEST-05 |
| DEP-07 | Stable Netty upgrade | M | High | SEC-04 |
| DEP-08 | JavaFX 21 upgrade | XL | High | BUILD-02, PKG-01, DEP-02 |
| DATA-01 | Canonical interchange format | XL | Critical | BASE-04 |
| DATA-02 | Read-only migration preflight | L | Critical | DATA-01 |
| DATA-03 | Verified backup mechanism | L | Critical | DATA-02 |
| DATA-04 | Migration CLI | XL | Critical | DATA-01, DATA-03 |
| DATA-05 | Isolated legacy H2 reader | XL | Critical | DATA-04 |
| DATA-06 | Explicit schema migrations | XL | Critical | TEST-08 |
| DATA-07 | Hibernate/Jakarta migration | XL | Critical | DATA-06 |
| DATA-08 | HSQLDB upgrade | L | High | DATA-06 |
| DATA-09 | Storage format policy | M | High | DATA-07, DATA-08, DATA-11 |
| DATA-10 | Migration verification/report | L | Critical | DATA-04, TEST-05 |
| DATA-11 | H2 destination engine upgrade | XL | Critical | DATA-05, DATA-06 |
| PKG-01 | Platform-specific jpackage images | XL | High | BUILD-02, BUILD-03 |
| PKG-02 | Retire Rust launcher | M | Medium | PKG-01, SEC-01 |
| PKG-03 | Signing/notarization | XL | High | PKG-01 |
| PKG-04 | Automated release workflow | L | High | PKG-03, CI-01 |
| PKG-05 | Standard application directories | M | Medium | PKG-01 |
| ARCH-01 | Composition root/application context | L | High | BUILD-02 |
| ARCH-02 | Reduce global engine access | XL | High | ARCH-01 |
| ARCH-03 | DataStore provider registry | L | High | TEST-03 |
| ARCH-04 | Module API cleanup | L | Medium | BUILD-03 |
| ARCH-05 | Reassess deferred JPMS decision | XL | High | PKG-01, ARCH-04, ARCH-07 |
| ARCH-06 | Shared modern HTTP client | L | Medium | ARCH-01 |
| ARCH-07 | Versioned plugin contract | XL | High | ARCH-01, TEST-07 |
| ARCH-08 | Concurrency ownership | XL | High | TEST-02, ARCH-01 |
| QUAL-01 | Formatting ratchet | M | Low | BUILD-03 |
| QUAL-02 | Static-analysis ratchet | L | Medium | BUILD-08 |
| QUAL-03 | Null/error strategy | XL | High | ARCH-01 |
| QUAL-04 | Selective Java 21 refactors | XL | Medium | BUILD-02 |
| QUAL-05 | Sanitized diagnostics | L | High | DEP-04, SEC-02 |
| UI-01 | UI/accessibility checklist | M | Low | DEP-08 |
| UI-02 | View-model extraction | XL | High | ARCH-01, TEST-06 |
| UI-03 | Long-running task UX | L | Medium | UI-02 |
| UI-04 | Migration UX | L | Critical | DATA-10, UI-02 |
| DOC-01 | README consolidation | M | Low | BUILD-02, PKG-01 |
| DOC-02 | Contributor guide | M | Low | CI-03 |
| DOC-03 | Architecture guide | L | Medium | ARCH-01 |
| DOC-04 | Release/recovery runbooks | M | High | PKG-04, DATA-10 |
| DOC-05 | Manual refresh | XL | Medium | UI-04, PKG-01 |

## 20. Implementation order and migration entry checks

1. **M2 coverage is complete.** The ledger records test discovery, the hosted coverage artifact, and the published 3.7.5 release for [CI-06](#ci-06-add-coverage-reporting).
2. **M3 packaged-runtime preview and distribution cutover.** `PKG-01` shipped unsigned images for all three supported targets in 3.7.6; `SEC-04` shipped in 3.7.7 using the secure disposition in [ADR 0009](docs/adr/0009-secure-remote-mode.md); `SEC-01` shipped in 3.7.8 with offline packaged startup and per-platform ZIP/checksum/SBOM sets. See [release verification](#sec-01-release-verification) for exact-byte smoke scope. The images make `DEP-08` and `TEST-07` validation possible.
3. **Finish dependency acceptance in M4.** Close `DEP-01` by documenting the upgrade lanes and use the partial entries in the [ledger](#execution-tracking) to pick up the remaining work. Complete [TEST-05](#test-05-characterize-legacy-storage-with-golden-fixtures) before `DEP-06` and other changes that could affect legacy storage behavior. Complete `TEST-03` before finishing `DEP-03` or `DEP-05`. `DEP-07` depends on the `SEC-04` implementation, and `DEP-08` depends on the `PKG-01` images.
4. **Prove migration on the existing stack in M5.** Agree on the interchange format in `DATA-01`, then deliver read-only inspection, verified backup and restore, conversion, and the isolated reader in `DATA-02` through `DATA-05`. After `DATA-04` and `TEST-05`, `DATA-10` can add the verifier and report. Close M5 only after [TEST-08](#test-08-verify-end-to-end-migration-with-golden-fixtures) passes against a currently supported destination engine.
5. **Move to the new storage stack in M6.** Complete `DATA-06` for explicit schema migrations, then finish the Hibernate/Jakarta (`DATA-07`), HSQLDB (`DATA-08`), and H2 (`DATA-11`) upgrades as separate work items. Rerun `TEST-08` against each candidate before accepting it. The deferred H2 update remains subject to these gates. The merged HSQLDB security update superseded Dependabot PR #12 and still needs full `DATA-08` acceptance. [H2 PR #11](https://github.com/rainguy/jgnash/pull/11) · [HSQLDB PR #22](https://github.com/rainguy/jgnash/pull/22)
6. **Follow the remaining milestones.** Use [M7–M10](#6-delivery-structure) for service boundaries, UI and accessibility, signed releases, and follow-up work. Use [§19](#19-work-item-index-and-prerequisites) to find the next available prerequisite when a milestone item is blocked.

Keep toolchain, packaging, remote access, serialization, and database changes independently reviewable.

## 21. Point releases and release milestones

### 21.1 Point release policy

- Publish one new jGnash 3.x patch version for each newly completed work item. The exemption is limited to work whose changes are entirely CI, documentation, or both. Classify the item by the delivered change. Any other change in the same item requires a point release.
- For a release, increment the patch version and update the convention plugin, its functional-test expectations, and `changelog.adoc`. Name the work item in the release notes.
- Run the clean Java 21 gate and the [full hosted CI matrix](#ci-01-replace-duplicated-ci-with-a-matrix-workflow) with wrapper validation on the release commit. Build and verify the distribution before tagging that commit. Publish the verified binaries and their SHA-256 checksums, then download them from GitHub and check the published hashes.
- Publish `jgnash-<version>-<target>-bin.zip` for Linux x64, Windows x64, and macOS Apple Silicon together with each `.zip.sha256` and matching `.cdx.json` from the [platform release inventory job](docs/security-checks.md#release-inventory). Each platform ZIP contains only its target's JavaFX libraries, and its checksum and SBOM cover all bundled contents. Keep native application images as unsigned previews until `PKG-03`; the cutover release notes list the binaries users should download.
- Record the published release link in the ledger and mark the item complete after the download check. For an exempt item, record the reason and acceptance evidence when marking it complete. The policy applies to items newly completed under this plan.

### 21.2 Release milestones

The previews and candidates below describe readiness. A point release that meets a milestone carries that designation.

### Release A: build-recovery preview

- Modern Gradle bridge.
- Java 21 toolchain.
- Current CI.
- No file-format changes.
- Intended for contributors, not broad end-user migration.

### Release B: packaged-runtime preview

- JavaFX 21.
- Platform-specific application images.
- No runtime downloads.
- Existing persistence versions unchanged.
- `SEC-04` has implemented and documented the reviewed remote-mode disposition for this preview.

### Release C: migration preview

- Standalone migration CLI.
- Verified backup and restore.
- Read-only legacy inspection.
- New preferred storage format available but not silently selected for existing files.

### Release D: persistence release candidate

- Jakarta Persistence and maintained ORM/database engine.
- Explicit schema migrations.
- Complete `TEST-08` validation on candidate engines, including backup and restore rehearsal.
- Old formats remain migration-readable according to policy.

### Release E: modernized stable release

- Signed/notarized artifacts.
- SBOM/checksums/provenance.
- Current documentation and recovery runbook.
- Security review completed for remote mode, or remote mode remains disabled/unsupported.
- Upgrade telemetry/feedback window completed without unresolved data-loss issues.

## 22. Definition of done

### 22.1 Build and dependency definition of done

- Clean checkout builds with the documented command.
- Java toolchain and bytecode target are explicit.
- No Gradle deprecation warnings on the selected target.
- No JCenter or implicit Maven Local resolution.
- Dependency locks and verification metadata are current.
- No unexplained pre-release dependencies.
- Reproducibility check passes for unsigned artifacts.

### 22.2 Test definition of done

- Unit, integration, migration, and UI suites are separately runnable.
- Required suites pass on the documented OS matrix.
- Test discovery count is monitored.
- Migration fixtures cover every supported legacy format.
- No known flaky test is silently retried indefinitely.
- Critical accounting, migration, backup, and security paths have meaningful coverage.

### 22.3 Data migration definition of done

- Source file is never modified during preflight.
- Verified backup is created before migration.
- Migration is written to a distinct destination unless the user explicitly completes a later replacement step.
- Post-migration account/transaction/balance/reference checks pass.
- Restore procedure is tested.
- Failure and cancellation preserve the source and backup.
- User receives a non-secret migration report.

### 22.4 Security definition of done

- No runtime executable dependency downloads.
- No password/token in URLs, logs, global properties, reports, or normal preferences.
- Legacy unauthenticated encryption is not used for new data/messages.
- Remote mode has a reviewed threat model and secure disposition.
- Deserialization inputs are allowlisted and bounded.
- Dependency/static security checks run in CI.
- `SECURITY.md` is published.

### 22.5 Packaging/release definition of done

- Native application image works offline on every supported target.
- Runtime and JavaFX are included.
- Command-line arguments and file paths are preserved exactly.
- Install/uninstall behavior is tested.
- Artifacts are signed/notarized as applicable.
- Checksums, SBOM, and provenance are published.
- Release and rollback runbooks have been executed in a rehearsal.

## 23. Pull-request verification template

Copy this checklist into modernization pull requests:

```markdown
## Scope

- Work item ID:
- Primary change category:
- Why this change is isolated:

## Compatibility

- [ ] No data-format change
- [ ] Data-format change described below
- [ ] No plugin API change
- [ ] Plugin API change described below
- [ ] Supported OS/JDK impact described

## Data safety

- [ ] Not applicable
- [ ] Legacy fixtures tested
- [ ] Backup behavior tested
- [ ] Migration rollback tested
- [ ] Source file remains unchanged on failure

## Security

- [ ] No new network/file/deserialization surface
- [ ] Threat/security impact reviewed
- [ ] Logs checked for secrets and financial data
- [ ] Dependency/security reports reviewed

## Verification

- [ ] `./gradlew test`
- [ ] `./gradlew integrationTest`
- [ ] `./gradlew migrationTest`
- [ ] `./gradlew uiTest`
- [ ] `./gradlew check --warning-mode fail`
- [ ] Platform/package checks listed below

## Rollback

- Revert procedure:
- Data recovery procedure, if applicable:

## Documentation

- [ ] README/support policy updated
- [ ] ADR added/updated
- [ ] User manual/release note updated
```

## 24. Migration implementation checklist

Use this checklist for every file/schema migration:

- [ ] Format/version detection occurs read-only.
- [ ] Password validation does not modify the source.
- [ ] All companion files are identified.
- [ ] Required free disk space is checked.
- [ ] Backup destination is writable.
- [ ] Source engine is closed/flushed before backup.
- [ ] Backup is stored under a new unique name.
- [ ] Source and backup SHA-256 checksums match.
- [ ] Backup manifest is written.
- [ ] Backup can be reopened or structurally validated.
- [ ] Migration writes to a new destination.
- [ ] Schema migrations are explicit and logged by version.
- [ ] Account hierarchy matches expected summary.
- [ ] Transaction and entry counts match.
- [ ] Currency totals and accounting invariants match.
- [ ] Investment history/events match.
- [ ] Budgets/reminders/tags match.
- [ ] Attachments and hashes match.
- [ ] Export/reopen round trip succeeds.
- [ ] Failure/cancellation leaves source and backup intact.
- [ ] Recovery instructions are displayed and tested.

## 25. Dependency upgrade checklist

- [ ] Read official release and migration notes.
- [ ] Select a stable maintained release, not simply the highest version.
- [ ] Record source/runtime Java requirements.
- [ ] Record transitive dependency changes.
- [ ] Compare dependency trees before/after.
- [ ] Update locks and verification metadata intentionally.
- [ ] Run relevant focused tests.
- [ ] Run full CI matrix.
- [ ] Run migration fixtures for serialization/database changes.
- [ ] Run rendering fixtures for POI/PDFBox/JavaFX changes.
- [ ] Run protocol tests for Netty/security changes.
- [ ] Review vulnerability scan changes.
- [ ] Document rollback version.
- [ ] Update SBOM/license notices if required.

## 26. Local validation commands

Run the focused [test lane](docs/building.md#test-lanes) for the change first. For example, this runs the reviewed legacy fixture suite on Java 21:

```bash
./gradlew :jgnash-tests:migrationTest --tests '*DataFormatFixtureCatalogTest' --warning-mode=fail --no-daemon
```

Run the complete Java 21 gate before acceptance. Use `gradlew.bat` with the same arguments on Windows.

```bash
./gradlew build-logic:test clean check --warning-mode=fail --no-daemon --stacktrace
```

- For dependency updates, run both strict dependency resolution checks and follow the lock and verification review. [Dependency update procedure](docs/dependency-policy.md#updating-dependencies)
- For release candidates, run Javadocs and dependency reporting, then build the per-platform ZIPs with `./gradlew :jgnash-fx:distPlatformZips --warning-mode=fail` and verify the host archive with `./gradlew :jgnash-fx:verifyPlatformDistribution --warning-mode=fail`. Use the hosted Windows release inventory job for the candidate platform ZIPs, checksums, and SBOMs. [Build guide](docs/building.md) · [Release inventory](docs/security-checks.md#release-inventory)
- For Rust launcher changes, run Cargo formatting, tests, and Clippy against `rust-launcher/Cargo.toml`, and verify launcher behavior on Windows.
- See the [coverage commands](docs/building.md#coverage-reports) and [native application image commands](docs/building.md#native-application-images) in the build guide.
- The scheduled fresh-cache Windows run on 2026-12-27 reached the job limit during `:jgnash-tests:integrationTest`. The same job passed on retry. The follow-up branch logs test progress, collects Gradle thread dumps at 20 minutes, and reserves time to upload diagnostics before the job deadline. Its fresh-cache Windows run passed with test progress in the log. A separate PowerShell simulation verified diagnostic capture and exit-status handling. The original timeout’s cause is unconfirmed. [Windows timeout](https://github.com/rainguy/jgnash/actions/runs/52124496596/job/161176776842) · [Windows retry](https://github.com/rainguy/jgnash/actions/runs/52124496596/job/161211382838) · [Follow-up Windows job](https://github.com/rainguy/jgnash/actions/runs/52136509414/job/161215266370)

## 27. Risk register

| Risk | Likelihood | Impact | Mitigation |
|---|---:|---:|---|
| Legacy H2 files cannot be opened by modern H2 | High | Critical | Isolated legacy reader, canonical export/import, fixture suite |
| ORM upgrade changes schema or query semantics | High | Critical | Explicit migrations, schema diff, staged Hibernate upgrade |
| XStream upgrade breaks old XML/binary data | Medium | Critical | Type allowlist plus golden round-trip fixtures |
| Custom encryption migration locks out users | Medium | Critical | Versioned envelope, legacy read path, independent review |
| Remote mode exposes credentials/data | Medium | Critical | TLS 1.3 mutual authentication, explicit fingerprint policy, fail-closed configuration, limits/backoff/timeouts, and loopback-only internal database backend; legacy releases remain unsupported on untrusted networks |
| JavaFX upgrade causes platform-native regressions | Medium | High | Native runner matrix, packaged smoke tests, UI checklist |
| Build upgrade hides lost tests | Medium | High | Track test discovery counts and reports before/after |
| Broad formatting obscures behavior changes | High | Medium | Isolated mechanical commit or changed-file ratchet |
| Mutable GitHub Actions dependency is compromised | Medium | High | Full SHA pinning, Dependabot/Renovate, minimal permissions |
| Reproducibility is broken by timestamps/signing | High | Medium | Reproducible unsigned artifacts, signing as final envelope |
| Plugin compatibility breaks silently | Medium | High | Versioned API, compatibility test plugins, clear rejection |
| Maintainer capacity is exhausted by parallel migrations | High | High | Sequential milestones, small PRs, explicit non-goals |
| Documentation diverges from behavior | Medium | Medium | One source of truth, release checklist validation |

## 28. Progress metrics

Track metrics per milestone, not as individual performance targets:

- clean-build success rate by platform;
- median CI duration and flaky-test rate;
- number of Gradle/compiler deprecation warnings;
- test count by suite and module;
- changed-line coverage in critical packages;
- number of dependencies on unsupported/pre-release lines;
- number and age of vulnerability exceptions;
- percentage of legacy migration fixtures passing;
- reproducible artifact hash success;
- packaged startup success by OS/architecture;
- number of direct UI references to global engine/message/preferences state;
- number of stored/logged credential paths remaining;
- unresolved critical/high modernization risks.

## 29. Open decisions requiring maintainer approval

- Should Java 25 be a tested compatibility lane immediately or only after the first stable modernization release?
- Which existing data formats must remain read/write versus migration-only?
- Is compressed XML acceptable as the canonical migration interchange format?
- Should remote multi-user mode be temporarily disabled, loopback-only, or fully redesigned now?
- Which supported targets will receive signed installers?
- What compatibility range should the future versioned plugin API support? Preserve the legacy contract as defined in ADR 0007 in the meantime.
- Should the manual PDF remain version-controlled or become a generated release artifact?
- What is the support window for the legacy-reader/migration utility?
- Which organization/account will own signing keys, vulnerability reports, and release approvals?

No issue that depends on one of these decisions should silently choose an answer. Record the decision in an ADR.

## 30. Reference guidance

Use primary documentation during implementation:

- Gradle Java compatibility matrix: <https://docs.gradle.org/current/userguide/compatibility.html>
- Gradle Java toolchains: <https://docs.gradle.org/current/userguide/toolchains.html>
- Gradle dependency verification: <https://docs.gradle.org/current/userguide/dependency_verification.html>
- Gradle dependency locking: <https://docs.gradle.org/current/userguide/dependency_locking.html>
- Hibernate migration guides: <https://hibernate.org/orm/documentation/migrate/>
- Hibernate ORM 6 migration guide and Jakarta transition: <https://docs.hibernate.org/orm/6.0/migration-guide/>
- OpenJFX documentation: <https://openjfx.io/>
- JDK `jpackage` guide: <https://docs.oracle.com/en/java/javase/21/jpackage/>
- GitHub Actions secure use: <https://docs.github.com/en/actions/reference/security/secure-use>
- OWASP Password Storage Cheat Sheet: <https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html>
- OWASP Cryptographic Storage Cheat Sheet: <https://cheatsheetseries.owasp.org/cheatsheets/Cryptographic_Storage_Cheat_Sheet.html>

Recheck current maintained versions and support status at the time each work item begins. Do not treat version numbers in this plan as permanent.
