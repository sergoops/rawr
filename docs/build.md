# Build and manual release

## Toolchain

macOS and Linux: JDK 17, Gradle wrapper 8.11.1, AGP 8.10.1, Kotlin/Compose
compiler 2.2.21, SDK 36, NDK 29.0.14206865, SDK CMake 3.31.6.
Install `uv` for Python build helpers and tools.
Use `ANDROID_HOME` or an untracked `local.properties` containing `sdk.dir`.
First builds require network access for Maven dependencies and pinned
libadrenotools sources. Termux and native Windows builds are not supported.

The app and standalone runners use the pinned SDK tools. Host Vulkan tests
additionally need Vulkan headers and a loader; GPU tests need a working Vulkan
implementation (MoltenVK on macOS). `VULKAN_INCLUDE` can select host headers.
Standalone Python tools requiring packages should run through `uv run --with`.

## Release APK

```sh
./gradlew :app:assembleRelease :app:testReleaseUnitTest :app:lintRelease
```

With no credentials, output is `app/build/outputs/apk/release/app-release-unsigned.apk`.
For private signing, create a key outside the checkout; keytool prompts for passwords:

```sh
keytool -genkeypair -keystore /private/path/rawr-release.jks -alias rawr \
  -keyalg RSA -keysize 4096 -validity 10000
```

Back up the keystore and credentials securely. Supply all four environment variables:
`RAWR_SIGNING_STORE_FILE`, `RAWR_SIGNING_STORE_PASSWORD`, `RAWR_SIGNING_KEY_ALIAS`,
and `RAWR_SIGNING_KEY_PASSWORD`. Alternatively use `rawr.signing.STORE_FILE`,
`rawr.signing.STORE_PASSWORD`, `rawr.signing.KEY_ALIAS`, and `rawr.signing.KEY_PASSWORD`
in your external Gradle user properties. Do not put credentials in command-line
arguments or repository files. Partial configuration fails explicitly.

Rebuild to produce `app-release.apk`. Verify with the SDK's `apksigner verify
--verbose --print-certs` and `uv run --no-project tools/release/release_artifact_check.py <apk>`.
The check verifies non-debuggable packaging, arm64 libraries, alignment, and
memory-mapped assets, and prints APK/DEX sizes. Preserve release mapping and
native symbol outputs with your private release records.

A private key cannot update the old debug-signed `oops.rawr.camera` installation;
export needed files and reinstall. Future updates must retain the private key
and increase `versionCode`.

## Release workflow

`.github/workflows/release.yml` builds and signs the release APK. It runs on
tags `v*` and on manual dispatch; pull requests are covered by the Debug build
workflow. The workflow installs the pinned NDK/CMake, runs
`tools/release/repository_hygiene.py`, builds `:app:assembleRelease`, names the
APK `rawr-<versionName>.apk`, verifies it with `apksigner`, and uploads it.

Release signing uses repository secrets `RELEASE_KEYSTORE_BASE64` (the
keystore, base64), `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and
optionally `RELEASE_KEY_PASSWORD` (defaults to the store password). Without
them the APK is unsigned and only uploaded as a run artifact; a tag build then
fails instead of publishing.

The workflow never injects a version: `versionName` and `versionCode` come from
the fork version block in `app/build.gradle.kts` (see [Fork versions](#fork-versions)),
so the same commit always builds the same version. A tag push must therefore
be `v<versionName>`, for example `v0.5.2-oops.1`, and a tag that does not match
the built APK fails before publishing. Tag pushes publish a GitHub Release;
manual runs only keep the artifact.

## Fork versions

The fork publishes under its own application ID (`oops.rawr.camera`), so it can
be installed next to the official app. Its version stays anchored to the
official release the branch is based on and adds a fork build index:
`versionName` is `<official>-oops.<index>` (for example `0.5.2-oops.3`), and
`versionCode` packs the same numbers as
`major * 1_000_000 + minor * 10_000 + patch * 100 + index` (`50203` for that
example), so it stays monotonic without any CI counter.

Both values live in `app/build.gradle.kts`: raise `oopsBuildIndex` for every
fork release, and when upstream ships a new version set `oopsBaseVersion` to
it and restart the index at 1. The index must stay below 100 to fit the
`versionCode` layout, and the build fails if it does not.

## Local tooling

Debug APKs use `debug-<short commit SHA>` as their version name, derived from
the checked-out Git commit in CI and local builds. Settings > About and native
photo metadata use the same version. Uncommitted edits do not change this SHA.
Release versions come from the fork version block in `app/build.gradle.kts`, with
no command-line override (see [Fork versions](#fork-versions)).

Use Gradle directly for APK builds and `adb install -r <apk>` for installation.
[Offline replay](replay.md) has one launcher: `uv run --no-project tools/replay.py`.
[Host behavior tests](../tests/README.md) build together with CMake/CTest.

Generated review images, logs, environments, and captures belong under `tmp/`.
Native build trees are ignored. Gradle copies the canonical film asset from
`native/spektrafilm/assets` into generated APK assets. Committed binary fixtures are intentional test
inputs; generated source tables and film assets are required build inputs.

## Debug signing

Without configuration, a debug build is signed with the machine's own generated debug key. That key differs
per machine, and a CI runner is fresh every run, so an APK from another machine (or another CI run) cannot
update an installed debug build; Android asks for an uninstall first. To share one key, create it outside
the checkout and give Gradle all four values (partial configuration fails):

```sh
keytool -genkeypair -keystore /private/path/rawr-debug.jks -alias rawrdebug \
  -keyalg RSA -keysize 2048 -validity 36500
```

`RAWR_DEBUG_SIGNING_STORE_FILE`, `RAWR_DEBUG_SIGNING_STORE_PASSWORD`, `RAWR_DEBUG_SIGNING_KEY_ALIAS` and
`RAWR_DEBUG_SIGNING_KEY_PASSWORD`, or `rawr.debugSigning.*` Gradle properties, or the same names in the
git-ignored `signing/debug.properties`. The Debug build workflow reads the key from the repository secrets
`DEBUG_KEYSTORE_BASE64` (the keystore, base64) and `DEBUG_KEYSTORE_PASSWORD` (store and key password, alias
`rawrdebug`); builds without them (forks' pull requests) use the runner's own key. Only the
`oops.rawr.camera.debug` package and the benchmark build use this key; release signing is above.
