<span class="image">![jGnash Logo](https://jgnash.github.io/img/jgnash-logo.png)</span>

## jGnash README

[jGnash](https://sourceforge.net/projects/jgnash/) is a free (no strings attached!) personal finance manager with many of the same features as commercially-available software. It was created in order to make tracking personal finances easy, but also provides the functionality needed by advanced users. jGnash is cross-platform and will run on any operating system that has a current Java Runtime Environment (e.g., Linux, Mac OS X, and Microsoft Windows).

-   The platform distribution ZIPs require **Java 21** or newer and are compatible with the open source OpenJDK Platform, and the Oracle JVM as well. Native application images bundle their own Java 21 runtime.

See the [Requirements](#Requirements) section below for more details.

### Contents:

-   [About jGnash](#About)

    -   [jGnash Features](#Features)

-   [Donations](#Donations)

-   [Support](#Support)

-   [Requirements](#Requirements)

    -   [Java](#Reqs-Java)

    -   [Supported Operating System versions](#Reqs-OS)

-   [Download jGnash](#Download)

-   [Installation](#Install)

-   [Running jGnash](#Running)

-   [Building and Development](#Development)

## About jGnash

### jGnash Features

-   Operates on any operating system with Java 21 or newer installed, or from a native application image with a bundled runtime

-   Double Entry Accounting with reconciliation tools

-   OFX, QFX, mt940, and QIF import capabilities

-   Investment Accounts and automatic import of Stocks, Bond, and Funds price history

-   Nestable accounts with automatic rollup of totals and intelligent handling of mixed currencies

-   Reminders with automatic transaction entry

-   Intelligent handling of multiple currencies and exchange rates with automatic online exchange rate updates

-   Printable reports with PDF and spreadsheet export capability

-   XML, Binary, and multiple relational database file formats

-   Supports concurrent multiple users over a network

To learn more about the features of jGnash, visit the [jGnash Website](https://sourceforge.net/projects/jgnash/).

The jGnash download includes a user manual to help get you started with the basics if you are new to tracking finances. It also covers some of the more subtle features, command line options, and shortcuts that are not immediately obvious.

The latest version of jGnash uses **OpenJFX** for the user interface. This replaces the old version that used Java Swing for the user interface. Experienced jGnash users will notice interface improvements. For example, try using the vertical and horizontal scroll wheels in a date picker, and the collapsible transaction forms.

## Donations

Donations are always welcome and appreciated. This helps to defer the cost of computer hardware and internet access.

[<span class="image">![PayPal](https://img.shields.io/badge/Donate-PayPal-green.svg)</span>](https://www.paypal.com/cgi-bin/webscr?cmd=_s-xclick&hosted_button_id=TYN4QECUL5C44)

## Support

The **[jGnash Help Group](https://groups.google.com/forum/#!forum/jgnash-user)** is always a good source if you need help and **is the prefered method of contact.** Your first post to the group will be moderated to filter spam.

Please use the search tool to check for similar questions.

The preferred method of reporting bugs is to use the [Github Issue tracker](https://github.com/ccavanaugh/jgnash/issues).

Project maintenance policies:

- [Support policy](docs/support-policy.md)
- [Security policy](SECURITY.md)
- [Modernization plan](MODERNIZATION_PLAN.md)
- [Java 21 build requirements](docs/building.md)

## Requirements

### 1. Java

Java 21 or newer is required for the platform distribution ZIPs. Native application images bundle their own Java 21 runtime and do not require a separate Java installation.

Use of a prebuilt installer is recommended. Any Java 21 OpenJDK distribution is supported, for example [Eclipse Temurin 21](https://adoptium.net/).

<table>
<colgroup>
<col style="width: 50%" />
<col style="width: 50%" />
</colgroup>
<tbody>
<tr>
<td class="icon"><div class="title">
Note
</div></td>
<td class="content">When performing a manual installation of Java, The <strong>JAVA_HOME</strong> Environment Variable must be set. Also, the Java bin directory must be added to the execution path.</td>
</tr>
</tbody>
</table>

<table>
<colgroup>
<col style="width: 50%" />
<col style="width: 50%" />
</colgroup>
<tbody>
<tr>
<td class="icon"><div class="title">
Note
</div></td>
<td class="content">If you have multiple versions of Java installed on your system, the <strong>JAVA_HOME</strong> Environment Variable must be set to Java 21 and the related Java bin directory must be the only version in the execution path. Mixing JVM and JDK versions can prevent jGnash from starting.</td>
</tr>
</tbody>
</table>

***Use of an OpenJDK package is recommended over use of Oracle JDK due to licensing requirements***

### 2. OpenJFX

jGnash uses OpenJFX 21 for the user interface. Each distribution artifact bundles the matching platform's JavaFX modules and native libraries, and native application images bundle the Java 21 runtime as well. No JavaFX components or executable JARs are downloaded at first launch; JavaFX extracts its bundled native libraries into the per-user JavaFX cache during startup.

### 3. Supported Operating Systems and Architectures

The supported target matrix is:

-   Windows 10 and 11 on x86-64;

-   macOS 13 or newer on Apple Silicon (AArch64);

-   Ubuntu 22.04 and 24.04 on x86-64.

<table>
<colgroup>
<col style="width: 50%" />
<col style="width: 50%" />
</colgroup>
<tbody>
<tr>
<td class="icon"><div class="title">
Note
</div></td>
<td class="content">jGnash is <em>not compatible</em> with GCJ pre-installed on older Linux distributions. You will need to install a Java 21 OpenJDK distribution for jGnash to operate correctly.</td>
</tr>
</tbody>
</table>

## Download jGnash

Download the release matching your operating system from the [GitHub releases page](https://github.com/rainguy/jgnash/releases). Starting with [3.7.8](https://github.com/rainguy/jgnash/releases/tag/3.7.8), each release publishes separate `jgnash-<version>-linux-x64-bin.zip`, `jgnash-<version>-windows-x64-bin.zip`, and `jgnash-<version>-macos-aarch64-bin.zip` archives with `.zip.sha256` checksums and CycloneDX SBOMs. Historic releases are available from the [jGnash Download Page](https://sourceforge.net/projects/jgnash/files/Active%20Stable%202.x/). <span class="image"><a href="https://sourceforge.net/projects/jgnash/files/latest/download" class="image"><img src="https://img.shields.io/sourceforge/dt/jgnash.svg" alt="Download button" /></a></span>

## To Install jGnash

1.  Download the archive for your operating system or build a native application image.

2.  Install **Java 21** if you are using a platform distribution ZIP. Native application images bundle the Java 21 runtime.

3.  Unzip all files into a directory of your choice leaving the directory structure unchanged.

### Windows Installation:

Unzip the Windows archive and double-click `jGnash.exe` in the extracted `jGnash-<version>-windows-x64` directory. The archive contains only the Windows JavaFX libraries and launchers. No JavaFX components or executable JARs are downloaded, and no restart is required; JavaFX extracts its bundled native libraries (for example, Glass) into the per-user JavaFX cache on first launch.

### Mac OS X Installation:

Unzip the macOS archive and run `./jGnash` from the extracted `jGnash-<version>-macos-aarch64` directory, or build the native application image and copy `jGnash.app` to `/Applications`.

## To Run:

Executable files are provided for Windows and UN\*X users at the root of the installation directory. (These are `.exe` and `bash shell` files, respectively). Platform archives also contain `bin/jgnash` and `bin/jgnash.bat` start scripts. No restart is required after the first launch; the bundled JavaFX native libraries are extracted into the JavaFX cache during startup.

-   Windows: Simply double-click on the jGnash.exe file.

-   UN\*X / MacOS: Start jGnash with the provided **jGnash** Bash script. If jGnash fails to launch, check your file permissions and make sure they are set to be executable or use an unzip tool that preserves file permissions.

An example for UN\*X users is shown below assuming you have changed to the installation directory:

``` CodeRay
./jGnash
```

## Building and Development

Travis-CI Build Status <span class="image"><a href="https://travis-ci.org/ccavanaugh/jgnash" class="image"><img src="https://travis-ci.org/ccavanaugh/jgnash.svg?branch=master" alt="Build Status" /></a></span>

### Development List

The [Google Groups jGnash Developer list](https://groups.google.com/forum/#!forum/jgnash-devel) is the best place to start if you have questions or ideas. Initial posts will are moderated to prevent spam.

### Development Tools

The IDE used for the development of jGnash is IntelliJ IDEA, but any IDE that supports a Gradle build environment should work.

<span class="image"><a href="https://www.jetbrains.com/idea/" class="image"><img src="https://github.com/jGnash/jgnash.github.io/blob/master/img/logo_IntelliJIDEA.png" height="90" alt="IntelliJIDEA Logo" /></a></span>

### Building jGnash:

**Gradle** is used as the primary build system for jGnash. The Gradle Wrapper is included (`gradlew` shell and .bat files) so that you do not need to install Gradle. The Wrapper will automatically download the necessary dependencies.

<table>
<colgroup>
<col style="width: 50%" />
<col style="width: 50%" />
</colgroup>
<tbody>
<tr>
<td class="icon"><div class="title">
Note
</div></td>
<td class="content">Depending on your OS (almost always Windows and OSX) the JCE Unlimited Strength Jurisdiction Policy Files for Java are needed for the unit tests to complete correctly. If you do not want to install these files or are restricted by your locale, modify the test build or disable tests. jGnash uses encryption for client / server communication and unit tests are performed to prevent regressions.</td>
</tr>
</tbody>
</table>

To build jGnash you’ll need the following software installed and correctly configured on your system:

OpenJDK 21 is required for current development builds. Gradle selects the Java
21 compiler and test runtime through its toolchain configuration; see the
[build requirements](docs/building.md) for discovery and troubleshooting.

The full Gradle `check` gate also requires Rust and Cargo on `PATH` for the
packaging regression test. The test builds a small dependency-free fixture
with locked Cargo and does not download any Rust crates.

To create the per-platform distribution ZIPs, start at the main directory and run the Gradle packaging task:

**Building on Windows:**

``` CodeRay
gradlew clean :jgnash-fx:distPlatformZips
```

**Building on UN\*X or Mac OS X:**

``` CodeRay
./gradlew clean :jgnash-fx:distPlatformZips
```

On Windows this produces `jgnash-<version>-linux-x64-bin.zip`, `jgnash-<version>-windows-x64-bin.zip`, and `jgnash-<version>-macos-aarch64-bin.zip` at the repository root using a freshly built Rust launcher. The Windows build targets x64 explicitly and fails if Cargo does not produce the launcher. On Linux or macOS it produces the Linux and macOS ZIPs. To include the Windows ZIP on a non-Windows host, supply a freshly built launcher with `-Pjgnash.windowsLauncher=<path to jGnash.exe>`. Each ZIP contains only its target platform's JavaFX libraries and starts offline. Use `./gradlew :jgnash-fx:verifyPlatformDistribution` to verify the host archive starts offline, including the first-run application smoke, and see [the build guide](docs/building.md) for native application image tasks.

Last updated 2026-12-31
