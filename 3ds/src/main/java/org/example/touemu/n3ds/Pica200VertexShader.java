package org.example.touemu.n3ds;

import java.util.Arrays;

/**
 * Clean-room Nintendo 3DS DMP PICA200 Vertex Shader (VSH / DVLE) interpreter,
 * implemented strictly from public 3dbrew {@code Shader_Instruction_Set} and
 * {@code GPU/Internal_Registers} ({@code 0x2B0..0x2DF}) specifications.
 */
public final class Pica200VertexShader {
    public static final int MAX_CODE = 1024;
    public static final int MAX_OPDESCS = 128;
    public static final int MAX_UNIFORMS = 96;

    // Uploaded shader microcode, operand descriptors, and uniforms
    private final int[] code = new int[MAX_CODE];
    private final int[] opDescs = new int[MAX_OPDESCS];
    private final float[][] c = new float[MAX_UNIFORMS][4];
    private final int[][] intUniforms = new int[4][4];
    private int boolUniforms;
    private int entryPoint;
    private boolean codeLoaded;

    // Upload cursors for VSH registers
    private int codeUploadIdx;
    private int opDescUploadIdx;
    private int floatUniformIdx;
    private boolean floatUniformIs32;
    private final int[] floatUniformBuf = new int[4];
    private int floatUniformWordPos;

    // Per-vertex execution state (reused across vertices with zero allocations)
    private final float[][] v = new float[16][4];
    private final float[][] r = new float[16][4];
    private final float[][] o = new float[16][4];
    private final int[] callStackRet = new int[16];
    private final int[] callStackEnd = new int[16];
    private final int[] ifStackEnd = new int[16];
    private final int[] ifStackElse = new int[16];
    private final int[] loopStart = new int[8];
    private final int[] loopEnd = new int[8];
    private final int[] loopCount = new int[8];
    private final int[] loopInc = new int[8];
    private final float[] src1 = new float[4];
    private final float[] src2 = new float[4];
    private final float[] src3 = new float[4];
    private final float[] dst = new float[4];

    public void reset() {
        Arrays.fill(code, 0);
        Arrays.fill(opDescs, 0);
        for (float[] row : c) Arrays.fill(row, 0.0f);
        for (int[] row : intUniforms) Arrays.fill(row, 0);
        boolUniforms = 0;
        entryPoint = 0;
        codeLoaded = false;
        codeUploadIdx = 0;
        opDescUploadIdx = 0;
        floatUniformIdx = 0;
        floatUniformIs32 = false;
        floatUniformWordPos = 0;
    }

    public boolean isLoaded() {
        return codeLoaded;
    }

    public int[] code() { return code; }
    public int[] opDescs() { return opDescs; }
    public float[][] floatUniforms() { return c; }
    public int entryPoint() { return entryPoint; }

    /** Fast 64-bit hash of the uploaded PICA200 shader microcode, opDescs, and entry point. */
    public long programHash() {
        long h = org.example.touemu.core.FastHash.mix64(entryPoint);
        for (int i = 0; i < 128; i++) {
            h = org.example.touemu.core.FastHash.mix64(h ^ code[(entryPoint + i) & (MAX_CODE - 1)]);
        }
        for (int i = 0; i < 64; i++) {
            h = org.example.touemu.core.FastHash.mix64(h ^ opDescs[i]);
        }
        return h;
    }

    /** Handles writes to PICA200 VSH registers {@code 0x2B0..0x2DF}. */
    public void writeRegister(int regId, int value) {
        if (regId == 0x2B0) {
            boolUniforms = value & 0xFFFF;
        } else if (regId >= 0x2B1 && regId <= 0x2B4) {
            int idx = regId - 0x2B1;
            intUniforms[idx][0] = value & 0xFF;
            intUniforms[idx][1] = (value >>> 8) & 0xFF;
            intUniforms[idx][2] = (value >>> 16) & 0xFF;
            intUniforms[idx][3] = (value >>> 24) & 0xFF;
        } else if (regId == 0x2BA) {
            entryPoint = value & 0xFFF;
        } else if (regId == 0x2C0) {
            floatUniformIdx = value & 0x7F;
            floatUniformIs32 = (value & 0x8000_0000) != 0;
            floatUniformWordPos = 0;
        } else if (regId >= 0x2C1 && regId <= 0x2C8) {
            pushFloatUniformWord(value);
        } else if (regId == 0x2CB) {
            codeUploadIdx = value & 0x3FF;
        } else if (regId >= 0x2CC && regId <= 0x2D3) {
            if (codeUploadIdx < MAX_CODE) {
                code[codeUploadIdx++] = value;
                codeLoaded = true;
            }
        } else if (regId == 0x2D5) {
            opDescUploadIdx = value & 0x7F;
        } else if (regId >= 0x2D6 && regId <= 0x2DD) {
            if (opDescUploadIdx < MAX_OPDESCS) {
                opDescs[opDescUploadIdx++] = value;
            }
        }
    }

    private void pushFloatUniformWord(int word) {
        floatUniformBuf[floatUniformWordPos++] = word;
        if (floatUniformIs32) {
            if (floatUniformWordPos == 4) {
                if (floatUniformIdx < MAX_UNIFORMS) {
                    // 3dbrew: float32 uniform upload order is W, Z, Y, X
                    c[floatUniformIdx][3] = Float.intBitsToFloat(floatUniformBuf[0]);
                    c[floatUniformIdx][2] = Float.intBitsToFloat(floatUniformBuf[1]);
                    c[floatUniformIdx][1] = Float.intBitsToFloat(floatUniformBuf[2]);
                    c[floatUniformIdx][0] = Float.intBitsToFloat(floatUniformBuf[3]);
                }
                floatUniformIdx = (floatUniformIdx + 1) & 0x7F;
                floatUniformWordPos = 0;
            }
        } else if (floatUniformWordPos == 3) {
            // 3dbrew: 3 × 32-bit words = 4 × 24-bit floats in order W, Z, Y, X
            int w0 = floatUniformBuf[0], w1 = floatUniformBuf[1], w2 = floatUniformBuf[2];
            int fW = w0 >>> 8;
            int fZ = ((w0 & 0xFF) << 16) | (w1 >>> 16);
            int fY = ((w1 & 0xFFFF) << 8) | (w2 >>> 24);
            int fX = w2 & 0x00FF_FFFF;
            if (floatUniformIdx < MAX_UNIFORMS) {
                c[floatUniformIdx][3] = Pica200Gpu.decodeFloat24(fW);
                c[floatUniformIdx][2] = Pica200Gpu.decodeFloat24(fZ);
                c[floatUniformIdx][1] = Pica200Gpu.decodeFloat24(fY);
                c[floatUniformIdx][0] = Pica200Gpu.decodeFloat24(fX);
            }
            floatUniformIdx = (floatUniformIdx + 1) & 0x7F;
            floatUniformWordPos = 0;
        }
    }

    public void setInput(int regIdx, float x, float y, float z, float w) {
        if (regIdx >= 0 && regIdx < 16) {
            v[regIdx][0] = x;
            v[regIdx][1] = y;
            v[regIdx][2] = z;
            v[regIdx][3] = w;
        }
    }

    public float[][] outputs() {
        return o;
    }

    /** Executes the uploaded PICA200 vertex shader starting at {@code entryPoint}. */
    public void run() {
        for (int i = 0; i < 16; i++) {
            r[i][0] = r[i][1] = r[i][2] = r[i][3] = 0.0f;
            o[i][0] = o[i][1] = o[i][2] = o[i][3] = 0.0f;
        }
        int pc = entryPoint & (MAX_CODE - 1);
        int addrX = 0, addrY = 0, addrL = 0;
        boolean cmpX = false, cmpY = false;
        int callDepth = 0, ifDepth = 0, loopDepth = 0;

        for (int steps = 0; steps < 2048 && pc >= 0 && pc < MAX_CODE; steps++) {
            int insn = code[pc++];
            int op = (insn >>> 26) & 0x3F;

            if (op >= 0x30) {
                // Format 5: MADI (0x30..0x37) / MAD (0x38..0x3F)
                boolean isMad = (op & 8) != 0;
                int descIdx = (insn >>> 24) & 0x1F; // Format 5 uses 5-bit desc at bits 0..4!
                descIdx = insn & 0x1F;
                int destIdx = (insn >>> 24) & 0x1F;
                int idxMode = (insn >>> 22) & 3;
                int s1Idx, s2Idx, s3Idx;
                if (isMad) {
                    s1Idx = (insn >>> 17) & 0x1F;
                    s2Idx = (insn >>> 10) & 0x7F;
                    s3Idx = (insn >>> 5) & 0x1F;
                } else {
                    s1Idx = (insn >>> 17) & 0x1F;
                    s2Idx = (insn >>> 12) & 0x1F;
                    s3Idx = (insn >>> 5) & 0x7F;
                }
                int desc = opDescs[descIdx];
                readSrc(s1Idx, 0, (desc >>> 5) & 0xFF, (desc & (1 << 4)) != 0, addrX, addrY, addrL, src1);
                readSrc(s2Idx, isMad ? idxMode : 0, (desc >>> 14) & 0xFF, (desc & (1 << 13)) != 0, addrX, addrY, addrL, src2);
                readSrc(s3Idx, isMad ? 0 : idxMode, (desc >>> 23) & 0xFF, (desc & (1 << 22)) != 0, addrX, addrY, addrL, src3);
                for (int k = 0; k < 4; k++) dst[k] = picaMul(src1[k], src2[k]) + src3[k];
                writeDest(destIdx, desc & 0xF, dst);
            } else {
                int desc = opDescs[insn & 0x7F];
                switch (op) {
                    case 0x00 -> { // ADD
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        for (int k = 0; k < 4; k++) dst[k] = src1[k] + src2[k];
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x01 -> { // DP3
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        float d = picaMul(src1[0], src2[0]) + picaMul(src1[1], src2[1]) + picaMul(src1[2], src2[2]);
                        dst[0] = dst[1] = dst[2] = dst[3] = d;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x02 -> { // DP4
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        float d = picaMul(src1[0], src2[0]) + picaMul(src1[1], src2[1])
                                + picaMul(src1[2], src2[2]) + picaMul(src1[3], src2[3]);
                        dst[0] = dst[1] = dst[2] = dst[3] = d;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x03 -> { // DPH
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        float d = picaMul(src1[0], src2[0]) + picaMul(src1[1], src2[1])
                                + picaMul(src1[2], src2[2]) + src2[3];
                        dst[0] = dst[1] = dst[2] = dst[3] = d;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x05 -> { // EX2
                        readFmt1Src1Only(insn, desc, addrX, addrY, addrL);
                        float val = (float) Math.pow(2.0, src1[0]);
                        dst[0] = dst[1] = dst[2] = dst[3] = val;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x06 -> { // LG2
                        readFmt1Src1Only(insn, desc, addrX, addrY, addrL);
                        float val = src1[0] > 0.0f ? (float) (Math.log(src1[0]) / Math.log(2.0)) : -1e20f;
                        dst[0] = dst[1] = dst[2] = dst[3] = val;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x08 -> { // MUL
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        for (int k = 0; k < 4; k++) dst[k] = picaMul(src1[k], src2[k]);
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x09 -> { // SGE
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        for (int k = 0; k < 4; k++) dst[k] = src1[k] >= src2[k] ? 1.0f : 0.0f;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x0A -> { // SLT
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        for (int k = 0; k < 4; k++) dst[k] = src1[k] < src2[k] ? 1.0f : 0.0f;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x0B -> { // FLR
                        readFmt1Src1Only(insn, desc, addrX, addrY, addrL);
                        for (int k = 0; k < 4; k++) dst[k] = (float) Math.floor(src1[k]);
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x0C -> { // MAX
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        for (int k = 0; k < 4; k++) dst[k] = Math.max(src1[k], src2[k]);
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x0D -> { // MIN
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        for (int k = 0; k < 4; k++) dst[k] = Math.min(src1[k], src2[k]);
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x0E -> { // RCP
                        readFmt1Src1Only(insn, desc, addrX, addrY, addrL);
                        float val = src1[0] == 0.0f ? 0.0f : (1.0f / src1[0]);
                        dst[0] = dst[1] = dst[2] = dst[3] = val;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x0F -> { // RSQ
                        readFmt1Src1Only(insn, desc, addrX, addrY, addrL);
                        float val = src1[0] <= 0.0f ? 0.0f : (float) (1.0 / Math.sqrt(src1[0]));
                        dst[0] = dst[1] = dst[2] = dst[3] = val;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x12 -> { // MOVA
                        readFmt1Src1Only(insn, desc, addrX, addrY, addrL);
                        if ((desc & 0x8) != 0) addrX = (int) src1[0];
                        if ((desc & 0x4) != 0) addrY = (int) src1[1];
                    }
                    case 0x13 -> { // MOV
                        readFmt1Src1Only(insn, desc, addrX, addrY, addrL);
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, src1);
                    }
                    case 0x18 -> { // DPHI (Fmt 1i)
                        readFmt1i(insn, desc, addrX, addrY, addrL);
                        float d = picaMul(src1[0], src2[0]) + picaMul(src1[1], src2[1])
                                + picaMul(src1[2], src2[2]) + src2[3];
                        dst[0] = dst[1] = dst[2] = dst[3] = d;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x1A -> { // SGEI
                        readFmt1i(insn, desc, addrX, addrY, addrL);
                        for (int k = 0; k < 4; k++) dst[k] = src1[k] >= src2[k] ? 1.0f : 0.0f;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x1B -> { // SLTI
                        readFmt1i(insn, desc, addrX, addrY, addrL);
                        for (int k = 0; k < 4; k++) dst[k] = src1[k] < src2[k] ? 1.0f : 0.0f;
                        writeDest((insn >>> 21) & 0x1F, desc & 0xF, dst);
                    }
                    case 0x20 -> { // BREAK
                        if (loopDepth > 0) {
                            pc = loopEnd[--loopDepth];
                        }
                    }
                    case 0x21 -> { } // NOP
                    case 0x22 -> { return; } // END
                    case 0x23 -> { // BREAKC
                        if (evalCond(insn, cmpX, cmpY) && loopDepth > 0) {
                            pc = loopEnd[--loopDepth];
                        }
                    }
                    case 0x24 -> { // CALL
                        int target = (insn >>> 10) & 0xFFF;
                        int num = insn & 0xFF;
                        if (callDepth < callStackRet.length) {
                            callStackRet[callDepth] = pc;
                            callStackEnd[callDepth] = target + num;
                            callDepth++;
                            pc = target;
                        }
                    }
                    case 0x25 -> { // CALLC
                        if (evalCond(insn, cmpX, cmpY)) {
                            int target = (insn >>> 10) & 0xFFF;
                            int num = insn & 0xFF;
                            if (callDepth < callStackRet.length) {
                                callStackRet[callDepth] = pc;
                                callStackEnd[callDepth] = target + num;
                                callDepth++;
                                pc = target;
                            }
                        }
                    }
                    case 0x26 -> { // CALLU
                        int bIdx = (insn >>> 22) & 0xF;
                        if (((boolUniforms >>> bIdx) & 1) != 0) {
                            int target = (insn >>> 10) & 0xFFF;
                            int num = insn & 0xFF;
                            if (callDepth < callStackRet.length) {
                                callStackRet[callDepth] = pc;
                                callStackEnd[callDepth] = target + num;
                                callDepth++;
                                pc = target;
                            }
                        }
                    }
                    case 0x27 -> { // IFU
                        int bIdx = (insn >>> 22) & 0xF;
                        int target = (insn >>> 10) & 0xFFF;
                        int num = insn & 0xFF;
                        if (((boolUniforms >>> bIdx) & 1) != 0) {
                            if (ifDepth < ifStackEnd.length) {
                                ifStackElse[ifDepth] = target;
                                ifStackEnd[ifDepth] = target + num;
                                ifDepth++;
                            }
                        } else {
                            pc = target;
                        }
                    }
                    case 0x28 -> { // IFC
                        int target = (insn >>> 10) & 0xFFF;
                        int num = insn & 0xFF;
                        if (evalCond(insn, cmpX, cmpY)) {
                            if (ifDepth < ifStackEnd.length) {
                                ifStackElse[ifDepth] = target;
                                ifStackEnd[ifDepth] = target + num;
                                ifDepth++;
                            }
                        } else {
                            pc = target;
                        }
                    }
                    case 0x29 -> { // LOOP
                        int iIdx = (insn >>> 22) & 3;
                        int target = (insn >>> 10) & 0xFFF;
                        if (loopDepth < loopStart.length) {
                            loopStart[loopDepth] = pc;
                            loopEnd[loopDepth] = target + 1;
                            loopCount[loopDepth] = intUniforms[iIdx][0];
                            addrL = intUniforms[iIdx][1];
                            loopInc[loopDepth] = intUniforms[iIdx][2];
                            loopDepth++;
                        }
                    }
                    case 0x2C -> { // JMPC
                        if (evalCond(insn, cmpX, cmpY)) pc = (insn >>> 10) & 0xFFF;
                    }
                    case 0x2D -> { // JMPU
                        int bIdx = (insn >>> 22) & 0xF;
                        boolean invert = (insn & 1) != 0;
                        boolean val = ((boolUniforms >>> bIdx) & 1) != 0;
                        if (val != invert) pc = (insn >>> 10) & 0xFFF;
                    }
                    case 0x2E, 0x2F -> { // CMP
                        readFmt1(insn, desc, addrX, addrY, addrL);
                        cmpX = evalCmp((insn >>> 24) & 7, src1[0], src2[0]);
                        cmpY = evalCmp((insn >>> 21) & 7, src1[1], src2[1]);
                    }
                    default -> { }
                }
            }

            // Control-flow end-of-block checks (loops, ifs, calls)
            while (loopDepth > 0 && pc == loopEnd[loopDepth - 1]) {
                int top = loopDepth - 1;
                if (loopCount[top] > 0) {
                    loopCount[top]--;
                    addrL += loopInc[top];
                    pc = loopStart[top];
                } else {
                    loopDepth--;
                }
            }
            while (ifDepth > 0 && pc == ifStackElse[ifDepth - 1]) {
                pc = ifStackEnd[--ifDepth];
            }
            while (callDepth > 0 && pc == callStackEnd[callDepth - 1]) {
                pc = callStackRet[--callDepth];
            }
        }
    }

    private void readFmt1(int insn, int desc, int ax, int ay, int al) {
        int idxMode = (insn >>> 19) & 3;
        int s1Idx = (insn >>> 12) & 0x7F;
        int s2Idx = (insn >>> 7) & 0x1F;
        readSrc(s1Idx, idxMode, (desc >>> 5) & 0xFF, (desc & (1 << 4)) != 0, ax, ay, al, src1);
        readSrc(s2Idx, 0, (desc >>> 14) & 0xFF, (desc & (1 << 13)) != 0, ax, ay, al, src2);
    }

    private void readFmt1Src1Only(int insn, int desc, int ax, int ay, int al) {
        int idxMode = (insn >>> 19) & 3;
        int s1Idx = (insn >>> 12) & 0x7F;
        readSrc(s1Idx, idxMode, (desc >>> 5) & 0xFF, (desc & (1 << 4)) != 0, ax, ay, al, src1);
    }

    private void readFmt1i(int insn, int desc, int ax, int ay, int al) {
        int idxMode = (insn >>> 19) & 3;
        int s1Idx = (insn >>> 14) & 0x1F;
        int s2Idx = (insn >>> 7) & 0x7F;
        readSrc(s1Idx, 0, (desc >>> 5) & 0xFF, (desc & (1 << 4)) != 0, ax, ay, al, src1);
        readSrc(s2Idx, idxMode, (desc >>> 14) & 0xFF, (desc & (1 << 13)) != 0, ax, ay, al, src2);
    }

    private void readSrc(int regIdx, int idxMode, int swizzle, boolean negate,
                         int ax, int ay, int al, float[] out) {
        int idx = regIdx;
        if (idx >= 0x20) {
            int offset = switch (idxMode) {
                case 1 -> ax;
                case 2 -> ay;
                case 3 -> al;
                default -> 0;
            };
            idx = 0x20 + (((idx - 0x20) + offset) & 0x7F);
        }
        float[] src;
        if (idx < 0x10) src = v[idx];
        else if (idx < 0x20) src = r[idx - 0x10];
        else if (idx - 0x20 < MAX_UNIFORMS) src = c[idx - 0x20];
        else src = r[0];

        // 3dbrew swizzle bits: [7:6]=X, [5:4]=Y, [3:2]=Z, [1:0]=W
        out[0] = src[(swizzle >>> 6) & 3];
        out[1] = src[(swizzle >>> 4) & 3];
        out[2] = src[(swizzle >>> 2) & 3];
        out[3] = src[swizzle & 3];
        if (negate) {
            out[0] = -out[0];
            out[1] = -out[1];
            out[2] = -out[2];
            out[3] = -out[3];
        }
    }

    private void writeDest(int destIdx, int mask, float[] val) {
        float[] target;
        if (destIdx < 0x10) target = o[destIdx];
        else if (destIdx < 0x20) target = r[destIdx - 0x10];
        else return;
        // 3dbrew dest mask bits: bit 3 = X, bit 2 = Y, bit 1 = Z, bit 0 = W
        if ((mask & 8) != 0) target[0] = val[0];
        if ((mask & 4) != 0) target[1] = val[1];
        if ((mask & 2) != 0) target[2] = val[2];
        if ((mask & 1) != 0) target[3] = val[3];
    }

    private static float picaMul(float a, float b) {
        // Per PICA200 IEEE-754 quirk: 0 * Inf/NaN = 0
        return (a == 0.0f || b == 0.0f) ? 0.0f : (a * b);
    }

    private static boolean evalCmp(int op, float a, float b) {
        return switch (op) {
            case 0 -> a == b;
            case 1 -> a != b;
            case 2 -> a < b;
            case 3 -> a <= b;
            case 4 -> a > b;
            case 5 -> a >= b;
            default -> false;
        };
    }

    private static boolean evalCond(int insn, boolean cx, boolean cy) {
        boolean refX = ((insn >>> 25) & 1) != 0;
        boolean refY = ((insn >>> 24) & 1) != 0;
        int op = (insn >>> 22) & 3;
        return switch (op) {
            case 0 -> (cx == refX) || (cy == refY);
            case 1 -> (cx == refX) && (cy == refY);
            case 2 -> cx == refX;
            default -> cy == refY;
        };
    }
}
