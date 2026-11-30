"""Manual, offline ARM64 APK native inventory; never executes an ELF.

Reuses verify_elf without changing its pinned PRoot provenance contract.
Not invoked by Gradle or CI. Geometry is not device acceptance.
"""
import argparse
import hashlib
import json
import lzma
import pathlib
import re
import sys
import tarfile
import zipfile

from verify_elf import inspect_elf, verify, require

ROOT = "lib/arm64-v8a/"
ROLES = {
    "libagclio_runtime_core.so": "pie",
    "libagclio_local_bridge.so": "pie",
    "libagclio_codex_cloud.so": "pie",
    "libcrest_chroot.so": "loader",
    "libagclio_proot.so": "proot",
    "libagclio_proot_loader.so": "loader",
    "libagclio_proot_talloc.so": "shared",
    "libagclio_proot_shmem.so": "shared",
}
REQUIRED = {ROOT + n for n in ROLES if n != "libagclio_codex_cloud.so"}
GO = {
    "assets/bin/agy_ide_bridge.xz": "android-go",
    "assets/bin/agy_ide_bridge_linux.xz": "guest-go",
}
REQUIRED.update(GO)
MAX_ELF = 128 * 1024 * 1024
GUEST_ARCHIVE = "assets/glibc-min-arm64.tar.xz"


def bounded_read(stream):
    data = stream.read(MAX_ELF + 1)
    require(len(data) <= MAX_ELF, "Native member exceeds audit limit")
    return data


def describe(data, role, name):
    if role in ("android-go", "guest-go"):
        info = inspect_elf(data)
        require(info["executable_entry"] and not info["soname"], "Expected Go executable")
        if role == "android-go":
            require(info["interpreter"] in (None, b"/system/bin/linker64"), "Unexpected Android interpreter")
        else:
            require(info["interpreter"] is None and not info["needed"], "Expected static Linux Go bridge")
    elif role == "jni":
        info = inspect_elf(data)
        require(info["kind"] == 3 and info["entry"] == 0 and info["interpreter"] is None,
                "Unclassified native executable or invalid JNI library")
        require(len(info["soname"]) <= 1, "Duplicate SONAME")
    else:
        info = verify(data, role, name if role == "shared" else None)
    return {
        "elf_type": info["kind"],
        "interpreter": info["interpreter"].decode("ascii") if info["interpreter"] else None,
        "needed": info["needed"],
        "soname": info["soname"],
        "rpath_or_runpath": info["runtime_paths"],
        "geometry_16k": "pass",
    }


def audit(apk, expected=None):
    expected = expected or {}
    rows, failures, pending = [], [], []
    names = apk.namelist()
    for name in sorted(REQUIRED | set(expected)):
        if names.count(name) != 1:
            failures.append(f"Missing or duplicate required member: {name}")
    for member in apk.infolist():
        path = member.filename
        if member.is_dir():
            continue
        if path.startswith("lib/"):
            if not re.fullmatch(r"lib/arm64-v8a/[^/]+\.so", path):
                failures.append(f"Unexpected native path/ABI: {path}")
                continue
            name = path.rsplit("/", 1)[-1]
            role = ROLES.get(name, "jni")
        elif path in GO:
            name = path.rsplit("/", 1)[-1]
            role = GO[path]
        else:
            continue
        row = {"path": path, "role": role}
        rows.append(row)
        try:
            require(names.count(path) == 1, "Duplicate member")
            if path.startswith(ROOT):
                require(member.compress_type == zipfile.ZIP_DEFLATED,
                        "Expected extracted-library packaging")
                with apk.open(member) as stream:
                    data = bounded_read(stream)
            else:
                with apk.open(member) as source, lzma.LZMAFile(source) as stream:
                    data = bounded_read(stream)
            row["sha256"] = hashlib.sha256(data).hexdigest()
            if path in expected:
                with expected[path].open("rb") as source:
                    require(data == bounded_read(source), "APK ELF differs from supplied source artifact")
                row["source_copy"] = "pass"
            else:
                row["source_copy"] = "not-supplied"
            if role == "android-go":
                digest_name = "assets/bin/agy_ide_bridge.sha256"
                require(names.count(digest_name) == 1, "Missing or duplicate Go digest")
                with apk.open(digest_name) as source:
                    require(source.read(128).decode("ascii").strip() == row["sha256"], "Go digest mismatch")
            row.update(describe(data, role, name))
        except (ValueError, OSError, EOFError, lzma.LZMAError, zipfile.BadZipFile) as exc:
            row["error"] = str(exc)
            failures.append(f"{path}: {exc}")
    # A JNI dependency may be provided by the Android linker namespace, not the APK.
    # Report external names; the target API symbol/namespace audit is separate.
    packaged = {r["path"].rsplit("/", 1)[-1] for r in rows if r["path"].startswith(ROOT)}
    for row in rows:
        if row.get("needed"):
            row["external_needed"] = sorted(set(row["needed"]) - packaged)
        if row.get("rpath_or_runpath"):
            pending.append(row["path"] + ": review runtime search paths")
    # This is Guest compatibility evidence, not an Android JNI packaging check.
    if names.count(GUEST_ARCHIVE) == 1:
        try:
            with apk.open(GUEST_ARCHIVE) as source, tarfile.open(fileobj=source, mode="r|xz") as archive:
                total = 0
                for index, member in enumerate(archive):
                    require(index < 10000, "Guest archive member limit")
                    total += member.size
                    require(total <= 512 * 1024 * 1024, "Guest archive logical size limit")
                    if not member.isfile():
                        continue
                    stream = archive.extractfile(member)
                    with stream:
                        prefix = stream.read(4)
                        if prefix != b"\x7fELF":
                            continue
                        require(member.size <= MAX_ELF, "Guest ELF exceeds audit limit")
                        data = prefix + stream.read()
                    row = {"path": GUEST_ARCHIVE + ":" + member.name, "role": "guest-archive",
                           "sha256": hashlib.sha256(data).hexdigest()}
                    rows.append(row)
                    try:
                        info = inspect_elf(data)
                        row.update(geometry_16k="pass", elf_type=info["kind"], needed=info["needed"])
                    except ValueError as exc:
                        row.update(geometry_16k="not-established", error=str(exc))
                        pending.append(row["path"] + ": " + str(exc))
        except (ValueError, OSError, EOFError, tarfile.TarError, lzma.LZMAError, zipfile.BadZipFile) as exc:
            pending.append(f"{GUEST_ARCHIVE}: incomplete inventory: {exc}")
    else:
        pending.append(f"{GUEST_ARCHIVE}: absent or duplicated; Guest archive unassessed")
    if not any(r["role"] == "jni" for r in rows):
        failures.append("No third-party/JNI library inventoried; check merged native dependencies")
    pending.extend(["NDK API symbol availability and Android linker namespace resolution",
                    "Merged manifest install-time extraction and on-device nativeLibraryDir",
                    "Downloaded CLI, Termux bootstrap and installed Guest packages",
                    "Host and Guest execution, page-size and lifecycle device acceptance"])
    return {"members": rows, "static_failures": failures, "unverified": pending,
            "decision": "static-failed" if failures else "static-inventory-only"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=pathlib.Path)
    parser.add_argument("--expect", action="append", default=[], metavar="APK_PATH=RAW_ELF")
    args = parser.parse_args()
    expected = {}
    for item in args.expect:
        path, sep, file = item.partition("=")
        if not sep or not file or path in expected or not (path.startswith(ROOT) or path in GO):
            parser.error("Invalid or duplicate --expect")
        expected[path] = pathlib.Path(file)
    with zipfile.ZipFile(args.apk) as apk:
        result = audit(apk, expected)
    print(json.dumps(result, indent=2, ensure_ascii=False))
    return bool(result["static_failures"])


if __name__ == "__main__":
    sys.exit(main())
