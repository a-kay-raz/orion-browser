#!/bin/sh
# Full build: Rust adblock library (all ABIs) + APKs.
# Usage: ./build.sh [--skip-rust] [debug]
#  - On the phone (Saturn's Alpine, `linux` helper + android-env.sh present): unchanged behaviour.
#  - On a PC: uses ./gradlew and build-rust.sh's NDK detection (ANDROID_NDK_HOME or ~/Android/Sdk/ndk).
set -e
cd "$(dirname "$0")"
DIR=$PWD
TASK=assembleRelease
SKIP=0
for a in "$@"; do case $a in --skip-rust) SKIP=1;; debug) TASK=assembleDebug;; esac; done

if command -v linux >/dev/null 2>&1 && [ -f "$HOME/android-env.sh" ]; then
  # On an arm64 phone inside Alpine: Rust + Gradle must run in the `linux` helper.
  [ $SKIP = 1 ] || linux sh "$DIR/build-rust.sh"
  # On an arm64 phone, aapt2 from Maven (x86 only) can't run: use the local aarch64 build.
  AAPT2="$HOME/android-sdk/build-tools/35.0.0/aapt2"
  EXTRA=""; [ -x "$AAPT2" ] && EXTRA="-Pandroid.aapt2FromMavenOverride=$AAPT2"
  linux sh -c "set -e; . \$HOME/android-env.sh; cd '$DIR'; rcf=\$(mktemp); trap 'rm -f \"\$rcf\"' EXIT; { gradle --no-daemon -q $EXTRA $TASK 2>&1; echo \$? > \"\$rcf\"; } | { grep -vi deprecat || true; }; exit \$(cat \"\$rcf\")"
else
  [ $SKIP = 1 ] || sh "$DIR/build-rust.sh"
  if [ -x "$DIR/gradlew" ]; then GRADLE="$DIR/gradlew"; else GRADLE=gradle; fi
  "$GRADLE" --no-daemon "$TASK"
fi
ls -la "$DIR"/app/build/outputs/apk/*/
