#!/usr/bin/env bash
# Build Android arm64-v8a Rust JNI library (libsnxandroid.so) and Debug APK for Pixel 11 Pro XL.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_DIR="$ROOT/android"
RUST_DIR="$ANDROID_DIR/rust"
JNI_OUT="$ANDROID_DIR/app/src/main/jniLibs"
TARGET_DIR="$ROOT/build/android-rust-target"

# Locate JDK 17
if [[ -z "${JAVA_HOME:-}" ]]; then
  for candidate in \
    "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" \
    "/usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"; do
    if [[ -d "$candidate" ]]; then
      export JAVA_HOME="$candidate"
      break
    fi
  done
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi

# Locate Android SDK
if [[ -z "${ANDROID_SDK_ROOT:-}" || ! -d "${ANDROID_SDK_ROOT:-}" ]]; then
  for candidate in \
    "${ANDROID_HOME:-}" \
    "/opt/homebrew/share/android-commandlinetools" \
    "$HOME/Library/Android/sdk"; do
    if [[ -n "$candidate" && -d "$candidate/platforms" ]]; then
      export ANDROID_SDK_ROOT="$candidate"
      export ANDROID_HOME="$candidate"
      break
    fi
  done
fi
: "${ANDROID_SDK_ROOT:?Android SDK not found. Set ANDROID_SDK_ROOT or install android-commandlinetools.}"
export ANDROID_HOME="$ANDROID_SDK_ROOT"

# Locate Android NDK
if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME:-}" ]]; then
  latest_ndk="$(ls -1d "$ANDROID_SDK_ROOT/ndk"/* 2>/dev/null | sort -V | tail -n 1 || true)"
  if [[ -n "$latest_ndk" ]]; then
    export ANDROID_NDK_HOME="$latest_ndk"
  fi
fi
: "${ANDROID_NDK_HOME:?Android NDK not found under $ANDROID_SDK_ROOT/ndk}"

MODE="${1:-all}"

build_rust() {
  echo "Building libsnxandroid.so (arm64-v8a, release)…"
  mkdir -p "$TARGET_DIR" "$JNI_OUT"
  export CARGO_TARGET_DIR="$TARGET_DIR"
  (
    cd "$RUST_DIR"
    cargo ndk -t arm64-v8a -p 33 -o "$JNI_OUT" build --release
  )
  ls -lh "$JNI_OUT/arm64-v8a/libsnxandroid.so"
}

run_gradle() {
  printf "sdk.dir=%s\n" "$ANDROID_SDK_ROOT" > "$ANDROID_DIR/local.properties"
  (
    cd "$ANDROID_DIR"
    ./gradlew "$@"
  )
}

case "$MODE" in
  rust)
    build_rust
    ;;
  test)
    run_gradle testDebugUnitTest
    ;;
  apk)
    build_rust
    run_gradle assembleRelease
    mkdir -p "$ROOT/build"
    cp "$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk" "$ROOT/build/CheckpointVPN-arm64.apk"
    echo "APK ready: $ROOT/build/CheckpointVPN-arm64.apk"
    ;;
  install)
    build_rust
    run_gradle assembleRelease
    APK="$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk"
    echo "Installing $APK via adb…"
    adb install -r "$APK"
    ;;
  all)
    build_rust
    run_gradle testDebugUnitTest assembleRelease
    mkdir -p "$ROOT/build"
    cp "$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk" "$ROOT/build/CheckpointVPN-arm64.apk"
    echo "APK ready: $ROOT/build/CheckpointVPN-arm64.apk"
    ;;
  *)
    echo "Usage: $0 [rust|test|apk|install|all]" >&2
    exit 1
    ;;
esac
