#!/bin/sh
# Builds the adblock JNI library for all ABIs and copies it into app/src/main/jniLibs.
# On the phone: run inside Alpine (`linux sh build-rust.sh`), linkers come from its cargo config.
# On a PC: set ANDROID_NDK_HOME (or have it under ~/Android/Sdk/ndk) and the NDK clang is used.
set -e
[ -f "$HOME/.cargo/env" ] && . "$HOME/.cargo/env"
cd "$(dirname "$0")"
ROOT=$PWD

NDK=${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Android/Sdk/ndk/* 2>/dev/null | sort -V | tail -1)}
if [ -n "$NDK" ] && [ -d "$NDK/toolchains/llvm/prebuilt" ]; then
  BIN=$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin | head -1)
  export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$BIN/aarch64-linux-android26-clang"
  export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$BIN/armv7a-linux-androideabi26-clang"
  export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$BIN/x86_64-linux-android26-clang"
  export AR="$BIN/llvm-ar"
fi

cd rust/adblock-jni
for pair in aarch64-linux-android:arm64-v8a armv7-linux-androideabi:armeabi-v7a x86_64-linux-android:x86_64; do
  t=${pair%%:*}; abi=${pair##*:}
  cargo build --release --target "$t"
  mkdir -p "$ROOT/app/src/main/jniLibs/$abi"
  cp "target/$t/release/libember_adblock.so" "$ROOT/app/src/main/jniLibs/$abi/"
done
ls -la "$ROOT"/app/src/main/jniLibs/*/
