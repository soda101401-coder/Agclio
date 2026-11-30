"""Manual, offline ARM64 APK native inventory; never executes an ELF.

Reuses verify_elf without changing its pinned PRoot provenance contract.
Formal release scripts invoke this offline inventory after APK creation.
Geometry and symbol observations are not device acceptance.
"""
import argparse
import hashlib
import json
import lzma
import pathlib
import re
import sys
import subprocess
import tempfile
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
RETIRED_BRIDGE_ASSETS = set(GO) | {
    "assets/bin/agy_ide_bridge",
    "assets/bin/agy_ide_bridge_linux",
    "assets/bin/agy_ide_bridge.sha256",
}
# Historical APKs can still be inspected explicitly; formal ARM64 APKs must not contain the retired bridge.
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



# LLVM is the symbol/version reader. The pinned verify_elf remains the geometry
# and role authority, and no APK member is ever executed.
SYMBOL = re.compile(r"^\s*\d+:\s+[0-9a-fA-F]+\s+\S+\s+\S+\s+(\S+)\s+(\S+)\s+(\S+)\s+(\S+)(?:\s+\((\d+)\))?\s*$")
VERSION_FILE = re.compile(r"\bFile:\s+(\S+)")
VERSION_NAME = re.compile(r"\bName:\s+(\S+).*?\bVersion:\s+(\d+)")
DYNAMIC_LOOKUP = {"dlopen", "android_dlopen_ext", "dlsym", "dlvsym"}


def parse_symbols(symbols, versions):
    imports, exports, providers = [], [], {}
    provider = None
    for line in versions.splitlines():
        match = VERSION_FILE.search(line)
        if match:
            provider = match.group(1)
        match = VERSION_NAME.search(line)
        if match and provider:
            providers[int(match.group(2))] = (provider, match.group(1))
    for line in symbols.splitlines():
        match = SYMBOL.match(line)
        if not match:
            continue
        binding, visibility, index, raw, version_index = match.groups()
        name, sep, version = raw.partition("@")
        default = version.startswith("@")
        version = version.lstrip("@") if sep else None
        if index == "UND" and binding in ("GLOBAL", "WEAK", "UNIQUE"):
            required_from = providers.get(int(version_index)) if version_index else None
            imports.append({"name": name, "version": version, "weak": binding == "WEAK",
                            "provider": required_from[0] if required_from and required_from[1] == version else None})
        elif index != "UND" and binding in ("GLOBAL", "WEAK", "UNIQUE") and visibility in ("DEFAULT", "PROTECTED"):
            exports.append((name, version, default))
    return imports, exports


def matches(symbol, exported):
    name, version, default = exported
    return name == symbol["name"] and (
        version == symbol["version"] if symbol["version"] is not None else version is None or default)


class NativeSymbols:
    def __init__(self, ndk, api, host_tag):
        self.ndk, self.api = ndk, api
        toolchain = ndk / "toolchains/llvm/prebuilt" / host_tag
        self.readelf = toolchain / "bin" / ("llvm-readelf.exe" if sys.platform == "win32" else "llvm-readelf")
        self.stubs = toolchain / "sysroot/usr/lib/aarch64-linux-android" / str(api)
        self.public = None
        self.metadata_error = None
        self.cache = {}
        try:
            data = json.loads((ndk / "meta/system_libs.json").read_text())
            require(isinstance(data, dict) and all(type(v) is int for v in data.values()),
                    "Unknown NDK system_libs metadata format")
            self.public = data
        except (OSError, ValueError) as exc:
            self.metadata_error = str(exc)

    def read(self, path):
        # Read GNU-format tables with a fixed locale; no shell or target loader.
        import os
        args = [str(self.readelf), "--wide", "--dyn-syms", "--version-info", str(path)]
        out = subprocess.run(args, capture_output=True, text=True, errors="replace", timeout=30,
                             env={**os.environ, "LC_ALL": "C"})
        require(out.returncode == 0 and not out.stderr.strip(), "llvm-readelf: " + out.stderr.strip()[:1024])
        # Fail closed on missing/unknown tables, rather than treating an
        # unrecognised llvm output format as an empty symbol table.
        heading = re.search(r"Symbol table '\.dynsym' contains (\d+) entr(?:y|ies):", out.stdout)
        require(heading is not None, "Dynamic symbol table not available")
        lines = [line for line in out.stdout.splitlines() if re.match(r"^\s*\d+:\s+[0-9a-fA-F]+\s+\d+\s+", line)]
        require(len(lines) == int(heading.group(1)), "Incomplete dynamic symbol table")
        for line in lines:
            # Null symbol 0 has no name; other rows must be understood.
            require(SYMBOL.match(line) is not None or re.match(r"^\s*0:\s+", line) is not None,
                    "Unrecognised dynamic symbol row")
        imports, exports = parse_symbols(out.stdout, out.stdout)
        require(all(s["version"] is None or s["provider"] is not None for s in imports),
                "Versioned import provider not established")
        return imports, exports

    def inspect(self, data):
        with tempfile.TemporaryDirectory(prefix="agclio-native-audit-") as directory:
            path = pathlib.Path(directory) / "object.elf"
            path.write_bytes(data)
            return self.read(path)

    def library(self, name):
        if name in self.cache:
            return self.cache[name]
        if not re.fullmatch(r"lib[^/\\]+\.so", name):
            result = ("non-standard-path", None)
        elif self.public is None:
            result = ("ndk-metadata-unverified", None)
        elif name not in self.public:
            result = ("non-ndk-public-or-external", None)
        elif self.public[name] > self.api:
            result = ("public-introduced-after-requested-api", None)
        elif not self.stubs.is_dir() or not (self.stubs / name).is_file():
            result = ("public-stub-unavailable", None)
        else:
            try:
                _, exports = self.read(self.stubs / name)
                result = ("ndk-public-stub", exports)
            except (ValueError, OSError, subprocess.SubprocessError) as exc:
                result = ("public-stub-unreadable: " + str(exc), None)
        self.cache[name] = result
        return result


def audit_symbols(rows, tables, checker, pending, failures):
    android = [r for r in rows if r["role"] not in ("guest-go", "guest-archive")]
    packaged = {}
    for row in android:
        if row["path"].startswith(ROOT) and row.get("geometry_16k") == "pass":
            name = row["path"].rsplit("/", 1)[-1]
            packaged[name] = row
            for soname in row.get("soname", []):
                if soname != name:
                    pending.append(row["path"] + ": SONAME differs from APK filename: " + soname)
    for row in rows:
        path = row["path"]
        guest = row["role"] in ("guest-go", "guest-archive")
        if "needed" not in row and not guest:
            continue
        imports, exports = tables.get(path, (None, None))
        row["undefined_symbols"] = imports
        if imports is not None:
            row["runtime_lookup_imports"] = sorted({s["name"] for s in imports} & DYNAMIC_LOOKUP)
        if guest:
            row["dependency_scope"] = "guest-linux; no Android stub comparison"
            if "needed" not in row:
                row["dependency_evidence"] = "unverified: strict ELF geometry inspection did not finish"
            continue
        # Traverse only declared dependencies; do not borrow unrelated APK
        # exports. Global/JNI namespace and dlopen scopes remain unverified.
        queue = list(row["needed"])
        seen, evidence, candidates = set(), {}, {}
        while queue:
            name = queue.pop()
            if name in seen:
                continue
            seen.add(name)
            if name in packaged:
                dep = packaged[name]
                table = tables.get(dep["path"])
                evidence[name] = "apk-packaged" if table else "apk-symbols-unverified"
                candidates[name] = table[1] if table else None
                queue.extend(dep.get("needed", []))
            elif checker is None:
                evidence[name] = "external-unverified-no-ndk"
                candidates[name] = None
            else:
                evidence[name], candidates[name] = checker.library(name)
        row["dependency_evidence"] = evidence
        if any(v == "public-introduced-after-requested-api" for v in evidence.values()):
            pending.append(path + ": public dependency newer than requested comparison API")
        if imports is None:
            row["symbol_comparison"] = "unverified"
            continue
        unmatched = []
        for symbol in imports:
            possible = [name for name, exported in candidates.items()
                        if (symbol["provider"] is None or symbol["provider"] == name)
                        and exported is not None and any(matches(symbol, e) for e in exported)]
            if not possible:
                unmatched.append(symbol)
        row["unmatched_strong"] = [s for s in unmatched if not s["weak"]]
        row["unmatched_weak"] = [s for s in unmatched if s["weak"]]
        if row["unmatched_strong"] or any(v is None for v in candidates.values()):
            row["symbol_comparison"] = "unverified-or-unmatched"
            pending.append(path + ": review unmatched imports or unavailable dependency evidence")
        else:
            row["symbol_comparison"] = "declared-scope-static-match-only"
        if row["runtime_lookup_imports"]:
            pending.append(path + ": runtime symbol/library lookup cannot be resolved statically")
    # No namespace or global lookup simulation. Unmatched strong references
    # may be provided by the real load context; never call them device failures.


def audit(apk, expected=None, checker=None, *, legacy_go=False, require_cloud=False):
    expected = expected or {}
    rows, failures, pending = [], [], []
    tables = {}
    if checker is None:
        pending.append("No NDK supplied; dynamic symbols and public API comparison unverified")
    else:
        if checker.metadata_error:
            pending.append("NDK public library metadata: " + checker.metadata_error)
        if not checker.stubs.is_dir():
            pending.append(f"Exact ARM64 API {checker.api} stub directory unavailable; no implicit API substitution")
    names = apk.namelist()
    required = REQUIRED | set(expected)
    if require_cloud:
        required.add(ROOT + "libagclio_codex_cloud.so")
    elif ROOT + "libagclio_codex_cloud.so" in names:
        failures.append("Retired standalone Codex Cloud helper in APK")
    if not legacy_go:
        for name in sorted(set(names) & RETIRED_BRIDGE_ASSETS):
            failures.append(f"Retired local Go Bridge asset in APK: {name}")
    for name in sorted(required):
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
            if checker is not None:
                try:
                    tables[path] = checker.inspect(data)
                except (ValueError, OSError, subprocess.SubprocessError) as exc:
                    pending.append(path + ": symbol reader unavailable: " + str(exc))
        except (ValueError, OSError, EOFError, lzma.LZMAError, zipfile.BadZipFile) as exc:
            row["error"] = str(exc)
            failures.append(f"{path}: {exc}")
    # Record names independently from optional LLVM symbol evidence.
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
                    if checker is not None:
                        try:
                            tables[row["path"]] = checker.inspect(data)
                        except (ValueError, OSError, subprocess.SubprocessError) as exc:
                            pending.append(row["path"] + ": symbol reader unavailable: " + str(exc))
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
    audit_symbols(rows, tables, checker, pending, failures)
    pending.extend(["Android linker namespace, runtime dlopen/dlsym and actual device library availability",
                    "Merged manifest install-time extraction and on-device nativeLibraryDir",
                    "Downloaded CLI, Termux bootstrap and installed Guest packages",
                    "Host and Guest execution, page-size and lifecycle device acceptance"])
    return {"members": rows, "static_failures": failures, "unverified": pending,
            "ndk_comparison_api": checker.api if checker else None,
            "decision": "static-failed" if failures else "static-inventory-only"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=pathlib.Path)
    parser.add_argument("--expect", action="append", default=[], metavar="APK_PATH=RAW_ELF")
    parser.add_argument("--ndk", type=pathlib.Path, help="Existing local NDK; never downloads or builds")
    parser.add_argument("--api", type=int, help="Exact ARM64 stub API to compare, not targetSdk")
    parser.add_argument("--host-tag", default="linux-x86_64")
    parser.add_argument("--legacy-go", action="store_true", help="Inspect historical APKs containing a local Go bridge")
    parser.add_argument("--with-cloud", action="store_true", help="Inspect historical APKs with the retired Cloud helper")
    args = parser.parse_args()
    if bool(args.ndk) != bool(args.api) or (args.api is not None and args.api < 21):
        parser.error("--ndk and --api >= 21 must be supplied together")
    checker = NativeSymbols(args.ndk, args.api, args.host_tag) if args.ndk else None
    expected = {}
    for item in args.expect:
        path, sep, file = item.partition("=")
        if not sep or not file or path in expected or not (path.startswith(ROOT) or path in GO):
            parser.error("Invalid or duplicate --expect")
        expected[path] = pathlib.Path(file)
    with zipfile.ZipFile(args.apk) as apk:
        result = audit(apk, expected, checker, legacy_go=args.legacy_go, require_cloud=args.with_cloud)
    print(json.dumps(result, indent=2, ensure_ascii=False))
    return bool(result["static_failures"])


if __name__ == "__main__":
    sys.exit(main())
