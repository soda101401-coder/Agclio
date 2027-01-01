"""Host-only synthetic fixtures; not run automatically."""
import struct
import unittest

from verify_elf import verify


def fake(kind=3, interp=b"/system/bin/linker64\0", entry=0x4000, align=16384):
    data = bytearray(512)
    data[:7] = b"\x7fELF\x02\x01\x01"
    struct.pack_into("<HH", data, 16, kind, 183)
    struct.pack_into("<QQ", data, 24, entry, 64)
    struct.pack_into("<HH", data, 54, 56, 2 if interp else 1)
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 5, 0, 0x4000, 0, len(data), len(data), align)
    if interp:
        struct.pack_into("<IIQQQQQQ", data, 120, 3, 4, 256, 0x4100, 0, len(interp), len(interp), 1)
        data[256:256+len(interp)] = interp
    return bytes(data)


class ElfRoleTests(unittest.TestCase):
    def test_pie(self):
        verify(fake())

    def test_loader_without_interpreter(self):
        verify(fake(kind=2, interp=None), "loader")

    def test_wrong_page_size(self):
        with self.assertRaises(ValueError):
            verify(fake(align=4096))

    def test_interpreter_not_allowed_for_loader(self):
        with self.assertRaises(ValueError):
            verify(fake(), "loader")

    def test_missing_shared_soname(self):
        with self.assertRaises(ValueError):
            verify(fake(interp=None, entry=0), "shared", "libtermux.so")

    def test_truncated(self):
        with self.assertRaises(ValueError):
            verify(fake()[:80])

    def test_app_private_application_id_rejected(self):
        for path in (b"/data/data/com.agclio/files", b"/data/user/0/ai.antidev/files",
                     b"/data/user_de/12/com.example_2/files", b"/data/data/android/files"):
            with self.subTest(path=path), self.assertRaisesRegex(ValueError, "Compiled Android app-private path"):
                verify(fake(kind=2, interp=None) + path, "loader")

    def test_non_package_adjacent_bytes_are_not_application_ids(self):
        for path in (b"/data/data/rootfs/", b"/data/user/0/1234/", b"/data/user_de/12/abc..def/files",
                     b"/data/user/0/"):
            with self.subTest(path=path):
                verify(fake(kind=2, interp=None) + path, "loader")
