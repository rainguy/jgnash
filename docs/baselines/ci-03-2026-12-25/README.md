# CI-03 test lane discovery comparison

Recorded on 2026-12-25 on Linux x64 with OpenJDK 21.0.13.1+2 and Gradle
wrapper 8.14.3. The baseline discovery reports come from the pre-CI-03 clean
Java 21 baseline recorded for this work item and were supplied read-only for
comparison; the after reports were produced by a clean local Java 21 gate.

## Before and after

| Project | Baseline | Fast `test` | `integrationTest` | `migrationTest` | `uiTest` | `compatibilityTest` | After total | Skipped after |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `build-logic` | 10 | 12 | 0 | 0 | 0 | 0 | 12 | 0 |
| `jgnash-fx` | 2 | 1 | 0 | 0 | 1 | 0 | 2 | 0 |
| `jgnash-tests` | 363 | 83 | 256 | 20 | 0 | 4 | 363 | 2 |
| `mt940` | 5 | 5 | 0 | 0 | 0 | 0 | 5 | 0 |
| **Total** | **380** | **101** | **256** | **20** | **1** | **4** | **382** | **2** |

All 380 baseline test identities (module, class name, and test display name,
including parameterized and dynamic invocations) are present exactly once in
the after lane reports. The only additions are two focused build-logic tests
in `TestLaneFunctionalTest` (see below), which account for the 10 to 12 change
and the 380 to 382 total. No pre-existing test was removed, renamed, skipped
newly, or duplicated. The two existing Yahoo network skips remain in
`jgnash.engine.net.security.YahooEventParserTest` inside `integrationTest`.
Every suite has zero failures and zero errors. Per-suite and per-lane details
are in [test-discovery.tsv](test-discovery.tsv).

## Lane assignment

- **`test`** — fast unit, parser, report, utility, recurring, and build-logic
  tests. In `jgnash-tests` this includes OFX/QIF parsing, PDFBox/POI report
  unit coverage, account-tree/cash-flow/config/data-store/priority-thread tests,
  utility tests, and recurring reminders. `jgnash-fx` contributes
  `BootLoaderTest`; `mt940` contributes its five parser tests. The included
  `build-logic` test task runs as part of the root fast lane, and also contains
  the two new lane-contract tests.
- **`integrationTest`** — persistence and network tests: the `EngineTest`
  subclasses (`BinaryXStream`, `XML`, `H2`, `H2MV`, `HSQL`), `ApiTest`,
  transaction/investment engine tests, OFX export, budget export, distributed
  lock and encrypted lock servers, file transfer networking, security-history
  parser/network tests, `VersionTest`, and `InvestmentHistoryExchangeTest`.
- **`migrationTest`** — `DataFormatFixtureCatalogTest` (20 tests), preserving
  all checked-in legacy fixtures and reviewed summaries in a required lane.
- **`uiTest`** — the headless JavaFX `AutoCompleteModelTest` in `jgnash-fx`.
  The test retains its own headless/TestFX properties and existing
  `@DisabledOnOs(OS.MAC)` condition; no JavaFX assertion or platform skip was
  changed.
- **`compatibilityTest`** — `JpaCredentialDiagnosticsTest` (4 tests), covering
  the selected H2, H2MV, and HSQL credential/SQL compatibility checks.

`verifyTestLaneSelection` runs in `check` and before every directly invoked test
lane, including the fast `test` task, after test compilation. It rejects
duplicate slow-lane assignments and assignments that do not match a compiled
test class. `check` depends on all five task selections and that verification
task.

## Focused verification

The new `TestLaneFunctionalTest` is included in the `build-logic` total above
and is counted separately from the 380 pre-existing tests:

- The positive case runs `check` with all five task selections (fast `test` plus
  integration, migration, UI, and compatibility) and verifies each lane runs
  once with separate XML/HTML report directories, including a two-invocation
  parameterized test in its lane.
- The negative case directly invokes `integrationTest` when its assignment names
  a missing class and confirms the lane fails on the stale assignment instead of
  passing or becoming NO-SOURCE.

Commands run locally:

```shell
./gradlew -p build-logic clean test --tests '*TestLaneFunctionalTest' --warning-mode=fail --no-daemon --stacktrace
./gradlew clean check --warning-mode=fail --no-daemon --stacktrace
./gradlew :jgnash-tests:verifyTestLaneSelection :jgnash-fx:verifyTestLaneSelection :mt940:verifyTestLaneSelection --warning-mode=fail --no-daemon --stacktrace
```

The full clean gate passed with 382 discovered tests, 0 failures, 0 errors,
and 2 expected skips. No fixture payloads, reviewed fixture expectations,
assertions, or network skip conditions were changed.

## CI coverage and platform notes

- Existing required check names remain `Test (ubuntu-latest)`,
  `Test (windows-latest)`, `Test (macos-15-intel)`, `Test (macos-15)`, and
  `Gradle wrapper validation`.
- Pull requests run the complete clean gate (all lanes, including integration,
  migration, and compatibility) on Linux, fast `test` plus headless `uiTest` on
  Windows, and fast `test` on macOS. UI tests are not run on macOS pull requests
  because the existing JavaFX test is annotated `@DisabledOnOs(OS.MAC)`; the
  macOS full-check jobs still run the complete lane set.
- Pushes to `master`, release tags, nightly runs, and manual full-check
  dispatches run `clean check` with every lane and fixture on all four platforms.
  Nightly runs automatically use an isolated Gradle user home with `setup-gradle`
  cache restoration disabled; manual full-check dispatches use a fresh cache only
  when `fresh_dependencies` is explicitly selected. The security workflow
  (`security.yml`) runs OSV and CodeQL nightly alongside the CI matrix on its
  own schedule, not necessarily at the same cron time. Ordinary events use the
  default CodeQL suite and `/language:java-kotlin` category; scheduled runs and
  manually extended dispatches use `queries: security-extended` with a distinct
  Code Scanning category and disable the Gradle cache.
- All four platforms still run the separate `resolveAllDependencies` gate for
  every resolvable configuration (the standard clean check validates the
  dependencies it resolves), validate standalone `build-logic` resolution, upload
  failure reports for every lane directory, run the locked Windows Cargo build,
  and verify reproducible archives.
