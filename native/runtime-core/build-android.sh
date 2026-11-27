#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Linux x86_64 Android NDK}"
if [[ $# != 1 || $1 != /* ]]; then
    echo "Usage: $0 /absolute/path/to/jniLibs" >&2
    exit 2
fi
output="$1/arm64-v8a"
target=aarch64-linux-android
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android28-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
cargo build --locked --release --target "$target" --target-dir target
binary="target/$target/release/agclio-runtime-core"
python3 verify_elf.py "$binary"
install -D -m 0755 "$binary" "$output/libagclio_runtime_core.so"
sha256sum "$output/libagclio_runtime_core.so"
