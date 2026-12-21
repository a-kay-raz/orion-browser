---
name: osiris-build
description: Builds, installs, tests, and debugs the OSIRIS (osiris-browser) Android app on PC/CI or on-phone (Alpine/proot). Use when compiling Rust JNI, running Gradle, configuring release signing, installing an APK, checking crash/logcat output, or troubleshooting build failures. Don't use for app UI design (use kit-ui), WebView/adblock logic (use webview-adblock), or extension runtime work (use osiris-extensions).
---

# OSIRIS Build (`osiris-browser`)

OSIRIS is a lightweight Android browser: plain Kotlin Android Views (no AppCompat/Compose), Android System WebView + `adblock-rust` via JNI. `minSdk 26`, `targetSdk 35`, `~3 MB` arm64 release APK. Gradle `8.9` via wrapper (`./gradlew`); `build.sh` is the maintained launcher and uses the wrapper on PC/CI.

**Naming map (intentional):**
- User-facing app & repo: **OSIRIS** (`osiris-browser`)
- Android package ID: `app.ember.browser` (dev builds: `app.ember.browser.dev`, installs side-by-side)
- Release APK assets & signing keys: `orion-*` (`orion-arm64-v8a.apk`, `orionKeystore`, etc.) — keep for update compatibility

Read repo `AGENTS.md` ("Build" and "Installing & debugging") before modifying build scripts.

## Decision tree: which build?

1. **Only Kotlin / JS / assets changed?**
   - Debug: `./build.sh --skip-rust debug`
   - Release: `./build.sh --skip-rust` (requires signing config below)
2. **Rust (`rust/adblock-jni/`) changed?**
   - PC / CI: `./build-rust.sh` (locates NDK via `$ANDROID_NDK_HOME` or `~/Android/Sdk/ndk`), then `./build.sh` (release) or `./build.sh debug`.
   - `build.sh` chooses the wrapper on PC/CI and the phone-specific Alpine workflow when `android-env.sh` is present.
3. **Never assume x86 tooling runs on arm64:** Maven's `aapt2` and NDK `clang` are x86_64-only.

## Release signing (required — fails fast if missing)

Release builds fail fast when signing credentials are absent. Provide them via git-ignored `keystore.properties`, `~/.gradle/gradle.properties`, or environment variables:

- `orionKeystore` / `ORION_KEYSTORE`
- `orionStorePassword` / `ORION_STORE_PASSWORD`
- `orionKeyAlias` / `ORION_KEY_ALIAS`
- `orionKeyPassword` / `ORION_KEY_PASSWORD`

Existing installs require the same signing certificate to update in place. Never commit keystores or `keystore.properties`.

## Optional: on-phone Alpine / Termux workflow (maintainer device only)

Skip this section on PC or CI. On the maintainer's arm64 phone (Alpine proot + Shizuku):
- Run Gradle and `cargo` inside Alpine (`linux`) after sourcing `~/android-env.sh` (Java `LD_PRELOAD` shim).
- `gradle.properties` keeps `android.aapt2FromMavenOverride`; on-phone builds pass `-Pandroid.aapt2FromMavenOverride=$HOME/android-sdk/build-tools/35.0.0/aapt2` via `build.sh` (never commit phone paths into `gradle.properties`).
- **Rust arm64 on phone:** use Alpine clang via `~/clang-resource/android-clang.sh` (`--target=aarch64-linux-android26`, NDK sysroot + `-resource-dir=$HOME/clang-resource`; requires `apk add build-base bash lld`).
- **Gradle aapt2 fallback on phone:** use `~/dl-aapt2/run-alpine.sh` (proot binding `/system` and `/apex` so Termux `aapt2` finds `/system/bin/linker64`).
- **Dev shortcut:** build arm64 JNI only (`cargo build --release --target aarch64-linux-android` + copy to `app/src/main/jniLibs/arm64-v8a/`), then `./build.sh --skip-rust debug`.

## Install & debug (`adb` on PC, `rish`/Shizuku on phone)

- **Install:**
  - PC: `adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`
  - Phone (`rish`): `cat app/build/outputs/apk/release/app-arm64-v8a-release.apk | rish -c 'cat > /data/local/tmp/o.apk && pm install -r /data/local/tmp/o.apk; rm /data/local/tmp/o.apk'`
- **Screenshot:**
  - PC: `adb exec-out screencap -p > /tmp/s.png`
  - Phone: `rish -c 'screencap -p /sdcard/Download/s.png'` then copy out (piping binary/base64 through `rish` corrupts output).
- **Screen recording (motion checks):** `screenrecord --time-limit 7 /data/local/tmp/t.mp4` via `adb shell` or `rish` (screen must be on or it fails with `UNASSIGNED_LAYER_STACK`).
- **Logs:** `logcat -d -b crash` for crashes; `logcat -d --pid=$(pidof app.ember.browser)` (or `app.ember.browser.dev`) for app logs.

## Releases & in-app updates

- `Updater.kt` checks `api.github.com/repos/gouravraghuwanshi/osiris-browser/releases/latest` (HTTPS, optional SHA-256 digest, and signing-certificate verification). Tag (`vX.Y.Z`) must be newer than `versionName`.
- Keep the updater's existing ABI assets (`orion-arm64-v8a.apk`, `orion-armeabi-v7a.apk`, and `orion-universal.apk` where published); verify `Updater.kt` before changing asset names.
- Release steps: update `ui/Changelog.kt` ("What's new" sheet), bump `versionCode` + `versionName`, build signed release APKs, and publish with `gh release create vX.Y.Z`.
- Background update check runs via JobScheduler id `4201` (~12 h, and every 6 h on app start). Trigger manually: `cmd jobscheduler run -f app.ember.browser 4201`.
- **Serialization:** bump `ENGINE_FORMAT` in `Adblock.kt` whenever `adblock-rust` engine serialization changes so stale `engine-v1.dat` caches rebuild cleanly.

## Verification before saying "done"

1. Right build command succeeded (`./build.sh` or `./build.sh --skip-rust`).
2. Kotlin changes: `./gradlew testDebugUnitTest` passes.
3. Rust changes: `cargo test --release` in `rust/adblock-jni/` passes.
4. Installed on device (`adb` or `rish`), app launches cleanly, and `logcat -d -b crash` is empty.
5. No machine-specific paths, `keystore.properties`, keystores, or phone-only `aapt2` flags were committed.
