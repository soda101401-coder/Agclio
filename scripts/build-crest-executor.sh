#!/usr/bin/env bash
set -euo pipefail

revision=1ccad611c9c5156e3cdefcb3e2a569a01672fe47
repository=https://github.com/Crest-IDE/Crest-Chroot.git
verify_bundle() {
    local output=$1
    (
        cd "$output"
        test "$(cat source.txt)" = "$(printf '%s\n' "$repository" "$revision")"
        # Verify exactly the required files, not just any paths listed by a cache.
        sha256sum jniLibs/arm64-v8a/libcrest_chroot.so LICENSE NOTICE source.txt | cmp - SHA256SUMS
        for name in LICENSE NOTICE source.txt; do
            cmp "$name" "assets/crest/$name"
        done
    )
    python3 "$(dirname "$0")/../native/runtime-core/verify_elf.py" "$output/jniLibs/arm64-v8a/libcrest_chroot.so" --role loader
}
if [[ $# == 2 && "$1" == --verify ]]; then
    [[ "$2" == /* ]] || exit 2
    verify_bundle "$2"
    exit
fi
if [[ $# != 2 || "$2" != /* ]]; then
    echo "Usage: $0 <Crest-Chroot checkout> <absolute output directory>" >&2
    exit 2
fi
source_dir=$1
output=$2
test "$(git -C "$source_dir" rev-parse HEAD)" = "$revision"
git -C "$source_dir" diff --quiet HEAD --
compiler=${CC:-aarch64-linux-gnu-gcc}
mkdir -p "$output"
identity=$(
    {
        printf '%s\n' "$revision"
        "$compiler" --version
        "$compiler" -dumpmachine
        sha256sum "$0"
    } | sha256sum | cut -d ' ' -f 1
)
if [[ ! -f "$output/.compiler-identity" || "$(cat "$output/.compiler-identity")" != "$identity" ]]; then
    rm -rf -- "$output/obj"
fi
make -C "$source_dir" CC="$compiler" BUILD="$output/obj" -j "${AGCLIO_NATIVE_JOBS:-2}"
printf '%s\n' "$identity" > "$output/.compiler-identity"
launcher="$output/jniLibs/arm64-v8a/libcrest_chroot.so"
if [[ ! -f "$launcher" ]] || ! cmp -s "$output/obj/chroot-ng" "$launcher"; then
    install -D -m 0755 "$output/obj/chroot-ng" "$launcher"
fi
# Reuse the existing freestanding ELF role and 16KB load-geometry contract.
python3 "$(dirname "$0")/../native/runtime-core/verify_elf.py" "$launcher" --role loader
install -m 0644 "$source_dir/LICENSE" "$output/LICENSE"
install -m 0644 "$source_dir/NOTICE" "$output/NOTICE"
install -D -m 0644 "$source_dir/LICENSE" "$output/assets/crest/LICENSE"
install -D -m 0644 "$source_dir/NOTICE" "$output/assets/crest/NOTICE"
printf '%s\n' "$repository" "$revision" > "$output/source.txt"
install -m 0644 "$output/source.txt" "$output/assets/crest/source.txt"
(
    cd "$output"
    sha256sum jniLibs/arm64-v8a/libcrest_chroot.so LICENSE NOTICE source.txt > SHA256SUMS
    sha256sum -c SHA256SUMS
)
verify_bundle "$output"
