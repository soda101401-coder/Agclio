"""Synthetic source fixtures for the manual APK inventory (not executed by CI)."""
import io
import lzma
import unittest
import zipfile

from test_verify_elf import fake
from verify_apk_native import audit, describe, ROOT, ROLES, REQUIRED


class NativeInventoryTests(unittest.TestCase):
    def test_unknown_executable_cannot_be_classified_as_jni(self):
        with self.assertRaises(ValueError):
            describe(fake(), "jni", "libunknown.so")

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
        self.assertIn("Retired local Go Bridge asset in APK: assets/bin/agy_ide_bridge_linux.xz",
                      result["static_failures"])

    def test_formal_inventory_rejects_retired_bridge_without_requiring_it(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as out:
            out.writestr("assets/bin/agy_ide_bridge.sha256", "old")
        with zipfile.ZipFile(buf) as apk:
            result = audit(apk)
        self.assertTrue(any("Retired local Go Bridge asset" in e for e in result["static_failures"]))
        self.assertFalse(any("Missing or duplicate required member: assets/bin/agy_ide_bridge" in e
                             for e in result["static_failures"]))
        self.assertFalse(any("libagclio_codex_cloud.so" in e for e in result["static_failures"]))

    def test_formal_inventory_rejects_retired_cloud_helper(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as out:
            out.writestr(ROOT + "libagclio_codex_cloud.so", fake())
        with zipfile.ZipFile(buf) as apk:
            result = audit(apk)
        self.assertIn("Retired standalone Codex Cloud helper in APK", result["static_failures"])

    def test_formal_inventory_rejects_raw_retired_bridge_assets(self):
        paths = ("assets/bin/agy_ide_bridge", "assets/bin/agy_ide_bridge_linux")
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as out:
            for path in paths:
                out.writestr(path, b"old")
            out.writestr("assets/bin/go", b"user tool")
        with zipfile.ZipFile(buf) as apk:
            result = audit(apk)
        retired = [e for e in result["static_failures"] if "Retired local Go Bridge asset" in e]
        self.assertEqual(sorted(retired), sorted("Retired local Go Bridge asset in APK: " + path for path in paths))

    def test_stored_executable_is_not_extracted_packaging_contract(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as out:
            out.writestr(ROOT + "libagclio_runtime_core.so", fake())
        with zipfile.ZipFile(buf) as apk:
            result = audit(apk)
        self.assertTrue(any("extracted-library packaging" in e for e in result["static_failures"]))

    def test_retired_executors_are_not_required_and_are_rejected(self):
        for name in ("libburrow.so", "libcrest_chroot.so", "libagclio_proot.so"):
            self.assertNotIn(ROOT + name, REQUIRED)
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as out:
                out.writestr(ROOT + name, fake(kind=2, interp=None))
            with zipfile.ZipFile(buf) as apk:
                result = audit(apk)
            self.assertIn("Retired Linux executor in APK: " + ROOT + name,
                          result["static_failures"])

    def test_agclio_rt_is_required_loader_elf(self):
        self.assertEqual(ROLES.get("libagclio_rt.so"), "loader")
        self.assertIn(ROOT + "libagclio_rt.so", REQUIRED)

        valid_buf = io.BytesIO()
        with zipfile.ZipFile(valid_buf, "w", compression=zipfile.ZIP_DEFLATED) as out:
            out.writestr(ROOT + "libagclio_rt.so", fake(kind=2, interp=None))
        with zipfile.ZipFile(valid_buf) as apk:
            valid_result = audit(apk)
        rt_rows = [r for r in valid_result["members"] if r["path"] == ROOT + "libagclio_rt.so"]
        self.assertEqual(len(rt_rows), 1)
        self.assertEqual(rt_rows[0]["role"], "loader")
        self.assertEqual(rt_rows[0]["geometry_16k"], "pass")
        self.assertFalse(any("libagclio_rt.so" in e for e in valid_result["static_failures"]))


class NativeSymbolEvidenceTests(unittest.TestCase):
    def test_versions_and_weak_imports(self):
        from verify_apk_native import parse_symbols, matches
        imports, exports = parse_symbols("""
  1: 0000000000000000 0 FUNC GLOBAL DEFAULT UND foo@LIBC (2)
  2: 0000000000000000 0 FUNC WEAK DEFAULT UND optional
  3: 0000000000000010 4 FUNC GLOBAL DEFAULT 7 foo@@LIBC
  4: 0000000000000020 4 FUNC GLOBAL DEFAULT 7 old@LIBC_OLD
""", "File: libc.so Cnt: 1\nName: LIBC Flags: none Version: 2")
        self.assertEqual(imports[0]["provider"], "libc.so")
        self.assertTrue(imports[1]["weak"])
        self.assertTrue(matches(imports[0], exports[0]))
        self.assertFalse(matches({"name": "old", "version": None}, exports[1]))

    def test_unrelated_apk_export_is_not_dependency_evidence(self):
        from verify_apk_native import audit_symbols
        rows = [
            {"path": ROOT + "liba.so", "role": "jni", "needed": ["libb.so"], "geometry_16k": "pass"},
            {"path": ROOT + "libb.so", "role": "jni", "needed": [], "geometry_16k": "pass"},
            {"path": ROOT + "libc_test.so", "role": "jni", "needed": [], "geometry_16k": "pass"},
        ]
        symbol = {"name": "foo", "version": None, "provider": None, "weak": False}
        tables = {rows[0]["path"]: ([symbol], []), rows[1]["path"]: ([], []),
                  rows[2]["path"]: ([], [("foo", None, False)])}
        audit_symbols(rows, tables, None, [], [])
        self.assertEqual(rows[0]["unmatched_strong"], [symbol])
