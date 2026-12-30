# SPDX-License-Identifier: MIT
"""Unit tests for .github/scripts/prepare-release.py."""

import importlib.util
from pathlib import Path
import unittest

SCRIPT_PATH = Path(__file__).with_name("prepare-release.py")
SPEC = importlib.util.spec_from_file_location("prepare_release", SCRIPT_PATH)
assert SPEC is not None and SPEC.loader is not None
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


def commit(subject: str, body: str = "", sha: str = "abc1234") -> object:
    message = subject if not body else f"{subject}\n\n{body}"
    return MOD.Commit(sha, subject, message)


class PrepareReleaseTest(unittest.TestCase):
    def test_graduates_from_0_x_tags_to_1_0_0(self) -> None:
        self.assertEqual((1, 0, 0), MOD.next_version(None, 0))
        self.assertEqual((1, 0, 0), MOD.next_version(None, 1))
        self.assertEqual((0, 10, 0), MOD.next_version((0, 10, 0), 0))
        self.assertEqual((1, 0, 0), MOD.next_version((0, 10, 0), 1))
        self.assertEqual((1, 0, 0), MOD.next_version((0, 10, 0), 2))
        self.assertEqual((1, 0, 0), MOD.next_version((0, 10, 0), 3))

    def test_semver_bumps_from_1_0_0_onward(self) -> None:
        self.assertEqual((1, 0, 0), MOD.next_version((1, 0, 0), 0))
        self.assertEqual((1, 0, 1), MOD.next_version((1, 0, 0), 1))
        self.assertEqual((1, 1, 0), MOD.next_version((1, 0, 0), 2))
        self.assertEqual((2, 0, 0), MOD.next_version((1, 0, 0), 3))
        self.assertEqual((1, 2, 4), MOD.next_version((1, 2, 3), 1))
        self.assertEqual((1, 3, 0), MOD.next_version((1, 2, 3), 2))
        self.assertEqual((2, 0, 0), MOD.next_version((1, 2, 3), 3))

    def test_parse_numstat_nul_and_renames_and_ignores_docs(self) -> None:
        raw = (
            "120\t30\tui/src/main/java/org/emu/ui/Main.java\0"
            "40\t10\t\0old/Name.java\0core/src/main/java/org/emu/core/New.java\0"
            "-\t-\tui/src/main/resources/icon.png\0"
            "900\t200\tdocs/ESTADO-DO-PROJETO.md\0"
            "50\t0\tREADME.md\0"
            "10\t2\tLICENSE\0"
            "5\t1\t.gitignore\0"
        )
        stats = MOD.parse_numstat(raw)
        self.assertEqual(3, stats.code_files)
        self.assertEqual(1, stats.binary_files)
        self.assertEqual(160, stats.lines_added)
        self.assertEqual(40, stats.lines_deleted)
        self.assertEqual(200, stats.total_lines)
        self.assertEqual(4, stats.ignored_files)
        self.assertEqual(("core", "ui"), stats.modules)

    def test_size_based_patch_minor_major_for_github_desktop_freeform_commits(self) -> None:
        # Comentário livre no GitHub Desktop (sem prefixo Conventional) + diff pequeno -> patch
        small = MOD.DiffStats(code_files=2, lines_added=40, lines_deleted=15, modules=("ui",))
        d_small = MOD.effective_bump((1, 0, 0), [commit("Corrige travamento no menu do GameCube")], small)
        self.assertEqual(1, d_small.bump)
        self.assertEqual((1, 0, 1), MOD.next_version((1, 0, 0), d_small.bump))

        # Comentário livre no GitHub Desktop + diff médio (>= 250 linhas) -> minor
        medium = MOD.DiffStats(code_files=4, lines_added=220, lines_deleted=60, modules=("nds", "ui"))
        d_medium = MOD.effective_bump((1, 0, 1), [commit("Melhora renderização 3D do DS")], medium)
        self.assertEqual(2, d_medium.bump)
        self.assertEqual((1, 1, 0), MOD.next_version((1, 0, 1), d_medium.bump))

        # Comentário livre no GitHub Desktop + 10 arquivos pequenos (ex.: 1 linha em 10 pom.xml) -> patch, não minor
        poms = MOD.DiffStats(
            code_files=10,
            lines_added=10,
            lines_deleted=10,
            modules=("core", "gba", "gbc", "nes", "nds", "n64", "3ds", "gamecube", "ui"),
        )
        d_poms = MOD.effective_bump((1, 0, 0), [commit("Ajusta versão nos pom.xml")], poms)
        self.assertEqual(1, d_poms.bump)

        # Comentário livre no GitHub Desktop + reforma massiva (>= 4000 linhas, >= 25 arquivos, >= 4 módulos) -> major
        huge = MOD.DiffStats(
            code_files=30,
            lines_added=3400,
            lines_deleted=850,
            modules=("core", "gamecube", "3ds", "ui", "android"),
        )
        d_huge = MOD.effective_bump((1, 3, 2), [commit("Reestruturação completa da engine 3D")], huge)
        self.assertEqual(3, d_huge.bump)
        self.assertEqual((2, 0, 0), MOD.next_version((1, 3, 2), d_huge.bump))

    def test_conventional_commits_and_manual_tags_combine_with_size(self) -> None:
        tiny = MOD.DiffStats(code_files=1, lines_added=8, lines_deleted=2, modules=("ui",))

        # feat: eleva para minor mesmo com poucas linhas (e aceita maiúscula do GitHub Desktop)
        d_feat = MOD.effective_bump((1, 0, 0), [commit("Feat(ui): adiciona atalho rápido")], tiny)
        self.assertEqual(2, d_feat.bump)
        self.assertEqual((1, 1, 0), MOD.next_version((1, 0, 0), d_feat.bump))

        # ! ou BREAKING CHANGE ou [major] eleva para major
        d_break = MOD.effective_bump((1, 2, 0), [commit("refactor!: novo formato de save")], tiny)
        self.assertEqual(3, d_break.bump)
        self.assertEqual((2, 0, 0), MOD.next_version((1, 2, 0), d_break.bump))

        d_tag = MOD.effective_bump((1, 2, 0), [commit("Grande virada [major]")], tiny)
        self.assertEqual(3, d_tag.bump)

        # fix: com alteração grande (>= 250 linhas) sobe para minor pelo tamanho
        big_fix = MOD.DiffStats(code_files=6, lines_added=280, lines_deleted=90, modules=("nds", "ui"))
        d_big_fix = MOD.effective_bump((1, 0, 0), [commit("fix(nds): corrige pipeline 3D inteiro")], big_fix)
        self.assertEqual(2, d_big_fix.bump)

    def test_non_release_and_skip_and_docs_only_do_not_publish(self) -> None:
        code_change = MOD.DiffStats(code_files=3, lines_added=300, lines_deleted=10, modules=("ui",))
        docs_only = MOD.DiffStats(code_files=0, ignored_files=5)

        # Apenas docs/chore/ci/style/test não dispara release mesmo mexendo em arquivos auxiliares
        d_ci = MOD.effective_bump((1, 0, 0), [commit("ci: ajusta runner Linux"), commit("chore: limpa script")], code_change)
        self.assertEqual(0, d_ci.bump)

        # [skip release] bloqueia
        d_skip = MOD.effective_bump((1, 0, 0), [commit("Ajuste interno [skip release]")], code_change)
        self.assertEqual(0, d_skip.bump)

        # Apenas docs/Markdown com comentário livre não dispara release
        d_docs = MOD.effective_bump((1, 0, 0), [commit("Atualiza README e documentação")], docs_only)
        self.assertEqual(0, d_docs.bump)

    def test_graduation_from_v0_10_0_records_summary_in_release_notes(self) -> None:
        stats = MOD.DiffStats(code_files=12, lines_added=540, lines_deleted=95, modules=("core", "ui", "android"))
        commits = [
            commit("feat(controls): suporte completo Bluetooth e GameSir Nova Lite", sha="1111111"),
            commit("Corrige versionamento para 1.0.0+", sha="2222222"),
        ]
        decision = MOD.effective_bump((0, 10, 0), commits, stats)
        self.assertTrue(decision.graduated)
        ver = MOD.version_string(MOD.next_version((0, 10, 0), decision.bump))
        self.assertEqual("1.0.0", ver)

        rendered = MOD.notes(ver, commits, stats=stats, decision=decision, previous_tag="v0.10.0")
        self.assertIn("# TouEmu 1.0.0", rendered)
        self.assertIn("## Resumo do versionamento", rendered)
        self.assertIn("`v0.10.0..HEAD`", rendered)
        self.assertIn("12 arquivo(s), +540 / -95 linhas (635 no total)", rendered)
        self.assertIn("graduação para a série 1.0.0+", rendered)
        self.assertIn("## Recursos", rendered)
        self.assertIn("## Outras alterações", rendered)


if __name__ == "__main__":
    unittest.main()
