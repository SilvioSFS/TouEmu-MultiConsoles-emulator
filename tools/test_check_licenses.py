# SPDX-License-Identifier: MIT
"""Unit tests for tools/check-licenses.py CI license gate."""

from __future__ import annotations

import contextlib
import importlib.util
import io
import pathlib
import tempfile
import unittest

SCRIPT_PATH = pathlib.Path(__file__).resolve().parent / "check-licenses.py"
SPEC = importlib.util.spec_from_file_location("check_licenses", SCRIPT_PATH)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
import sys
sys.modules[SPEC.name] = MOD
SPEC.loader.exec_module(MOD)


def run_quiet(argv: list[str]) -> int:
    """Runs the gate capturing stdout/stderr so synthetic ::error:: lines of negative tests
    do not become red GitHub Actions annotations."""
    with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
        return MOD.main(argv)


class CheckLicensesTest(unittest.TestCase):
    def test_current_repository_passes_gradle_and_native_and_maven_when_m2_present(self) -> None:
        repo_root = pathlib.Path(__file__).resolve().parents[1]
        m2_marker = pathlib.Path.home() / ".m2/repository/org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3.pom"
        with tempfile.TemporaryDirectory() as tmp:
            report_path = pathlib.Path(tmp) / "licenses.md"
            argv = ["--root", str(repo_root), "--gradle", "--native", "--report", str(report_path)]
            if m2_marker.is_file():
                argv.append("--maven")
            rc = MOD.main(argv)
            self.assertEqual(0, rc)
            report = report_path.read_text(encoding="utf-8")
            for expected in (
                "mgba",
                "MPL-2.0",
                "blip_buf",
                "LGPL-2.1",
                "binjnes",
                "touemu_vk",
                "junit:junit",
                "Falhas: 0",
            ):
                self.assertIn(expected, report)
            if m2_marker.is_file():
                for expected in ("jackson-core", "org.lwjgl:lwjgl", "junit-jupiter"):
                    self.assertIn(expected, report)
                self.assertNotIn("junrar", report)
                self.assertNotIn("LicenseRef-UnRAR", report)

    def test_self_contained_maven_transitive_permissive_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp) / "repo"
            m2 = pathlib.Path(tmp) / "m2"
            root.mkdir()
            (root / "pom.xml").write_text(
                """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>org.emu</groupId>
  <artifactId>demo</artifactId>
  <version>1.0.0</version>
  <dependencies>
    <dependency>
      <groupId>com.ok</groupId>
      <artifactId>mit-lib</artifactId>
      <version>1.0.0</version>
    </dependency>
  </dependencies>
</project>""",
                encoding="utf-8",
            )
            p1 = m2 / "com/ok/mit-lib/1.0.0/mit-lib-1.0.0.pom"
            p1.parent.mkdir(parents=True)
            p1.write_text(
                """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.ok</groupId>
  <artifactId>mit-lib</artifactId>
  <version>1.0.0</version>
  <licenses><license><name>MIT License</name></license></licenses>
  <dependencies>
    <dependency><groupId>com.ok</groupId><artifactId>apache-sub</artifactId><version>2.0.0</version></dependency>
  </dependencies>
</project>""",
                encoding="utf-8",
            )
            p2 = m2 / "com/ok/apache-sub/2.0.0/apache-sub-2.0.0.pom"
            p2.parent.mkdir(parents=True)
            p2.write_text(
                """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.ok</groupId>
  <artifactId>apache-sub</artifactId>
  <version>2.0.0</version>
  <licenses><license><name>Apache License, Version 2.0</name></license></licenses>
</project>""",
                encoding="utf-8",
            )
            rc = MOD.main(["--root", str(root), "--m2-repo", str(m2), "--maven"])
            self.assertEqual(0, rc)

    def test_disallowed_gpl_or_lgpl_or_unknown_maven_dependency_fails_gate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp) / "repo"
            m2 = pathlib.Path(tmp) / "m2"
            root.mkdir()
            (root / "pom.xml").write_text(
                """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>org.emu</groupId>
  <artifactId>demo</artifactId>
  <version>1.0.0</version>
  <dependencies>
    <dependency>
      <groupId>com.bad</groupId>
      <artifactId>copyleft-lib</artifactId>
      <version>1.0.0</version>
    </dependency>
  </dependencies>
</project>""",
                encoding="utf-8",
            )
            bad_pom = m2 / "com/bad/copyleft-lib/1.0.0/copyleft-lib-1.0.0.pom"
            bad_pom.parent.mkdir(parents=True)
            bad_pom.write_text(
                """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.bad</groupId>
  <artifactId>copyleft-lib</artifactId>
  <version>1.0.0</version>
  <licenses>
    <license>
      <name>GNU General Public License v3.0</name>
      <url>https://www.gnu.org/licenses/gpl-3.0.txt</url>
    </license>
  </licenses>
</project>""",
                encoding="utf-8",
            )
            rc = run_quiet(["--root", str(root), "--m2-repo", str(m2), "--maven"])
            self.assertEqual(1, rc, "Dependência GPL-3.0 deve falhar o gate de licenças")

            # Also verify a brand-new UnRAR or MPL dependency fails (only pinned exceptions allowed)
            bad_pom.write_text(
                """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.bad</groupId>
  <artifactId>copyleft-lib</artifactId>
  <version>1.0.0</version>
  <licenses>
    <license>
      <name>Mozilla Public License 2.0</name>
      <url>https://www.mozilla.org/en-US/MPL/2.0/</url>
    </license>
  </licenses>
</project>""",
                encoding="utf-8",
            )
            rc_mpl = run_quiet(["--root", str(root), "--m2-repo", str(m2), "--maven"])
            self.assertEqual(1, rc_mpl, "Nova dependência MPL-2.0 fora da exceção mGBA deve falhar o gate")

            # Verify UnRAR non-OSI license is also strictly rejected after Decision 1.A
            unrar_pom = m2 / "com/github/junrar/junrar/8.1.2/junrar-8.1.2.pom"
            unrar_pom.parent.mkdir(parents=True, exist_ok=True)
            unrar_pom.write_text(
                """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.github.junrar</groupId>
  <artifactId>junrar</artifactId>
  <version>8.1.2</version>
  <licenses>
    <license>
      <name>UnRar License</name>
      <url>https://github.com/junrar/junrar/blob/master/LICENSE</url>
    </license>
  </licenses>
</project>""",
                encoding="utf-8",
            )
            (root / "pom.xml").write_text(
                """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>org.emu</groupId>
  <artifactId>demo</artifactId>
  <version>1.0.0</version>
  <dependencies>
    <dependency>
      <groupId>com.github.junrar</groupId>
      <artifactId>junrar</artifactId>
      <version>8.1.2</version>
    </dependency>
  </dependencies>
</project>""",
                encoding="utf-8",
            )
            unrar_report = pathlib.Path(tmp) / "unrar-report.md"
            rc_unrar = run_quiet(
                ["--root", str(root), "--m2-repo", str(m2), "--maven", "--report", str(unrar_report)]
            )
            self.assertEqual(1, rc_unrar, "Licença UnRAR não-OSI deve falhar o gate após Decisão 1.A")
            unrar_text = unrar_report.read_text(encoding="utf-8")
            self.assertIn("LicenseRef-UnRAR", unrar_text)
            self.assertIn("Falhas: 1", unrar_text)

    def test_unaudited_gradle_dependency_fails_gate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp) / "repo"
            (root / "android/app").mkdir(parents=True)
            (root / "android/app/build.gradle").write_text(
                "dependencies {\n  implementation 'com.unknown:mystery:2.0.0'\n}\n",
                encoding="utf-8",
            )
            rc = run_quiet(["--root", str(root), "--gradle"])
            self.assertEqual(1, rc, "Dependência Gradle não auditada deve falhar o gate")


if __name__ == "__main__":
    unittest.main()
