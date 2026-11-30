#!/usr/bin/env bash
set -euo pipefail

# Build 16 KB page-size aligned libtermux.so from the pinned termux-app v0.118.3 JNI source.
# Replaces the 4 KB-aligned prebuilt copy bundled inside terminal-emulator:v0.118.3 AAR.

if [[ $# -ne 2 ]]; then
    echo "Usage: $0 <android-ndk-dir> <output-dir>" >&2
    exit 2
fi

ndk_dir="$1"
out_dir="$2"
repo_root="$(cd "$(dirname "$0")/.." && pwd)"
source_c="$repo_root/native/termux-jni/termux.c"
expected_sha256="af9485e2f170eb91b5c5594063190727fd5d4b7932a30e32349c6fdea0b7eee5"

actual_sha256="$(sha256sum "$source_c" | awk '{print $1}')"
if [[ "$actual_sha256" != "$expected_sha256" ]]; then
    echo "termux.c SHA-256 mismatch: expected $expected_sha256, got $actual_sha256" >&2
    exit 1
fi

toolchain_bin="$(find "$ndk_dir/toolchains/llvm/prebuilt" -maxdepth 2 -type d -name bin | head -n 1)"
if [[ -z "$toolchain_bin" || ! -x "$toolchain_bin/aarch64-linux-android24-clang" ]]; then
    echo "NDK aarch64-linux-android24-clang not found under $ndk_dir" >&2
    exit 1
fi

jni_dir="$out_dir/jniLibs/arm64-v8a"
mkdir -p "$jni_dir"
target_so="$jni_dir/libtermux.so"

"$toolchain_bin/aarch64-linux-android24-clang" \
    -shared -fPIC -O2 -Wall -Wextra \
    -Wl,-z,max-page-size=16384 \
    -Wl,-z,common-page-size=16384 \
    -Wl,-soname,libtermux.so \
    -o "$target_so" \
    "$source_c"

if [[ -x "$toolchain_bin/llvm-strip" ]]; then
    "$toolchain_bin/llvm-strip" --strip-unneeded "$target_so"
fi

python3 "$repo_root/native/runtime-core/verify_elf.py" --role shared --soname libtermux.so "$target_so"
echo "Built and verified 16 KB-aligned $target_so"
