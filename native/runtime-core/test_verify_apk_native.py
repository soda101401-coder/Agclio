"""Synthetic source fixtures for the manual APK inventory (not executed by CI)."""
import io
import lzma
import unittest
import zipfile

from test_verify_elf import fake
from verify_apk_native import audit, describe, ROOT


class NativeInventoryTests(unittest.TestCase):
    def test_unknown_executable_cannot_be_classified_as_jni(self):
        with self.assertRaises(ValueError):
            describe(fake(), "jni", "libunknown.so")

    def test_guest_static_go_requires_no_interpreter(self):
        with self.assertRaises(ValueError):
            describe(fake(), "guest-go", "agy_ide_bridge_linux.xz")

    def test_inventory_does_not_ignore_extra_native_members(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as out:
            out.writestr(ROOT + "libunknown.so", fake(align=4096))
            out.writestr("lib/x86_64/libunexpected.so", fake())
            out.writestr("assets/bin/agy_ide_bridge_linux.xz", lzma.compress(fake(interp=None)))
        with zipfile.ZipFile(buf) as apk:
            result = audit(apk)
        self.assertEqual(result["decision"], "static-failed")
        self.assertTrue(any("libunknown.so" in e for e in result["static_failures"]))
        self.assertTrue(any("libunexpected.so" in e for e in result["static_failures"]))
        self.assertTrue(any(r["role"] == "guest-go" for r in result["members"]))

    def test_stored_executable_is_not_extracted_packaging_contract(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as out:
            out.writestr(ROOT + "libagclio_runtime_core.so", fake())
        with zipfile.ZipFile(buf) as apk:
            result = audit(apk)
        self.assertTrue(any("extracted-library packaging" in e for e in result["static_failures"]))
