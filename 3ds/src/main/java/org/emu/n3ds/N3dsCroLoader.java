// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Clean-room Nintendo 3DS {@code ldr:ro} (CRS / CRO0) dynamic module loader and relocator,
 * implemented strictly from public 3dbrew {@code RO_Services} and {@code CRO0} format specifications.
 * Maps CRO modules into ARM11 userland virtual memory, rebases header tables, applies ARM ELF
 * internal/external relocations, and resolves named/indexed/anonymous imports across the static
 * CRS module and loaded CROs.
 */
public final class N3dsCroLoader {
    private static final int CRO0_MAGIC = 0x304F_5243; // "CRO0"

    private static final class LoadedModule {
        final String name;
        final int baseAddr;
        final int size;
        final boolean isCrs;
        final int[] segAddrs;
        final int[] indexedExports;
        final Map<String, Integer> namedExports = new HashMap<>();

        LoadedModule(String name, int baseAddr, int size, boolean isCrs, int[] segAddrs, int[] indexedExports) {
            this.name = name;
            this.baseAddr = baseAddr;
            this.size = size;
            this.isCrs = isCrs;
            this.segAddrs = segAddrs;
            this.indexedExports = indexedExports;
        }

        int decodeTag(int tag) {
            int seg = tag & 0xF;
            int off = tag >>> 4;
            if (seg < segAddrs.length && segAddrs[seg] != 0) {
                return segAddrs[seg] + off;
            }
            return 0;
        }
    }

    private final N3dsMemory mem;
    private final Map<String, LoadedModule> modulesByName = new LinkedHashMap<>();
    private final List<LoadedModule> modulesByAddr = new ArrayList<>();
    private final Map<String, Integer> globalExports = new HashMap<>();
    private LoadedModule crsModule;
    private int loadedCount;

    public N3dsCroLoader(N3dsMemory mem) {
        this.mem = mem;
    }

    public void reset() {
        modulesByName.clear();
        modulesByAddr.clear();
        globalExports.clear();
        crsModule = null;
        loadedCount = 0;
    }

    public int loadedModuleCount() {
        return loadedCount;
    }

    /** Handles {@code ldr:ro} {@code Initialize (0x0001)} by registering the static CRS module. */
    public boolean initializeCrs(int crsBuf, int crsSize, int crsAddr) {
        if (crsBuf == 0 || crsSize < 0x140) return false;
        int target = crsAddr != 0 ? crsAddr : crsBuf;
        if (target != crsBuf) {
            mem.mapRange(target, crsSize);
            byte[] data = new byte[crsSize];
            mem.readBytes(crsBuf, data, 0, crsSize);
            mem.writeBytes(target, data, 0, crsSize);
        }
        if (mem.read32(target + 0x80) != CRO0_MAGIC) return false;
        crsModule = registerModule(target, crsSize, true, 0, 0, 0, 0);
        return crsModule != null;
    }

    /** Handles {@code ldr:ro} {@code LoadCRO (0x0004)} / {@code LoadCRO_New (0x0009)}. */
    public int loadCro(int croBuf, int croAddr, int croSize,
                       int dataBuf, int dataSize, int bssBuf, int bssSize, boolean autoLink) {
        if (croBuf == 0 || croAddr == 0 || croSize < 0x140) return 0;
        mem.mapRange(croAddr, croSize);
        if (croAddr != croBuf) {
            byte[] data = new byte[croSize];
            mem.readBytes(croBuf, data, 0, croSize);
            mem.writeBytes(croAddr, data, 0, croSize);
        }
        if (bssBuf != 0 && bssSize > 0) {
            mem.mapRange(bssBuf, bssSize);
            mem.zeroRange(bssBuf, bssSize);
        }
        if (dataBuf != 0 && dataSize > 0) {
            mem.mapRange(dataBuf, dataSize);
        }
        if (mem.read32(croAddr + 0x80) != CRO0_MAGIC) return croSize;

        LoadedModule mod = registerModule(croAddr, croSize, false, dataBuf, dataSize, bssBuf, bssSize);
        if (mod == null) return croSize;
        loadedCount++;

        // Apply internal relocations and resolve imports from CRS and already-loaded CROs
        applyInternalRelocations(mod);
        if (autoLink) {
            resolveImports(mod);
            // Reverse-link: patch any previously loaded modules (including static.crs!) importing from this newly loaded CRO
            for (LoadedModule existing : modulesByAddr) {
                if (existing != mod) {
                    resolveImportsFromSource(existing, mod);
                }
            }
        }
        int fixedSize = mem.read32(croAddr + 0x98);
        return fixedSize > 0 ? fixedSize : croSize;
    }

    /** Handles {@code ldr:ro} {@code UnloadCRO (0x0005)}. */
    public void unloadCro(int croAddr) {
        for (int i = 0; i < modulesByAddr.size(); i++) {
            LoadedModule m = modulesByAddr.get(i);
            if (m.baseAddr == croAddr && !m.isCrs) {
                modulesByAddr.remove(i);
                modulesByName.remove(m.name);
                break;
            }
        }
    }

    private LoadedModule registerModule(int base, int size, boolean isCrs,
                                        int dataBuf, int dataSize, int bssBuf, int bssSize) {
        // Rebase header table offset fields (per 3dbrew CRO0 header +0x84..+0x130)
        int[] rebaseHeaderOffsets = {
                0x84, 0xB0, 0xB8, 0xC0, 0xC8, 0xD0, 0xD8, 0xE0, 0xE8,
                0xF0, 0xF8, 0x100, 0x108, 0x110, 0x118, 0x120, 0x128, 0x130
        };
        for (int off : rebaseHeaderOffsets) {
            int val = mem.read32(base + off);
            if (val != 0 && val < size) {
                mem.write32(base + off, base + val);
            }
        }

        // Parse & rebase segment table (12 bytes per entry: offset, size, id)
        int segTable = mem.read32(base + 0xC8);
        int segNum = Math.min(16, Math.max(0, mem.read32(base + 0xCC)));
        int[] segAddrs = new int[Math.max(4, segNum)];
        for (int i = 0; i < segNum; i++) {
            int entry = segTable + i * 12;
            int segOff = mem.read32(entry);
            int segSize = mem.read32(entry + 4);
            int segId = mem.read32(entry + 8);
            int addr;
            if (isCrs) {
                // Static CRS segments refer to the main .code binary mapped at 0x00100000
                addr = (segOff != 0 && segOff < 0x0010_0000) ? (N3dsMemory.CODE_BASE + segOff) : segOff;
                if (segId == 0 && addr == 0) addr = N3dsMemory.CODE_BASE;
            } else if (segId == 2 && dataBuf != 0) {
                addr = dataBuf;
                if (segOff != 0 && segSize > 0 && segOff < size) {
                    int copyLen = Math.min(segSize, dataSize > 0 ? dataSize : segSize);
                    byte[] tmp = new byte[copyLen];
                    mem.readBytes(base + segOff, tmp, 0, copyLen);
                    mem.writeBytes(dataBuf, tmp, 0, copyLen);
                }
            } else if (segId == 3 && bssBuf != 0) {
                addr = bssBuf;
            } else {
                addr = (segOff != 0 && segOff < size) ? (base + segOff) : segOff;
            }
            if (i < segAddrs.length) segAddrs[i] = addr;
            mem.write32(entry, addr);
        }

        // Per 3dbrew CRO0, +0xA0..+0xAC (nnroControlObject_, OnLoad, OnExit, OnUnresolved) remain segment tags
        // for nn::ro userland code; only table offset fields above are rebased.

        int namePtr = mem.read32(base + 0xC0);
        int nameLen = Math.min(128, Math.max(0, mem.read32(base + 0xC4)));
        String name = namePtr != 0 ? readCString(namePtr, nameLen > 0 ? nameLen : 64) : (isCrs ? "static.crs" : "cro_" + Integer.toHexString(base));

        // Rebase export named symbol table and collect exports
        int expNamedTable = mem.read32(base + 0xD0);
        int expNamedNum = Math.min(65536, Math.max(0, mem.read32(base + 0xD4)));
        int expIdxTable = mem.read32(base + 0xD8);
        int expIdxNum = Math.min(65536, Math.max(0, mem.read32(base + 0xDC)));

        int[] indexedExports = new int[expIdxNum];
        for (int i = 0; i < expIdxNum; i++) {
            int tag = mem.read32(expIdxTable + i * 4);
            indexedExports[i] = decodeTag(segAddrs, tag);
        }

        LoadedModule mod = new LoadedModule(name, base, size, isCrs, segAddrs, indexedExports);
        for (int i = 0; i < expNamedNum; i++) {
            int e = expNamedTable + i * 8;
            int symNameOff = mem.read32(e);
            int symTag = mem.read32(e + 4);
            if (symNameOff != 0 && symNameOff < size) {
                symNameOff += base;
                mem.write32(e, symNameOff);
            }
            if (symNameOff != 0) {
                String symName = readCString(symNameOff, 256);
                int symAddr = mod.decodeTag(symTag);
                if (!symName.isEmpty() && symAddr != 0) {
                    mod.namedExports.put(symName, symAddr);
                    globalExports.put(symName, symAddr);
                }
            }
        }

        // Rebase import tables' internal offsets so subsequent relocations and runtime lookups see virtual pointers
        rebaseImportTables(base, size);

        modulesByName.put(name, mod);
        modulesByAddr.add(mod);
        return mod;
    }

    private void rebaseImportTables(int base, int size) {
        int impModTable = mem.read32(base + 0xF0);
        int impModNum = Math.min(1024, Math.max(0, mem.read32(base + 0xF4)));
        for (int i = 0; i < impModNum; i++) {
            int e = impModTable + i * 20;
            rebasePtrField(e + 0, base, size);  // module name
            rebasePtrField(e + 4, base, size);  // indexed symbol table
            rebasePtrField(e + 12, base, size); // anonymous symbol table
            int idxTbl = mem.read32(e + 4);
            int idxNum = Math.min(65536, Math.max(0, mem.read32(e + 8)));
            for (int j = 0; j < idxNum; j++) rebasePtrField(idxTbl + j * 8 + 4, base, size);
            int anonTbl = mem.read32(e + 12);
            int anonNum = Math.min(65536, Math.max(0, mem.read32(e + 16)));
            for (int j = 0; j < anonNum; j++) rebasePtrField(anonTbl + j * 8 + 4, base, size);
        }

        int impNamedTable = mem.read32(base + 0x100);
        int impNamedNum = Math.min(65536, Math.max(0, mem.read32(base + 0x104)));
        for (int i = 0; i < impNamedNum; i++) {
            int e = impNamedTable + i * 8;
            rebasePtrField(e + 0, base, size);
            rebasePtrField(e + 4, base, size);
        }

        int staticAnonTable = mem.read32(base + 0x120);
        int staticAnonNum = Math.min(65536, Math.max(0, mem.read32(base + 0x124)));
        for (int i = 0; i < staticAnonNum; i++) {
            rebasePtrField(staticAnonTable + i * 8 + 4, base, size);
        }
    }

    private void rebasePtrField(int fieldAddr, int base, int size) {
        int v = mem.read32(fieldAddr);
        if (v != 0 && v < size) {
            mem.write32(fieldAddr, base + v);
        }
    }

    private void applyInternalRelocations(LoadedModule mod) {
        int relTable = mem.read32(mod.baseAddr + 0x128);
        int relNum = Math.min(131072, Math.max(0, mem.read32(mod.baseAddr + 0x12C)));
        for (int i = 0; i < relNum; i++) {
            int e = relTable + i * 12;
            int targetTag = mem.read32(e);
            int type = mem.read8(e + 4) & 0xFF;
            int symSeg = mem.read8(e + 5) & 0xFF;
            int addend = mem.read32(e + 8);
            int targetAddr = mod.decodeTag(targetTag);
            int symBase = symSeg < mod.segAddrs.length ? mod.segAddrs[symSeg] : 0;
            if (targetAddr != 0 && symBase != 0) {
                applyReloc(targetAddr, type, symBase + addend);
            }
        }
    }

    private void resolveImports(LoadedModule mod) {
        // 1. Named symbol imports
        int impNamedTable = mem.read32(mod.baseAddr + 0x100);
        int impNamedNum = Math.min(65536, Math.max(0, mem.read32(mod.baseAddr + 0x104)));
        for (int i = 0; i < impNamedNum; i++) {
            int e = impNamedTable + i * 8;
            int namePtr = mem.read32(e);
            int batchPtr = mem.read32(e + 4);
            if (namePtr == 0 || batchPtr == 0) continue;
            String symName = readCString(namePtr, 256);
            Integer symAddr = globalExports.get(symName);
            if (symAddr != null && symAddr != 0) {
                applyRelocBatch(mod, batchPtr, symAddr);
            }
        }

        // 2. Per-module indexed & anonymous imports
        int impModTable = mem.read32(mod.baseAddr + 0xF0);
        int impModNum = Math.min(1024, Math.max(0, mem.read32(mod.baseAddr + 0xF4)));
        for (int i = 0; i < impModNum; i++) {
            int e = impModTable + i * 20;
            int modNamePtr = mem.read32(e);
            if (modNamePtr == 0) continue;
            String targetName = readCString(modNamePtr, 128);
            LoadedModule src = modulesByName.get(targetName);
            if (src == null && crsModule != null && ("static.crs".equals(targetName) || targetName.equals(crsModule.name))) {
                src = crsModule;
            }
            if (src != null) {
                applyModuleImportEntry(mod, e, src);
            }
        }

        // 3. Static anonymous symbol exports: symbols in this CRO patched into static.crs via StaticRelocationTable
        if (crsModule != null) {
            int staticAnonTable = mem.read32(mod.baseAddr + 0x120);
            int staticAnonNum = Math.min(65536, Math.max(0, mem.read32(mod.baseAddr + 0x124)));
            for (int i = 0; i < staticAnonNum; i++) {
                int e = staticAnonTable + i * 8;
                int srcTag = mem.read32(e);
                int batchPtr = mem.read32(e + 4);
                int symAddr = mod.decodeTag(srcTag);
                if (symAddr != 0 && batchPtr != 0) {
                    applyRelocBatch(crsModule, batchPtr, symAddr);
                }
            }
        }
    }

    private void resolveImportsFromSource(LoadedModule consumer, LoadedModule newlyLoaded) {
        // Named exports provided by newlyLoaded
        int impNamedTable = mem.read32(consumer.baseAddr + 0x100);
        int impNamedNum = Math.min(65536, Math.max(0, mem.read32(consumer.baseAddr + 0x104)));
        for (int i = 0; i < impNamedNum; i++) {
            int e = impNamedTable + i * 8;
            int namePtr = mem.read32(e);
            int batchPtr = mem.read32(e + 4);
            if (namePtr == 0 || batchPtr == 0) continue;
            Integer symAddr = newlyLoaded.namedExports.get(readCString(namePtr, 256));
            if (symAddr != null && symAddr != 0) {
                applyRelocBatch(consumer, batchPtr, symAddr);
            }
        }

        // Module table entry matching newlyLoaded.name
        int impModTable = mem.read32(consumer.baseAddr + 0xF0);
        int impModNum = Math.min(1024, Math.max(0, mem.read32(consumer.baseAddr + 0xF4)));
        for (int i = 0; i < impModNum; i++) {
            int e = impModTable + i * 20;
            int modNamePtr = mem.read32(e);
            if (modNamePtr != 0 && newlyLoaded.name.equals(readCString(modNamePtr, 128))) {
                applyModuleImportEntry(consumer, e, newlyLoaded);
            }
        }
    }

    private void applyModuleImportEntry(LoadedModule consumer, int modEntryAddr, LoadedModule src) {
        int idxTbl = mem.read32(modEntryAddr + 4);
        int idxNum = Math.min(65536, Math.max(0, mem.read32(modEntryAddr + 8)));
        for (int j = 0; j < idxNum; j++) {
            int symIdx = mem.read32(idxTbl + j * 8);
            int batchPtr = mem.read32(idxTbl + j * 8 + 4);
            if (symIdx >= 0 && symIdx < src.indexedExports.length && batchPtr != 0) {
                int symAddr = src.indexedExports[symIdx];
                if (symAddr != 0) applyRelocBatch(consumer, batchPtr, symAddr);
            }
        }

        int anonTbl = mem.read32(modEntryAddr + 12);
        int anonNum = Math.min(65536, Math.max(0, mem.read32(modEntryAddr + 16)));
        for (int j = 0; j < anonNum; j++) {
            int srcTag = mem.read32(anonTbl + j * 8);
            int batchPtr = mem.read32(anonTbl + j * 8 + 4);
            int symAddr = src.decodeTag(srcTag);
            if (symAddr != 0 && batchPtr != 0) applyRelocBatch(consumer, batchPtr, symAddr);
        }
    }

    private void applyRelocBatch(LoadedModule mod, int batchPtr, int symAddr) {
        int ptr = batchPtr;
        for (int step = 0; step < 4096; step++) {
            int targetTag = mem.read32(ptr);
            int type = mem.read8(ptr + 4) & 0xFF;
            int isEnd = mem.read8(ptr + 5) & 0xFF;
            int addend = mem.read32(ptr + 8);
            int targetAddr = mod.decodeTag(targetTag);
            if (targetAddr != 0) {
                applyReloc(targetAddr, type, symAddr + addend);
            }
            if (isEnd != 0) break;
            ptr += 12;
        }
    }

    private void applyReloc(int targetAddr, int type, int value) {
        switch (type) {
            case 0 -> { } // R_ARM_NONE
            case 2, 38 -> mem.write32(targetAddr, value); // R_ARM_ABS32 / R_ARM_TARGET1
            case 3 -> mem.write32(targetAddr, value - targetAddr); // R_ARM_REL32
            case 28, 29 -> { // R_ARM_CALL / R_ARM_JUMP24
                int insn = mem.read32(targetAddr);
                int disp = ((value - (targetAddr + 8)) >> 2) & 0x00FF_FFFF;
                mem.write32(targetAddr, (insn & 0xFF00_0000) | disp);
            }
            case 42 -> { // R_ARM_PREL31
                int cur = mem.read32(targetAddr);
                mem.write32(targetAddr, (cur & 0x8000_0000) | ((value - targetAddr) & 0x7FFF_FFFF));
            }
            default -> { }
        }
    }

    private static int decodeTag(int[] segAddrs, int tag) {
        int seg = tag & 0xF;
        int off = tag >>> 4;
        return (seg < segAddrs.length && segAddrs[seg] != 0) ? (segAddrs[seg] + off) : 0;
    }

    private String readCString(int addr, int maxLen) {
        byte[] buf = new byte[maxLen];
        int len = 0;
        for (int i = 0; i < maxLen; i++) {
            int b = mem.read8(addr + i) & 0xFF;
            if (b == 0) break;
            buf[len++] = (byte) b;
        }
        return new String(buf, 0, len, StandardCharsets.US_ASCII);
    }
}
