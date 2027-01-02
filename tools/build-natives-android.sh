#!/usr/bin/env bash
# SPDX-License-Identifier: MIT
# Reproducible native core builder for Android (arm64-v8a, armeabi-v7a, x86_64)
# producing libtouemu_mgba.so, libtouemu_nes.so and libtouemu_vk.so using the pinned Android NDK.
# Also satisfies LGPL-2.1 §6(a) relinking of blip_buf for Android APKs.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NATIVE_SRC="$ROOT_DIR/core/src/main/native"
BUILD_ROOT="$ROOT_DIR/android/app/build/reproducible-natives"
ABIS="arm64-v8a,armeabi-v7a,x86_64"
ANDROID_API="33"
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
MGBA_ARCHIVE=""
MGBA_SHA256=""
ALLOW_CUSTOM_MGBA=0
BINJNES_SOURCE=""
DRY_RUN=0

usage() {
  cat <<'EOF'
Uso: tools/build-natives-android.sh [opções]

Compila libtouemu_mgba.so, libtouemu_nes.so e libtouemu_vk.so para Android (API 33+)
usando o Android NDK 28.2.13676358 (ou --ndk).

Opções:
  --ndk DIR               Caminho do Android NDK (padrão: $ANDROID_NDK_HOME ou $ANDROID_HOME/ndk/28.2.13676358)
  --abis LISTA            Lista separada por vírgula (padrão: arm64-v8a,armeabi-v7a,x86_64)
  --api NIVEL             API Android mínima (padrão: 33)
  --mgba-archive PATH     Tarball local de mGBA (ou versão customizada para relinkagem LGPL-2.1 §6(a))
  --mgba-sha256 HASH      SHA-256 do tarball acima
  --allow-custom-mgba     Calcula automaticamente o SHA-256 de --mgba-archive customizado
  --binjnes-source DIR    Diretório local do binjnes fixado
  --build-dir DIR         Diretório de build (padrão: android/app/build/reproducible-natives)
  --dry-run               Mostra os comandos CMake por ABI sem executar
  -h, --help              Exibe esta ajuda
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --ndk) NDK_DIR="$2"; shift 2 ;;
    --abis) ABIS="$2"; shift 2 ;;
    --api) ANDROID_API="$2"; shift 2 ;;
    --mgba-archive) MGBA_ARCHIVE="$2"; shift 2 ;;
    --mgba-sha256) MGBA_SHA256="$2"; shift 2 ;;
    --allow-custom-mgba) ALLOW_CUSTOM_MGBA=1; shift ;;
    --binjnes-source) BINJNES_SOURCE="$2"; shift 2 ;;
    --build-dir) BUILD_ROOT="$2"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Opção desconhecida: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ -z "$NDK_DIR" ]]; then
  SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
  NDK_DIR="$SDK_ROOT/ndk/28.2.13676358"
fi
TOOLCHAIN="$NDK_DIR/build/cmake/android.toolchain.cmake"

if [[ "$DRY_RUN" -eq 0 && ! -f "$TOOLCHAIN" ]]; then
  echo "ERRO: android.toolchain.cmake não encontrado em $TOOLCHAIN." >&2
  echo "Instale o NDK 28.2.13676358 ou informe --ndk /caminho/do/ndk." >&2
  exit 1
fi

extra_args=()
if [[ -n "$MGBA_ARCHIVE" ]]; then
  extra_args+=("-DMGBA_ARCHIVE=$MGBA_ARCHIVE")
  if [[ -n "$MGBA_SHA256" ]]; then
    extra_args+=("-DMGBA_ARCHIVE_SHA256=$MGBA_SHA256")
  elif [[ "$ALLOW_CUSTOM_MGBA" -eq 1 ]]; then
    if [[ ! -f "$MGBA_ARCHIVE" ]]; then
      echo "ERRO: arquivo --mgba-archive não encontrado: $MGBA_ARCHIVE" >&2
      exit 1
    fi
    MGBA_SHA256="$(sha256sum "$MGBA_ARCHIVE" | awk '{print $1}')"
    extra_args+=("-DMGBA_ARCHIVE_SHA256=$MGBA_SHA256")
  fi
fi
if [[ -n "$BINJNES_SOURCE" ]]; then
  extra_args+=("-DBINJNES_SOURCE=$BINJNES_SOURCE")
fi

jobs="$(nproc 2>/dev/null || echo 2)"
IFS=',' read -r -a abi_list <<< "$ABIS"

for abi in "${abi_list[@]}"; do
  abi_build="$BUILD_ROOT/$abi"
  cmake_args=(
    -S "$NATIVE_SRC"
    -B "$abi_build"
    -DCMAKE_BUILD_TYPE=RelWithDebInfo
    "-DCMAKE_TOOLCHAIN_FILE=$TOOLCHAIN"
    "-DANDROID_ABI=$abi"
    "-DANDROID_PLATFORM=android-$ANDROID_API"
    "${extra_args[@]}"
  )
  if [[ "$DRY_RUN" -eq 1 ]]; then
    printf '[%s] cmake' "$abi"
    printf ' %q' "${cmake_args[@]}"
    printf '\n'
    printf '[%s] cmake --build %q --target touemu_mgba touemu_nes touemu_vk --parallel %q\n' "$abi" "$abi_build" "$jobs"
  else
    cmake "${cmake_args[@]}"
    cmake --build "$abi_build" --target touemu_mgba touemu_nes touemu_vk --parallel "$jobs"
    echo "=== Bibliotecas nativas Android ($abi) ==="
    sha256sum "$abi_build/libtouemu_mgba.so" "$abi_build/libtouemu_nes.so" "$abi_build/libtouemu_vk.so"
  fi
done
