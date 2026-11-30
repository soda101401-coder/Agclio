"""Verify source candidate consistency, not build trust or device acceptance."""
import argparse
import hashlib
import json
import pathlib
import sys
import re
import zipfile
from proot_source_identity import verify_archive
from importlib.util import spec_from_file_location, module_from_spec

REPO = pathlib.Path(__file__).resolve().parents[1]
LOCK = REPO / "native/proot/source-lock.json"
LEGACY_LOCK = REPO / "native/proot/source-lock-legacy.json"
NAMES = ("libagclio_proot.so", "libagclio_proot_loader.so",
         "libagclio_proot_talloc.so", "libagclio_proot_shmem.so")
spec = spec_from_file_location("agclio_verify_elf", REPO / "native/runtime-core/verify_elf.py")
elf = module_from_spec(spec)
sys.dont_write_bytecode = True
spec.loader.exec_module(elf)


def check(condition, message):
    if not condition:
        raise ValueError(message)


def hash_file(path):
    check(path.is_file() and not path.is_symlink(), f"Missing or unsafe file: {path}")
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def verify(root, apk=None, expected_profile=None, expected_provenance=None):
    assets = root / "assets/proot"
    source = root / "sources"
    jni = root / "jniLibs/arm64-v8a"
    for directory in (root, root / "assets", assets, source, root / "jniLibs", jni):
        check(directory.is_dir() and not directory.is_symlink(), "Unsafe bundle directory")
    provenance = assets / "provenance.json"
    provenance_digest = hash_file(provenance)
    if expected_provenance is not None:
        check(re.fullmatch(r"[0-9a-f]{64}", expected_provenance) is not None and
              provenance_digest == expected_provenance, "Explicit provenance digest mismatch")
    record = json.loads(provenance.read_text())
    check(record["schema"] == "agclio-proot-source-v1" and record["origin"] == "source"
          and record["acceptance"] == "not-run" and record["reproducibility"] == "not-compared",
          "Not an unaccepted source candidate")
    profile = record["profile"]
    if expected_profile is not None:
        check(profile == expected_profile, "Explicit candidate profile mismatch")
        check(expected_provenance is not None, "Source bundle requires a recorded exact provenance digest")
        check(record["builder_sha256"] == hash_file(REPO / "scripts/build-proot-source.py") and
              record["verifier_sha256"] == hash_file(REPO / "native/runtime-core/verify_elf.py"),
              "Candidate builder/verifier does not match the current checkout")
        check(set(p.name for p in (root / "jniLibs").iterdir()) == {"arm64-v8a"}, "Unexpected candidate ABI")
        check(set(p.name for p in (root / "assets").iterdir()) == {"proot"}, "Unexpected candidate asset directory")
    lock_path = LOCK if profile in ("upstream", "enhanced", "socket-review", "hardlink-review", "enhanced-hardlink") else LEGACY_LOCK
    lock = json.loads(lock_path.read_text())
    if lock_path == LOCK and expected_profile is not None:
        gradle = (REPO / "app/build.gradle.kts").read_text()
        check(re.findall(r"(?m)^\s*minSdk\s*=\s*(\d+)\s*$", gradle) == [str(lock["app_min_sdk"])],
              "App minSdk changed; review source lock before reusing PRoot")
    check(record["source_lock_sha256"] == hash_file(lock_path), "Source lock mismatch")
    for key in ("abi", "app_min_sdk", "native_api", "ndk", "source_date_epoch", "sources"):
        check(record[key] == lock[key], f"Lock mismatch: {key}")
    known = {p["id"]: p for p in lock["patches"]}
    selected = record["patches"]
    ids = [p["id"] for p in selected]
    check(len(ids) == len(set(ids)) and all(p in known for p in ids), "Invalid patch IDs")
    check(selected == sorted([known[p] for p in ids], key=lambda p: p["order"]), "Patch metadata/order mismatch")
    check(all(set(p["requires"]) <= set(ids) and not set(p["exclusive_with"]) & set(ids)
              for p in selected), "Incompatible patches")
    effective_profile = "upstream" if profile == "legacy-upstream" else profile
    check((profile == "selected" and ids) or (effective_profile in lock["profiles"] and ids == lock["profiles"][effective_profile]),
          "Profile mismatch")
    check({p.name for p in jni.iterdir()} == set(NAMES), "Unexpected native file set")
    expected = {f"jniLibs/arm64-v8a/{name}": hash_file(jni / name) for name in NAMES}
    check(record["artifact_sha256"] == expected, "ELF digest mismatch")
    sums = "".join(f"{h}  {p}\n" for p, h in sorted(expected.items()))
    hash_file(assets / "SHA256SUMS")
    check((assets / "SHA256SUMS").read_text() == sums, "SHA256SUMS mismatch")
    for i, name in enumerate(NAMES):
        binary = jni / name
        data = binary.read_bytes()
        elf.verify(data, ("proot", "loader", "shared", "shared")[i], name if i >= 2 else None)
        if apk:
            elf.verify_apk(binary, data, apk)
    material = {p.name: hash_file(p) for p in source.iterdir()}
    check(material == record["source_material_sha256"], "Source material mismatch")
    for item in lock["sources"]:
        check(item["archive"] in material, "Missing source archive")
        verify_archive(item, source / item["archive"])
    check(material.get("proot_source_identity.py") == hash_file(REPO / "scripts/proot_source_identity.py"),
          "Source identity verifier mismatch")
    for p in selected:
        check(material.get(p["file"]) == p["sha256"], "Applied patch mismatch")
    for key, filename in (("source_lock_sha256", "source-lock.json"),
                          ("builder_sha256", "build-proot-source.py"),
                          ("verifier_sha256", "verify_elf.py"),
                          ("cross_answers_sha256", "talloc-cross-answers.txt"),
                          ("configured_cross_answers_sha256", "talloc-configured-cross-answers.txt"),
                          ("shmem_adapted_sha256", "shmem-agclio.c"),
                          ("build_make_fragment_sha256", "android-build.mk")):
        check(material.get(filename) == record[key], f"Source metadata mismatch: {filename}")
    licenses = {p.name: hash_file(p) for p in assets.iterdir()
                if p.name not in {"SHA256SUMS", "provenance.json"}}
    check(licenses == record["license_sha256"], "License material mismatch")
    check(all(any(name.startswith(s["id"] + "-") for name in licenses) for s in lock["sources"]),
          "Missing upstream license")
    if apk:
        with zipfile.ZipFile(apk) as archive:
            expected_assets = {"assets/proot/" + p.name: p for p in assets.iterdir()}
            actual_assets = [entry.filename for entry in archive.infolist()
                             if entry.filename.startswith("assets/proot/") and not entry.is_dir()]
            check(sorted(actual_assets) == sorted(expected_assets), "APK PRoot provenance/license file set mismatch")
            for name, source_file in expected_assets.items():
                check(hashlib.sha256(archive.read(name)).hexdigest() == hash_file(source_file),
                      "APK PRoot asset differs from bundle: " + name)
    print(json.dumps({"status": "consistent-not-accepted", "origin": "source", "profile": profile,
                      "patches": ids, "provenance_sha256": provenance_digest,
                      "artifact_sha256": expected}, sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=pathlib.Path)
    parser.add_argument("--apk", type=pathlib.Path)
    parser.add_argument("--profile", choices=("upstream", "enhanced"), help="Explicit locked source profile")
    parser.add_argument("--provenance-sha256", help="Independently recorded exact candidate provenance SHA-256")
    args = parser.parse_args()
    if bool(args.profile) != bool(args.provenance_sha256):
        parser.error("--profile and --provenance-sha256 must be supplied together")
    verify(args.bundle, args.apk, args.profile, args.provenance_sha256)
