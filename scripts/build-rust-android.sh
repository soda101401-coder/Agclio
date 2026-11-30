#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ $# != 2 || $2 != /* ]]; then
    echo "Usage: $0 {core|runtime-core|local-bridge|codex-cloud} /absolute/path/to/jniLibs" >&2
    exit 2
fi
case "$1" in
    core)
        # Before the workspace migration is merged, retain the two standalone builds.
        if [[ ! -f "$root/native/Cargo.toml" ]]; then
            bash "$0" runtime-core "$2"
            exec bash "$0" local-bridge "$2"
        fi
        components=(runtime-core local-bridge); directory="$root/native" ;;
    runtime-core|local-bridge|codex-cloud)
        components=("$1"); directory="$root/native/$1" ;;
    *) echo "Unknown native component: $1" >&2; exit 2 ;;
esac
component="$1"
jni_dir="$2/arm64-v8a"
cd "$directory"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Linux x86_64 Android NDK}"
toolchain=$(sed -n 's/^channel = "\([^"]*\)"$/\1/p' "$root/rust-toolchain.toml")
test -n "$toolchain"
target=aarch64-linux-android
ndk_version=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["ndk"])' "$root/native/proot/source-lock.json")
test -f "$ANDROID_NDK_HOME/source.properties" || { echo "NDK source.properties missing" >&2; exit 2; }
actual_ndk=$(sed -nE 's/^Pkg\.Revision[[:space:]]*=[[:space:]]*([^[:space:]]+)[[:space:]]*$/\1/p' "$ANDROID_NDK_HOME/source.properties")
[[ "$actual_ndk" == "$ndk_version" ]] || { echo "NDK mismatch: expected $ndk_version, got $actual_ndk" >&2; exit 2; }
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
if [[ "$component" == codex-cloud ]]; then
    # A caller's common CARGO_TARGET_DIR must not merge the upstream build cache.
    export CARGO_TARGET_DIR="${AGCLIO_CLOUD_TARGET_DIR:-$root/native/codex-cloud/target}"
fi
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
    RUSTC_WRAPPER=$(command -v sccache) || { echo "Install sccache or disable AGCLIO_USE_SCCACHE" >&2; exit 2; }
    export RUSTC_WRAPPER
    export CARGO_INCREMENTAL=0
fi
printf '[native] %s target=%s workspace=%s\n' "$component" "$target" "$workspace"
started=$SECONDS
packages=()
for item in "${components[@]}"; do packages+=(--package "agclio-$item"); done
cargo +"$toolchain" build --locked --release --target "$target" "${packages[@]}"
printf '[native] %s Cargo completed in %ss\n' "$component" "$((SECONDS-started))"
for item in "${components[@]}"; do
    binary="$target_dir/$target/release/agclio-$item"
    output="$jni_dir/libagclio_${item//-/_}.so"
    python3 "$root/native/runtime-core/verify_elf.py" "$binary"
    # Preserve timestamps of unchanged inputs so downstream Gradle tasks stay incremental.
    if [[ ! -f "$output" || ! -x "$output" ]] || ! cmp -s "$binary" "$output"; then
        install -D -m 0755 "$binary" "$output"
    fi
    sha256sum "$output"
done
