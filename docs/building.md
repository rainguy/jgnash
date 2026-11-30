# Building jGnash

The current build requires a Java 21 JDK. The Gradle wrapper is pinned
to Gradle 8.14.3 and verifies the downloaded distribution before use.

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
./gradlew clean test --warning-mode fail
./gradlew :jgnash-fx:distZip --warning-mode fail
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
SHA-256 hashes of the module JARs and unsigned distribution ZIP and TAR. It
writes the verification ZIPs to temporary directories. The regular `distZip`
command writes the release ZIP to the repository root.

CI runs the comparison independently on each target. Compare builds of the same
revision with the same target and toolchain. Signing and notarization happen
after building the unsigned archives.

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
