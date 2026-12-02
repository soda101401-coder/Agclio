"""Validate ARM64 Android ELF load geometry, role, dependencies and APK copy.

The original two-positional-argument CLI remains the Rust PIE contract.
No binary is executed by this verifier.
"""
import argparse
import pathlib
import re
import struct
import zipfile

PAGE = 16384
SYSTEM = {"libc.so", "libdl.so", "libm.so", "liblog.so", "libandroid.so"}
TALLOC = "libagclio_proot_talloc.so"
SHMEM = "libagclio_proot_shmem.so"
TERMUX_EXEC_HINT = (
    b"It seems that termux-exec is active and is prepending "
    b"/data/data/com.termux/... to executable paths\n"
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def inspect_elf(elf):
    require(len(elf) >= 64 and elf[:7] == b"\x7fELF\x02\x01\x01", "Expected ELF64 little-endian")
    kind, machine = struct.unpack_from("<HH", elf, 16)
    require(machine == 183 and kind in (2, 3), "Expected AArch64 ET_EXEC/ET_DYN")
    entry, table = struct.unpack_from("<QQ", elf, 24)
    size, count = struct.unpack_from("<HH", elf, 54)
    require(size == 56 and count > 0 and table + size * count <= len(elf), "Invalid program headers")
    loads, dynamic, interpreters = [], [], []
    for i in range(count):
        segment, flags, offset, address, _, file_size, mem_size, alignment = struct.unpack_from(
            "<IIQQQQQQ", elf, table + i * size
        )
        require(offset <= len(elf) and file_size <= len(elf) - offset, "Truncated segment")
        if segment == 1:
            require(file_size <= mem_size and alignment >= PAGE and alignment & (alignment - 1) == 0
                    and (address - offset) % alignment == 0, "16 KB PT_LOAD mismatch")
            loads.append((flags, offset, address, file_size, mem_size))
        elif segment == 3:
            interpreters.append(elf[offset:offset + file_size])
        elif segment == 2:
            dynamic.append((offset, file_size))
    require(loads and len(interpreters) <= 1 and len(dynamic) <= 1, "Invalid load/interpreter/dynamic table")
    interp = None
    if interpreters:
        require(interpreters[0].endswith(b"\0") and b"\0" not in interpreters[0][:-1], "Invalid PT_INTERP")
        interp = interpreters[0][:-1]
    tags = {}
    if dynamic:
        offset, length = dynamic[0]
        require(length % 16 == 0, "Invalid dynamic table")
        terminated = False
        for pos in range(offset, offset + length, 16):
            tag, val = struct.unpack_from("<qQ", elf, pos)
            if tag == 0:
                terminated = True
                break
            tags.setdefault(tag, []).append(val)
        require(terminated, "Missing DT_NULL")
    strings = {}
    if any(tag in tags for tag in (1, 14, 15, 29)):
        require(len(tags.get(5, [])) == len(tags.get(10, [])) == 1, "Missing dynamic strings")
        addr, length = tags[5][0], tags[10][0]
        offsets = [off + addr - va for _, off, va, fs, _ in loads if va <= addr and addr + length <= va + fs]
        require(len(offsets) == 1, "Invalid DT_STRTAB")
        data = elf[offsets[0]:offsets[0] + length]
        for tag in (1, 14, 15, 29):
            values = []
            for start in tags.get(tag, []):
                end = data.find(b"\0", start)
                require(start < len(data) and end >= start, "Invalid dynamic string")
                values.append(data[start:end].decode("ascii"))
            strings[tag] = values
    return dict(kind=kind, entry=entry,
                executable_entry=bool(entry and any(flags & 1 and va <= entry < va + fs for flags, _, va, fs, _ in loads)),
                interpreter=interp, needed=strings.get(1, []), soname=strings.get(14, []),
                runtime_paths=15 in tags or 29 in tags)


def verify(elf, role="pie", soname=None):
    info = inspect_elf(elf)
    if role in ("pie", "proot"):
        require(info["kind"] == 3 and info["executable_entry"] and info["interpreter"] == b"/system/bin/linker64",
                "Expected Android Bionic PIE")
    elif role == "loader":
        require(info["executable_entry"] and info["interpreter"] is None and not info["needed"]
                and not info["soname"], "Expected freestanding executable loader")
    elif role == "shared":
        require(info["kind"] == 3 and info["entry"] == 0 and info["interpreter"] is None
                and soname and info["soname"] == [soname], "Invalid shared library role/SONAME")
    else:
        raise ValueError("Unknown ELF role")
    if role != "pie":
        allowed = SYSTEM | ({TALLOC, SHMEM} if role == "proot" else set())
        require(set(info["needed"]) <= allowed, "Unexpected DT_NEEDED: " + str(info["needed"]))
        require(not info["runtime_paths"], "RPATH/RUNPATH forbidden")
        # The exact upstream PRoot help text uses an ellipsis as a placeholder.
        # All other occurrences of app-private paths remain forbidden.
        path_data = elf.replace(TERMUX_EXEC_HINT, b"\0" * len(TERMUX_EXEC_HINT)) if role == "proot" else elf
        require(not re.search(rb"/data/(?:data|user(?:_de)?/[0-9]+)/[A-Za-z0-9_.]+/", path_data),
                "Compiled Android app-private path")
        if role == "proot":
            require({TALLOC, SHMEM} <= set(info["needed"]), "Missing packaged dependency")
    return info


def verify_apk(binary, elf, apk_path):
    with zipfile.ZipFile(apk_path) as apk:
        name = f"lib/arm64-v8a/{binary.name}"
        require(apk.namelist().count(name) == 1, "Missing or duplicate native executable")
        require(apk.read(name) == elf, "APK payload differs from verified ELF")
        require(apk.getinfo(name).compress_type == zipfile.ZIP_DEFLATED, "Expected install-time extraction")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=pathlib.Path)
    parser.add_argument("apk", nargs="?", type=pathlib.Path)
    parser.add_argument("--role", choices=("pie", "proot", "loader", "shared"), default="pie")
    parser.add_argument("--soname")
    args = parser.parse_args()
    elf = args.binary.read_bytes()
    verify(elf, args.role, args.soname)
    if args.apk:
        verify_apk(args.binary, elf, args.apk)
    print(f"Verified AArch64 {args.role} and 16 KB PT_LOAD alignment")


if __name__ == "__main__":
    main()
