import io
from pathlib import Path
import struct
import tarfile
import tempfile
import unittest
from build_rootfs import inspect_rootfs

DISTRO = {"id": "debian", "version": "13"}

def fixture(path, *, machine=183, extra=None, bad_path=False):
    elf = bytearray(64)
    elf[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<H", elf, 18, machine)
    entries = {p: bytes(elf) for p in ("usr/bin/bash", "usr/bin/dpkg", "usr/bin/apt",
               "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1")}
    entries["usr/lib/os-release"] = b'ID=debian\nVERSION_ID="13"\n'
    entries["usr/share/doc/bash/copyright"] = b"fixture license"
    packages = ["bash", "dpkg", "apt", "libc6"] + ([extra] if extra else [])
    entries["var/lib/dpkg/status"] = "\n\n".join(
        f"Package: {p}\nStatus: install ok installed\nVersion: 1\nArchitecture: arm64"
        for p in packages).encode()
    if bad_path:
        entries["../outside"] = b"bad"
    with tarfile.open(path, "w:gz") as archive:
        for name, data in entries.items():
            member = tarfile.TarInfo(name)
            member.size = len(data)
            archive.addfile(member, io.BytesIO(data))

class RootfsTests(unittest.TestCase):
    def check(self, **kwargs):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "rootfs.tar.gz"
            fixture(path, **kwargs)
            return inspect_rootfs(path, DISTRO)

    def test_valid(self):
        self.assertEqual(len(self.check()), 4)

    def test_wrong_machine(self):
        with self.assertRaisesRegex(ValueError, "ARM64 ELF"):
            self.check(machine=62)

    def test_optional_software(self):
        with self.assertRaisesRegex(ValueError, "optional developer"):
            self.check(extra="nodejs")

    def test_unsafe_path(self):
        with self.assertRaisesRegex(ValueError, "unsafe archive"):
            self.check(bad_path=True)

if __name__ == "__main__":
    unittest.main()
