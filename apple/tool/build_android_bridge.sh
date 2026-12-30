#!/usr/bin/env bash
set -euo pipefail

# Use the same FFI entry points and shared music services as the Apple targets.
# Override only this build's crate type, leaving the Xcode archives untouched.
root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:?Set ANDROID_HOME}/ndk/29.0.14206865}"
export CARGO_TARGET_DIR="$root/build/pipo_android/cargo"
export CARGO_PROFILE_RELEASE_STRIP=none
# Keep full optimization and unwinding for the audio pipeline. Let LLVM drop
# dead cross-crate code and lld pack relocations (supported since API 23).
export CARGO_PROFILE_RELEASE_LTO=fat
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384,--pack-dyn-relocs=android,--icf=safe"
if [[ -z "${LIBCLANG_PATH:-}" && -f /opt/homebrew/opt/llvm/lib/libclang.dylib ]]; then
  export LIBCLANG_PATH=/opt/homebrew/opt/llvm/lib
fi
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo "Build the Android bridge on macOS or Linux" >&2; exit 1 ;;
esac
llvm="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$host"
out="$root/build/pipo_android/jniLibs/arm64-v8a"
cd "$root/native"
cargo ndk --target arm64-v8a --platform 26 \
  rustc --locked --release --lib --crate-type cdylib
mkdir -p "$out"
"$llvm/bin/llvm-strip" --strip-unneeded -o "$out/libpipo_apple_bridge.so" \
  "$CARGO_TARGET_DIR/aarch64-linux-android/release/libpipo_apple_bridge.so"
"$llvm/bin/llvm-strip" --strip-unneeded -o "$out/libc++_shared.so" \
  "$llvm/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so"
