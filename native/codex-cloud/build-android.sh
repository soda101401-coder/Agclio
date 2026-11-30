#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Linux x86_64 Android NDK}"
if [[ $# != 1 || $1 != /* ]]; then
    echo "Usage: $0 /absolute/path/to/jniLibs" >&2
    exit 2
fi
test -f Cargo.lock || { echo "Generate and review Cargo.lock before building" >&2; exit 2; }
target=aarch64-linux-android
ndk_bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ndk_bin/aarch64-linux-android28-clang"
# Bundled SQLite and other C/C++ dependencies must use the same target and API
# as the Rust linker, not host tools or a compiler discovered on PATH.
export CC_aarch64_linux_android="$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
export CXX_aarch64_linux_android="$ndk_bin/aarch64-linux-android28-clang++"
export AR_aarch64_linux_android="$ndk_bin/llvm-ar"
export RANLIB_aarch64_linux_android="$ndk_bin/llvm-ranlib"
for tool in "$CC_aarch64_linux_android" "$CXX_aarch64_linux_android" "$AR_aarch64_linux_android" "$RANLIB_aarch64_linux_android"; do
    test -x "$tool" || { echo "Missing Android NDK tool: $tool" >&2; exit 2; }
done
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
cargo build --locked --release --target "$target" --target-dir target
binary="target/$target/release/agclio-codex-cloud"
python3 ../runtime-core/verify_elf.py "$binary"
output="$1/arm64-v8a/libagclio_codex_cloud.so"
install -D -m 0755 "$binary" "$output"
sha256sum "$output"
