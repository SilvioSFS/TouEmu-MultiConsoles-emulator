#!/usr/bin/env bash
# SPDX-License-Identifier: MIT
# Reproducible native core builder for Linux (libtouemu_mgba.so, libtouemu_nes.so, libtouemu_vk.so).
# Also satisfies LGPL-2.1 §6(a) by allowing users to relink libtouemu_mgba with a custom blip_buf/mGBA archive.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NATIVE_SRC="$ROOT_DIR/core/src/main/native"
BUILD_DIR="$ROOT_DIR/core/target/native"
JAVA_OUTPUT="$ROOT_DIR/core/target/classes"
MGBA_ARCHIVE=""
MGBA_SHA256=""
BINJNES_SOURCE=""
DRY_RUN=0

usage() {
  cat <<'EOF'
Uso: tools/build-natives-linux.sh [opções]

Compila de forma reproduzível libtouemu_mgba.so, libtouemu_nes.so e libtouemu_vk.so no Linux.
Fontes fixados por padrão:
  - mGBA 0.10.5 (MPL-2.0, com blip_buf LGPL-2.1 e inih BSD-3-Clause)
    SHA-256: 91d6fbd32abcbdf030d58d3f562de25ebbc9d56040d513ff8e5c19bee9dacf14
  - binjnes commit e2f5871a28ff189daa82b70be9324a42e2aaf9fd (MIT, 10 arquivos com SHA-256)
  - touemu_vk.c (MIT, implementação própria sem SDK Vulkan)

Opções:
  --mgba-archive PATH     Tarball local de mGBA (ou versão modificada com outro blip_buf para relinkagem LGPL-2.1)
  --mgba-sha256 HASH      SHA-256 do tarball acima (opcional se usar --mgba-archive customizado; calculado se omitido com --allow-custom-mgba)
  --allow-custom-mgba     Calcula automaticamente o SHA-256 de --mgba-archive customizado (relinkagem LGPL-2.1 §6(a))
  --binjnes-source DIR    Diretório local contendo LICENSE e src/ do binjnes fixado
  --build-dir DIR         Diretório de build CMake (padrão: core/target/native)
  --output-dir DIR        Diretório de saída de classes/recursos (padrão: core/target/classes)
  --dry-run               Mostra os comandos CMake sem executar
  -h, --help              Exibe esta ajuda
EOF
}

ALLOW_CUSTOM_MGBA=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --mgba-archive) MGBA_ARCHIVE="$2"; shift 2 ;;
    --mgba-sha256) MGBA_SHA256="$2"; shift 2 ;;
    --allow-custom-mgba) ALLOW_CUSTOM_MGBA=1; shift ;;
    --binjnes-source) BINJNES_SOURCE="$2"; shift 2 ;;
    --build-dir) BUILD_DIR="$2"; shift 2 ;;
    --output-dir) JAVA_OUTPUT="$2"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Opção desconhecida: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ -z "${JAVA_HOME:-}" ]]; then
  if command -v javac >/dev/null 2>&1; then
    JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
    export JAVA_HOME
  else
    echo "ERRO: defina JAVA_HOME apontando para um JDK completo (com include/jni.h)." >&2
    exit 1
  fi
fi

cmake_args=(
  -S "$NATIVE_SRC"
  -B "$BUILD_DIR"
  -DCMAKE_BUILD_TYPE=Release
  "-DJAVA_OUTPUT=$JAVA_OUTPUT"
)

if [[ -n "$MGBA_ARCHIVE" ]]; then
  cmake_args+=("-DMGBA_ARCHIVE=$MGBA_ARCHIVE")
  if [[ -n "$MGBA_SHA256" ]]; then
    cmake_args+=("-DMGBA_ARCHIVE_SHA256=$MGBA_SHA256")
  elif [[ "$ALLOW_CUSTOM_MGBA" -eq 1 ]]; then
    if [[ ! -f "$MGBA_ARCHIVE" ]]; then
      echo "ERRO: arquivo --mgba-archive não encontrado: $MGBA_ARCHIVE" >&2
      exit 1
    fi
    MGBA_SHA256="$(sha256sum "$MGBA_ARCHIVE" | awk '{print $1}')"
    cmake_args+=("-DMGBA_ARCHIVE_SHA256=$MGBA_SHA256")
  fi
fi

if [[ -n "$BINJNES_SOURCE" ]]; then
  cmake_args+=("-DBINJNES_SOURCE=$BINJNES_SOURCE")
fi

jobs="$(nproc 2>/dev/null || echo 2)"
if [[ "$DRY_RUN" -eq 1 ]]; then
  printf 'JAVA_HOME=%s\n' "$JAVA_HOME"
  printf 'cmake'
  printf ' %q' "${cmake_args[@]}"
  printf '\n'
  printf 'cmake --build %q --target touemu_mgba touemu_nes touemu_vk --parallel %q\n' "$BUILD_DIR" "$jobs"
  exit 0
fi

cmake "${cmake_args[@]}"
cmake --build "$BUILD_DIR" --target touemu_mgba touemu_nes touemu_vk --parallel "$jobs"

out_dir="$JAVA_OUTPUT/org/emu/core/native"
echo "=== Bibliotecas nativas geradas (Linux) ==="
sha256sum "$out_dir/libtouemu_mgba.so" "$out_dir/libtouemu_nes.so" "$out_dir/libtouemu_vk.so"
