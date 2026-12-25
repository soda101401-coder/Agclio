#!/usr/bin/env python3
"""Export only a bounded delta of public Maven content-addressed files and
Gradle 9.6.1 portable module metadata, never the Gradle User Home or config cache.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import tarfile

MAX_UNPACKED = 350 * 1024 * 1024
MAX_COMPRESSED = 300 * 1024 * 1024
METADATA = "metadata-2.107"
SHA1 = re.compile(r"[0-9a-f]{1,40}\Z")

def digest(path, algorithm):
    value = hashlib.new(algorithm)
    with path.open("rb") as f:
        while chunk := f.read(1024 * 1024):
            value.update(chunk)
    return value.hexdigest()

def path_id(path):
    return hashlib.sha1(path.as_posix().encode("utf-8")).digest()

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--gradle-home", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    known_raw = base64.b64decode(os.environ.get("KNOWN_ARTIFACT_PATH_IDS", ""), validate=True)
    if len(known_raw) % 20 or len(known_raw) > 48_000:
        raise ValueError("Invalid bounded public-artifact path id list")
    known = {known_raw[i:i+20] for i in range(0, len(known_raw), 20)}
    root = args.gradle_home / "caches" / "modules-2"
    modules = root / "files-2.1"
    metadata = root / METADATA
    if not modules.is_dir() or not metadata.is_dir():
        raise RuntimeError("Exact Gradle portable dependency cache missing")
    if not (modules / "androidx.compose" / "compose-bom" / "2026.12.00").is_dir():
        raise RuntimeError("Exact requested Compose BOM 2026.12.00 not resolved")
    selected = []
    skipped_bytes = 0
    for path in sorted(modules.rglob("*")):
        if not path.is_file() or path.is_symlink():
            continue
        rel = path.relative_to(modules)
        # group / module / version / SHA-1 / filename (Maven artifact store).
        if len(rel.parts) != 5 or not SHA1.fullmatch(rel.parts[3]):
            continue
        if path.name.endswith(".lock") or path.name == "gc.properties":
            continue
        if digest(path, "sha1") != rel.parts[3].zfill(40):
            raise RuntimeError("Gradle content-address mismatch: " + rel.as_posix())
        if path_id(rel) in known:
            skipped_bytes += path.stat().st_size
        else:
            selected.append(path)
    for path in sorted(metadata.rglob("*")):
        if path.is_file() and not path.is_symlink() and not path.name.endswith(".lock") and path.name != "gc.properties":
            selected.append(path)
    # Exactly these two portable cache subtrees. No credentials, settings,
    # daemon state, configuration cache, wrapper or writable project cache.
    records = []
    total = 0
    for path in selected:
        size = path.stat().st_size
        total += size
        if total > MAX_UNPACKED:
            raise RuntimeError("Dependency delta exceeded 350 MiB uncompressed cap")
        records.append({"path": (Path("modules-2") / path.relative_to(root)).as_posix(),
                        "size": size, "sha256": digest(path, "sha256")})
    args.output.mkdir(parents=True, exist_ok=False)
    archive = args.output / "modules-cache.tgz"
    with tarfile.open(archive, "w:gz", compresslevel=6) as output:
        for path, record in zip(selected, records):
            output.add(path, arcname=record["path"], recursive=False)
    compressed = archive.stat().st_size
    if compressed > MAX_COMPRESSED:
        raise RuntimeError("Dependency delta exceeded 300 MiB compressed cap")
    manifest = {"gradle": "9.6.1", "metadata": METADATA, "composeBom": "2026.12.00",
                "cache_bytes_skipped": skipped_bytes, "uncompressed_bytes": total,
                "archive_bytes": compressed, "archive_sha256": digest(archive, "sha256"),
                "files": records}
    (args.output / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Portable cache delta: {len(records)} files, {total} bytes uncompressed, {compressed} bytes compressed; {skipped_bytes} cached artifact bytes omitted")

if __name__ == "__main__":
    main()
