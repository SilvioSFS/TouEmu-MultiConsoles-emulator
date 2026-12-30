# SPDX-License-Identifier: MIT
# Fetch only the core sources and license. The full upstream tree includes game assets and a test ROM.
set(binjnes_commit e2f5871a28ff189daa82b70be9324a42e2aaf9fd)
if(BINJNES_SOURCE)
    set(binjnes_directory "${BINJNES_SOURCE}")
else()
    set(binjnes_directory "${CMAKE_CURRENT_BINARY_DIR}/binjnes-source")
    file(MAKE_DIRECTORY "${binjnes_directory}/src")
endif()

set(binjnes_manifest
    "LICENSE|85a646746fecd24ea3dcfdfe814a614419826a2119048e69f09b5c62a6b1e420"
    "src/emulator.c|7ab92e2104e31f769d7dc86d9c1120082fefaee1d1ee789dbde30b58b84a9a9d"
    "src/emulator.h|5b53df6baa1d52e983a08e5d2c6061ab94077e654ce075a8e38010f064b1af30"
    "src/common.c|b6d446b0defa1e4cfc7349d0c1590fb177e27c347386d4a33e9d061e688f1120"
    "src/common.h|b6bb16a9dfb480002ae71f39af650273f304124c04b248b160aca0de9cbd83d4"
    "src/cartdb.c|afcbdaababde3863b6da0be699c105d20b05f8e61f4da741d8df234482b92ebe"
    "src/cartdb.h|4aa8b7a78f04a0e456cee68a33ba926f097a515ea93d44dad59b3bf4c7d03399"
    "src/cartdb.inc.h|03849e3872bd907a2556351ff3d521586d2538374c216c984fb740aea7bf102a"
    "src/memory.h|01e8ee44eea4bd085b29a66774fec4ddaee1c5b3f7f5c8d749396330ae06c7d2"
    "src/vec.h|9d19520817f2790089057d1c272edf803717ff16912bd1204ff84fd7dd5d027a"
)

function(binjnes_hash_matches path expected out_var)
    if(EXISTS "${path}")
        file(SHA256 "${path}" actual)
        if(actual STREQUAL expected)
            set(${out_var} TRUE PARENT_SCOPE)
            return()
        endif()
    endif()
    set(${out_var} FALSE PARENT_SCOPE)
endfunction()

function(binjnes_download_with_retry url destination expected_sha256 out_ok out_err)
    set(last_err "")
    foreach(attempt RANGE 1 4)
        file(REMOVE "${destination}")
        set(dl_args "${url}" "${destination}" TLS_VERIFY ON TIMEOUT 60 STATUS dl_status)
        if(NOT expected_sha256 STREQUAL "")
            list(APPEND dl_args EXPECTED_HASH "SHA256=${expected_sha256}")
        endif()
        file(DOWNLOAD ${dl_args})
        list(GET dl_status 0 dl_code)
        list(GET dl_status 1 dl_msg)
        if(dl_code EQUAL 0)
            if(expected_sha256 STREQUAL "")
                set(${out_ok} TRUE PARENT_SCOPE)
                set(${out_err} "" PARENT_SCOPE)
                return()
            endif()
            binjnes_hash_matches("${destination}" "${expected_sha256}" hash_ok)
            if(hash_ok)
                set(${out_ok} TRUE PARENT_SCOPE)
                set(${out_err} "" PARENT_SCOPE)
                return()
            endif()
            set(last_err "SHA-256 divergente apos download de ${url}")
        else()
            set(last_err "[${dl_code}] ${dl_msg}")
        endif()
        file(REMOVE "${destination}")
        if(attempt LESS 4)
            message(STATUS "binjnes: tentativa ${attempt}/4 falhou para ${url} (${last_err}); tentando novamente...")
            execute_process(COMMAND "${CMAKE_COMMAND}" -E sleep ${attempt})
        endif()
    endforeach()
    set(${out_ok} FALSE PARENT_SCOPE)
    set(${out_err} "${last_err}" PARENT_SCOPE)
endfunction()

function(binjnes_populate_from_tarball)
    set(tarball "${CMAKE_CURRENT_BINARY_DIR}/binjnes-${binjnes_commit}.tar.gz")
    set(extract_dir "${CMAKE_CURRENT_BINARY_DIR}/binjnes-extract")
    set(tar_url "https://codeload.github.com/binji/binjnes/tar.gz/${binjnes_commit}")
    binjnes_download_with_retry("${tar_url}" "${tarball}" "" tar_ok tar_err)
    if(NOT tar_ok)
        message(STATUS "binjnes: download do tarball (${tar_url}) falhou (${tar_err}); usando fallback por arquivo.")
        return()
    endif()
    file(REMOVE_RECURSE "${extract_dir}")
    file(MAKE_DIRECTORY "${extract_dir}")
    file(ARCHIVE_EXTRACT INPUT "${tarball}" DESTINATION "${extract_dir}")
    set(root_dir "${extract_dir}/binjnes-${binjnes_commit}")
    if(EXISTS "${root_dir}")
        foreach(entry IN LISTS binjnes_manifest)
            string(REPLACE "|" ";" parts "${entry}")
            list(GET parts 0 name)
            list(GET parts 1 sha256)
            set(src_file "${root_dir}/${name}")
            set(dst_file "${binjnes_directory}/${name}")
            if(EXISTS "${src_file}")
                get_filename_component(dst_parent "${dst_file}" DIRECTORY)
                file(MAKE_DIRECTORY "${dst_parent}")
                configure_file("${src_file}" "${dst_file}" COPYONLY)
            endif()
        endforeach()
    endif()
    file(REMOVE_RECURSE "${extract_dir}")
    file(REMOVE "${tarball}")
endfunction()

if(NOT BINJNES_SOURCE)
    set(binjnes_missing FALSE)
    foreach(entry IN LISTS binjnes_manifest)
        string(REPLACE "|" ";" parts "${entry}")
        list(GET parts 0 name)
        list(GET parts 1 sha256)
        binjnes_hash_matches("${binjnes_directory}/${name}" "${sha256}" already_ok)
        if(NOT already_ok)
            set(binjnes_missing TRUE)
            break()
        endif()
    endforeach()
    if(binjnes_missing)
        # Prefer single tarball fetch from codeload (avoids 10x raw.githubusercontent.com rate limits in CI)
        binjnes_populate_from_tarball()
    endif()
endif()

foreach(entry IN LISTS binjnes_manifest)
    string(REPLACE "|" ";" parts "${entry}")
    list(GET parts 0 name)
    list(GET parts 1 sha256)
    set(destination "${binjnes_directory}/${name}")
    binjnes_hash_matches("${destination}" "${sha256}" file_ok)
    if(NOT file_ok)
        if(BINJNES_SOURCE)
            if(NOT EXISTS "${destination}")
                message(FATAL_ERROR "Arquivo binjnes ausente em BINJNES_SOURCE: ${destination}")
            endif()
            message(FATAL_ERROR "SHA-256 inesperado para ${destination}")
        else()
            set(raw_url "https://raw.githubusercontent.com/binji/binjnes/${binjnes_commit}/${name}")
            binjnes_download_with_retry("${raw_url}" "${destination}" "${sha256}" dl_ok dl_err)
            if(NOT dl_ok)
                message(FATAL_ERROR "Falha ao baixar ${name} do binjnes (${raw_url}): ${dl_err}")
            endif()
        endif()
    endif()
endforeach()

set(binjnes_source "${binjnes_directory}/src")
set(binjnes_generated "${CMAKE_CURRENT_BINARY_DIR}/binjnes")
file(MAKE_DIRECTORY "${binjnes_generated}")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
    "${binjnes_source}/emulator.c" "${binjnes_source}/emulator.h")

function(binjnes_replace variable old new)
    string(FIND "${${variable}}" "${old}" offset)
    if(offset EQUAL -1)
        message(FATAL_ERROR "Trecho esperado do código-fonte binjnes ausente: ${old}")
    endif()
    string(REPLACE "${old}" "${new}" updated "${${variable}}")
    set(${variable} "${updated}" PARENT_SCOPE)
endfunction()

file(READ "${binjnes_source}/emulator.h" header)
string(REPLACE "\r\n" "\n" header "${header}")
binjnes_replace(header "bool allow_simulataneous_dpad_opposites;"
    "bool allow_simulataneous_dpad_opposites;\n  u8 muted_channels;")
binjnes_replace(header "EmulatorConfig config;" [=[
EmulatorConfig config;
  unsigned game_genie_count;
  struct { u16 address; u8 value; int compare; } game_genie[64];]=])
file(CONFIGURE OUTPUT "${binjnes_generated}/emulator.h" CONTENT "${header}" @ONLY)

if(ANDROID_ABI STREQUAL "armeabi-v7a")
    # The ARMv7 compiler supports the vector operations, but not this unused scalar member.
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${binjnes_source}/vec.h")
    file(READ "${binjnes_source}/vec.h" vector_header)
    string(REPLACE "\r\n" "\n" vector_header "${vector_header}")
    binjnes_replace(vector_header "  unsigned __int128 u128;\n" "")
    file(CONFIGURE OUTPUT "${binjnes_generated}/vec.h" CONTENT "${vector_header}" @ONLY)
endif()

file(READ "${binjnes_source}/emulator.c" source)
string(REPLACE "\r\n" "\n" source "${source}")
binjnes_replace(source "static inline u8 rom_read(E *e, u16 addr) {" [=[
static inline u8 game_genie_read(E* e, u16 address, u8 original) {
  for (unsigned i = 0; i < e->game_genie_count; ++i) {
    if (e->game_genie[i].address == address &&
        (e->game_genie[i].compare < 0 || e->game_genie[i].compare == original)) {
      return e->game_genie[i].value;
    }
  }
  return original;
}

static inline u8 rom_read(E *e, u16 addr) {]=])
binjnes_replace(source "return e->s.c.open_bus = e->prg_rom_map[(addr >> 13) & 3][addr & 0x1fff];"
    "return e->s.c.open_bus = game_genie_read(e, addr, e->prg_rom_map[(addr >> 13) & 3][addr & 0x1fff]);")
binjnes_replace(source "return c->open_bus = e->mapper_read(e, addr);\n    }\n    return rom_read(e, addr);"
    "return c->open_bus = game_genie_read(e, addr, e->mapper_read(e, addr));\n    }\n    return rom_read(e, addr);")
# Mute at the mixer to preserve timers, envelopes, DMA and IRQs in the emulated APU.
binjnes_replace(source "if (a->update & 0b11) {" [=[
for (int track = 0; track < 4; ++track) {
      if (e->config.muted_channels & (1 << track)) {
        sampvol.af32[track] = 0;
      }
    }
    if (a->update & 0b11) {]=])
binjnes_replace(source "a->dmcout;\n      a->tridmc_mixed"
    "((e->config.muted_channels & (1 << 4)) ? 0 : a->dmcout);\n      a->tridmc_mixed")

# Releasing a core must also free its PCM storage.
binjnes_replace(source "CHECK(SUCCESS(set_rom_file_data(e, &init->rom)));"
    "CHECK(e != NULL);\n  CHECK(SUCCESS(set_rom_file_data(e, &init->rom)));")
binjnes_replace(source "xfree(e->ppu_steps);\n    xfree(e);"
    "xfree(e->audio_buffer.data);\n    xfree(e->ppu_steps);\n    xfree(e);")

# Correct the NES 2.0 CHR bank count and check the buffers before mapper initialization.
binjnes_replace(source "(flag9 & 0xf0) | file_data->data[5]"
    "((flag9 & 0xf0) << 4) | file_data->data[5]")
binjnes_replace(source "(flag6 & 4) != 0 &&\n                      (file_data->size & 8191) == kHeaderSize + kTrainerSize"
    "(flag6 & 4) != 0")
foreach(message IN ITEMS "Found in cartdb" "Found NES 2.0 header" "Found iNES header"
        "Found archaic iNES header" "system=%s" "prgrom:" "prgram:" "chrr*m:")
    binjnes_replace(source "printf(\"${message}" "LOG(\"${message}")
endforeach()
binjnes_replace(source "static const char* s_system_name[] = {" [=[
size_t prg_offset = (size_t)(ci->prg_data - file_data->data);
  size_t prg_size = (size_t)ci->prg8k_banks * 8192;
  size_t chr_size = (size_t)ci->chr1k_banks * 1024;
  CHECK_MSG(prg_size > 0 && prg_offset <= file_data->size &&
            prg_size <= file_data->size - prg_offset, "Invalid PRG size.\n");
  CHECK_MSG(ci->prgram_bytes <= sizeof e->s.c.prg_ram, "Invalid PRG RAM size.\n");
  CHECK_MSG(chr_size > 0 && (ci->chr_data == e->s.p.chr_ram
      ? chr_size <= sizeof e->s.p.chr_ram
      : chr_size <= file_data->size - prg_offset - prg_size), "Invalid CHR size.\n");

  static const char* s_system_name[] = {]=])
file(CONFIGURE OUTPUT "${binjnes_generated}/emulator.c" CONTENT "${source}" @ONLY)

add_library(touemu_nes SHARED nes_bridge.c "${binjnes_generated}/emulator.c"
    "${binjnes_source}/cartdb.c" "${binjnes_source}/common.c")
target_include_directories(touemu_nes PRIVATE ${JNI_INCLUDE_DIRS} "${binjnes_generated}" "${binjnes_source}")
target_compile_definitions(touemu_nes PRIVATE
    "$<$<C_COMPILER_ID:GNU>:BINJNES_GCC>"
    "$<$<C_COMPILER_ID:Clang,AppleClang>:BINJNES_CLANG>"
    "$<$<C_COMPILER_ID:MSVC>:BINJNES_MSVC;_CRT_SECURE_NO_WARNINGS>")
