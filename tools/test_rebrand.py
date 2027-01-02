# SPDX-License-Identifier: MIT
"""Unit tests for tools/rebrand (dry-run safety, apply correctness and LICENSE preservation)."""

from __future__ import annotations

import contextlib
import importlib.machinery
import importlib.util
import io
import pathlib
import shutil
import sys
import tempfile
import unittest

SCRIPT_PATH = pathlib.Path(__file__).resolve().parent / "rebrand"
LOADER = importlib.machinery.SourceFileLoader("rebrand_tool", str(SCRIPT_PATH))
SPEC = importlib.util.spec_from_loader("rebrand_tool", LOADER)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = MOD
SPEC.loader.exec_module(MOD)


def _create_mini_repo(dst: pathlib.Path, real_root: pathlib.Path) -> None:
    files = [
        "LICENSE",
        "THIRD-PARTY-NOTICES.md",
        "pom.xml",
        "core/pom.xml",
        "ui/pom.xml",
        "core/src/main/java/org/emu/core/AppInfo.java",
        "core/src/main/java/org/emu/core/GraphicsQuality.java",
        "core/src/main/native/mgba_bridge.c",
        "core/src/main/native/nes_bridge.c",
        "core/src/main/native/touemu_vk.c",
        "core/src/main/native/CMakeLists.txt",
        "core/src/main/resources/org/emu/core/console-quality.properties",
        "ui/src/main/packaging/linux.args",
        "ui/src/main/packaging/windows.args",
        "ui/src/main/resources/org/emu/ui/art/touemu-icon.png",
        "ui/src/main/resources/org/emu/ui/art/touemu-icon.ico",
        "ui/src/main/resources/org/emu/ui/art/touemu-logo.png",
        "android/app/build.gradle",
        "android/app/proguard-rules.pro",
        "android/app/src/main/res/values/strings.xml",
        "android/app/src/main/res/drawable-nodpi/touemu.png",
        "android/app/src/main/java/org/emu/android/AndroidText.java",
        ".github/workflows/release.yml",
    ]
    for rel in files:
        src = real_root / rel
        target = dst / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, target)


class RebrandToolTest(unittest.TestCase):
    def test_dry_run_modifies_zero_files_and_prints_plan(self) -> None:
        real_root = pathlib.Path(__file__).resolve().parents[1]
        with tempfile.TemporaryDirectory() as tmp:
            copy = pathlib.Path(tmp) / "fork"
            _create_mini_repo(copy, real_root)
            before = {
                str(p.relative_to(copy)): p.read_bytes()
                for p in sorted(copy.rglob("*"))
                if p.is_file()
            }
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = MOD.main([
                    "--root", str(copy),
                    "--name", "NostalgiaBox",
                    "--package", "com.acme.nostalgia",
                    "--slogan", "NostalgiaBox — jogos clássicos",
                ])
            self.assertEqual(0, rc)
            self.assertIn("REBRAND_DRY_RUN_OK", buf.getvalue())
            after = {
                str(p.relative_to(copy)): p.read_bytes()
                for p in sorted(copy.rglob("*"))
                if p.is_file()
            }
            self.assertEqual(before, after, "Modo --dry-run não pode alterar nenhum arquivo")

    def test_apply_renames_package_jni_installers_icons_and_preserves_license(self) -> None:
        real_root = pathlib.Path(__file__).resolve().parents[1]
        with tempfile.TemporaryDirectory() as tmp:
            copy = pathlib.Path(tmp) / "fork"
            _create_mini_repo(copy, real_root)
            custom_png = pathlib.Path(tmp) / "new-icon.png"
            custom_png.write_bytes(b"\x89PNG\r\n\x1a\nFAKEPNGDATA")
            custom_ico = pathlib.Path(tmp) / "new-icon.ico"
            custom_ico.write_bytes(b"\x00\x00\x01\x00FAKEICODATA")
            orig_license = (copy / "LICENSE").read_bytes()
            orig_notices = (copy / "THIRD-PARTY-NOTICES.md").read_bytes()

            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = MOD.main([
                    "--root", str(copy),
                    "--name", "RetroCube",
                    "--package", "io.exemplo.retrocube",
                    "--slogan", "RetroCube emulador livre",
                    "--icon-png", str(custom_png),
                    "--icon-ico", str(custom_ico),
                    "--apply",
                ])
            self.assertEqual(0, rc)
            self.assertIn("REBRAND_APPLIED_OK", buf.getvalue())

            # Package relocated and Java/JNI updated
            app_info = copy / "core/src/main/java/io/exemplo/retrocube/core/AppInfo.java"
            self.assertTrue(app_info.is_file())
            self.assertFalse((copy / "core/src/main/java/org").exists())
            app_info_txt = app_info.read_text(encoding="utf-8")
            self.assertIn('package io.exemplo.retrocube.core;', app_info_txt)
            self.assertIn('NAME = "RetroCube"', app_info_txt)
            self.assertIn('SLOGAN = "RetroCube emulador livre"', app_info_txt)

            mgba_c = (copy / "core/src/main/native/mgba_bridge.c").read_text(encoding="utf-8")
            self.assertIn("Java_io_exemplo_retrocube_core_MgbaConsole_openCore", mgba_c)
            self.assertNotIn("Java_org_emu_", mgba_c)

            vk_c = (copy / "core/src/main/native/touemu_vk.c").read_text(encoding="utf-8")
            self.assertIn("Java_io_exemplo_retrocube_core_NativeVulkan_nativeProbe", vk_c)

            # Packaging metadata & Android updated
            self.assertIn("--linux-package-name retrocube", (copy / "ui/src/main/packaging/linux.args").read_text(encoding="utf-8"))
            win_args = (copy / "ui/src/main/packaging/windows.args").read_text(encoding="utf-8")
            self.assertIn("--win-menu-group RetroCube", win_args)
            self.assertNotIn("383ca97a-4ee1-4eb5-ba5c-5c6ccb7d82c4", win_args)

            gradle = (copy / "android/app/build.gradle").read_text(encoding="utf-8")
            self.assertIn("applicationId 'io.exemplo.retrocube'", gradle)
            self.assertIn("namespace 'io.exemplo.retrocube.android'", gradle)

            strings_xml = (copy / "android/app/src/main/res/values/strings.xml").read_text(encoding="utf-8")
            self.assertIn('<string name="app_name">RetroCube</string>', strings_xml)
            self.assertIn('<string name="slogan">RetroCube emulador livre</string>', strings_xml)

            # Icons copied to both desktop (new package path) and Android
            self.assertEqual(
                custom_png.read_bytes(),
                (copy / "ui/src/main/resources/io/exemplo/retrocube/ui/art/touemu-icon.png").read_bytes(),
            )
            self.assertEqual(
                custom_png.read_bytes(),
                (copy / "android/app/src/main/res/drawable-nodpi/touemu.png").read_bytes(),
            )
            self.assertEqual(
                custom_ico.read_bytes(),
                (copy / "ui/src/main/resources/io/exemplo/retrocube/ui/art/touemu-icon.ico").read_bytes(),
            )

            # Legal files strictly preserved untouched
            self.assertEqual(orig_license, (copy / "LICENSE").read_bytes())
            self.assertEqual(orig_notices, (copy / "THIRD-PARTY-NOTICES.md").read_bytes())

    def test_rejects_invalid_package_or_corrupt_icon(self) -> None:
        real_root = pathlib.Path(__file__).resolve().parents[1]
        with tempfile.TemporaryDirectory() as tmp:
            bad_png = pathlib.Path(tmp) / "not-a-png.png"
            bad_png.write_text("not png", encoding="utf-8")
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc_pkg = MOD.main(["--root", str(real_root), "--name", "Demo", "--package", "single"])
                rc_img = MOD.main(["--root", str(real_root), "--name", "Demo", "--package", "com.ok.demo", "--icon-png", str(bad_png)])
            self.assertEqual(2, rc_pkg)
            self.assertEqual(2, rc_img)


if __name__ == "__main__":
    unittest.main()
