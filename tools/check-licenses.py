#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Automated license audit gate for TouEmu (Maven, Gradle, and native C/CMake).

Inspects all Maven POMs (direct + transitive via local .m2 repository),
Android Gradle build scripts, and CMake native sources. Fails with non-zero
exit code if any unknown, copyleft-incompatible, or unapproved license appears.
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass

MAVEN_NS = {"m": "http://maven.apache.org/POM/4.0.0"}

# Permissive licenses always allowed for runtime/compile dependencies
RUNTIME_ALLOWED_SPDX = {
    "MIT",
    "BSD-2-Clause",
    "BSD-3-Clause",
    "ISC",
    "Zlib",
    "Unlicense",
    "CC0-1.0",
    "Apache-2.0",
}

# Additional licenses allowed strictly for test/build-only scopes (never distributed)
TEST_ONLY_ALLOWED_SPDX = RUNTIME_ALLOWED_SPDX | {
    "EPL-2.0",
    "EPL-1.0",
}

# No non-OSI Maven/Gradle exceptions remain after removing junrar (Decision 1.A).
DOCUMENTED_EXCEPTIONS: dict[tuple[str, str], str] = {}

# Audited Gradle dependencies/plugins (verified in docs/AUDITORIA-DE-LICENCAS.md)
KNOWN_GRADLE_LICENSES: dict[tuple[str, str], tuple[str, str]] = {
    ("junit", "junit"): ("EPL-1.0", "test"),
    ("org.hamcrest", "hamcrest-core"): ("BSD-3-Clause", "test"),
    ("com.android.application", "plugin"): ("Apache-2.0", "build"),
}

# Audited native C/C++ components pinned in core/src/main/native/{CMakeLists.txt,binjnes.cmake}
ALLOWED_NATIVE_COMPONENTS = {
    "mgba": ("0.10.5", "MPL-2.0", "exceção documentada (biblioteca nativa separada)"),
    "blip_buf": ("0.10.5 (embutido no mGBA)", "LGPL-2.1", "exceção documentada (relinkável via código aberto §6(a))"),
    "inih": ("0.10.5 (embutido no mGBA)", "BSD-3-Clause", "compatível com MIT"),
    "binjnes": ("e2f5871a", "MIT", "compatível com MIT"),
    "touemu_vk": ("local", "MIT", "código próprio MIT"),
}


@dataclass(frozen=True)
class AuditRecord:
    ecosystem: str
    coord: str
    version: str
    scope: str
    origin: str
    spdx: str
    status: str
    reason: str


def normalize_license(name: str, url: str) -> str:
    combined = f"{name} {url}".lower()
    if "unrar" in combined:
        return "LicenseRef-UnRAR"
    if "agpl" in combined or "affero" in combined:
        return "AGPL-unknown"
    if "lgpl" in combined or "lesser general public" in combined:
        if "2.1" in combined:
            return "LGPL-2.1"
        if "3" in combined:
            return "LGPL-3.0"
        return "LGPL-unknown"
    if "classpath" in combined and ("gpl" in combined or "general public" in combined):
        return "GPL-2.0-with-classpath-exception"
    if re.search(r"\bgpl\b|general public license", combined):
        if "3" in combined:
            return "GPL-3.0-only"
        if "2" in combined:
            return "GPL-2.0-only"
        return "GPL-unknown"
    if "mpl" in combined or "mozilla public" in combined:
        return "MPL-2.0" if "2.0" in combined else "MPL-unknown"
    if "epl-2.0" in combined or "epl-v20" in combined or "eclipse public license v2.0" in combined or "eclipse public license 2.0" in combined:
        return "EPL-2.0"
    if "epl-1.0" in combined or "epl-v10" in combined or "eclipse public license 1.0" in combined or "eclipse public license v1.0" in combined:
        return "EPL-1.0"
    if "apache" in combined and ("2.0" in combined or "2" in combined):
        return "Apache-2.0"
    if "bsd-3" in combined or "3-clause" in combined or "new bsd" in combined or "lwjgl.org/license" in combined:
        return "BSD-3-Clause"
    if "bsd-2" in combined or "2-clause" in combined or "simplified bsd" in combined:
        return "BSD-2-Clause"
    if "zlib" in combined:
        return "Zlib"
    if "isc" in combined:
        return "ISC"
    if "unlicense" in combined:
        return "Unlicense"
    if "cc0" in combined:
        return "CC0-1.0"
    if re.search(r"\bmit\b", combined):
        return "MIT"
    return f"UNKNOWN({name or url or 'missing'})"


def _read_pom(m2_repo: pathlib.Path, g: str, a: str, v: str) -> ET.Element | None:
    p = m2_repo / pathlib.Path(*g.split(".")) / a / v / f"{a}-{v}.pom"
    if not p.is_file():
        return None
    return ET.parse(p).getroot()


def _resolve_props(root: ET.Element, m2_repo: pathlib.Path) -> dict[str, str]:
    props: dict[str, str] = {}
    parent = root.find("m:parent", MAVEN_NS)
    if parent is not None:
        pg = (parent.findtext("m:groupId", "", MAVEN_NS) or "").strip()
        pa = (parent.findtext("m:artifactId", "", MAVEN_NS) or "").strip()
        pv = (parent.findtext("m:version", "", MAVEN_NS) or "").strip()
        proot = _read_pom(m2_repo, pg, pa, pv)
        if proot is not None:
            props.update(_resolve_props(proot, m2_repo))
        props["project.parent.version"] = pv
        props["project.groupId"] = pg
        props["project.version"] = pv
    gid = root.findtext("m:groupId", None, MAVEN_NS)
    ver = root.findtext("m:version", None, MAVEN_NS)
    if gid:
        props["project.groupId"] = gid.strip()
    if ver:
        props["project.version"] = ver.strip()
    pnode = root.find("m:properties", MAVEN_NS)
    if pnode is not None:
        for child in pnode:
            tag = child.tag.split("}")[-1]
            props[tag] = (child.text or "").strip()
    return props


def _sub(val: str, props: dict[str, str]) -> str:
    if not val:
        return ""
    for _ in range(5):
        changed = False
        for k, v in props.items():
            tok = "${" + k + "}"
            if tok in val:
                val = val.replace(tok, v)
                changed = True
        if not changed:
            break
    return val.strip()


def _extract_pom_licenses(g: str, a: str, v: str, m2_repo: pathlib.Path, depth: int = 0) -> list[str]:
    if depth > 6:
        return ["UNKNOWN(parent-cycle)"]
    root = _read_pom(m2_repo, g, a, v)
    if root is None:
        return ["UNKNOWN(pom-not-found)"]
    found: list[str] = []
    for lic in root.findall("m:licenses/m:license", MAVEN_NS):
        name = (lic.findtext("m:name", "", MAVEN_NS) or "").strip()
        url = (lic.findtext("m:url", "", MAVEN_NS) or "").strip()
        found.append(normalize_license(name, url))
    if found:
        return found
    parent = root.find("m:parent", MAVEN_NS)
    if parent is not None:
        pg = (parent.findtext("m:groupId", "", MAVEN_NS) or "").strip()
        pa = (parent.findtext("m:artifactId", "", MAVEN_NS) or "").strip()
        pv = (parent.findtext("m:version", "", MAVEN_NS) or "").strip()
        return _extract_pom_licenses(pg, pa, pv, m2_repo, depth + 1)
    return ["UNKNOWN(no-license-element)"]


def _collect_dm(root: ET.Element, props: dict[str, str], m2_repo: pathlib.Path, dm: dict[tuple[str, str], str], depth: int = 0) -> None:
    if depth > 6:
        return
    parent = root.find("m:parent", MAVEN_NS)
    if parent is not None:
        pg = (parent.findtext("m:groupId", "", MAVEN_NS) or "").strip()
        pa = (parent.findtext("m:artifactId", "", MAVEN_NS) or "").strip()
        pv = (parent.findtext("m:version", "", MAVEN_NS) or "").strip()
        proot = _read_pom(m2_repo, pg, pa, pv)
        if proot is not None:
            _collect_dm(proot, props, m2_repo, dm, depth + 1)
    for d in root.findall("m:dependencyManagement/m:dependencies/m:dependency", MAVEN_NS):
        dg = _sub(d.findtext("m:groupId", "", MAVEN_NS) or "", props)
        da = _sub(d.findtext("m:artifactId", "", MAVEN_NS) or "", props)
        dv = _sub(d.findtext("m:version", "", MAVEN_NS) or "", props)
        ds = _sub(d.findtext("m:scope", "", MAVEN_NS) or "", props)
        if ds == "import" and dv:
            broot = _read_pom(m2_repo, dg, da, dv)
            if broot is not None:
                bprops = _resolve_props(broot, m2_repo)
                _collect_dm(broot, bprops, m2_repo, dm, depth + 1)
        elif dv:
            dm[(dg, da)] = dv


def _deps_of(root: ET.Element, props: dict[str, str], m2_repo: pathlib.Path, include_test: bool) -> list[tuple[str, str, str, str]]:
    dm: dict[tuple[str, str], str] = {}
    _collect_dm(root, props, m2_repo, dm)
    out: list[tuple[str, str, str, str]] = []
    # Main dependencies + profile dependencies
    dep_lists = [root.findall("m:dependencies/m:dependency", MAVEN_NS)]
    for prof in root.findall("m:profiles/m:profile", MAVEN_NS):
        dep_lists.append(prof.findall("m:dependencies/m:dependency", MAVEN_NS))
    for deps in dep_lists:
        for d in deps:
            opt = (d.findtext("m:optional", "false", MAVEN_NS) or "false").strip().lower() == "true"
            if opt:
                continue
            scope = _sub(d.findtext("m:scope", "compile", MAVEN_NS) or "compile", props) or "compile"
            if scope == "test" and not include_test:
                continue
            if scope == "provided":
                continue
            dg = _sub(d.findtext("m:groupId", "", MAVEN_NS) or "", props)
            da = _sub(d.findtext("m:artifactId", "", MAVEN_NS) or "", props)
            dv = _sub(d.findtext("m:version", "", MAVEN_NS) or "", props) or dm.get((dg, da), "")
            out.append((dg, da, dv, scope))
    return out


def evaluate_policy(g: str, a: str, scope: str, spdx_list: list[str]) -> tuple[str, str]:
    allowed_set = TEST_ONLY_ALLOWED_SPDX if scope in ("test", "build") else RUNTIME_ALLOWED_SPDX
    # Dual-licensed artifacts pass if ANY license in the POM satisfies the allowlist
    for lic in spdx_list:
        if lic in allowed_set:
            return ("PASS", "compatível com MIT" if lic in RUNTIME_ALLOWED_SPDX else "permitida apenas em teste/build")
    exc = DOCUMENTED_EXCEPTIONS.get((g, a))
    if exc and exc in spdx_list:
        return ("WARN", f"exceção documentada ({exc}) — ver docs/AUDITORIA-DE-LICENCAS.md")
    return ("FAIL", f"licença não permitida para escopo {scope}: {', '.join(spdx_list)}")


def audit_maven(root: pathlib.Path, m2_repo: pathlib.Path) -> list[AuditRecord]:
    root_pom_path = root / "pom.xml"
    if not root_pom_path.is_file():
        return []
    root_pom = ET.parse(root_pom_path).getroot()
    root_props = _resolve_props(root_pom, m2_repo)
    root_group = root_props.get("project.groupId", "org.emu")

    pom_files = [root_pom_path]
    for mod in root_pom.findall("m:modules/m:module", MAVEN_NS):
        if mod.text:
            mp = root / mod.text.strip() / "pom.xml"
            if mp.is_file():
                pom_files.append(mp)

    queue: list[tuple[str, str, str, str, str]] = []
    for pf in pom_files:
        r = ET.parse(pf).getroot()
        props = dict(root_props)
        props.update(_resolve_props(r, m2_repo))
        mod_name = pf.parent.name if pf != root_pom_path else "root"
        for g, a, v, s in _deps_of(r, props, m2_repo, include_test=True):
            if g == root_group:
                continue
            queue.append((g, a, v, s, f"direta ({mod_name})"))

    visited: dict[tuple[str, str, str], AuditRecord] = {}
    while queue:
        g, a, v, scope, origin = queue.pop(0)
        key = (g, a, v)
        if key in visited:
            # If previously visited only as test, upgrade to compile/runtime if referenced there
            prev = visited[key]
            if prev.scope == "test" and scope != "test":
                pass
            else:
                continue
        spdx_list = _extract_pom_licenses(g, a, v, m2_repo)
        status, reason = evaluate_policy(g, a, scope, spdx_list)
        visited[key] = AuditRecord(
            ecosystem="Maven",
            coord=f"{g}:{a}",
            version=v or "?",
            scope=scope,
            origin=origin,
            spdx=" OR ".join(dict.fromkeys(spdx_list)),
            status=status,
            reason=reason,
        )
        dep_root = _read_pom(m2_repo, g, a, v)
        if dep_root is not None:
            dep_props = _resolve_props(dep_root, m2_repo)
            for dg, da, dv, ds in _deps_of(dep_root, dep_props, m2_repo, include_test=False):
                eff_scope = "test" if scope == "test" else ds
                if (dg, da, dv) not in visited:
                    queue.append((dg, da, dv, eff_scope, f"transitiva (via {a})"))

    return sorted(visited.values(), key=lambda r: (r.scope, r.coord, r.version))


def audit_gradle(root: pathlib.Path) -> list[AuditRecord]:
    gradle_file = root / "android/app/build.gradle"
    if not gradle_file.is_file():
        return []
    text = gradle_file.read_text(encoding="utf-8")
    # Strip single-line comments
    clean = re.sub(r"//.*", "", text)
    records: list[AuditRecord] = []

    # Plugins
    for m in re.finditer(r"id\s+['\"]([^'\"]+)['\"]\s+version\s+['\"]([^'\"]+)['\"]", clean):
        pid, ver = m.group(1), m.group(2)
        known = KNOWN_GRADLE_LICENSES.get((pid, "plugin"))
        if known:
            spdx, scope = known
            status, reason = evaluate_policy(pid, "plugin", scope, [spdx])
        else:
            spdx, scope = "UNKNOWN(unregistered-gradle-plugin)", "build"
            status, reason = "FAIL", f"plugin Gradle não auditado: {pid}:{ver}"
        records.append(AuditRecord("Gradle", pid, ver, scope, "plugin (android/app)", spdx, status, reason))

    # Dependencies
    dep_pattern = re.compile(
        r"\b(implementation|api|runtimeOnly|compileOnly|testImplementation|androidTestImplementation)\s*\(?\s*['\"]([^:'\"]+):([^:'\"]+):([^'\"]+)['\"]"
    )
    for m in dep_pattern.finditer(clean):
        cfg, g, a, v = m.group(1), m.group(2), m.group(3), m.group(4)
        scope = "test" if "test" in cfg.lower() else "runtime"
        known = KNOWN_GRADLE_LICENSES.get((g, a))
        if known:
            spdx, _ = known
            status, reason = evaluate_policy(g, a, scope, [spdx])
        else:
            spdx = "UNKNOWN(unregistered-gradle-dep)"
            status, reason = "FAIL", f"dependência Gradle não auditada: {g}:{a}:{v}"
        records.append(AuditRecord("Gradle", f"{g}:{a}", v, scope, f"{cfg} (android/app)", spdx, status, reason))

    return records


def audit_native(root: pathlib.Path) -> list[AuditRecord]:
    cmake_file = root / "core/src/main/native/CMakeLists.txt"
    binjnes_file = root / "core/src/main/native/binjnes.cmake"
    records: list[AuditRecord] = []

    if not cmake_file.is_file() or not binjnes_file.is_file():
        return [AuditRecord("Native", "CMakeLists.txt", "-", "runtime", "core/native", "UNKNOWN", "FAIL", "CMakeLists.txt ou binjnes.cmake ausente")]

    cmake_txt = cmake_file.read_text(encoding="utf-8")
    binjnes_txt = binjnes_file.read_text(encoding="utf-8")

    # Verify FetchContent_Declare only pulls audited components
    for m in re.finditer(r"FetchContent_Declare\s*\(\s*([A-Za-z0-9_\-]+)", cmake_txt):
        comp = m.group(1).lower()
        if comp not in ALLOWED_NATIVE_COMPONENTS:
            records.append(AuditRecord("Native", comp, "?", "runtime", "CMake FetchContent", "UNKNOWN", "FAIL", f"FetchContent não auditado: {comp}"))

    # Verify pinned SHA-256 for mGBA and binjnes
    if "URL_HASH SHA256=" not in cmake_txt:
        records.append(AuditRecord("Native", "mgba", "0.10.5", "runtime", "CMakeLists.txt", "MPL-2.0", "FAIL", "mGBA sem URL_HASH SHA256 fixado"))
    else:
        records.append(AuditRecord("Native", "mgba", "0.10.5", "runtime", "libtouemu_mgba (JNI)", "MPL-2.0", "WARN", "exceção documentada (MPL-2.0 por arquivo, código-fonte fixado por SHA-256)"))
        records.append(AuditRecord("Native", "blip_buf (em mGBA)", "0.10.5", "runtime", "libtouemu_mgba (estático)", "LGPL-2.1", "WARN", "exceção documentada (LGPL-2.1 §6(a) cumprido via build aberto reproduzível)"))
        records.append(AuditRecord("Native", "inih (em mGBA)", "0.10.5", "runtime", "libtouemu_mgba (estático)", "BSD-3-Clause", "PASS", "compatível com MIT"))

    if "set(binjnes_commit " not in binjnes_txt or "SHA256=" not in binjnes_txt:
        records.append(AuditRecord("Native", "binjnes", "?", "runtime", "binjnes.cmake", "MIT", "FAIL", "binjnes sem commit ou SHA256 fixado"))
    else:
        records.append(AuditRecord("Native", "binjnes", "e2f5871a", "runtime", "libtouemu_nes (JNI)", "MIT", "PASS", "compatível com MIT"))

    if "touemu_vk.c" in cmake_txt:
        records.append(AuditRecord("Native", "touemu_vk", "1.0.0", "runtime", "libtouemu_vk (JNI)", "MIT", "PASS", "código próprio MIT (sem SDK Vulkan)"))

    return records


def format_report(records: list[AuditRecord]) -> str:
    lines = [
        "# Relatório Automático de Verificação de Licenças (TouEmu)",
        "",
        "| Ecossistema | Componente | Versão | Escopo | Origem | Licença (SPDX) | Veredito | Observação |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for r in records:
        lines.append(
            f"| {r.ecosystem} | `{r.coord}` | `{r.version}` | `{r.scope}` | {r.origin} | `{r.spdx}` | **{r.status}** | {r.reason} |"
        )
    fails = [r for r in records if r.status == "FAIL"]
    warns = [r for r in records if r.status == "WARN"]
    lines.append("")
    lines.append(f"Total verificado: {len(records)} | Aprovados: {len(records) - len(fails) - len(warns)} | Exceções documentadas: {len(warns)} | Falhas: {len(fails)}")
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="TouEmu CI license audit gate (Maven, Gradle, Native).")
    parser.add_argument("--root", type=pathlib.Path, default=pathlib.Path(__file__).resolve().parents[1])
    parser.add_argument("--m2-repo", type=pathlib.Path, default=pathlib.Path.home() / ".m2/repository")
    parser.add_argument("--maven", action="store_true", help="Audit Maven direct and transitive dependencies.")
    parser.add_argument("--gradle", action="store_true", help="Audit Android Gradle dependencies and plugins.")
    parser.add_argument("--native", action="store_true", help="Audit CMake native dependencies.")
    parser.add_argument("--report", type=pathlib.Path, help="Optional Markdown report output path.")
    args = parser.parse_args(argv)

    if not (args.maven or args.gradle or args.native):
        args.maven = args.gradle = args.native = True

    root = args.root.resolve()
    records: list[AuditRecord] = []
    if args.maven:
        records.extend(audit_maven(root, args.m2_repo.resolve()))
    if args.gradle:
        records.extend(audit_gradle(root))
    if args.native:
        records.extend(audit_native(root))

    report = format_report(records)
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(report, encoding="utf-8")

    fails = [r for r in records if r.status == "FAIL"]
    warns = [r for r in records if r.status == "WARN"]
    if fails:
        print(report)
        for f in fails:
            print(f"::error::Licença não permitida em {f.ecosystem} {f.coord}:{f.version} ({f.spdx}) — {f.reason}", file=sys.stderr)
        return 1

    print(f"LICENSE_AUDIT_OK (checked={len(records)}, documented_exceptions={len(warns)}, failures=0)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
