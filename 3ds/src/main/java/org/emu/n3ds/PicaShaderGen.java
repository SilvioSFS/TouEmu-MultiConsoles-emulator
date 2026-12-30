// SPDX-License-Identifier: MIT
package org.emu.n3ds;

/**
 * Clean-room GLSL 330 Core shader generator for Nintendo 3DS DMP PICA200 6-stage TEV
 * combiners and Stereoscopic 3D (Off / Anaglyph / Side-by-Side) screen composition,
 * written purely from public 3dbrew PICA200 register documentation.
 */
public final class PicaShaderGen {
    private PicaShaderGen() {}

    /** Standard PICA200 vertex shader converting framebuffer pixel coordinates to GL NDC. */
    public static String vertexShader() {
        return """
                #version 330 core
                layout(location = 0) in vec4 aPosW;
                layout(location = 1) in vec4 aColor;
                layout(location = 2) in vec2 aUv;

                uniform vec2 uFbSize;

                out vec4 vColor;
                out vec2 vUv;

                void main() {
                    float ndcX = (aPosW.x / uFbSize.x) * 2.0 - 1.0;
                    float ndcY = (aPosW.y / uFbSize.y) * 2.0 - 1.0;
                    float ndcZ = clamp(aPosW.z, 0.0, 1.0) * 2.0 - 1.0;
                    gl_Position = vec4(ndcX, ndcY, ndcZ, 1.0);
                    vColor = aColor;
                    vUv = aUv;
                }
                """;
    }

    /** Fullscreen quad vertex shader for DisplayTransfer and Stereoscopic 3D presentation. */
    public static String blitVertexShader() {
        return """
                #version 330 core
                layout(location = 0) in vec2 aPos;
                layout(location = 1) in vec2 aUv;
                out vec2 vUv;
                void main() {
                    gl_Position = vec4(aPos, 0.0, 1.0);
                    vUv = aUv;
                }
                """;
    }

    /** DisplayTransfer blit fragment shader with sub-rectangle UV crop and optional vertical flip. */
    public static String blitFragmentShader() {
        return """
                #version 330 core
                in vec2 vUv;
                uniform sampler2D uTex;
                uniform int uFlipY;
                uniform vec4 uUvRect; // x=u0, y=v0, z=uScale, w=vScale
                out vec4 fragColor;
                void main() {
                    vec2 local = vec2(vUv.x, uFlipY != 0 ? (1.0 - vUv.y) : vUv.y);
                    vec2 uv = uUvRect.xy + local * uUvRect.zw;
                    fragColor = texture(uTex, uv);
                }
                """;
    }

    /**
     * Stereoscopic 3D top-screen compositor (0=Off, 1=Anaglyph Red/Cyan, 2=Side-by-Side).
     * Also rotates PICA200's 240×400 portrait framebuffer into 400×240 landscape when uRotate != 0.
     */
    public static String stereoFragmentShader() {
        return """
                #version 330 core
                in vec2 vUv;
                uniform sampler2D uLeftTex;
                uniform sampler2D uRightTex;
                uniform int uStereoMode;
                uniform int uHasRight;
                uniform int uRotate;
                out vec4 fragColor;

                vec2 mapUv(vec2 uv) {
                    if (uRotate != 0) {
                        return vec2(uv.y, 1.0 - uv.x);
                    }
                    return uv;
                }

                void main() {
                    if (uStereoMode == 1) {
                        vec2 uvL = mapUv(vUv);
                        vec2 uvR = mapUv(uHasRight != 0 ? vUv : vec2(min(1.0, vUv.x + 0.01), vUv.y));
                        vec4 left = texture(uLeftTex, uvL);
                        vec4 right = uHasRight != 0 ? texture(uRightTex, uvR) : texture(uLeftTex, uvR);
                        fragColor = vec4(left.r, right.g, right.b, 1.0);
                    } else if (uStereoMode == 2) {
                        if (vUv.x < 0.5) {
                            vec2 uv = mapUv(vec2(vUv.x * 2.0, vUv.y));
                            fragColor = vec4(texture(uLeftTex, uv).rgb, 1.0);
                        } else {
                            vec2 uv = mapUv(vec2((vUv.x - 0.5) * 2.0, vUv.y));
                            fragColor = uHasRight != 0
                                    ? vec4(texture(uRightTex, uv).rgb, 1.0)
                                    : vec4(texture(uLeftTex, uv).rgb, 1.0);
                        }
                    } else {
                        fragColor = vec4(texture(uLeftTex, mapUv(vUv)).rgb, 1.0);
                    }
                }
                """;
    }

    /**
     * Zero-allocation 64-bit hash of the exact 6-stage PICA200 TEV state (matches {@link #stateKey}).
     */
    public static long stateHash(int[] regs) {
        long h = 0xcbf29ce484222325L ^ (regs[0x080] & 1);
        h *= 0x100000001b3L;
        for (int s = 0; s < 6; s++) {
            int base = s < 4 ? (0x0C0 + s * 8) : (0x0F0 + (s - 4) * 8);
            h = (h ^ Integer.toUnsignedLong(regs[base])) * 0x100000001b3L;
            h = (h ^ Integer.toUnsignedLong(regs[base + 1])) * 0x100000001b3L;
            h = (h ^ Integer.toUnsignedLong(regs[base + 2])) * 0x100000001b3L;
            h = (h ^ Integer.toUnsignedLong(regs[base + 4])) * 0x100000001b3L;
        }
        return h == 0L ? 1L : h;
    }

    /**
     * Deterministic cache key capturing all 6 PICA200 TEV stage source/combiner/scale configs and
     * texture-unit enable bit so specialized shaders reuse compiled binaries across sessions.
     */
    public static String stateKey(int[] regs) {
        StringBuilder sb = new StringBuilder(144);
        sb.append("pica3_t").append(regs[0x080] & 1);
        for (int s = 0; s < 6; s++) {
            int base = s < 4 ? (0x0C0 + s * 8) : (0x0F0 + (s - 4) * 8);
            sb.append('_').append(Integer.toHexString(regs[base]))
                    .append('.').append(Integer.toHexString(regs[base + 1]))
                    .append('.').append(Integer.toHexString(regs[base + 2]))
                    .append('.').append(Integer.toHexString(regs[base + 4]));
        }
        return sb.toString();
    }

    /**
     * Immediate 6-stage PICA200 TEV uber-shader (zero stutter on first frame while specialized
     * shaders compile asynchronously in the background).
     */
    public static String uberFragmentShader() {
        return """
                #version 330 core
                in vec4 vColor;
                in vec2 vUv;

                uniform sampler2D uTex0;
                uniform int uTex0Enabled;
                uniform ivec4 uTevSrc[6];   // x=srcReg, y=combReg, z=opReg, w=scaleReg
                uniform vec4 uTevConst[6];
                uniform int uAlphaTest;     // GPUREG_FRAGOP_ALPHA_TEST (0x104)

                out vec4 fragColor;

                vec4 selectSrc(int id, vec4 primary, vec4 tex0, vec4 kcol, vec4 prev) {
                    if (id == 0) return primary;
                    if (id == 3) return tex0;
                    if (id == 14) return kcol;
                    if (id == 15) return prev;
                    return primary;
                }

                vec3 applyRgbOp(vec4 s, int op) {
                    if (op == 1) return vec3(1.0) - s.rgb;
                    if (op == 2) return vec3(s.a);
                    if (op == 3) return vec3(1.0 - s.a);
                    if (op == 4) return vec3(s.r);
                    if (op == 5) return vec3(1.0 - s.r);
                    if (op == 8) return vec3(s.g);
                    if (op == 9) return vec3(1.0 - s.g);
                    if (op == 12) return vec3(s.b);
                    if (op == 13) return vec3(1.0 - s.b);
                    return s.rgb;
                }

                float applyAlphaOp(vec4 s, int op) {
                    if (op == 1) return 1.0 - s.a;
                    if (op == 2) return s.r;
                    if (op == 3) return 1.0 - s.r;
                    if (op == 4) return s.g;
                    if (op == 5) return 1.0 - s.g;
                    if (op == 6) return s.b;
                    if (op == 7) return 1.0 - s.b;
                    return s.a;
                }

                vec3 combineRgb(int op, vec3 c0, vec3 c1, vec3 c2) {
                    if (op == 1) return c0 * c1;
                    if (op == 2) return clamp(c0 + c1, 0.0, 1.0);
                    if (op == 3) return clamp(c0 + c1 - vec3(0.5), 0.0, 1.0);
                    if (op == 4) return mix(c1, c0, c2);
                    if (op == 5) return clamp(c0 - c1, 0.0, 1.0);
                    if (op == 6 || op == 7) return vec3(clamp(4.0 * dot(c0 - vec3(0.5), c1 - vec3(0.5)), 0.0, 1.0));
                    if (op == 8) return clamp(c0 * c1 + c2, 0.0, 1.0);
                    if (op == 9) return clamp((c0 + c1) * c2, 0.0, 1.0);
                    return c0;
                }

                float combineAlpha(int op, float a0, float a1, float a2) {
                    if (op == 1) return a0 * a1;
                    if (op == 2) return clamp(a0 + a1, 0.0, 1.0);
                    if (op == 3) return clamp(a0 + a1 - 0.5, 0.0, 1.0);
                    if (op == 4) return mix(a1, a0, a2);
                    if (op == 5) return clamp(a0 - a1, 0.0, 1.0);
                    if (op == 8) return clamp(a0 * a1 + a2, 0.0, 1.0);
                    if (op == 9) return clamp((a0 + a1) * a2, 0.0, 1.0);
                    return a0;
                }

                void main() {
                    vec4 primary = clamp(vColor, 0.0, 1.0);
                    vec4 tex0 = uTex0Enabled != 0 ? texture(uTex0, vec2(vUv.x, 1.0 - vUv.y)) : vec4(1.0);
                    vec4 prev = primary;
                    bool anyCfg = false;
                    for (int s = 0; s < 6; s++) {
                        int srcReg = uTevSrc[s].x;
                        int combReg = uTevSrc[s].y;
                        int opReg = uTevSrc[s].z;
                        int scaleReg = uTevSrc[s].w;
                        if (srcReg == 0 && combReg == 0) continue;
                        anyCfg = true;
                        vec4 kcol = uTevConst[s];
                        vec3 c0 = applyRgbOp(selectSrc(srcReg & 15, primary, tex0, kcol, prev), opReg & 15);
                        vec3 c1 = applyRgbOp(selectSrc((srcReg >> 4) & 15, primary, tex0, kcol, prev), (opReg >> 4) & 15);
                        vec3 c2 = applyRgbOp(selectSrc((srcReg >> 8) & 15, primary, tex0, kcol, prev), (opReg >> 8) & 15);
                        float rgbScale = float(1 << min(2, scaleReg & 3));
                        vec3 rgb = clamp(combineRgb(combReg & 15, c0, c1, c2) * rgbScale, 0.0, 1.0);

                        float a0 = applyAlphaOp(selectSrc((srcReg >> 16) & 15, primary, tex0, kcol, prev), (opReg >> 12) & 7);
                        float a1 = applyAlphaOp(selectSrc((srcReg >> 20) & 15, primary, tex0, kcol, prev), (opReg >> 15) & 7);
                        float a2 = applyAlphaOp(selectSrc((srcReg >> 24) & 15, primary, tex0, kcol, prev), (opReg >> 18) & 7);
                        float alpScale = float(1 << min(2, (scaleReg >> 16) & 3));
                        float alp = clamp(combineAlpha((combReg >> 16) & 15, a0, a1, a2) * alpScale, 0.0, 1.0);
                        prev = vec4(rgb, alp);
                    }
                    vec4 outColor = anyCfg ? prev : (primary * tex0);
                    if ((uAlphaTest & 1) != 0) {
                        int fn = (uAlphaTest >> 4) & 7;
                        int aByte = int(clamp(outColor.a, 0.0, 1.0) * 255.0 + 0.5);
                        int ref = (uAlphaTest >> 8) & 255;
                        bool pass = (fn == 1) || (fn == 2 && aByte == ref) || (fn == 3 && aByte != ref)
                                || (fn == 4 && aByte < ref) || (fn == 5 && aByte <= ref)
                                || (fn == 6 && aByte > ref) || (fn == 7 && aByte >= ref);
                        if (!pass) discard;
                    }
                    fragColor = outColor;
                }
                """;
    }

    /** Generates a branch-free specialized GLSL 330 Core shader for the exact 6-stage TEV config. */
    public static String specializedFragmentShader(int[] regs) {
        boolean tex0On = (regs[0x080] & 1) != 0;
        StringBuilder sb = new StringBuilder(1024);
        sb.append("#version 330 core\n");
        sb.append("in vec4 vColor;\nin vec2 vUv;\n");
        sb.append("uniform sampler2D uTex0;\n");
        sb.append("uniform vec4 uTevConst[6];\n");
        sb.append("uniform int uAlphaTest;\n");
        sb.append("out vec4 fragColor;\n");
        sb.append("void main() {\n");
        sb.append("  vec4 primary = clamp(vColor, 0.0, 1.0);\n");
        sb.append(tex0On
                ? "  vec4 tex0 = texture(uTex0, vec2(vUv.x, 1.0 - vUv.y));\n"
                : "  vec4 tex0 = vec4(1.0);\n");
        sb.append("  vec4 prev = primary;\n");

        boolean anyCfg = false;
        for (int s = 0; s < 6; s++) {
            int base = s < 4 ? (0x0C0 + s * 8) : (0x0F0 + (s - 4) * 8);
            int srcReg = regs[base];
            int opReg = regs[base + 1];
            int combReg = regs[base + 2];
            int scaleReg = regs[base + 4];
            if (srcReg == 0 && combReg == 0) continue;
            anyCfg = true;
            String s0 = rgbOpExpr(srcExpr(srcReg & 0xF, s), opReg & 0xF);
            String s1 = rgbOpExpr(srcExpr((srcReg >>> 4) & 0xF, s), (opReg >>> 4) & 0xF);
            String s2 = rgbOpExpr(srcExpr((srcReg >>> 8) & 0xF, s), (opReg >>> 8) & 0xF);
            String rgbExpr = combineExpr(combReg & 0xF, s0, s1, s2, "vec3(0.0)", "vec3(1.0)", true);
            int rSh = Math.min(2, scaleReg & 3);
            if (rSh > 0) rgbExpr = "clamp(" + rgbExpr + " * " + (1 << rSh) + ".0, vec3(0.0), vec3(1.0))";

            String a0 = alphaOpExpr(srcExpr((srcReg >>> 16) & 0xF, s), (opReg >>> 12) & 7);
            String a1 = alphaOpExpr(srcExpr((srcReg >>> 20) & 0xF, s), (opReg >>> 15) & 7);
            String a2 = alphaOpExpr(srcExpr((srcReg >>> 24) & 0xF, s), (opReg >>> 18) & 7);
            String aExpr = combineExpr((combReg >>> 16) & 0xF, a0, a1, a2, "0.0", "1.0", false);
            int aSh = Math.min(2, (scaleReg >>> 16) & 3);
            if (aSh > 0) aExpr = "clamp(" + aExpr + " * " + (1 << aSh) + ".0, 0.0, 1.0)";
            sb.append("  prev = vec4(").append(rgbExpr).append(", ").append(aExpr).append(");\n");
        }
        sb.append(anyCfg ? "  vec4 outColor = prev;\n" : "  vec4 outColor = primary * tex0;\n");
        sb.append("  if ((uAlphaTest & 1) != 0) {\n");
        sb.append("    int fn = (uAlphaTest >> 4) & 7;\n");
        sb.append("    int aByte = int(clamp(outColor.a, 0.0, 1.0) * 255.0 + 0.5);\n");
        sb.append("    int ref = (uAlphaTest >> 8) & 255;\n");
        sb.append("    bool pass = (fn == 1) || (fn == 2 && aByte == ref) || (fn == 3 && aByte != ref)\n");
        sb.append("        || (fn == 4 && aByte < ref) || (fn == 5 && aByte <= ref)\n");
        sb.append("        || (fn == 6 && aByte > ref) || (fn == 7 && aByte >= ref);\n");
        sb.append("    if (!pass) discard;\n");
        sb.append("  }\n");
        sb.append("  fragColor = outColor;\n");
        sb.append("}\n");
        return sb.toString();
    }

    /** Generates a branch-free specialized GLSL 450 (Vulkan SPIR-V) shader for the exact 6-stage PICA200 TEV config. */
    public static String specializedVulkanFragmentShader(int[] regs) {
        boolean tex0On = (regs[0x080] & 1) != 0;
        StringBuilder sb = new StringBuilder(1024);
        sb.append("#version 450\n")
                .append("layout(location = 0) in vec4 vColor;\n")
                .append("layout(location = 1) in vec2 vUv;\n")
                .append("layout(location = 0) out vec4 fragColor;\n")
                .append("layout(std140, set = 0, binding = 0) uniform PicaUbo {\n")
                .append("  vec4  uFbAndFlags;\n")
                .append("  ivec4 uTevSrc[6];\n")
                .append("  vec4  uTevConst[6];\n")
                .append("} ubo;\n")
                .append("layout(set = 0, binding = 1) uniform sampler2D uTex0;\n")
                .append("void main() {\n")
                .append("  vec4 primary = clamp(vColor, 0.0, 1.0);\n")
                .append(tex0On
                        ? "  vec4 tex0 = texture(uTex0, vec2(vUv.x, 1.0 - vUv.y));\n"
                        : "  vec4 tex0 = vec4(1.0);\n")
                .append("  vec4 prev = primary;\n");

        boolean anyCfg = false;
        for (int s = 0; s < 6; s++) {
            int base = s < 4 ? (0x0C0 + s * 8) : (0x0F0 + (s - 4) * 8);
            int srcReg = regs[base];
            int opReg = regs[base + 1];
            int combReg = regs[base + 2];
            int scaleReg = regs[base + 4];
            if (srcReg == 0 && combReg == 0) continue;
            anyCfg = true;
            String s0 = rgbOpExpr(srcExprVk(srcReg & 0xF, s), opReg & 0xF);
            String s1 = rgbOpExpr(srcExprVk((srcReg >>> 4) & 0xF, s), (opReg >>> 4) & 0xF);
            String s2 = rgbOpExpr(srcExprVk((srcReg >>> 8) & 0xF, s), (opReg >>> 8) & 0xF);
            String rgbExpr = combineExpr(combReg & 0xF, s0, s1, s2, "vec3(0.0)", "vec3(1.0)", true);
            int rSh = Math.min(2, scaleReg & 3);
            if (rSh > 0) rgbExpr = "clamp(" + rgbExpr + " * " + (1 << rSh) + ".0, vec3(0.0), vec3(1.0))";

            String a0 = alphaOpExpr(srcExprVk((srcReg >>> 16) & 0xF, s), (opReg >>> 12) & 7);
            String a1 = alphaOpExpr(srcExprVk((srcReg >>> 20) & 0xF, s), (opReg >>> 15) & 7);
            String a2 = alphaOpExpr(srcExprVk((srcReg >>> 24) & 0xF, s), (opReg >>> 18) & 7);
            String aExpr = combineExpr((combReg >>> 16) & 0xF, a0, a1, a2, "0.0", "1.0", false);
            int aSh = Math.min(2, (scaleReg >>> 16) & 3);
            if (aSh > 0) aExpr = "clamp(" + aExpr + " * " + (1 << aSh) + ".0, 0.0, 1.0)";
            sb.append("  prev = vec4(").append(rgbExpr).append(", ").append(aExpr).append(");\n");
        }
        sb.append(anyCfg ? "  vec4 outCol = prev;\n" : "  vec4 outCol = primary * tex0;\n")
                .append("  int alphaTest = floatBitsToInt(ubo.uFbAndFlags.w);\n")
                .append("  if ((alphaTest & 1) != 0) {\n")
                .append("    int fn = (alphaTest >> 4) & 7;\n")
                .append("    int aByte = int(clamp(outCol.a, 0.0, 1.0) * 255.0 + 0.5);\n")
                .append("    int ref = (alphaTest >> 8) & 255;\n")
                .append("    bool pass = (fn == 1)\n")
                .append("        || (fn == 2 && aByte == ref)\n")
                .append("        || (fn == 3 && aByte != ref)\n")
                .append("        || (fn == 4 && aByte < ref) || (fn == 5 && aByte <= ref)\n")
                .append("        || (fn == 6 && aByte > ref) || (fn == 7 && aByte >= ref);\n")
                .append("    if (!pass) discard;\n")
                .append("  }\n")
                .append("  fragColor = outCol;\n}\n");
        return sb.toString();
    }

    private static String srcExprVk(int id, int stage) {
        return switch (id) {
            case 0 -> "primary";
            case 3 -> "tex0";
            case 14 -> "ubo.uTevConst[" + stage + "]";
            case 15 -> "prev";
            default -> "primary";
        };
    }

    private static String srcExpr(int id, int stage) {
        return switch (id) {
            case 0 -> "primary";
            case 3 -> "tex0";
            case 14 -> "uTevConst[" + stage + "]";
            case 15 -> "prev";
            default -> "primary";
        };
    }

    private static String rgbOpExpr(String s, int op) {
        return switch (op) {
            case 1 -> "(vec3(1.0) - " + s + ".rgb)";
            case 2 -> "vec3(" + s + ".a)";
            case 3 -> "vec3(1.0 - " + s + ".a)";
            case 4 -> "vec3(" + s + ".r)";
            case 5 -> "vec3(1.0 - " + s + ".r)";
            case 8 -> "vec3(" + s + ".g)";
            case 9 -> "vec3(1.0 - " + s + ".g)";
            case 12 -> "vec3(" + s + ".b)";
            case 13 -> "vec3(1.0 - " + s + ".b)";
            default -> s + ".rgb";
        };
    }

    private static String alphaOpExpr(String s, int op) {
        return switch (op) {
            case 1 -> "(1.0 - " + s + ".a)";
            case 2 -> s + ".r";
            case 3 -> "(1.0 - " + s + ".r)";
            case 4 -> s + ".g";
            case 5 -> "(1.0 - " + s + ".g)";
            case 6 -> s + ".b";
            case 7 -> "(1.0 - " + s + ".b)";
            default -> s + ".a";
        };
    }

    private static String combineExpr(int op, String c0, String c1, String c2, String lo, String hi, boolean isRgb) {
        return switch (op) {
            case 1 -> "(" + c0 + " * " + c1 + ")";
            case 2 -> "clamp(" + c0 + " + " + c1 + ", " + lo + ", " + hi + ")";
            case 3 -> "clamp(" + c0 + " + " + c1 + " - " + (isRgb ? "vec3(0.5)" : "0.5") + ", " + lo + ", " + hi + ")";
            case 4 -> "mix(" + c1 + ", " + c0 + ", " + c2 + ")";
            case 5 -> "clamp(" + c0 + " - " + c1 + ", " + lo + ", " + hi + ")";
            case 6, 7 -> isRgb ? "vec3(clamp(4.0 * dot(" + c0 + " - vec3(0.5), " + c1 + " - vec3(0.5)), 0.0, 1.0))" : c0;
            case 8 -> "clamp(" + c0 + " * " + c1 + " + " + c2 + ", " + lo + ", " + hi + ")";
            case 9 -> "clamp((" + c0 + " + " + c1 + ") * " + c2 + ", " + lo + ", " + hi + ")";
            default -> c0;
        };
    }
}
