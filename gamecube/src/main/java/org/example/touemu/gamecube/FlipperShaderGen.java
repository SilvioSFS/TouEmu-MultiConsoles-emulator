package org.example.touemu.gamecube;

/**
 * Clean-room GLSL 330 Core shader generator for the Nintendo GameCube Flipper GPU:
 * provides both an immediate zero-stutter 16-stage TEV uber-shader (color + alpha + KONST)
 * and a specialized per-TEV-configuration fragment shader generator for asynchronous compilation
 * and disk caching.
 */
public final class FlipperShaderGen {
    public static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec4 aColor;
            layout(location = 2) in vec2 aUv;
            uniform int uUseGpuTransform;
            uniform mat4 uPosMtx;
            uniform mat4 uProjMtx;
            uniform vec4 uViewport; // x, y, halfW, halfH
            out vec4 vColor;
            out vec2 vUv;
            void main() {
                if (uUseGpuTransform != 0) {
                    vec4 eye = uPosMtx * vec4(aPos, 1.0);
                    vec4 clip = uProjMtx * vec4(eye.xyz, 1.0);
                    float invW = abs(clip.w) > 1e-6 ? (1.0 / clip.w) : 1.0;
                    float sx = uViewport.x + (clip.x * invW + 1.0) * uViewport.z;
                    float sy = uViewport.y + (1.0 - clip.y * invW) * uViewport.w;
                    float ndcX = (sx / 320.0) - 1.0;
                    float ndcY = 1.0 - (sy / 264.0);
                    float ndcZ = clamp(clip.z * invW * 0.5 + 0.5, 0.0, 1.0) * 2.0 - 1.0;
                    float cw = abs(clip.w) > 1e-6 ? abs(clip.w) : 1.0;
                    gl_Position = vec4(ndcX * cw, ndcY * cw, ndcZ * cw, cw);
                } else {
                    float ndcX = (aPos.x / 320.0) - 1.0;
                    float ndcY = 1.0 - (aPos.y / 264.0);
                    float ndcZ = clamp(aPos.z, 0.0, 1.0) * 2.0 - 1.0;
                    gl_Position = vec4(ndcX, ndcY, ndcZ, 1.0);
                }
                vColor = aColor;
                vUv = aUv;
            }
            """;

    /**
     * Immediate 16-stage TEV uber-shader (color + alpha + KONST) used on first draw of any new
     * TEV state to guarantee zero compilation stutter while specialized shaders link asynchronously.
     */
    public static final String UBER_FRAGMENT_SHADER = """
            #version 330 core
            in vec4 vColor;
            in vec2 vUv;
            out vec4 fragColor;

            uniform int uNumStages;
            uniform int uColEnv[16];
            uniform int uAlpEnv[16];
            uniform int uTref[16];
            uniform int uKsel[8];
            uniform vec4 uTevReg[4];
            uniform vec4 uKonst[4];
            uniform int uTexPresent;
            uniform int uFogType;
            uniform vec3 uFogColor;
            uniform vec2 uFogParams; // x = A scale, y = C offset
            uniform sampler2D uTex0;
            uniform sampler2D uTex1;
            uniform sampler2D uTex2;
            uniform sampler2D uTex3;

            vec3 applyFlipperFog(vec3 col) {
                if (uFogType == 0) return col;
                float z = clamp(gl_FragCoord.z, 0.0, 1.0);
                float f = clamp(uFogParams.x * z - uFogParams.y, 0.0, 1.0);
                if (uFogType == 4) f = 1.0 - exp2(-8.0 * f);
                else if (uFogType == 5) f = 1.0 - exp2(-8.0 * f * f);
                else if (uFogType == 6) f = exp2(-8.0 * (1.0 - f));
                else if (uFogType == 7) { float inv = 1.0 - f; f = exp2(-8.0 * inv * inv); }
                return mix(col, uFogColor, clamp(f, 0.0, 1.0));
            }

            vec4 sampleMap(int m, vec2 uv) {
                int idx = m & 3;
                if ((uTexPresent & (1 << idx)) == 0) return vec4(1.0);
                if (idx == 0) return texture(uTex0, uv);
                if (idx == 1) return texture(uTex1, uv);
                if (idx == 2) return texture(uTex2, uv);
                return texture(uTex3, uv);
            }

            vec3 selKonstRgb(int stage) {
                int ksel = uKsel[stage >> 1];
                int kc = ((stage & 1) == 0) ? ((ksel >> 4) & 31) : ((ksel >> 14) & 31);
                if (kc < 8) return vec3(float(8 - kc) / 8.0);
                if (kc >= 12 && kc <= 15) return uKonst[kc - 12].rgb;
                if (kc >= 16 && kc <= 19) return vec3(uKonst[kc - 16].r);
                if (kc >= 20 && kc <= 23) return vec3(uKonst[kc - 20].g);
                if (kc >= 24 && kc <= 27) return vec3(uKonst[kc - 24].b);
                if (kc >= 28 && kc <= 31) return vec3(uKonst[kc - 28].a);
                return vec3(1.0);
            }

            float selKonstAlpha(int stage) {
                int ksel = uKsel[stage >> 1];
                int ka = ((stage & 1) == 0) ? ((ksel >> 9) & 31) : ((ksel >> 19) & 31);
                if (ka < 8) return float(8 - ka) / 8.0;
                if (ka >= 16 && ka <= 19) return uKonst[ka - 16].r;
                if (ka >= 20 && ka <= 23) return uKonst[ka - 20].g;
                if (ka >= 24 && ka <= 27) return uKonst[ka - 24].b;
                if (ka >= 28 && ka <= 31) return uKonst[ka - 28].a;
                return 1.0;
            }

            vec3 selColor(int sel, vec4 prev, vec4 c1, vec4 c2, vec4 c3, vec4 tex, vec4 ras, int stage) {
                if (sel == 0) return prev.rgb;
                if (sel == 1) return vec3(prev.a);
                if (sel == 2) return c1.rgb;
                if (sel == 3) return vec3(c1.a);
                if (sel == 4) return c2.rgb;
                if (sel == 5) return vec3(c2.a);
                if (sel == 6) return c3.rgb;
                if (sel == 7) return vec3(c3.a);
                if (sel == 8) return tex.rgb;
                if (sel == 9) return vec3(tex.a);
                if (sel == 10) return ras.rgb;
                if (sel == 11) return vec3(ras.a);
                if (sel == 12) return vec3(1.0);
                if (sel == 13) return vec3(0.5);
                if (sel == 14) return selKonstRgb(stage);
                return vec3(0.0);
            }

            float selAlpha(int sel, vec4 prev, vec4 c1, vec4 c2, vec4 c3, vec4 tex, vec4 ras, int stage) {
                if (sel == 0) return prev.a;
                if (sel == 1) return c1.a;
                if (sel == 2) return c2.a;
                if (sel == 3) return c3.a;
                if (sel == 4) return tex.a;
                if (sel == 5) return ras.a;
                if (sel == 6) return selKonstAlpha(stage);
                return 0.0;
            }

            void main() {
                vec4 ras = vColor;
                vec4 prev = ras;
                vec4 c1 = uTevReg[1];
                vec4 c2 = uTevReg[2];
                vec4 c3 = uTevReg[3];
                bool anyCfg = false;
                for (int s = 0; s < 16; s++) {
                    if (s >= uNumStages) break;
                    int ce = uColEnv[s];
                    int ae = uAlpEnv[s];
                    if (ce == 0 && ae == 0) continue;
                    anyCfg = true;
                    int tref = uTref[s];
                    vec4 tex = ((tref & 0x40) != 0) ? sampleMap(tref & 7, vUv) : vec4(1.0);

                    vec3 a = selColor((ce >> 12) & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 b = selColor((ce >> 8) & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 c = selColor((ce >> 4) & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 d = selColor(ce & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 blend = mix(a, b, c);
                    vec3 val = ((ce >> 18) & 1) != 0 ? (d - blend) : (d + blend);
                    int sh = (ce >> 20) & 3;
                    if (sh == 1) val *= 2.0;
                    else if (sh == 2) val *= 4.0;
                    else if (sh == 3) val *= 0.5;
                    if (((ce >> 19) & 1) != 0) val = clamp(val, 0.0, 1.0);
                    else val = fract(val);

                    float aval = ras.a;
                    if (ae != 0) {
                        float aa = selAlpha((ae >> 13) & 7, prev, c1, c2, c3, tex, ras, s);
                        float ab = selAlpha((ae >> 10) & 7, prev, c1, c2, c3, tex, ras, s);
                        float ac = selAlpha((ae >> 7) & 7, prev, c1, c2, c3, tex, ras, s);
                        float ad = selAlpha((ae >> 4) & 7, prev, c1, c2, c3, tex, ras, s);
                        float ablend = mix(aa, ab, ac);
                        aval = ((ae >> 18) & 1) != 0 ? (ad - ablend) : (ad + ablend);
                        int ash = (ae >> 20) & 3;
                        if (ash == 1) aval *= 2.0;
                        else if (ash == 2) aval *= 4.0;
                        else if (ash == 3) aval *= 0.5;
                        if (((ae >> 19) & 1) != 0) aval = clamp(aval, 0.0, 1.0);
                        else aval = fract(aval);
                    }

                    int dst = (ce >> 22) & 3;
                    int adst = (ae >> 22) & 3;
                    if (dst == 0) prev.rgb = val;
                    else if (dst == 1) c1.rgb = val;
                    else if (dst == 2) c2.rgb = val;
                    else c3.rgb = val;

                    if (adst == 0) prev.a = aval;
                    else if (adst == 1) c1.a = aval;
                    else if (adst == 2) c2.a = aval;
                    else c3.a = aval;
                }
                vec4 outCol = anyCfg ? prev : ras;
                outCol.rgb = applyFlipperFog(outCol.rgb);
                fragColor = outCol;
            }
            """;

    private FlipperShaderGen() { }

    /** Computes a deterministic key identifying the active Flipper TEV stage + fog configuration. */
    public static String stateKey(int numStages, int[] bpRegs, int texPresentMask) {
        int fogType = (bpRegs[0xEE] >>> 21) & 7;
        StringBuilder sb = new StringBuilder(96);
        sb.append("v3_s").append(numStages).append("_t").append(texPresentMask).append("_f").append(fogType);
        for (int s = 0; s < numStages; s++) {
            int ce = bpRegs[0xC0 + s * 2];
            int ae = bpRegs[0xC1 + s * 2];
            int tref = bpRegs[0x28 + (s >>> 1)];
            int trefHalf = (s & 1) == 0 ? (tref & 0xFFF) : ((tref >>> 12) & 0xFFF);
            int ksel = bpRegs[0xF6 + (s >>> 1)];
            int ks = (s & 1) == 0 ? ((ksel >>> 4) & 0x3FF) : ((ksel >>> 14) & 0x3FF);
            sb.append('_').append(Integer.toHexString(ce))
                    .append('.').append(Integer.toHexString(ae))
                    .append('.').append(Integer.toHexString(trefHalf & 0x47))
                    .append('.').append(Integer.toHexString(ks));
        }
        return sb.toString();
    }

    /** Generates a specialized branch-free GLSL 330 Core fragment shader for an exact TEV state. */
    public static String generateSpecializedFragment(int numStages, int[] colEnv, int[] alpEnv,
                                                     int[] trefHalf, int texPresentMask) {
        return generateSpecializedFragment(numStages, colEnv, alpEnv, trefHalf, null, texPresentMask);
    }

    public static String generateSpecializedFragment(int numStages, int[] colEnv, int[] alpEnv,
                                                     int[] trefHalf, int[] kselRegs, int texPresentMask) {
        StringBuilder sb = new StringBuilder(1536);
        sb.append("#version 330 core\n")
                .append("in vec4 vColor;\n")
                .append("in vec2 vUv;\n")
                .append("out vec4 fragColor;\n")
                .append("uniform vec4 uTevReg[4];\n")
                .append("uniform vec4 uKonst[4];\n")
                .append("uniform int uFogType;\n")
                .append("uniform vec3 uFogColor;\n")
                .append("uniform vec2 uFogParams;\n")
                .append("uniform sampler2D uTex0;\n")
                .append("uniform sampler2D uTex1;\n")
                .append("uniform sampler2D uTex2;\n")
                .append("uniform sampler2D uTex3;\n")
                .append("void main() {\n")
                .append("  vec4 ras = vColor;\n")
                .append("  vec4 prev = ras;\n")
                .append("  vec4 c1 = uTevReg[1];\n")
                .append("  vec4 c2 = uTevReg[2];\n")
                .append("  vec4 c3 = uTevReg[3];\n");

        boolean anyCfg = false;
        for (int s = 0; s < numStages; s++) {
            int ce = colEnv[s];
            int ae = alpEnv[s];
            if (ce == 0 && ae == 0) continue;
            anyCfg = true;
            int tref = trefHalf[s];
            boolean texEnabled = (tref & 0x40) != 0;
            int map = tref & 3;
            if (texEnabled && (texPresentMask & (1 << map)) != 0) {
                sb.append("  vec4 tex").append(s).append(" = texture(uTex").append(map).append(", vUv);\n");
            } else {
                sb.append("  vec4 tex").append(s).append(" = vec4(1.0);\n");
            }
            int ksel = (kselRegs != null && (s >>> 1) < kselRegs.length) ? kselRegs[s >>> 1] : 0;
            int kc = (s & 1) == 0 ? ((ksel >>> 4) & 31) : ((ksel >>> 14) & 31);
            int ka = (s & 1) == 0 ? ((ksel >>> 9) & 31) : ((ksel >>> 19) & 31);
            String texVar = "tex" + s;
            String a = selExpr((ce >>> 12) & 15, texVar, kc);
            String b = selExpr((ce >>> 8) & 15, texVar, kc);
            String c = selExpr((ce >>> 4) & 15, texVar, kc);
            String d = selExpr(ce & 15, texVar, kc);
            boolean sub = ((ce >>> 18) & 1) != 0;
            boolean clamp = ((ce >>> 19) & 1) != 0;
            int sh = (ce >>> 20) & 3;
            int dst = (ce >>> 22) & 3;

            sb.append("  vec3 v").append(s).append(" = ").append(d)
                    .append(sub ? " - " : " + ")
                    .append("mix(").append(a).append(", ").append(b).append(", ").append(c).append(");\n");
            if (sh == 1) sb.append("  v").append(s).append(" *= 2.0;\n");
            else if (sh == 2) sb.append("  v").append(s).append(" *= 4.0;\n");
            else if (sh == 3) sb.append("  v").append(s).append(" *= 0.5;\n");
            if (clamp) sb.append("  v").append(s).append(" = clamp(v").append(s).append(", 0.0, 1.0);\n");
            else sb.append("  v").append(s).append(" = fract(v").append(s).append(");\n");

            int adst = (ae >>> 22) & 3;
            if (ae != 0) {
                String aa = selAlphaExpr((ae >>> 13) & 7, texVar, ka);
                String ab = selAlphaExpr((ae >>> 10) & 7, texVar, ka);
                String ac = selAlphaExpr((ae >>> 7) & 7, texVar, ka);
                String ad = selAlphaExpr((ae >>> 4) & 7, texVar, ka);
                boolean aSub = ((ae >>> 18) & 1) != 0;
                boolean aClamp = ((ae >>> 19) & 1) != 0;
                int ash = (ae >>> 20) & 3;
                sb.append("  float a").append(s).append(" = ").append(ad)
                        .append(aSub ? " - " : " + ")
                        .append("mix(").append(aa).append(", ").append(ab).append(", ").append(ac).append(");\n");
                if (ash == 1) sb.append("  a").append(s).append(" *= 2.0;\n");
                else if (ash == 2) sb.append("  a").append(s).append(" *= 4.0;\n");
                else if (ash == 3) sb.append("  a").append(s).append(" *= 0.5;\n");
                if (aClamp) sb.append("  a").append(s).append(" = clamp(a").append(s).append(", 0.0, 1.0);\n");
                else sb.append("  a").append(s).append(" = fract(a").append(s).append(");\n");
            } else {
                sb.append("  float a").append(s).append(" = ras.a;\n");
            }
            String dstVar = switch (dst) { case 1 -> "c1"; case 2 -> "c2"; case 3 -> "c3"; default -> "prev"; };
            String adstVar = switch (adst) { case 1 -> "c1"; case 2 -> "c2"; case 3 -> "c3"; default -> "prev"; };
            sb.append("  ").append(dstVar).append(".rgb = v").append(s).append(";\n");
            sb.append("  ").append(adstVar).append(".a = a").append(s).append(";\n");
        }
        sb.append("  vec4 outCol = ").append(anyCfg ? "prev" : "ras").append(";\n")
                .append("  if (uFogType != 0) {\n")
                .append("    float fz = clamp(uFogParams.x * clamp(gl_FragCoord.z, 0.0, 1.0) - uFogParams.y, 0.0, 1.0);\n")
                .append("    if (uFogType == 4) fz = 1.0 - exp2(-8.0 * fz);\n")
                .append("    else if (uFogType == 5) fz = 1.0 - exp2(-8.0 * fz * fz);\n")
                .append("    else if (uFogType == 6) fz = exp2(-8.0 * (1.0 - fz));\n")
                .append("    else if (uFogType == 7) { float fi = 1.0 - fz; fz = exp2(-8.0 * fi * fi); }\n")
                .append("    outCol.rgb = mix(outCol.rgb, uFogColor, clamp(fz, 0.0, 1.0));\n")
                .append("  }\n")
                .append("  fragColor = outCol;\n")
                .append("}\n");
        return sb.toString();
    }

    private static String selExpr(int sel, String texVar, int kc) {
        return switch (sel) {
            case 0 -> "prev.rgb";
            case 1 -> "vec3(prev.a)";
            case 2 -> "c1.rgb";
            case 3 -> "vec3(c1.a)";
            case 4 -> "c2.rgb";
            case 5 -> "vec3(c2.a)";
            case 6 -> "c3.rgb";
            case 7 -> "vec3(c3.a)";
            case 8 -> texVar + ".rgb";
            case 9 -> "vec3(" + texVar + ".a)";
            case 10 -> "ras.rgb";
            case 11 -> "vec3(ras.a)";
            case 12 -> "vec3(1.0)";
            case 13 -> "vec3(0.5)";
            case 14 -> konstColorExpr(kc);
            default -> "vec3(0.0)";
        };
    }

    private static String selAlphaExpr(int sel, String texVar, int ka) {
        return switch (sel) {
            case 0 -> "prev.a";
            case 1 -> "c1.a";
            case 2 -> "c2.a";
            case 3 -> "c3.a";
            case 4 -> texVar + ".a";
            case 5 -> "ras.a";
            case 6 -> konstAlphaExpr(ka);
            default -> "0.0";
        };
    }

    private static String konstColorExpr(int kc) {
        if (kc < 8) return "vec3(" + ((8 - kc) / 8.0f) + ")";
        if (kc >= 12 && kc <= 15) return "uKonst[" + (kc - 12) + "].rgb";
        if (kc >= 16 && kc <= 19) return "vec3(uKonst[" + (kc - 16) + "].r)";
        if (kc >= 20 && kc <= 23) return "vec3(uKonst[" + (kc - 20) + "].g)";
        if (kc >= 24 && kc <= 27) return "vec3(uKonst[" + (kc - 24) + "].b)";
        if (kc >= 28 && kc <= 31) return "vec3(uKonst[" + (kc - 28) + "].a)";
        return "vec3(1.0)";
    }

    private static String konstAlphaExpr(int ka) {
        if (ka < 8) return Float.toString((8 - ka) / 8.0f);
        if (ka >= 16 && ka <= 19) return "uKonst[" + (ka - 16) + "].r";
        if (ka >= 20 && ka <= 23) return "uKonst[" + (ka - 20) + "].g";
        if (ka >= 24 && ka <= 27) return "uKonst[" + (ka - 24) + "].b";
        if (ka >= 28 && ka <= 31) return "uKonst[" + (ka - 28) + "].a";
        return "1.0";
    }
}
