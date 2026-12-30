# SPDX-License-Identifier: MIT
"""Compute the installer version and release notes from the checked-out Git history."""

import argparse
from dataclasses import dataclass
from pathlib import Path
import re
import subprocess

TAG = re.compile(r"v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)")
HEADER = re.compile(r"^([a-z]+)(?:\([^()]+\))?(!)?:\s", re.IGNORECASE)
BREAKING = re.compile(r"^BREAKING[ -]CHANGE:", re.MULTILINE)
SKIP = "[skip release]"
EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"
MIN_RELEASE = (1, 0, 0)
INITIAL = MIN_RELEASE
SLOGAN = "TouEmu, o emulador da nostalgia"

NON_RELEASE_KINDS = frozenset({"docs", "chore", "ci", "style", "test"})
MODULES = frozenset({
    "core", "gba", "gbc", "nes", "nds", "n64", "3ds", "gamecube", "ui", "android",
})
IGNORED_FILES = frozenset({"LICENSE", ".gitignore", ".gitattributes"})

# Limiares de incremento automático pelo tamanho das alterações de código (excluindo docs/Markdown)
MAJOR_MIN_LINES = 4000
MAJOR_MIN_FILES = 25
MAJOR_MIN_MODULES = 4
MINOR_MIN_LINES = 250
MINOR_MULTI_FILE_COUNT = 10
MINOR_MULTI_FILE_LINES = 100
MINOR_MULTI_MODULE_COUNT = 3
MINOR_MULTI_MODULE_LINES = 150

BUMP_NAMES = {0: "nenhum", 1: "patch", 2: "minor", 3: "major"}


@dataclass(frozen=True)
class Commit:
    short_sha: str
    subject: str
    message: str

    @property
    def skipped(self) -> bool:
        return SKIP in self.message.lower()

    @property
    def kind(self) -> str:
        header = HEADER.match(self.subject)
        return header[1].lower() if header else ""

    @property
    def breaking(self) -> bool:
        header = HEADER.match(self.subject)
        return bool(
            (header and header[2])
            or BREAKING.search(self.message)
            or "[major]" in self.message.lower()
        )

    @property
    def bump(self) -> int:
        if self.skipped:
            return 0
        lowered = self.message.lower()
        if self.breaking:
            return 3
        if self.kind == "feat" or "[minor]" in lowered:
            return 2
        if self.kind in {"fix", "perf", "refactor"} or "[patch]" in lowered:
            return 1
        return 0

    @property
    def is_non_release_only(self) -> bool:
        if self.skipped or self.breaking:
            return False
        lowered = self.message.lower()
        if "[minor]" in lowered or "[patch]" in lowered:
            return False
        return self.kind in NON_RELEASE_KINDS


@dataclass(frozen=True)
class DiffStats:
    code_files: int = 0
    binary_files: int = 0
    lines_added: int = 0
    lines_deleted: int = 0
    ignored_files: int = 0
    modules: tuple[str, ...] = ()

    @property
    def total_lines(self) -> int:
        return self.lines_added + self.lines_deleted

    @property
    def module_count(self) -> int:
        return len(self.modules)


@dataclass(frozen=True)
class BumpDecision:
    bump: int
    commit_bump: int
    size_bump: int
    graduated: bool
    reason: str


def git(*args: str) -> str:
    return subprocess.check_output(
        ["git", *args], encoding="utf-8", errors="replace"
    )


def latest_tag() -> tuple[int, int, int] | None:
    return max(
        (tuple(map(int, match.groups()))
         for name in git("tag", "--list", "v*").splitlines()
         if (match := TAG.fullmatch(name))),
        default=None,
    )


def commits_since(tag: str | None) -> list[Commit]:
    revision = f"{tag}..HEAD" if tag else "HEAD"
    fields = git("log", "-z", "--format=%h%x00%s%x00%B", revision).split("\0")
    return [Commit(*fields[i:i + 3]) for i in range(0, len(fields) - 1, 3)]


def normalize_path(path: str) -> str:
    cleaned = path.strip().replace("\\", "/")
    while cleaned.startswith("./"):
        cleaned = cleaned[2:]
    return cleaned


def is_ignored_path(path: str) -> bool:
    cleaned = normalize_path(path)
    if not cleaned:
        return True
    if cleaned.lower().endswith(".md"):
        return True
    if cleaned.startswith("docs/"):
        return True
    return cleaned in IGNORED_FILES


def module_for_path(path: str) -> str | None:
    cleaned = normalize_path(path)
    if not cleaned:
        return None
    top = cleaned.split("/", 1)[0]
    return top if top in MODULES else None


def _resolve_text_rename(path: str) -> str:
    if " => " not in path:
        return path
    if "{" in path and "}" in path:
        prefix, rest = path.split("{", 1)
        body, suffix = rest.split("}", 1)
        if " => " in body:
            _, new_part = body.split(" => ", 1)
            combined = f"{prefix}{new_part}{suffix}"
            return combined.replace("//", "/")
    return path.split(" => ", 1)[1]


def parse_numstat(raw: str) -> DiffStats:
    code_files = 0
    binary_files = 0
    lines_added = 0
    lines_deleted = 0
    ignored_files = 0
    modules: set[str] = set()

    entries: list[tuple[str, str, str]] = []
    if "\0" in raw:
        tokens = raw.split("\0")
        i = 0
        while i < len(tokens):
            token = tokens[i]
            if not token:
                i += 1
                continue
            parts = token.split("\t", 2)
            if len(parts) < 3:
                i += 1
                continue
            added_s, deleted_s, path_s = parts
            if path_s == "":
                if i + 2 >= len(tokens):
                    break
                entries.append((added_s, deleted_s, tokens[i + 2]))
                i += 3
            else:
                entries.append((added_s, deleted_s, path_s))
                i += 1
    else:
        for line in raw.splitlines():
            if not line.strip():
                continue
            parts = line.split("\t", 2)
            if len(parts) < 3:
                continue
            added_s, deleted_s, path_s = parts
            entries.append((added_s, deleted_s, _resolve_text_rename(path_s)))

    for added_s, deleted_s, path in entries:
        if is_ignored_path(path):
            ignored_files += 1
            continue
        code_files += 1
        if added_s == "-" or deleted_s == "-":
            binary_files += 1
        else:
            lines_added += int(added_s)
            lines_deleted += int(deleted_s)
        mod = module_for_path(path)
        if mod:
            modules.add(mod)

    return DiffStats(
        code_files=code_files,
        binary_files=binary_files,
        lines_added=lines_added,
        lines_deleted=lines_deleted,
        ignored_files=ignored_files,
        modules=tuple(sorted(modules)),
    )


def diff_stats_since(tag: str | None) -> DiffStats:
    base_ref = tag if tag else EMPTY_TREE
    raw = git("-c", "core.quotepath=false", "diff", "--numstat", "-z", "-M", f"{base_ref}..HEAD")
    return parse_numstat(raw)


def bump_from_size(stats: DiffStats) -> int:
    if stats.code_files == 0:
        return 0
    total = stats.total_lines
    if (
        total >= MAJOR_MIN_LINES
        and stats.code_files >= MAJOR_MIN_FILES
        and stats.module_count >= MAJOR_MIN_MODULES
    ):
        return 3
    if (
        total >= MINOR_MIN_LINES
        or (stats.code_files >= MINOR_MULTI_FILE_COUNT and total >= MINOR_MULTI_FILE_LINES)
        or (stats.module_count >= MINOR_MULTI_MODULE_COUNT and total >= MINOR_MULTI_MODULE_LINES)
    ):
        return 2
    return 1


def effective_bump(
    previous: tuple[int, int, int] | None,
    commits: list[Commit],
    stats: DiffStats,
) -> BumpDecision:
    active = [commit for commit in commits if not commit.skipped]
    if not active:
        return BumpDecision(0, 0, 0, False, "nenhum commit elegível desde a última tag")

    commit_bump = max((commit.bump for commit in active), default=0)
    size_bump = bump_from_size(stats)

    if all(commit.is_non_release_only for commit in active):
        return BumpDecision(
            0, 0, size_bump, False,
            "apenas commits de manutenção sem release (docs/chore/ci/style/test)",
        )

    if stats.code_files == 0 and commit_bump == 0:
        return BumpDecision(0, 0, 0, False, "apenas arquivos de documentação ou ignorados")

    final_bump = max(commit_bump, size_bump)
    graduated = final_bump > 0 and (previous is None or previous < MIN_RELEASE)

    if graduated:
        origin = f"graduação para a série {version_string(MIN_RELEASE)}+"
    elif size_bump > commit_bump:
        origin = f"tamanho das alterações ({BUMP_NAMES[size_bump]})"
    elif commit_bump > size_bump:
        origin = f"mensagem de commit ({BUMP_NAMES[commit_bump]})"
    else:
        origin = f"tamanho das alterações e commits ({BUMP_NAMES[final_bump]})"

    return BumpDecision(final_bump, commit_bump, size_bump, graduated, origin)


def next_version(base: tuple[int, int, int] | None, bump: int) -> tuple[int, int, int]:
    if base is None:
        return MIN_RELEASE
    if bump <= 0:
        return base
    if base < MIN_RELEASE:
        return MIN_RELEASE
    major, minor, patch = base
    if bump == 3:
        return major + 1, 0, 0
    if bump == 2:
        return major, minor + 1, 0
    return major, minor, patch + 1


def version_string(version: tuple[int, int, int]) -> str:
    return ".".join(map(str, version))


def notes(
    version: str,
    commits: list[Commit],
    stats: DiffStats | None = None,
    decision: BumpDecision | None = None,
    previous_tag: str | None = None,
) -> str:
    groups: dict[str, list[str]] = {
        "Recursos": [],
        "Correções": [],
        "Melhorias": [],
        "Outras alterações": [],
    }
    for commit in commits:
        group = {
            "feat": "Recursos",
            "fix": "Correções",
            "perf": "Melhorias",
            "refactor": "Melhorias",
        }.get(commit.kind, "Outras alterações")
        groups[group].append(f"- {commit.subject} (`{commit.short_sha}`)")
    lines = [f"# TouEmu {version}", "", SLOGAN]
    if stats is not None and decision is not None:
        range_label = f"`{previous_tag}..HEAD`" if previous_tag else "histórico inicial (`HEAD`)"
        modules_label = ", ".join(f"`{m}`" for m in stats.modules) if stats.modules else "raiz/infra"
        bin_note = f", {stats.binary_files} binário(s)" if stats.binary_files else ""
        lines.extend([
            "",
            "## Resumo do versionamento",
            "",
            f"- Intervalo analisado: {range_label}",
            (
                f"- Tamanho das alterações de código: {stats.code_files} arquivo(s){bin_note}, "
                f"+{stats.lines_added} / -{stats.lines_deleted} linhas "
                f"({stats.total_lines} no total), módulos: {modules_label}"
            ),
            (
                f"- Incremento calculado: **{BUMP_NAMES[decision.bump]}** "
                f"(motivo: {decision.reason}; tamanho={BUMP_NAMES[decision.size_bump]}, "
                f"commits={BUMP_NAMES[decision.commit_bump]})"
            ),
        ])
    for group, changes in groups.items():
        if changes:
            lines.extend(["", f"## {group}", "", *changes])
    return "\n".join(lines) + "\n"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--notes", type=Path, required=True)
    parser.add_argument("--can-publish", action="store_true")
    args = parser.parse_args()

    previous = latest_tag()
    tag = f"v{version_string(previous)}" if previous else None
    commits = commits_since(tag)
    stats = diff_stats_since(tag)
    decision = effective_bump(previous, commits, stats)
    bump = decision.bump

    can_publish = args.can_publish
    if can_publish and tag:
        result = subprocess.run(["git", "merge-base", "--is-ancestor", tag, "HEAD"], check=False)
        if result.returncode > 1:
            result.check_returncode()
        if result.returncode == 1:
            print(f"Publicação pulada. A última tag {tag} está fora do histórico deste commit.")
            can_publish = False
    if can_publish and SKIP in git("log", "-1", "--format=%B", "HEAD").lower():
        can_publish = False

    calculated = next_version(previous, bump)
    major, minor, patch = calculated
    if major > 255 or minor > 255 or patch > 999:
        parser.error("Versão fora dos limites de empacotamento do Windows ou Android.")
    version = version_string(calculated)
    publish = can_publish and bump > 0
    if args.can_publish and not bump:
        print(f"Publicação pulada. Motivo: {decision.reason}.")
    print(
        f"Base: {tag or 'sem tag'}. Build: {version}. Publicação: {publish}. "
        f"Alterações: {stats.code_files} arq., +{stats.lines_added}/-{stats.lines_deleted} linhas, "
        f"módulos={list(stats.modules)}. Decisão: {BUMP_NAMES[bump]} ({decision.reason})."
    )
    with args.output.open("a", encoding="utf-8") as output:
        print(f"version={version}", file=output)
        print(f"publish={str(publish).lower()}", file=output)
    args.notes.write_text(
        notes(version, commits, stats=stats, decision=decision, previous_tag=tag),
        encoding="utf-8",
    )


if __name__ == "__main__":
    main()
