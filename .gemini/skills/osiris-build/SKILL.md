---
name: osiris-build
description: Builds, installs, and debugs the Orion/osiris-browser Android app on this phone (Alpine/proot) or a PC. Use when compiling Rust JNI, running Gradle, installing an APK, checking crash/logcat output, or when a build fails. Don't use for app feature design or UI work (use kit-ui), and don't use the generic Android/Flutter/Firebase build flow — Orion has Views-only, no Compose, and phone-specific build gotchas encoded here.
---

# Orion build (osiris-browser)

Orion is a lightweight Android browser: Kotlin plain Android Views (no AppCompat/Compose),
System WebView + adblock-rust via JNI. minSdk 26, targetSdk 35, ~2.7 MB arm64.
Canonical detail lives in repo `AGENTS.md` — read its "Build" and "Installing & debugging"
sections before changing build scripts. This skill is the operational checklist.

## Decision tree: which build?

1. **Only Kotlin/JS/assets changed?** `./build.sh --skip-rust` (add `debug` for a debug build).
2. **Rust (`rust/adblock-jni/`) changed?** Full `./build.sh` — it compiles arm64/armv7/x86_64
   then `assembleRelease` (R8, signed with the debug key).
3. **On a PC instead?** `./build-rust.sh` finds the NDK under `~/Android/Sdk/ndk`
   (or `ANDROID_NDK_HOME`), then `gradle assembleDebug` → `app.ember.browser.dev`.
4. Never assume x86 tooling works: Maven's aapt2 is x86-only, and the NDK clang is
   x86_64-only and cannot exec on arm64.

## On-phone rules (hard-won, do not rediscover)

- Gradle and cargo run **inside Alpine** (`linux`), with `. ~/android-env.sh`
  (Java needs the LD_PRELOAD shim).
- `gradle.properties` must keep `android.aapt2FromMavenOverride`; on the phone also pass
  `-Pandroid.aapt2FromMavenOverride=$HOME/android-sdk/build-tools/35.0.0/aapt2`
  (`build.sh` adds it; it is deliberately not committed so the repo builds elsewhere).
- **Rust arm64 on phone:** use Alpine clang via `~/clang-resource/android-clang.sh`
  (`--target=aarch64-linux-android26 --sysroot=<NDK sysroot> -L<NDK lib/clang/21/lib/linux/aarch64> -resource-dir=$HOME/clang-resource`; needs `apk add build-base bash lld`). The NDK clang itself is x86_64-only and cannot exec on arm64.
- **Gradle on phone:** use `~/dl-aapt2/run-alpine.sh` (custom proot binding `/system`/`/apex`, wd set to this repo) instead of `./build.sh` when aapt2 fails — Termux aapt2 needs `/system/bin/linker64`, which plain `linux` doesn't bind.
- **Release signing:** releases are signed with the debug keystore that lives on the phone (`~/.android/debug.keystore` inside Saturn's Alpine). A release built elsewhere must use that same keystore or it cannot update existing installs. PC debug builds use `app.ember.browser.dev` so they sit beside the real app.
- **Serialization:** bump `ENGINE_FORMAT` in `Adblock.kt` if the Rust engine serialization changes, or old `engine-v1.dat` caches break.

## Install & debug on the phone (Shizuku / rish)

- Silent install (no popup): `cat app/build/outputs/apk/release/app-arm64-v8a-release.apk | rish -c 'cat > /data/local/tmp/o.apk && pm install -r /data/local/tmp/o.apk; rm /data/local/tmp/o.apk'`
- Screenshot: `rish -c 'screencap -p /sdcard/Download/s.png'` then copy it out (piping screencap/base64 through rish corrupts binary).
- Screen recording for animation checks: `rish -c 'screenrecord --time-limit 7 /data/local/tmp/t.mp4'` (fails with UNASSIGNED_LAYER_STACK if the screen is off); copy via `/sdcard/Download`, then ffmpeg crop + mpdecimate frames.
- Crash logs: `rish -c 'logcat -d -b crash'`; app logs: `rish -c 'logcat -d --pid=$(pidof app.ember.browser)'`
- `rish` = Shizuku shell wrapper (`$PREFIX/bin/rish`, files in `~/.rish`); Shizuku must be running.
- Dev shortcut: arm64 JNI libs only (`cargo build --release --target aarch64-linux-android` in Alpine + copy), then `./build.sh --skip-rust debug`.

## Releases & in-app updates

- `Updater.kt` checks `api.github.com/repos/gouravraghuwanshi/osiris-browser/releases/latest`; the tag (`vX.Y.Z`) must be newer than versionName. It picks the asset whose name contains the CPU ABI (`orion-arm64-v8a.apk`), else `orion-universal.apk` — keep those asset names.
- Release = bump versionCode + versionName, build, `gh release create vX.Y.Z` with the three renamed APKs. Phones notice within ~12 h (JobScheduler id 4201) and on app start (every 6 h).
- Test the background check now: `rish -c 'cmd jobscheduler run -f app.ember.browser 4201'` (Orion must have been opened once since install).

## Verification before you say "done"

1. Build succeeded with the right command for what changed (see decision tree).
2. APK installed on device and the app launches; no crash in `logcat -b crash`.
3. For Rust changes: `cargo test --release` in `rust/adblock-jni/` passes.
4. You did not commit machine-specific paths, keystores, or the phone-only `-Pandroid.aapt2FromMavenOverride` flag into `gradle.properties`.
