#!/usr/bin/env bash
set -euo pipefail

revision=1ccad611c9c5156e3cdefcb3e2a569a01672fe47
repository=https://github.com/Crest-IDE/Crest-Chroot.git
if [[ $# != 2 || "$2" != /* ]]; then
    echo "Usage: $0 <Crest-Chroot checkout> <absolute output directory>" >&2
    exit 2
fi
source_dir=$1
output=$2
test "$(git -C "$source_dir" rev-parse HEAD)" = "$revision"
git -C "$source_dir" diff --quiet HEAD --
make -C "$source_dir" CC="${CC:-aarch64-linux-gnu-gcc}" BUILD="$output/obj"
launcher="$output/jniLibs/arm64-v8a/libcrest_chroot.so"
install -D -m 0755 "$output/obj/chroot-ng" "$launcher"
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
