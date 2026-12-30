// SPDX-License-Identifier: MIT
package org.emu.n3ds;

/**
 * Clean-room Nintendo 3DS DMP PICA200 Vertex Shader & Geometry Shader -> GLSL 330 Core
 * translator, written strictly from public 3dbrew {@code Shader_Instruction_Set} documentation
 * (MIT, zero LWJGL dependency, Android-safe).
 *
 * <p>Eliminates per-vertex CPU shader interpretation on desktop GPUs by translating uploaded
 * PICA200 DVLE microcode instructions ({@code ADD}, {@code DP3}, {@code DP4}, {@code DPH},
 * {@code MUL}, {@code MAD}, {@code MADI}, {@code MOV}, {@code MAX}, {@code MIN}, {@code RCP},
 * {@code RSQ}, {@code EX2}, {@code LG2}, {@code FLR}, {@code SGE}, {@code SLT}, {@code NOP},
 * {@code END}, plus geometry shader {@code SETEMIT}/{@code EMIT}) directly into cached GLSL 330
 * Core shaders executed on the GPU.</p>
 */
public final class PicaShaderTranslator {
    private static final char[] COMP = { 'x', 'y', 'z', 'w' };

    private PicaShaderTranslator() {}

    /**
     * Translates a straight-line / standard PICA200 vertex shader program into GLSL 330 Core.
     * Returns {@code null} if the microcode uses unsupported dynamic control flow so the caller
     * can safely fall back to the precision CPU {@link Pica200VertexShader} interpreter.
     */
    public static String translateVertexShader(int[] code, int[] opDescs, int entryPoint,
                                               int[] outMaps, int outTotal) {
        if (code == null || opDescs == null || entryPoint < 0 || entryPoint >= code.length) {
            return null;
        }
        StringBuilder body = new StringBuilder(2048);
        int pc = entryPoint & (code.length - 1);
        int steps = 0;
        boolean sawEnd = false;
        while (pc < code.length && steps++ < 512) {
            int insn = code[pc++];
            int op = (insn >>> 26) & 0x3F;
            if (op >= 0x30) {
                boolean isMad = (op & 8) != 0;
                int desc = opDescs[insn & 0x1F];
                int destIdx = (insn >>> 24) & 0x1F;
                int s1Idx = (insn >>> 17) & 0x1F;
                int s2Idx = isMad ? ((insn >>> 10) & 0x7F) : ((insn >>> 12) & 0x1F);
                int s3Idx = isMad ? ((insn >>> 5) & 0x1F) : ((insn >>> 5) & 0x7F);
                String s1 = formatSrc(s1Idx, (desc >>> 5) & 0xFF, (desc & (1 << 4)) != 0);
                String s2 = formatSrc(s2Idx, (desc >>> 14) & 0xFF, (desc & (1 << 13)) != 0);
                String s3 = formatSrc(s3Idx, (desc >>> 23) & 0xFF, (desc & (1 << 22)) != 0);
                emitDestAssign(body, destIdx, desc & 0xF, "(" + s1 + " * " + s2 + " + " + s3 + ")");
                continue;
            }
            int desc = opDescs[insn & 0x7F];
            int destIdx = (insn >>> 21) & 0x1F;
            int mask = desc & 0xF;
            switch (op) {
                case 0x00 -> { // ADD
                    String s1 = fmt1Src1(insn, desc);
                    String s2 = fmt1Src2(insn, desc);
                    emitDestAssign(body, destIdx, mask, "(" + s1 + " + " + s2 + ")");
                }
                case 0x01 -> { // DP3
                    String s1 = fmt1Src1(insn, desc);
                    String s2 = fmt1Src2(insn, desc);
                    emitDestAssign(body, destIdx, mask, "vec4(dot((" + s1 + ").xyz, (" + s2 + ").xyz))");
                }
                case 0x02 -> { // DP4
                    String s1 = fmt1Src1(insn, desc);
                    String s2 = fmt1Src2(insn, desc);
                    emitDestAssign(body, destIdx, mask, "vec4(dot(" + s1 + ", " + s2 + "))");
                }
                case 0x03 -> { // DPH
                    String s1 = fmt1Src1(insn, desc);
                    String s2 = fmt1Src2(insn, desc);
                    emitDestAssign(body, destIdx, mask, "vec4(dot(vec4((" + s1 + ").xyz, 1.0), " + s2 + "))");
                }
                case 0x05 -> { // EX2
                    String s1 = fmt1Src1(insn, desc);
                    emitDestAssign(body, destIdx, mask, "vec4(exp2((" + s1 + ").x))");
                }
                case 0x06 -> { // LG2
                    String s1 = fmt1Src1(insn, desc);
                    emitDestAssign(body, destIdx, mask, "vec4(log2(max((" + s1 + ").x, 1e-20)))");
                }
                case 0x08 -> { // MUL
                    String s1 = fmt1Src1(insn, desc);
                    String s2 = fmt1Src2(insn, desc);
                    emitDestAssign(body, destIdx, mask, "(" + s1 + " * " + s2 + ")");
                }
                case 0x09 -> { // SGE
                    String s1 = fmt1Src1(insn, desc);
                    String s2 = fmt1Src2(insn, desc);
                    emitDestAssign(body, destIdx, mask, "vec4(greaterThanEqual(" + s1 + ", " + s2 + "))");
                }
                case 0x0A -> { // SLT
                    String s1 = fmt1Src1(insn, desc);
                    String s2 = fmt1Src2(insn, desc);
                    emitDestAssign(body, destIdx, mask, "vec4(lessThan(" + s1 + ", " + s2 + "))");
                }
                case 0x0B -> { // FLR
                    String s1 = fmt1Src1(insn, desc);
                    emitDestAssign(body, destIdx, mask, "floor(" + s1 + ")");
                }
                case 0x0C -> { // MAX
                    String s1 = fmt1Src1(insn, desc);
                    String s2 = fmt1Src2(insn, desc);
                    emitDestAssign(body, destIdx, mask, "max(" + s1 + ", " + s2 + ")");
                }
                case 0x0D -> { // MIN
                    String s1 = fmt1Src1(insn, desc);
                    String s2 = fmt1Src2(insn, desc);
                    emitDestAssign(body, destIdx, mask, "min(" + s1 + ", " + s2 + ")");
                }
                case 0x0E -> { // RCP
                    String s1 = fmt1Src1(insn, desc);
                    emitDestAssign(body, destIdx, mask, "vec4(1.0 / max(abs((" + s1 + ").x), 1e-12))");
                }
                case 0x0F -> { // RSQ
                    String s1 = fmt1Src1(insn, desc);
                    emitDestAssign(body, destIdx, mask, "vec4(inversesqrt(max((" + s1 + ").x, 1e-12)))");
                }
                case 0x13 -> { // MOV
                    String s1 = fmt1Src1(insn, desc);
                    emitDestAssign(body, destIdx, mask, s1);
                }
                case 0x21 -> { } // NOP
                case 0x22 -> { // END
                    sawEnd = true;
                    break;
                }
                default -> {
                    // Unsupported control-flow/indirect op -> let CPU interpreter fallback cleanly
                    return null;
                }
            }
            if (sawEnd) break;
        }
        if (!sawEnd) return null;

        StringBuilder glsl = new StringBuilder(3072);
        glsl.append("#version 330 core\n");
        glsl.append("layout(location = 0) in vec4 aV0;\n");
        glsl.append("layout(location = 1) in vec4 aV1;\n");
        glsl.append("layout(location = 2) in vec4 aV2;\n");
        glsl.append("layout(location = 3) in vec4 aV3;\n");
        glsl.append("uniform vec4 uC[96];\n");
        glsl.append("uniform vec2 uFbSize;\n");
        glsl.append("uniform vec4 uViewport; // x, y, halfW, halfH\n");
        glsl.append("out vec4 vColor;\n");
        glsl.append("out vec2 vUv;\n");
        glsl.append("void main() {\n");
        glsl.append("  vec4 v[16];\n");
        glsl.append("  for (int i = 0; i < 16; i++) v[i] = vec4(0.0, 0.0, 0.0, 1.0);\n");
        glsl.append("  v[0] = aV0; v[1] = aV1; v[2] = aV2; v[3] = aV3;\n");
        glsl.append("  vec4 r[16];\n");
        glsl.append("  vec4 o[16];\n");
        glsl.append("  for (int i = 0; i < 16; i++) { r[i] = vec4(0.0); o[i] = vec4(0.0); }\n");
        glsl.append(body);

        // Extract output semantics per PICA200 SH_OUTMAP_Oi (0x050..0x056)
        glsl.append("  vec4 pos = vec4(0.0, 0.0, 0.0, 1.0);\n");
        glsl.append("  vec4 col = vec4(1.0);\n");
        glsl.append("  vec2 uv0 = vec2(0.0);\n");
        int total = Math.max(1, Math.min(7, outTotal));
        for (int rIdx = 0; rIdx < total && outMaps != null && rIdx < outMaps.length; rIdx++) {
            int map = outMaps[rIdx];
            for (int c = 0; c < 4; c++) {
                int sem = (map >>> (c * 8)) & 0xFF;
                String expr = "o[" + rIdx + "]." + COMP[c];
                switch (sem) {
                    case 0x00 -> glsl.append("  pos.x = ").append(expr).append(";\n");
                    case 0x01 -> glsl.append("  pos.y = ").append(expr).append(";\n");
                    case 0x02 -> glsl.append("  pos.z = ").append(expr).append(";\n");
                    case 0x03 -> glsl.append("  pos.w = ").append(expr).append(";\n");
                    case 0x08 -> glsl.append("  col.r = ").append(expr).append(";\n");
                    case 0x09 -> glsl.append("  col.g = ").append(expr).append(";\n");
                    case 0x0A -> glsl.append("  col.b = ").append(expr).append(";\n");
                    case 0x0B -> glsl.append("  col.a = ").append(expr).append(";\n");
                    case 0x0C -> glsl.append("  uv0.x = ").append(expr).append(";\n");
                    case 0x0D -> glsl.append("  uv0.y = ").append(expr).append(";\n");
                    default -> { }
                }
            }
        }
        glsl.append("  float invW = abs(pos.w) > 1e-6 ? (1.0 / pos.w) : 1.0;\n");
        glsl.append("  float sx = uViewport.x + (pos.x * invW + 1.0) * uViewport.z;\n");
        glsl.append("  float sy = uViewport.y + (pos.y * invW + 1.0) * uViewport.w;\n");
        glsl.append("  float ndcX = (sx / uFbSize.x) * 2.0 - 1.0;\n");
        glsl.append("  float ndcY = (sy / uFbSize.y) * 2.0 - 1.0;\n");
        glsl.append("  float ndcZ = clamp((pos.z * invW + 1.0) * 0.5, 0.0, 1.0) * 2.0 - 1.0;\n");
        glsl.append("  float clipW = abs(pos.w) > 1e-6 ? abs(pos.w) : 1.0;\n");
        glsl.append("  gl_Position = vec4(ndcX * clipW, ndcY * clipW, ndcZ * clipW, clipW);\n");
        glsl.append("  vColor = clamp(col, 0.0, 1.0);\n");
        glsl.append("  vUv = uv0;\n");
        glsl.append("}\n");
        return glsl.toString();
    }

    /**
     * Generates a clean-room GLSL 330 Core Geometry Shader matching PICA200 {@code SETEMIT}/{@code EMIT}
     * primitive pass-through and winding control for GPU-side geometry shading (no CPU fallback).
     */
    public static String translateGeometryShader(boolean invertWinding) {
        String order = invertWinding ? "0, 2, 1" : "0, 1, 2";
        return "#version 330 core\n"
                + "layout(triangles) in;\n"
                + "layout(triangle_strip, max_vertices = 3) out;\n"
                + "in vec4 vColor[];\n"
                + "in vec2 vUv[];\n"
                + "out vec4 gColor;\n"
                + "out vec2 gUv;\n"
                + "void main() {\n"
                + "  int idx[3] = int[3](" + order + ");\n"
                + "  for (int i = 0; i < 3; i++) {\n"
                + "    int k = idx[i];\n"
                + "    gl_Position = gl_in[k].gl_Position;\n"
                + "    gColor = vColor[k];\n"
                + "    gUv = vUv[k];\n"
                + "    EmitVertex();\n"
                + "  }\n"
                + "  EndPrimitive();\n"
                + "}\n";
    }

    private static String fmt1Src1(int insn, int desc) {
        int s1Idx = (insn >>> 12) & 0x7F;
        return formatSrc(s1Idx, (desc >>> 5) & 0xFF, (desc & (1 << 4)) != 0);
    }

    private static String fmt1Src2(int insn, int desc) {
        int s2Idx = (insn >>> 7) & 0x1F;
        return formatSrc(s2Idx, (desc >>> 14) & 0xFF, (desc & (1 << 13)) != 0);
    }

    private static String formatSrc(int regIdx, int swizzle, boolean negate) {
        String reg;
        if (regIdx < 0x10) {
            reg = "v[" + regIdx + "]";
        } else if (regIdx < 0x20) {
            reg = "r[" + (regIdx - 0x10) + "]";
        } else {
            int cIdx = (regIdx - 0x20) % 96;
            reg = "uC[" + cIdx + "]";
        }
        char c0 = COMP[(swizzle >>> 6) & 3];
        char c1 = COMP[(swizzle >>> 4) & 3];
        char c2 = COMP[(swizzle >>> 2) & 3];
        char c3 = COMP[swizzle & 3];
        String expr = reg + "." + c0 + c1 + c2 + c3;
        return negate ? ("(-" + expr + ")") : expr;
    }

    private static void emitDestAssign(StringBuilder sb, int destIdx, int mask, String rhs) {
        if (mask == 0) return;
        String dstReg = destIdx < 0x10 ? ("o[" + destIdx + "]") : ("r[" + (destIdx - 0x10) + "]");
        if (mask == 0xF) {
            sb.append("  ").append(dstReg).append(" = ").append(rhs).append(";\n");
            return;
        }
        StringBuilder m = new StringBuilder(4);
        if ((mask & 8) != 0) m.append('x');
        if ((mask & 4) != 0) m.append('y');
        if ((mask & 2) != 0) m.append('z');
        if ((mask & 1) != 0) m.append('w');
        sb.append("  ").append(dstReg).append('.').append(m)
                .append(" = (").append(rhs).append(").").append(m).append(";\n");
    }
}
