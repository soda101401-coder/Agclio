"""Host-only synthetic fixtures; not run automatically."""
import struct
import unittest

from verify_elf import SHMEM, TALLOC, verify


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


def proot_with_string(text):
    data = bytearray(fake())
    data.extend(b"\0" * 128)
    strings = b"\0" + TALLOC.encode() + b"\0" + SHMEM.encode() + b"\0"
    struct.pack_into("<H", data, 56, 3)
    struct.pack_into("<IIQQQQQQ", data, 176, 2, 4, 280, 0x4118, 0, 80, 80, 8)
    for i, (tag, value) in enumerate(((1, 1), (1, len(TALLOC) + 2), (5, 0x4168),
                                     (10, len(strings)), (0, 0))):
        struct.pack_into("<qQ", data, 280 + i * 16, tag, value)
    data[360:360 + len(strings)] = strings
    data[416:416 + len(text)] = text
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
            verify(fake(interp=None, entry=0), "shared", "libagclio_proot_shmem.so")

    def test_proot_diagnostic_uses_placeholder(self):
        diagnostic = (b"It seems that termux-exec is active and is prepending "
                      b"/data/data/com.termux/... to executable paths\n")
        verify(proot_with_string(diagnostic), "proot")
        with self.assertRaisesRegex(ValueError, "Compiled Android app-private path"):
            verify(proot_with_string(diagnostic + b"\0/data/data/com.termux/files/"), "proot")

    def test_truncated(self):
        with self.assertRaises(ValueError):
            verify(fake()[:80])
