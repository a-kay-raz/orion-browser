#!/bin/sh
# Full build on the phone: Rust adblock library (all ABIs) + release APKs.
# Usage (from Saturn's shell):  ./build.sh [--skip-rust] [debug]
set -e
cd "$(dirname "$0")"
DIR=$PWD
TASK=assembleRelease
SKIP=0
for a in "$@"; do case $a in --skip-rust) SKIP=1;; debug) TASK=assembleDebug;; esac; done
[ $SKIP = 1 ] || linux sh "$DIR/build-rust.sh"
# On an arm64 phone, aapt2 from Maven (x86 only) can't run: use the local aarch64 build.
AAPT2="$HOME/android-sdk/build-tools/35.0.0/aapt2"
EXTRA=""; [ -x "$AAPT2" ] && EXTRA="-Pandroid.aapt2FromMavenOverride=$AAPT2"
linux sh -c "set -e; . \$HOME/android-env.sh; cd '$DIR'; rcf=\$(mktemp); trap 'rm -f \"\$rcf\"' EXIT; { gradle --no-daemon -q $EXTRA $TASK 2>&1; echo \$? > \"\$rcf\"; } | { grep -vi deprecat || true; }; exit \$(cat \"\$rcf\")"
ls -la "$DIR"/app/build/outputs/apk/*/
