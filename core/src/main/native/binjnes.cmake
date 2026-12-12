# Fetch only the core sources and license. The full upstream tree includes game assets and a test ROM.
set(binjnes_commit e2f5871a28ff189daa82b70be9324a42e2aaf9fd)
if(BINJNES_SOURCE)
    set(binjnes_directory "${BINJNES_SOURCE}")
else()
    set(binjnes_directory "${CMAKE_CURRENT_BINARY_DIR}/binjnes-source")
    file(MAKE_DIRECTORY "${binjnes_directory}/src")
endif()

function(binjnes_file name sha256)
    set(destination "${binjnes_directory}/${name}")
    if(BINJNES_SOURCE)
        file(SHA256 "${destination}" digest)
        if(NOT digest STREQUAL sha256)
            message(FATAL_ERROR "SHA-256 inesperado para ${destination}")
        endif()
    else()
        file(DOWNLOAD "https://raw.githubusercontent.com/binji/binjnes/${binjnes_commit}/${name}"
            "${destination}" EXPECTED_HASH "SHA256=${sha256}" TLS_VERIFY ON TIMEOUT 60)
    endif()
endfunction()

binjnes_file(LICENSE 85a646746fecd24ea3dcfdfe814a614419826a2119048e69f09b5c62a6b1e420)
binjnes_file(src/emulator.c 7ab92e2104e31f769d7dc86d9c1120082fefaee1d1ee789dbde30b58b84a9a9d)
binjnes_file(src/emulator.h 5b53df6baa1d52e983a08e5d2c6061ab94077e654ce075a8e38010f064b1af30)
binjnes_file(src/common.c b6d446b0defa1e4cfc7349d0c1590fb177e27c347386d4a33e9d061e688f1120)
binjnes_file(src/common.h b6bb16a9dfb480002ae71f39af650273f304124c04b248b160aca0de9cbd83d4)
binjnes_file(src/cartdb.c afcbdaababde3863b6da0be699c105d20b05f8e61f4da741d8df234482b92ebe)
binjnes_file(src/cartdb.h 4aa8b7a78f04a0e456cee68a33ba926f097a515ea93d44dad59b3bf4c7d03399)
binjnes_file(src/cartdb.inc.h 03849e3872bd907a2556351ff3d521586d2538374c216c984fb740aea7bf102a)
binjnes_file(src/memory.h 01e8ee44eea4bd085b29a66774fec4ddaee1c5b3f7f5c8d749396330ae06c7d2)
binjnes_file(src/vec.h 9d19520817f2790089057d1c272edf803717ff16912bd1204ff84fd7dd5d027a)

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
    binjnes_replace(vector_header "  unsigned __int128 u128;\n" "")
    file(CONFIGURE OUTPUT "${binjnes_generated}/vec.h" CONTENT "${vector_header}" @ONLY)
endif()

file(READ "${binjnes_source}/emulator.c" source)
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
