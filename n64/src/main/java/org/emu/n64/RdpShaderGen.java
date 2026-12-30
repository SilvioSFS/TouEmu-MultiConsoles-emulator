// SPDX-License-Identifier: MIT
package org.emu.n64;

/**
 * Clean-room GLSL 330 Core shader generator for Nintendo 64 RDP 1-cycle & 2-cycle
 * Color Combiner equations, alpha compare, and fog, derived strictly from public n64brew
 * RDP command documentation.
 */
public final class RdpShaderGen {
    private RdpShaderGen() {}

    public static String vertexShader() {
        return """
                #version 330 core
                layout(location = 0) in vec4 aPosW;   // x, y, z(0..1), 1/W (or object x,y,z,1 when uUseGpuMvp!=0)
                layout(location = 1) in vec4 aColor;  // r, g, b, a (0..1)
                layout(location = 2) in vec2 aUv;     // tile 0 s, t
                layout(location = 3) in vec2 aUv1;    // tile 1 s, t (2-cycle multi-texturing)

                uniform vec2 uFbSize;
                uniform int uUseGpuMvp;
                uniform mat4 uMvpMatrix;

                out vec4 vColor;
                out vec2 vUv;
                out vec2 vUv1;

                void main() {
                    if (uUseGpuMvp != 0) {
                        gl_Position = uMvpMatrix * vec4(aPosW.xyz, 1.0);
                    } else {
                        float ndcX = (aPosW.x / uFbSize.x) * 2.0 - 1.0;
                        float ndcY = 1.0 - (aPosW.y / uFbSize.y) * 2.0;
                        float ndcZ = clamp(aPosW.z, 0.0, 1.0) * 2.0 - 1.0;
                        float clipW = (aPosW.w > 1e-6) ? (1.0 / aPosW.w) : 1.0;
                        gl_Position = vec4(ndcX * clipW, ndcY * clipW, ndcZ * clipW, clipW);
                    }
                    vColor = aColor;
                    vUv = aUv;
                    vUv1 = aUv1;
                }
                """;
    }

    /** Cache key for specialized N64 Color Combiner shaders (v2: perspective + dual TEXEL0/TEXEL1 + CVG_X_ALPHA). */
    public static String stateKey(int combineHigh, int combineLow, int cycleType, boolean textured) {
        return "rdp2_" + Integer.toHexString(combineHigh) + "_" + Integer.toHexString(combineLow)
                + "_c" + cycleType + "_t" + (textured ? 1 : 0);
    }

    /** Returns true when the RDP Color Combiner configuration references TEXEL1 (selector 2). */
    public static boolean usesTexel1(int combineHigh, int combineLow, int cycleType) {
        if (cycleType == 2 || cycleType == 3) return false;
        return cycleUsesTexel1(combineHigh, combineLow, true)
                || (cycleType == 1 && cycleUsesTexel1(combineHigh, combineLow, false));
    }

    private static boolean cycleUsesTexel1(int high, int low, boolean last) {
        int a = (high >>> (last ? 5 : 20)) & 15;
        int b = (low >>> (last ? 24 : 28)) & 15;
        int factor = (high >>> (last ? 0 : 15)) & 31;
        int c = (factor >= 7 && factor <= 12) ? (factor - 7) : Math.min(15, factor);
        int d = (low >>> (last ? 6 : 15)) & 7;
        int aa = (last ? low >>> 21 : high >>> 12) & 7;
        int ab = (last ? low >>> 3 : low >>> 12) & 7;
        int ac = (last ? low >>> 18 : high >>> 9) & 7;
        int ad = (last ? low >>> 0 : low >>> 9) & 7;
        return a == 2 || b == 2 || c == 2 || d == 2 || aa == 2 || ab == 2 || ac == 2 || ad == 2;
    }

    /** Immediate N64 RDP 1-cycle & 2-cycle Color Combiner uber-shader (zero first-frame stutter). */
    public static String uberFragmentShader() {
        return """
                #version 330 core
                in vec4 vColor;
                in vec2 vUv;
                in vec2 vUv1;

                uniform sampler2D uTex0;
                uniform sampler2D uTex1;
                uniform int uTextured;
                uniform int uHasTex1;
                uniform int uCycleType;   // 0=1-cycle, 1=2-cycle, 2=copy, 3=fill
                uniform ivec4 uRgb0;      // a, b, c, d (cycle 0)
                uniform ivec4 uAlp0;      // aa, ab, ac, ad (cycle 0)
                uniform ivec4 uRgb1;      // a, b, c, d (cycle 1)
                uniform ivec4 uAlp1;      // aa, ab, ac, ad (cycle 1)
                uniform int uAlphaFactor0;
                uniform int uAlphaFactor1;
                uniform vec4 uPrimColor;
                uniform vec4 uEnvColor;
                uniform vec4 uFogColor;
                uniform vec4 uBlendColor;
                uniform float uPrimLodFrac;
                uniform int uAlphaCompare;
                uniform int uAlphaCutout; // CVG_X_ALPHA cutout (fences/leaves/foliage)
                uniform int uFogMode;     // 0=off, 1=shade alpha, 2=fog alpha

                out vec4 fragColor;

                vec4 pickColor(int idx, vec4 combined, vec4 tex0, vec4 tex1, vec4 shade) {
                    if (idx == 0) return combined;
                    if (idx == 1) return tex0;
                    if (idx == 2) return tex1;
                    if (idx == 3) return uPrimColor;
                    if (idx == 4) return shade;
                    if (idx == 5) return uEnvColor;
                    if (idx == 6) return vec4(1.0);
                    if (idx == 14) return vec4(uPrimLodFrac);
                    return vec4(0.0);
                }

                vec4 evalCycle(ivec4 rgbSel, ivec4 alpSel, int alphaFac, vec4 combined, vec4 tex0, vec4 tex1, vec4 shade) {
                    vec4 a = pickColor(rgbSel.x, combined, tex0, tex1, shade);
                    vec4 b = pickColor(rgbSel.y, combined, tex0, tex1, shade);
                    vec4 c = pickColor(rgbSel.z, combined, tex0, tex1, shade);
                    vec4 d = pickColor(rgbSel.w, combined, tex0, tex1, shade);
                    vec3 scale = alphaFac != 0 ? vec3(c.a) : c.rgb;
                    vec3 rgb = clamp((a.rgb - b.rgb) * scale + d.rgb, 0.0, 1.0);

                    float aa = pickColor(alpSel.x, combined, tex0, tex1, shade).a;
                    float ab = pickColor(alpSel.y, combined, tex0, tex1, shade).a;
                    float ac = pickColor(alpSel.z, combined, tex0, tex1, shade).a;
                    float ad = pickColor(alpSel.w, combined, tex0, tex1, shade).a;
                    float alp = clamp((aa - ab) * ac + ad, 0.0, 1.0);
                    return vec4(rgb, alp);
                }

                void main() {
                    if (uCycleType == 3) {
                        fragColor = vec4(vColor.rgb, 1.0);
                        return;
                    }
                    vec4 tex0 = uTextured != 0 ? texture(uTex0, vUv) : vec4(1.0);
                    vec4 tex1 = (uTextured != 0 && uHasTex1 != 0) ? texture(uTex1, vUv1) : tex0;
                    vec4 shade = clamp(vColor, 0.0, 1.0);
                    vec4 res;
                    if (uCycleType == 2) {
                        res = tex0;
                    } else {
                        vec4 comb = vec4(0.0);
                        if (uCycleType == 1) {
                            comb = evalCycle(uRgb0, uAlp0, uAlphaFactor0, comb, tex0, tex1, shade);
                        }
                        res = evalCycle(uRgb1, uAlp1, uAlphaFactor1, comb, tex0, tex1, shade);
                    }
                    if (uAlphaCutout != 0 && res.a < 0.125) {
                        discard;
                    }
                    if (uAlphaCompare != 0 && res.a < uBlendColor.a) {
                        discard;
                    }
                    if (uFogMode != 0) {
                        float f = (uFogMode == 1) ? shade.a : uFogColor.a;
                        res.rgb = mix(res.rgb, uFogColor.rgb, f);
                    }
                    fragColor = res;
                }
                """;
    }

    /** Generates a branch-free specialized GLSL 330 Core shader for an exact RDP Combine mode. */
    public static String specializedFragmentShader(int combineHigh, int combineLow, int cycleType, boolean textured) {
        boolean needTex1 = textured && usesTexel1(combineHigh, combineLow, cycleType);
        StringBuilder sb = new StringBuilder(1024);
        sb.append("#version 330 core\n");
        sb.append("in vec4 vColor;\nin vec2 vUv;\nin vec2 vUv1;\n");
        sb.append("uniform sampler2D uTex0;\nuniform sampler2D uTex1;\nuniform int uHasTex1;\n");
        sb.append("uniform vec4 uPrimColor;\nuniform vec4 uEnvColor;\nuniform vec4 uFogColor;\nuniform vec4 uBlendColor;\n");
        sb.append("uniform float uPrimLodFrac;\nuniform int uAlphaCompare;\nuniform int uAlphaCutout;\nuniform int uFogMode;\n");
        sb.append("out vec4 fragColor;\nvoid main() {\n");
        if (cycleType == 3) {
            sb.append("  fragColor = vec4(vColor.rgb, 1.0);\n}\n");
            return sb.toString();
        }
        sb.append(textured ? "  vec4 tex0 = texture(uTex0, vUv);\n" : "  vec4 tex0 = vec4(1.0);\n");
        sb.append(needTex1 ? "  vec4 tex1 = (uHasTex1 != 0) ? texture(uTex1, vUv1) : tex0;\n" : "  vec4 tex1 = tex0;\n");
        sb.append("  vec4 shade = clamp(vColor, 0.0, 1.0);\n");
        if (cycleType == 2) {
            sb.append("  vec4 res = tex0;\n");
        } else {
            sb.append("  vec4 comb = vec4(0.0);\n");
            if (cycleType == 1) {
                appendCycle(sb, "comb", combineHigh, combineLow, false);
            }
            appendCycle(sb, "vec4 res", combineHigh, combineLow, true);
        }
        sb.append("  if (uAlphaCutout != 0 && res.a < 0.125) discard;\n");
        sb.append("  if (uAlphaCompare != 0 && res.a < uBlendColor.a) discard;\n");
        sb.append("  if (uFogMode != 0) {\n");
        sb.append("    float f = (uFogMode == 1) ? shade.a : uFogColor.a;\n");
        sb.append("    res.rgb = mix(res.rgb, uFogColor.rgb, f);\n  }\n");
        sb.append("  fragColor = res;\n}\n");
        return sb.toString();
    }

    private static void appendCycle(StringBuilder sb, String target, int high, int low, boolean last) {
        int a = (high >>> (last ? 5 : 20)) & 15;
        int b = (low >>> (last ? 24 : 28)) & 15;
        int factor = (high >>> (last ? 0 : 15)) & 31;
        boolean alphaFactor = factor >= 7 && factor <= 12;
        int c = alphaFactor ? factor - 7 : Math.min(15, factor);
        int d = (low >>> (last ? 6 : 15)) & 7;
        int aa = (last ? low >>> 21 : high >>> 12) & 7;
        int ab = (low >>> (last ? 3 : 12)) & 7;
        int ac = (last ? low >>> 18 : high >>> 9) & 7;
        int ad = (low >>> (last ? 0 : 9)) & 7;

        String cExpr = alphaFactor ? ("vec3(" + colorExpr(c) + ".a)") : (colorExpr(c) + ".rgb");
        sb.append("  ").append(target).append(" = vec4(clamp((")
                .append(colorExpr(a)).append(".rgb - ").append(colorExpr(b)).append(".rgb) * ")
                .append(cExpr).append(" + ").append(colorExpr(d)).append(".rgb, 0.0, 1.0), clamp((")
                .append(colorExpr(aa)).append(".a - ").append(colorExpr(ab)).append(".a) * ")
                .append(colorExpr(ac)).append(".a + ").append(colorExpr(ad)).append(".a, 0.0, 1.0));\n");
    }

    private static String colorExpr(int idx) {
        return switch (idx) {
            case 0 -> "comb";
            case 1 -> "tex0";
            case 2 -> "tex1";
            case 3 -> "uPrimColor";
            case 4 -> "shade";
            case 5 -> "uEnvColor";
            case 6 -> "vec4(1.0)";
            case 14 -> "vec4(uPrimLodFrac)";
            default -> "vec4(0.0)";
        };
    }
}
