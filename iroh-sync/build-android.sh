#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles libkotozute_iroh.so for Android arm64-v8a and copies it into
# presentation/src/main/jniLibs/arm64-v8a/. Requires rustup target aarch64-linux-android
# and an Android NDK (set ANDROID_NDK_HOME or install under $ANDROID_HOME/ndk/).

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

NDK_DIR="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK_DIR" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
  NDK_DIR="$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -n 1)"
fi
if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
  echo "error: set ANDROID_NDK_HOME (or ANDROID_HOME with an installed NDK)" >&2
  exit 1
fi

NDK_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
if [ ! -x "$NDK_BIN/aarch64-linux-android26-clang" ]; then
  echo "error: expected clang at $NDK_BIN/aarch64-linux-android26-clang" >&2
  exit 1
fi

cd "$SCRIPT_DIR"
CC_aarch64_linux_android="$NDK_BIN/aarch64-linux-android26-clang" \
AR_aarch64_linux_android="$NDK_BIN/llvm-ar" \
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android26-clang" \
  cargo build --release -p kotozute-iroh-android --target aarch64-linux-android

OUT_DIR="$REPO_ROOT/presentation/src/main/jniLibs/arm64-v8a"
mkdir -p "$OUT_DIR"
cp "$SCRIPT_DIR/target/aarch64-linux-android/release/libkotozute_iroh.so" "$OUT_DIR/libkotozute_iroh.so"
"$NDK_BIN/llvm-strip" --strip-unneeded "$OUT_DIR/libkotozute_iroh.so" || true

ls -lh "$OUT_DIR/libkotozute_iroh.so"
