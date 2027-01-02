#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Idempotent SPDX header manager for TouEmu's own source files.

Applies or verifies ``SPDX-License-Identifier: MIT`` only on original TouEmu
source trees, strictly skipping third-party dependencies, generated targets,
Gradle wrapper files, and license/font resource assets.
"""

from __future__ import annotations

import argparse
import pathlib
import sys

OWN_SOURCE_ROOTS = (
    "core/src",
    "gba/src",
    "gbc/src",
    "nes/src",
    "nds/src",
    "n64/src",
    "3ds/src",
    "gamecube/src",
    "ui/src",
    "android/app/src",
    ".github/scripts",
    "tools",
)

OWN_SINGLE_FILES = (
    "android/app/build.gradle",
    "android/settings.gradle",
)

SKIP_PARTS = {
    ".git",
    "target",
    "build",
    "BIOS",
    "Vulkan",
    "__pycache__",
    "licenses",
    "font",
}

HEADER_BY_SUFFIX = {
    ".java": "// SPDX-License-Identifier: MIT",
    ".gradle": "// SPDX-License-Identifier: MIT",
    ".c": "/* SPDX-License-Identifier: MIT */",
    ".h": "/* SPDX-License-Identifier: MIT */",
    ".cmake": "# SPDX-License-Identifier: MIT",
    ".py": "# SPDX-License-Identifier: MIT",
    ".sh": "# SPDX-License-Identifier: MIT",
    ".ps1": "# SPDX-License-Identifier: MIT",
}


def header_for(path: pathlib.Path) -> str | None:
    if path.name in ("CMakeLists.txt", "rebrand"):
        return "# SPDX-License-Identifier: MIT"
    return HEADER_BY_SUFFIX.get(path.suffix)


def iter_own_files(root: pathlib.Path) -> list[pathlib.Path]:
    found: list[pathlib.Path] = []
    seen: set[pathlib.Path] = set()
    for rel in OWN_SOURCE_ROOTS:
        base = root / rel
        if not base.exists():
            continue
        for p in sorted(base.rglob("*")):
            if not p.is_file():
                continue
            if any(part in SKIP_PARTS for part in p.relative_to(root).parts):
                continue
            if header_for(p) is None:
                continue
            if p not in seen:
                seen.add(p)
                found.append(p)
    for rel in OWN_SINGLE_FILES:
        p = root / rel
        if p.is_file() and header_for(p) is not None and p not in seen:
            seen.add(p)
            found.append(p)
    return found


def has_spdx(text: str) -> bool:
    head = "\n".join(text.splitlines()[:5])
    return "SPDX-License-Identifier:" in head


def insert_header(text: str, header: str) -> str:
    newline = "\r\n" if "\r\n" in text else "\n"
    if text.startswith("\ufeff"):
        text = text[1:]
    if text.startswith("#!"):
        lines = text.splitlines(keepends=True)
        first = lines[0]
        rest = "".join(lines[1:])
        return first + header + newline + rest
    return header + newline + text


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Apply or check SPDX MIT headers on TouEmu source files.")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true", help="Fail if any own source file lacks SPDX header.")
    mode.add_argument("--apply", action="store_true", help="Insert SPDX header where missing.")
    parser.add_argument("--root", type=pathlib.Path, default=pathlib.Path(__file__).resolve().parents[1])
    args = parser.parse_args(argv)

    root = args.root.resolve()
    files = iter_own_files(root)
    missing: list[pathlib.Path] = []
    updated = 0

    for path in files:
        header = header_for(path)
        assert header is not None
        text = path.read_text(encoding="utf-8")
        if has_spdx(text):
            continue
        missing.append(path)
        if args.apply:
            path.write_text(insert_header(text, header), encoding="utf-8")
            updated += 1

    if args.check:
        if missing:
            for p in missing:
                print(f"MISSING SPDX: {p.relative_to(root)}")
            print(f"Total missing: {len(missing)}/{len(files)}")
            return 1
        print(f"SPDX_CHECK_OK ({len(files)} own files verified)")
        return 0

    print(f"SPDX_APPLY_OK (updated={updated}, total={len(files)})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
