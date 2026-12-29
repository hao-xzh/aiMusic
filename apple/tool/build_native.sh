#!/usr/bin/env bash
set -euo pipefail

apple_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
build_root="$apple_root/build/pipo_native"
export CARGO_TARGET_DIR="$build_root/cargo"
# macOS 27 dyld rejects misaligned LINKEDIT data from stripped proc macros.
export CARGO_PROFILE_RELEASE_STRIP=none
export IPHONEOS_DEPLOYMENT_TARGET="${IPHONEOS_DEPLOYMENT_TARGET:-15.0}"
export MACOSX_DEPLOYMENT_TARGET="${MACOSX_DEPLOYMENT_TARGET:-13.0}"

build_slice() {
  local sdk="$1" target="$2" sdk_path clang
  sdk_path="$(xcrun --sdk "$sdk" --show-sdk-path)"
  clang="$(xcrun --sdk "$sdk" --find clang)"

  local bindgen_target=""
  case "$sdk" in
    iphonesimulator) bindgen_target="--target=arm64-apple-ios${IPHONEOS_DEPLOYMENT_TARGET}-simulator" ;;
    iphoneos) bindgen_target="--target=arm64-apple-ios${IPHONEOS_DEPLOYMENT_TARGET}" ;;
  esac
  SDKROOT="$sdk_path" \
    LIBCLANG_PATH="${LIBCLANG_PATH:-$(dirname -- "$clang")/../lib}" \
    BINDGEN_EXTRA_CLANG_ARGS="$bindgen_target -isysroot \"$sdk_path\"${BINDGEN_EXTRA_CLANG_ARGS:+ $BINDGEN_EXTRA_CLANG_ARGS}" \
    cargo build --locked --release --target "$target" \
      --manifest-path "$apple_root/native/Cargo.toml"
}

install_slice() {
  local sdk="$1" target="$2"
  build_slice "$sdk" "$target"
  mkdir -p -- "$build_root/$sdk"
  cp -- "$CARGO_TARGET_DIR/$target/release/libpipo_apple_bridge.a" "$build_root/$sdk/"
}

case "${1:-all}" in
  macos)
    install_slice macosx aarch64-apple-darwin
    ;;
  macos-universal)
    build_slice macosx aarch64-apple-darwin
    build_slice macosx x86_64-apple-darwin
    mkdir -p -- "$build_root/macosx"
    xcrun lipo -create \
      "$CARGO_TARGET_DIR/aarch64-apple-darwin/release/libpipo_apple_bridge.a" \
      "$CARGO_TARGET_DIR/x86_64-apple-darwin/release/libpipo_apple_bridge.a" \
      -output "$build_root/macosx/libpipo_apple_bridge.a"
    ;;
  ios-sim)
    install_slice iphonesimulator aarch64-apple-ios-sim
    ;;
  ios)
    install_slice iphoneos aarch64-apple-ios
    ;;
  all)
    install_slice macosx aarch64-apple-darwin
    install_slice iphonesimulator aarch64-apple-ios-sim
    install_slice iphoneos aarch64-apple-ios
    ;;
  *)
    echo "Usage: $0 [macos|macos-universal|ios-sim|ios|all]" >&2
    exit 2
    ;;
esac
