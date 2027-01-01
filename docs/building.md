# Building jGnash

The current build requires a Java 21 JDK. The Gradle wrapper is pinned
to Gradle 8.14.3 and verifies the downloaded distribution before use.

Python 3.9 or newer is also required for the packaged-distribution and
native-image verifier unit tests run by `check`, `verifyNativeImage`, and
`verifyPlatformDistribution`. The build expects `python3` on Linux and macOS
and `python` on Windows on `PATH`; `checkNativeImagePython` emits installation
guidance if the interpreter is missing or too old.

Rust and Cargo must be on `PATH` for `build-logic:test` (also run by `check`).
The packaging regression uses the same Gradle task registrations as the
release build. It uses a dependency-free Rust fixture and locked, offline Cargo
on every host, then verifies the generated manifest, staged launcher, and ZIP
after a runtime JAR rename and a resource change without running `clean`.

## Java toolchain behavior

The root build declares a Java 21 toolchain for every Java project. This means:

- every Java compilation uses a Java 21 compiler;
- `--release 21` produces Java 21 class files without depending on the JVM that
  launched Gradle;
- every test task runs on the selected Java 21 toolchain;
- source, Javadoc, and generated documentation encodings are UTF-8;
- preview Java features are not enabled.

Gradle can discover JDK installations from standard operating-system
locations, `JAVA_HOME`, and Gradle's Java installation settings. If Java 21 is
not discoverable, the `verifyJava21Toolchain` task fails with installation and
configuration guidance before compilation starts.

To use an installation in a non-standard location, add its absolute path to a
user-level Gradle property; do not commit a developer-specific path:

```properties
org.gradle.java.installations.paths=/absolute/path/to/jdk-21
```

## Common commands

On Linux or macOS:

```shell
./gradlew verifyJava21Toolchain
./gradlew test --warning-mode fail
./gradlew clean check --warning-mode fail
./gradlew :jgnash-fx:distPlatformZips --warning-mode fail
./gradlew :jgnash-fx:verifyPlatformDistribution --warning-mode fail
```

`test` is the fast unit-test lane. The complete local gate is
`./gradlew clean check --warning-mode fail`, which runs every lane below plus
the lane-selection check and validates dependency locks and verification for the
configurations it resolves. The separate `resolveAllDependencies` gate below
resolves every resolvable configuration in both builds.

## Test lanes

Tests are partitioned into independently runnable JUnit Platform lanes. Each
test class belongs to exactly one lane, and `check` runs all lanes and verifies
that slow-lane class selections match compiled test classes:

| Task | Purpose | Typical use |
|---|---|---|
| `./gradlew test` | Fast unit, parser, utility, report, recurring, and build-logic tests | Fast feedback on every platform |
| `./gradlew integrationTest` | Persistence engine, database, network, lock, and transfer tests | Persistence/network changes |
| `./gradlew migrationTest` | Legacy fixture catalog and reviewed migration summaries | Any persistence or format change |
| `./gradlew uiTest` | Headless JavaFX tests | JavaFX changes on supported platforms |
| `./gradlew compatibilityTest` | Selected runtime/database compatibility checks | Database/credential compatibility changes |

Run one lane in one module with its project path, for example
`./gradlew :jgnash-tests:migrationTest --tests '*DataFormatFixtureCatalogTest'`.
Reports are separate per lane under `build/test-results/<lane>` and
`build/reports/tests/<lane>` (with the default `test` lane using `test` as its
name). The included `build-logic` tests run as part of the root `test` lane.
`verifyTestLaneSelection` runs as part of `check` and before every directly
invoked test lane, including `test`, so stale or unknown lane assignments fail
instead of silently turning a lane into NO-SOURCE. Lane assignments are declared
with the `jgnashTestLanes` DSL in the module build script.

The complete developer gate is:

```shell
./gradlew resolveAllDependencies build-logic:resolveAllDependencies --warning-mode fail
./gradlew clean check --warning-mode fail
./gradlew -p build-logic resolveAllDependencies --warning-mode fail
```

On Windows use `gradlew.bat` with the same tasks. The two existing Yahoo network
tests remain disabled and reported as skipped in `integrationTest`. The
recorded discovery baseline and lane counts are in
[docs/baselines/ci-03-2026-12-25/README.md](baselines/ci-03-2026-12-25/README.md).

In CI, feature branches are checked through pull requests. The hosted matrix
covers Ubuntu x64, Windows x64, and macOS Apple Silicon. Pull requests run fast
tests on each platform, the complete clean gate including integration and
migration on Linux, and the headless JavaFX smoke lane on Windows. Pushes to
`master`, tag pushes, nightly runs, and manual full-check dispatches run
`clean check` with every lane and fixture across the full hosted matrix.
Nightly runs automatically use a fresh dependency cache, and manual full-check
dispatches do so when `fresh_dependencies` is explicitly selected. The security
workflow's OSV and CodeQL analysis runs nightly alongside the CI matrix with its own schedule, so the two need not share
the same cron time. The macOS JavaFX test keeps its existing
`@DisabledOnOs(OS.MAC)` skip, so the UI lane is not a required pull-request lane
on macOS; it still runs in the full macOS gate.

On full Windows runs, `-PjgnashTestProgress` logs the test starts and results.
If verification is still running after 20 minutes, the watchdog records Gradle
daemon and test-worker thread dumps. The verification step has a 25-minute
limit so Actions can upload diagnostics and available test reports before the
30-minute job limit. Look in the `test-reports-windows-latest` artifact under
`build/reports/ci/windows` for the dumps.

## Coverage reports

Coverage is collected with JaCoCo on Java 21 and stays informational: there
are no coverage thresholds, and `check` does not depend on the coverage report
tasks. Every test lane writes its execution data to a separate file under the
module's `build/jacoco/` directory, using the lane task name (`test.exec`,
`integrationTest.exec`, `migrationTest.exec`, `uiTest.exec`, and
`compatibilityTest.exec`). Lanes that are skipped because a module has no
assigned tests do not produce an execution-data file.

Generate merged HTML, XML, and CSV reports for every production module:

```shell
./gradlew jacocoTestReport --warning-mode fail
```

Each production report combines the five lanes across all projects that apply
the Java convention plugin. JaCoCo matches recorded execution to that module's
classes, so tests in `jgnash-tests`, `jgnash-fx`, and other modules contribute
where they exercise shared code. Running a report directly executes the lane
and compilation tasks needed to collect those contributions. After `clean check`,
Gradle can reuse the lane results. To generate one module's report, use its
project path, for example
`./gradlew :jgnash-core:jacocoTestReport --warning-mode fail`.

Each module writes its reports under `build/reports/jacoco/`:

- `build/reports/jacoco/html/index.html` — browsable HTML report;
- `build/reports/jacoco/jacoco.xml` — XML report for tooling;
- `build/reports/jacoco/jacoco.csv` — CSV summary.

In GitHub Actions, the Linux `Test (ubuntu-latest)` job runs the complete
`check` gate and then generates the merged reports. Download the
`coverage-reports` artifact from that workflow run's **Artifacts** section, or
from the command line:

```shell
gh run download <run-id> -n coverage-reports
```

On Windows, use `gradlew.bat` with the same task names and options.

`JAVA_HOME` may point to a Gradle-compatible launcher JDK instead of the JDK
used for compilation, provided a Java 21 toolchain is discoverable. CI installs
Temurin 21 explicitly and treats Gradle deprecations as failures.

The historical Java 11 environment under `docs/baselines/legacy-java11` exists
only to reproduce the pre-modernization baseline. It is not the toolchain for
current development builds.

## Reproducible archives

Run `python3 gradle/check-reproducible-build.py` on Linux or macOS, or
`python gradle/check-reproducible-build.py` on Windows, with Java 21 available.
The check runs two clean builds with Gradle's build cache disabled and compares
SHA-256 hashes of the module JARs and the per-platform distribution ZIPs built
on that host: Linux x64 and macOS Apple Silicon ZIPs on Unix hosts, plus the
Windows x64 ZIP on Windows. It writes the verification ZIPs to temporary
directories. The regular `assembleDist` and `distPlatformZips` tasks write
`jgnash-<version>-<target>-bin.zip` to the repository root, or to
`-Pjgnash.distDir=<directory>`. The legacy cross-platform `distZip` and
`distTar` tasks are disabled because a single archive must not mix JavaFX native
classifiers.

No prebuilt Windows launcher binary is tracked in the repository. On Windows,
the build compiles `rust-launcher` with the locked Cargo graph for the explicit
`x86_64-pc-windows-msvc` target. Gradle passes `--target-dir` for the crate's
`target` directory, so inherited settings such as `CARGO_TARGET_DIR` and
`CARGO_BUILD_TARGET` cannot redirect the packaged binary. Staging and smoke
verification use `rust-launcher/target/x86_64-pc-windows-msvc/release/jGnash.exe`;
a missing executable fails the build instead of producing a ZIP without it.
Building the Windows ZIP on a non-Windows host requires an
explicit fresh launcher path with
`-Pjgnash.windowsLauncher=<path to freshly built jGnash.exe>`; the staging task
fails with guidance when the launcher is missing.

CI runs the comparison independently on each target. Compare builds of the same
revision with the same target and toolchain. Signing and notarization happen
after building the unsigned archives.

## Native application images

The `jgnash-fx` native packaging tasks build unsigned platform-specific
application images with the JDK's `jpackage` tool. `jpackage` cannot
cross-compile, so build each target natively on the host it will run on. The
supported targets in [ADR 0008](adr/0008-supported-packaging-targets.md) are
Linux x64, Windows x64, and macOS Apple Silicon.

```shell
./gradlew :jgnash-fx:packageNativeImage --warning-mode fail
./gradlew :jgnash-fx:verifyNativeImage --warning-mode fail
```

On Windows use `gradlew.bat` with the same tasks. `packageNativeImage` writes the
image under `jgnash-fx/build/native-image/output/`:

- Linux x64: `jGnash/` with `bin/jGnash`;
- Windows x64: `jGnash/` with `jGnash.exe`;
- macOS Apple Silicon: `jGnash.app/` with `Contents/MacOS/jGnash`.

The image bundles the selected Java 21 runtime, only the host platform's seven
JavaFX classifier JARs and native libraries, the application JARs, the shipped
`mt940` plugin in the plugin loader's default directory, and `COPYING`,
`README.adoc`, `README.html`, `changelog.adoc`, and `Manual.pdf` under the
image's `docs` directory. JavaFX classifiers for other operating systems are
excluded from the staging directory. The launcher accepts no default arguments:
the runtime JavaFX downloader and restart-on-first-launch contract are removed,
and the application never downloads executable JARs at startup.

`verifyNativeImage` requires Python 3.9+ (`python3` on Linux/macOS, `python`
on Windows), runs the verifier unit tests, then checks the image layout
and JVM release metadata for the selected platform, rejects foreign JavaFX
classifiers and unexpected JavaFX JAR names or versions, confirms the host
JavaFX native library is present, and parses the generated launcher
configuration. Every application JAR must appear in the launcher's effective
classpath using the host's native path separators, with the expected main class
and version property and no default launcher arguments or bootloader
classes/resources in application JARs. The shipped plugin must declare the
loader-compatible `Plugin-Version` and a non-empty `Plugin-Activator` class. A
copied image is then exercised through its packaged launcher and bundled Java
21 runtime to confirm the effective classpath loads jGnash, JavaFX, AWT, Glass,
and the plugin with network access denied from an isolated temporary home and
JavaFX cache. A second copied-image run uses the same packaged launcher to
start `jgnash.app.jGnash` on the headless Monocle JavaFX platform with network
access denied and confirms the first-run window, menu bar, tab view, status
bar, and bundled plugin become active before exiting cleanly; the original
launcher is then checked with `--version` and `--help`. The task also tracks the
selected Java 21 `jpackage`/`jlink` tools, runtime metadata, and JDK `jmods`
contents so switching toolchains or changing runtime module inputs rebuilds the
image. It writes a verification report with image sizes and JAR SHA-256 hashes to
`jgnash-fx/build/reports/native-image/<target>.json`.

The first images use the complete `jpackage` default runtime rather than a
custom `jlink` module list. On Linux x64 the measured 3.7.8 image is 282.0 MiB:
160.6 MiB for the bundled runtime (63 modules), 115.3 MiB for 78 application
JARs, and the remaining launcher, native library, documentation, and plugin
files. Trimming the runtime with `jlink` remains a later optimization once
packaged startup and functional coverage can validate the selected modules.

`verifyNativeImage` is finalized by `verifyPlatformDistribution`, so the hosted
matrix on Ubuntu x64, Windows x64, and macOS Apple Silicon exercises both
packaged formats on every supported target. The `Native image` jobs upload the
native-image report and its matching distribution report as the
`native-image-<os>` artifact. The images remain unsigned until `PKG-03`;
releasing signed native assets is part of the packaged-runtime cutover.

## Platform distribution ZIPs

The transitional distribution format is a separate ZIP per supported platform
(`jgnash-<version>-linux-x64-bin.zip`, `jgnash-<version>-windows-x64-bin.zip`,
and `jgnash-<version>-macos-aarch64-bin.zip`). Each ZIP has a top-level
`jGnash-<version>-<target>` directory containing the application and
non-JavaFX dependency JARs, exactly that platform's seven JavaFX 21 classifier
JARs and native libraries, the shipped `mt940` plugin, the manual, changelog
and README documents, the platform launcher (`jGnash` for Unix targets,
`jGnash.exe` for Windows), and generated `bin/jgnash` and `bin/jgnash.bat`
start scripts whose classpath is limited to the bundled JARs. The Unix script
lists each bundled JAR explicitly; the Windows script uses the
`%APP_HOME%\lib\*` wildcard because `cmd.exe` rejects the expanded explicit
classpath when the extraction path is long, and the archive verifier checks
that `lib` contains exactly the expected JAR set. No archive contains JavaFX
classifiers for another platform. `distPlatformZips` builds the Linux and macOS
ZIPs on Unix hosts and all three ZIPs on Windows; on any host the Windows ZIP
packages a freshly built `jGnash.exe` as described above.

```shell
./gradlew :jgnash-fx:distPlatformZips --warning-mode fail
./gradlew :jgnash-fx:verifyPlatformDistribution --warning-mode fail
```

`verifyPlatformDistribution` builds the host platform's ZIP, runs the verifier
unit tests, and validates every stored path before extracting anything. The
ZIP verifier and release SBOM both reject Windows-forbidden characters and
device aliases in every component, as well as absolute paths, dot segments,
and trailing dots and spaces. Both use Unicode-normalized, case-folded path
keys to reject duplicates and entries nested under files, including composed and
decomposed filename spellings that alias on macOS. The layout validator compares
the ZIP against the exact runtime JAR list produced by the Gradle
build, enforcing exact `lib/` and `plugins/` relative paths, the exact seven
versioned JavaFX JARs for the target platform, no misplaced, extra, or
case-variant JARs, no runtime bootloader content, bundled documents, scripts,
plugin, launcher, and executable permissions. It extracts the ZIP into a
temporary directory and runs an isolated Java 21 probe with network access
denied to confirm jGnash, JavaFX, Glass, and the bundled plugin load offline.
A second isolated run starts the packaged application entry point
(`jgnash.app.jGnash`) on the headless Monocle JavaFX platform with network
access denied and confirms the first-run window, menu bar, tab view, status
bar, and bundled plugin appear before a clean exit. Both this check and the
native-image first-run check require the actual in-memory preference backend.
On Linux the verifier first seeds a sentinel through Java Preferences and
checks that a fresh JVM with the default backend can read it from the temporary
home. The smoke must not read or modify that sentinel. On Windows and macOS the
verifier does not seed the OS-native preference store; the in-memory backend
assertion still applies. The packaged `jGnash.exe` hash is matched to the freshly
built Rust launcher, and both
`jGnash.exe` and `bin/jgnash.bat` are exercised with `--version` and `--help`;
Unix launchers run the extracted `jGnash` script. All launchers reject the
removed `--bypassBootloader` option. The report is written to
`jgnash-fx/build/reports/native-image/<target>-distribution.json` alongside the
native-image report uploaded by CI.

## Dependency repositories

Both the application and the included `build-logic` build resolve library
dependencies exclusively from Maven Central. Their settings files enforce
`FAIL_ON_PROJECT_REPOS`, so a module or plugin adding a project repository fails
the build. Gradle plugins resolve through the explicitly declared Gradle Plugin
Portal; the convention plugin is supplied by the included build.

Normal builds and CI never consult Maven Local or JCenter. There is currently no
local-publication opt-in; developing the included convention plugin does not
require publishing it to a local Maven repository. Gradle's own dependency cache
remains available for subsequent and offline builds.

Repository policy is tested against copies of both production settings files,
including rejection of module repositories and an artifact planted in a temporary
Maven Local repository. See Gradle's
[repository management documentation](https://docs.gradle.org/current/userguide/centralizing_repositories.html).

All resolvable project configurations use strict dependency locks. SHA-256
verification covers external artifacts and their metadata, including Gradle
plugins and every supported JavaFX native variant. Normal builds validate the
committed state; dependency updates must deliberately refresh and review it.
See the [dependency maintenance procedure](dependency-policy.md) for commands,
review requirements, standalone build-logic behavior, and fresh-cache CI.

## Test dependencies

The shared convention plugin and the included `build-logic` build import the
JUnit BOM from `gradle/libs.versions.toml`. Jupiter and Platform dependencies
omit individual versions so the BOM keeps the API, parameterized tests,
engine, and launcher aligned. Change the catalog's `junit` version when
updating JUnit, then run the build-logic functional test and the complete
`check` gate and compare test discovery counts.

Use JUnit's built-in `@TempDir` for temporary directories. Tests must close
engines and other file handles before JUnit cleans up those directories,
including on failure. The former `junit-extensions` dependency is no longer
needed; its temporary-folder support and the remaining Hamcrest type checks
have JUnit equivalents.

See JUnit's [BOM guidance](https://docs.junit.org/5.14.4/running-tests/build-support.html#_aligning_dependency_versions)
and [temporary-directory documentation](https://docs.junit.org/5.14.4/writing-tests/built-in-extensions.html#writing-tests-built-in-extensions-TempDirectory).
