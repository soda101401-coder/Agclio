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
# Cargo owns the workspace target directory; do not force a per-member target.
# Discover the actual lock and output paths (including CARGO_TARGET_DIR overrides).
metadata=$(cargo +"$toolchain" metadata --locked --no-deps --format-version 1)
workspace=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["workspace_root"])' <<< "$metadata")
target_dir=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["target_directory"])' <<< "$metadata")
test -f "$workspace/Cargo.lock" || { echo "Missing reviewed lock: $workspace/Cargo.lock" >&2; exit 2; }
if [[ "$component" == codex-cloud && "$workspace" != "$root/native/codex-cloud" ]]; then
    echo "Codex Cloud must retain its independent workspace" >&2
    exit 2
fi
# Keep existing caller settings; bound parallelism explicitly on constrained hosts.
if [[ -n "${AGCLIO_NATIVE_JOBS:-}" ]]; then
    [[ "$AGCLIO_NATIVE_JOBS" =~ ^[1-9][0-9]*$ ]] || { echo "Invalid AGCLIO_NATIVE_JOBS" >&2; exit 2; }
    export CARGO_BUILD_JOBS="$AGCLIO_NATIVE_JOBS"
fi
# Optional, never download a compiler cache as part of an APK build.
if [[ "${AGCLIO_USE_SCCACHE:-0}" == 1 && -z "${RUSTC_WRAPPER:-}" ]]; then
    export RUSTC_WRAPPER="$(command -v sccache)" || exit 2
    test -n "$RUSTC_WRAPPER" || { echo "Install sccache or disable AGCLIO_USE_SCCACHE" >&2; exit 2; }
    export CARGO_INCREMENTAL=0
fi
printf '[native] %s target=%s workspace=%s\n' "$component" "$target" "$workspace"
started=$SECONDS
cargo +"$toolchain" build --locked --release --target "$target" --package "agclio-$component"
printf '[native] %s Cargo completed in %ss\n' "$component" "$((SECONDS-started))"
binary="$target_dir/$target/release/agclio-$component"
python3 "$root/native/runtime-core/verify_elf.py" "$binary"
# Preserve timestamps of unchanged inputs so downstream Gradle tasks stay incremental.
if [[ ! -f "$output" ]] || ! cmp -s "$binary" "$output"; then
    install -D -m 0755 "$binary" "$output"
fi
sha256sum "$output"
