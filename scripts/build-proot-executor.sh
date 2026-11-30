#!/usr/bin/env bash
set -euo pipefail

# Explicit source builds use a separate output root and never fall back to deb.
if [[ ${1:-} == --source ]]; then
    shift
    exec python3 "$(dirname "$0")/build-proot-source.py" "$@"
fi

if [[ $# != 1 || "$1" != /* ]]; then
    echo "Usage: $0 <absolute output directory>" >&2
    exit 2
fi
output=$1
package_url=https://packages-cf.termux.dev/apt/termux-main
mkdir -p "$output/downloads" "$output/jniLibs/arm64-v8a" "$output/assets/proot"
manifest="$output/assets/proot/packages.tsv"
cat > "$manifest" <<'MANIFEST'
10a394b585c2fc2b2c8502544f4e5f1be581dc8bfff79e8ba62f16207423e030 pool/main/p/proot/proot_5.1.107.102_aarch64.deb
556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7 pool/main/libt/libtalloc/libtalloc_2.5.0_aarch64.deb
0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6 pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb
MANIFEST
while read -r digest path; do
    archive="$output/downloads/${path##*/}"
    if [[ ! -f "$archive" ]]; then
        curl -fLsS --retry 2 --max-time 60 "$package_url/$path" -o "$archive"
    fi
    printf '%s  %s\n' "$digest" "$archive" | sha256sum -c -
    dpkg-deb -x "$archive" "$output/extracted"
done < "$manifest"

prefix="$output/extracted/data/data/com.termux/files/usr"
jni="$output/jniLibs/arm64-v8a"
install -m 0755 "$prefix/bin/proot" "$jni/libagclio_proot.so"
install -m 0755 "$prefix/libexec/proot/loader" "$jni/libagclio_proot_loader.so"
install -m 0755 "$prefix/lib/libtalloc.so.2" "$jni/libagclio_proot_talloc.so"
install -m 0755 "$prefix/lib/libandroid-shmem.so" "$jni/libagclio_proot_shmem.so"
patchelf --set-soname libagclio_proot_talloc.so "$jni/libagclio_proot_talloc.so"
patchelf --set-soname libagclio_proot_shmem.so "$jni/libagclio_proot_shmem.so"
patchelf --replace-needed libtalloc.so.2 libagclio_proot_talloc.so \
    --replace-needed libandroid-shmem.so libagclio_proot_shmem.so "$jni/libagclio_proot.so"
(
    cd "$output"
    sha256sum jniLibs/arm64-v8a/libagclio_proot*.so > assets/proot/SHA256SUMS
    sha256sum -c assets/proot/SHA256SUMS
)
