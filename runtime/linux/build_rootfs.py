#!/usr/bin/env python3
"""Export pinned official ARM64 base images without executing or installing anything in them."""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import struct
import subprocess
import tarfile
import tempfile

HERE = Path(__file__).resolve().parent

def command(*args):
    return subprocess.check_output(args, text=True).strip()

def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def inspect_rootfs(path, distro):
    with tarfile.open(path, "r:*") as archive:
        members = {}
        for member in archive:
            name = PurePosixPath(member.name)
            if name.is_absolute() or ".." in name.parts:
                raise ValueError("unsafe archive path: " + member.name)
            key = name.as_posix()
            if key in members:
                raise ValueError("duplicate archive path: " + key)
            if not (member.isfile() or member.isdir() or member.issym() or member.islnk()):
                raise ValueError("unexpected special archive entry: " + key)
            members[key] = member
        def read(name, limit):
            member = members.get(name)
            if member is None or not member.isfile():
                raise ValueError("missing regular file: " + name)
            with archive.extractfile(member) as stream:
                return stream.read(limit)
        # Merged-/usr rootfs: the actual files, not /bin or /lib symlinks.
        for executable in ("usr/bin/bash", "usr/bin/dpkg", "usr/bin/apt",
                           "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"):
            header = read(executable, 64)
            if (len(header) < 64 or header[:6] != b"\x7fELF\x02\x01"
                    or struct.unpack_from("<H", header, 18)[0] != 183):
                raise ValueError("not an ARM64 ELF: " + executable)
        os_release = read("usr/lib/os-release", 65536).decode()
        fields = dict(line.split("=", 1) for line in os_release.splitlines() if "=" in line)
        if fields.get("ID", "").strip('"') != distro["id"] or fields.get("VERSION_ID", "").strip('"') != distro["version"]:
            raise ValueError("unexpected distribution or version")
        status = read("var/lib/dpkg/status", 16 * 1024 * 1024).decode()
        packages = []
        for stanza in status.split("\n\n"):
            values = dict(line.split(": ", 1) for line in stanza.splitlines()
                          if not line.startswith((" ", "\t")) and ": " in line)
            if values.get("Status") == "install ok installed":
                packages.append({key.lower(): values[key] for key in ("Package", "Version", "Architecture")})
        names = {p["package"] for p in packages}
        if not {"bash", "dpkg", "apt", "libc6"} <= names:
            raise ValueError("missing core OS packages")
        optional = {"nodejs", "npm", "git", "python3", "python3-minimal", "codex", "opencode", "claude-code"}
        unexpected = names & optional
        if unexpected:
            raise ValueError("optional developer packages present: " + ", ".join(sorted(unexpected)))
        if any(p["architecture"] not in ("arm64", "all") for p in packages):
            raise ValueError("unexpected package architecture")
        if not any(name.startswith("usr/share/doc/") and name.endswith("/copyright") for name in members):
            raise ValueError("missing distribution copyright notices")
        return sorted(packages, key=lambda p: p["package"])

def build(distro, out):
    image = distro["image"]
    if not re.fullmatch(r"docker\.io/library/(ubuntu|debian)@sha256:[0-9a-f]{64}", image):
        raise ValueError("source must be an official digest-pinned image")
    subprocess.run(["docker", "pull", "--platform", "linux/arm64", image], check=True)
    info = json.loads(command("docker", "image", "inspect", image))[0]
    if info["Architecture"] != "arm64" or info["Os"] != "linux":
        raise ValueError("image architecture mismatch")
    name = f'agclio-{distro["id"]}-{distro["version"]}-arm64.tar.gz'
    with tempfile.TemporaryDirectory(prefix="agclio-rootfs-") as temp:
        raw = Path(temp) / "rootfs.tar"
        cid = command("docker", "create", "--platform", "linux/arm64", image)
        try:
            subprocess.run(["docker", "export", "--output", str(raw), cid], check=True)
        finally:
            subprocess.run(["docker", "rm", cid], check=True, stdout=subprocess.DEVNULL)
        packages = inspect_rootfs(raw, distro)
        archive = out / name
        with raw.open("rb") as source, archive.open("wb") as target:
            with gzip.GzipFile(filename="", fileobj=target, mode="wb", mtime=0, compresslevel=6) as compressed:
                shutil.copyfileobj(source, compressed)
        # Validate the final downloadable archive, not merely the uncompressed export.
        if inspect_rootfs(archive, distro) != packages:
            raise ValueError("package inventory changed during compression")
        inventory = out / (name + ".packages.json")
        inventory.write_text(json.dumps(packages, indent=2) + "\n")
        return {"id": distro["id"], "version": distro["version"], "codename": distro["codename"],
                "abi": "arm64-v8a", "arch": "aarch64", "libc": "glibc", "format": "tar.gz",
                "source_image": image, "source_image_id": info["Id"], "asset_name": name,
                "sha256": digest(archive), "size_bytes": archive.stat().st_size,
                "unpacked_tar_bytes": raw.stat().st_size, "package_inventory": inventory.name,
                "package_inventory_sha256": digest(inventory), "status": "build-candidate"}

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path, help="New, empty output directory")
    args = parser.parse_args()
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    if any(out.iterdir()):
        parser.error("output directory must be empty")
    lock = json.loads((HERE / "sources.lock.json").read_text())
    if lock["schema_version"] != 1 or lock["architecture"] != "arm64":
        raise ValueError("invalid source lock")
    revision = command("git", "-C", str(HERE), "rev-parse", "HEAD")
    if command("git", "-C", str(HERE), "status", "--porcelain", "--untracked-files=no", "--", "."):
        raise ValueError("tracked runtime sources are modified; commit before building")
    artifacts = [build(distro, out) for distro in lock["distributions"]]
    manifest = out / "linux-runtime-candidates.json"
    manifest.write_text(json.dumps({"schema_version": 1, "source_revision": revision,
                                    "sources_lock_sha256": digest(HERE / "sources.lock.json"),
                                    "artifacts": artifacts}, indent=2) + "\n")
    paths = sorted(out.iterdir())
    (out / "SHA256SUMS").write_text("".join(f"{digest(p)}  {p.name}\n" for p in paths))
    print(manifest.read_text())

if __name__ == "__main__":
    main()
