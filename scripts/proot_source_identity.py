"""Verify GitHub source archives against a pinned Git tree, before extraction.

The commit and tree are fixed from upstream Git data. Archive compression bytes
may vary; verify the actual filenames, executable modes, symlinks and blob
contents. No network or build is needed to verify a supplied archive.
"""
import hashlib
import pathlib
import tarfile

def _object(kind, data):
    return hashlib.sha1(kind + b" " + str(len(data)).encode("ascii") + b"\0" + data).digest()

def _tree(entries):
    output = bytearray()
    for name, value in sorted(entries.items(), key=lambda item: item[0] + (b"/" if isinstance(item[1], dict) else b"")):
        mode, digest = (b"40000", _tree(value)) if isinstance(value, dict) else value
        output.extend(mode + b" " + name + b"\0" + digest)
    return _object(b"tree", bytes(output))

def verify_archive(source, archive):
    expected = source.get("sha256")
    if expected is not None:
        with pathlib.Path(archive).open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != expected:
                raise ValueError("Source checksum mismatch: " + source["id"])
        return
    if source.get("id") != "proot" or not source.get("git_tree"):
        raise ValueError("Missing source identity")
    root = "proot-" + source["commit"]
    entries = {}
    seen = set()
    total = 0
    with tarfile.open(archive, "r:gz") as tar:
        for item in tar:
            name = item.name
            parts = name.split("/")
            if parts[0] != root or any(p in ("", ".", "..", ".git") for p in parts) or name in seen:
                raise ValueError("Unexpected or duplicate archive path: " + name)
            seen.add(name)
            if len(seen) > 4096:
                raise ValueError("Oversized source archive inventory")
            if len(parts) == 1:
                if not item.isdir():
                    raise ValueError("Invalid archive root")
                continue
            node = entries
            for part in parts[1:-1]:
                node = node.setdefault(part.encode("utf-8", "surrogateescape"), {})
                if not isinstance(node, dict):
                    raise ValueError("File/directory collision")
            key = parts[-1].encode("utf-8", "surrogateescape")
            if item.isdir():
                if not isinstance(node.setdefault(key, {}), dict):
                    raise ValueError("File/directory collision")
                continue
            if key in node:
                raise ValueError("Duplicate archive entry")
            if item.issym():
                # Git records link text, not the target's content. The builder
                # also applies tarfile's data filter before extraction.
                content = item.linkname.encode("utf-8", "surrogateescape")
                mode = b"120000"
            elif item.isfile():
                total += item.size
                if item.size > 32 * 1024 * 1024 or total > 128 * 1024 * 1024:
                    raise ValueError("Oversized source content")
                with tar.extractfile(item) as stream:
                    content = stream.read()
                mode = b"100755" if item.mode & 0o111 else b"100644"
            else:
                raise ValueError("Unsupported source archive entry: " + name)
            node[key] = (mode, _object(b"blob", content))
    if not entries or _tree(entries).hex() != source["git_tree"]:
        raise ValueError("Pinned upstream Git tree mismatch")
