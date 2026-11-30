#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ $# != 2 || $2 != /* ]]; then
    echo "Usage: $0 {runtime-core|local-bridge|codex-cloud} /absolute/path/to/jniLibs" >&2
    exit 2
fi
case "$1" in
    runtime-core) library=libagclio_runtime_core.so ;;
    local-bridge) library=libagclio_local_bridge.so ;;
    codex-cloud) library=libagclio_codex_cloud.so ;;
    *) echo "Unknown native component: $1" >&2; exit 2 ;;
esac
component="$1"
output="$2/arm64-v8a/$library"
cd "$root/native/$component"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Linux x86_64 Android NDK}"
test -f Cargo.lock || { echo "Generate and review $component/Cargo.lock before building" >&2; exit 2; }
toolchain=$(sed -n 's/^channel = "\([^"]*\)"$/\1/p' "$root/rust-toolchain.toml")
test -n "$toolchain"
target=aarch64-linux-android
ndk_bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ndk_bin/aarch64-linux-android28-clang"
export CC_aarch64_linux_android="$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
export CXX_aarch64_linux_android="$ndk_bin/aarch64-linux-android28-clang++"
export AR_aarch64_linux_android="$ndk_bin/llvm-ar"
export RANLIB_aarch64_linux_android="$ndk_bin/llvm-ranlib"
for tool in "$CC_aarch64_linux_android" "$CXX_aarch64_linux_android" "$AR_aarch64_linux_android" "$RANLIB_aarch64_linux_android"; do
    test -x "$tool" || { echo "Missing Android NDK tool: $tool" >&2; exit 2; }
done
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
# Keep the heavy upstream Cloud dependency graph isolated from the self-owned core.
# An explicit target directory remains compatible with existing local tooling.
cargo +"$toolchain" build --locked --release --target "$target" --target-dir target
binary="target/$target/release/agclio-$component"
python3 "$root/native/runtime-core/verify_elf.py" "$binary"
install -D -m 0755 "$binary" "$output"
sha256sum "$output"
