"""Compute the installer version and release notes from the checked-out Git history."""

import argparse
from dataclasses import dataclass
from pathlib import Path
import re
import subprocess

TAG = re.compile(r"v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)")
HEADER = re.compile(r"^([a-z]+)(?:\([^()]+\))?(!)?:\s")
BREAKING = re.compile(r"^BREAKING[ -]CHANGE:", re.MULTILINE)
SKIP = "[skip release]"
INITIAL = (0, 1, 0)
SLOGAN = "TouEmu, o emulador da nostalgia"


@dataclass(frozen=True)
class Commit:
    short_sha: str
    subject: str
    message: str

    @property
    def kind(self) -> str:
        header = HEADER.match(self.subject)
        return header[1] if header else ""

    @property
    def bump(self) -> int:
        if SKIP in self.message.lower():
            return 0
        header = HEADER.match(self.subject)
        if (header and header[2]) or BREAKING.search(self.message):
            return 3
        if self.kind == "feat":
            return 2
        return int(self.kind in {"fix", "perf", "refactor"})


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


def next_version(base: tuple[int, int, int] | None, bump: int) -> tuple[int, int, int]:
    if base is None:
        return INITIAL
    major, minor, patch = base
    if bump == 3:
        return major + 1, 0, 0
    if bump == 2:
        return major, minor + 1, 0
    return major, minor, patch + bump


def version_string(version: tuple[int, int, int]) -> str:
    return ".".join(map(str, version))


def notes(version: str, commits: list[Commit]) -> str:
    groups: dict[str, list[str]] = {"Recursos": [], "Correções": [], "Outras alterações": []}
    for commit in commits:
        group = {"feat": "Recursos", "fix": "Correções"}.get(commit.kind, "Outras alterações")
        groups[group].append(f"- {commit.subject} (`{commit.short_sha}`)")
    lines = [f"# TouEmu {version}", "", SLOGAN]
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
    bump = max((commit.bump for commit in commits), default=0)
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
        print("Publicação pulada. Nenhum commit elegível desde a última tag.")
    print(f"Base: {tag or 'sem tag'}. Build: {version}. Publicação: {publish}.")
    with args.output.open("a", encoding="utf-8") as output:
        print(f"version={version}", file=output)
        print(f"publish={str(publish).lower()}", file=output)
    args.notes.write_text(notes(version, commits), encoding="utf-8")


if __name__ == "__main__":
    main()
