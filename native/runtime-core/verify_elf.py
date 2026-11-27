"""Check ARM64 Android PIE load geometry and, optionally, the packaged copy."""
import pathlib
import struct
import sys
import zipfile

binary = pathlib.Path(sys.argv[1])
elf = binary.read_bytes()
assert elf[:7] == b"\x7fELF\x02\x01\x01", "Expected ELF64 little-endian"
kind, machine = struct.unpack_from("<HH", elf, 16)
assert (kind, machine) == (3, 183), "Expected AArch64 ET_DYN"
entry, table = struct.unpack_from("<QQ", elf, 24)
assert entry, "Missing executable entry point"
size, count = struct.unpack_from("<HH", elf, 54)
load_count = 0
interpreter = None
for i in range(count):
    segment, _, offset, address, _, file_size, _, alignment = struct.unpack_from(
        "<IIQQQQQQ", elf, table + i * size
    )
    if segment == 1:
        load_count += 1
        assert alignment >= 16384 and (address - offset) % 16384 == 0, "16 KB PT_LOAD mismatch"
    if segment == 3:
        interpreter = elf[offset:offset + file_size].rstrip(b"\0")
assert load_count and interpreter == b"/system/bin/linker64", "Expected Android Bionic PIE"
if len(sys.argv) > 2:
    with zipfile.ZipFile(sys.argv[2]) as apk:
        name = f"lib/arm64-v8a/{binary.name}"
        assert apk.namelist().count(name) == 1, "Missing or duplicate native executable"
        assert apk.read(name) == elf, "APK payload differs from verified native executable"
        assert apk.getinfo(name).compress_type == zipfile.ZIP_DEFLATED, "Expected install-time extraction"
print("Verified AArch64 Android PIE and 16 KB PT_LOAD alignment")
