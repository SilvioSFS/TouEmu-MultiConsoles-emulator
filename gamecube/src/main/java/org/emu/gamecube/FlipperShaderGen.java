// SPDX-License-Identifier: MIT
package org.emu.gamecube;

/**
 * Clean-room GLSL 330 Core shader generator for the Nintendo GameCube Flipper GPU:
 * provides both an immediate zero-stutter 16-stage TEV uber-shader (color + alpha + KONST +
 * bias + raster channel + 8 texture units + SU_SSIZE/TSIZE scaling + alpha compare + fog)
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
     * Immediate 16-stage TEV uber-shader (color + alpha + KONST + bias + 8 textures + alpha compare + fog)
     * used on first draw of any new TEV state to guarantee zero compilation stutter while specialized
     * shaders link asynchronously.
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
            uniform vec2 uUvScale[8];
            uniform int uAlphaComp;
            uniform int uFogType;
            uniform vec3 uFogColor;
            uniform vec2 uFogParams; // x = A scale, y = C offset
            uniform sampler2D uTex0;
            uniform sampler2D uTex1;
            uniform sampler2D uTex2;
            uniform sampler2D uTex3;
            uniform sampler2D uTex4;
            uniform sampler2D uTex5;
            uniform sampler2D uTex6;
            uniform sampler2D uTex7;

            bool evalAlphaCmp(int alpha8, int ref8, int op) {
                if (op == 0) return false;
                if (op == 1) return alpha8 < ref8;
                if (op == 2) return alpha8 == ref8;
                if (op == 3) return alpha8 <= ref8;
                if (op == 4) return alpha8 > ref8;
                if (op == 5) return alpha8 != ref8;
                if (op == 6) return alpha8 >= ref8;
                return true;
            }

            bool passAlphaCompare(float aFloat) {
                int c0 = (uAlphaComp >> 16) & 7;
                int c1 = (uAlphaComp >> 19) & 7;
                int logic = (uAlphaComp >> 22) & 3;
                if (c0 == 7 && c1 == 7 && logic == 0) return true;
                int a8 = int(clamp(aFloat, 0.0, 1.0) * 255.0 + 0.5);
                bool r0 = evalAlphaCmp(a8, uAlphaComp & 255, c0);
                bool r1 = evalAlphaCmp(a8, (uAlphaComp >> 8) & 255, c1);
                if (logic == 0) return r0 && r1;
                if (logic == 1) return r0 || r1;
                if (logic == 2) return r0 != r1;
                return r0 == r1;
            }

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
                int idx = m & 7;
                if ((uTexPresent & (1 << idx)) == 0) return vec4(1.0);
                vec2 suv = uv * uUvScale[idx];
                if (idx == 0) return texture(uTex0, suv);
                if (idx == 1) return texture(uTex1, suv);
                if (idx == 2) return texture(uTex2, suv);
                if (idx == 3) return texture(uTex3, suv);
                if (idx == 4) return texture(uTex4, suv);
                if (idx == 5) return texture(uTex5, suv);
                if (idx == 6) return texture(uTex6, suv);
                return texture(uTex7, suv);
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

            float pickChan(vec4 v, int ch) {
                if (ch == 0) return v.r;
                if (ch == 1) return v.g;
                if (ch == 2) return v.b;
                return v.a;
            }

            vec4 applyTevSwap(vec4 v, int tableIdx) {
                int k0 = uKsel[tableIdx * 2];
                int k1 = uKsel[tableIdx * 2 + 1];
                int sr = k0 & 3;
                int sg = (k0 >> 2) & 3;
                int sb = k1 & 3;
                int sa = (k1 >> 2) & 3;
                if (sr == 0 && sg == 1 && sb == 2 && sa == 3) return v;
                return vec4(pickChan(v, sr), pickChan(v, sg), pickChan(v, sb), pickChan(v, sa));
            }

            bool evalTevCompare(vec3 a, vec3 b, int cmpMode, bool eq) {
                ivec3 ai = ivec3(clamp(a, 0.0, 1.0) * 255.0 + 0.5);
                ivec3 bi = ivec3(clamp(b, 0.0, 1.0) * 255.0 + 0.5);
                if (cmpMode == 0) return eq ? (ai.r == bi.r) : (ai.r > bi.r);
                if (cmpMode == 1) {
                    int av = (ai.g << 8) | ai.r;
                    int bv = (bi.g << 8) | bi.r;
                    return eq ? (av == bv) : (av > bv);
                }
                int av = (ai.b << 16) | (ai.g << 8) | ai.r;
                int bv = (bi.b << 16) | (bi.g << 8) | bi.r;
                return eq ? (av == bv) : (av > bv);
            }

            void main() {
                vec4 prev = uTevReg[0];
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
                    int rasChan = (tref >> 7) & 7;
                    vec4 ras = (rasChan == 7) ? vec4(0.0) : vColor;
                    vec4 tex = ((tref & 0x40) != 0) ? sampleMap(tref & 7, vUv) : vec4(1.0);
                    ras = applyTevSwap(ras, ae & 3);
                    tex = applyTevSwap(tex, (ae >> 2) & 3);

                    vec3 a = selColor((ce >> 12) & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 b = selColor((ce >> 8) & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 c = selColor((ce >> 4) & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 d = selColor(ce & 15, prev, c1, c2, c3, tex, ras, s);
                    int bias = (ce >> 16) & 3;
                    vec3 val;
                    if (bias == 3) {
                        bool eq = ((ce >> 18) & 1) != 0;
                        int cmpMode = (ce >> 20) & 3;
                        if (cmpMode == 3) {
                            ivec3 ai = ivec3(clamp(a, 0.0, 1.0) * 255.0 + 0.5);
                            ivec3 bi = ivec3(clamp(b, 0.0, 1.0) * 255.0 + 0.5);
                            bvec3 pass = eq ? equal(ai, bi) : greaterThan(ai, bi);
                            val = d + vec3(pass.x ? c.x : 0.0, pass.y ? c.y : 0.0, pass.z ? c.z : 0.0);
                        } else {
                            bool pass = evalTevCompare(a, b, cmpMode, eq);
                            val = d + (pass ? c : vec3(0.0));
                        }
                    } else {
                        vec3 blend = mix(a, b, c);
                        val = ((ce >> 18) & 1) != 0 ? (d - blend) : (d + blend);
                        if (bias == 1) val += vec3(0.5);
                        else if (bias == 2) val -= vec3(0.5);
                        int sh = (ce >> 20) & 3;
                        if (sh == 1) val *= 2.0;
                        else if (sh == 2) val *= 4.0;
                        else if (sh == 3) val *= 0.5;
                    }
                    if (((ce >> 19) & 1) != 0) val = clamp(val, 0.0, 1.0);
                    else val = clamp(val, -4.0, 1023.0 / 255.0);

                    float aval = ras.a;
                    if (ae != 0) {
                        float aa = selAlpha((ae >> 13) & 7, prev, c1, c2, c3, tex, ras, s);
                        float ab = selAlpha((ae >> 10) & 7, prev, c1, c2, c3, tex, ras, s);
                        float ac = selAlpha((ae >> 7) & 7, prev, c1, c2, c3, tex, ras, s);
                        float ad = selAlpha((ae >> 4) & 7, prev, c1, c2, c3, tex, ras, s);
                        int abias = (ae >> 16) & 3;
                        if (abias == 3) {
                            bool eq = ((ae >> 18) & 1) != 0;
                            int acmp = (ae >> 20) & 3;
                            bool pass;
                            if (acmp == 3) {
                                int aai = int(clamp(aa, 0.0, 1.0) * 255.0 + 0.5);
                                int abi = int(clamp(ab, 0.0, 1.0) * 255.0 + 0.5);
                                pass = eq ? (aai == abi) : (aai > abi);
                            } else {
                                pass = evalTevCompare(a, b, acmp, eq);
                            }
                            aval = ad + (pass ? ac : 0.0);
                        } else {
                            float ablend = mix(aa, ab, ac);
                            aval = ((ae >> 18) & 1) != 0 ? (ad - ablend) : (ad + ablend);
                            if (abias == 1) aval += 0.5;
                            else if (abias == 2) aval -= 0.5;
                            int ash = (ae >> 20) & 3;
                            if (ash == 1) aval *= 2.0;
                            else if (ash == 2) aval *= 4.0;
                            else if (ash == 3) aval *= 0.5;
                        }
                        if (((ae >> 19) & 1) != 0) aval = clamp(aval, 0.0, 1.0);
                        else aval = clamp(aval, -4.0, 1023.0 / 255.0);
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
                vec4 outCol = anyCfg ? prev : vColor;
                if (!passAlphaCompare(outCol.a)) discard;
                outCol.rgb = applyFlipperFog(clamp(outCol.rgb, 0.0, 1.0));
                fragColor = vec4(outCol.rgb, clamp(outCol.a, 0.0, 1.0));
            }
            """;

    private FlipperShaderGen() { }

    /** Zero-allocation 64-bit hash of active Flipper TEV stage + swap + fog state (matches {@link #stateKey}). */
    public static long stateHash(int numStages, int[] bpRegs, int texPresentMask) {
        int fogType = (bpRegs[0xEE] >>> 21) & 7;
        long swapBits = 0L;
        for (int k = 0; k < 8; k++) {
            swapBits |= ((long) (bpRegs[0xF6 + k] & 0xF)) << (k * 4);
        }
        long h = 0xcbf29ce484222325L ^ ((long) numStages << 16) ^ ((long) texPresentMask << 4) ^ fogType ^ (swapBits << 24);
        h *= 0x100000001b3L;
        for (int s = 0; s < numStages; s++) {
            int ce = bpRegs[0xC0 + s * 2];
            int ae = bpRegs[0xC1 + s * 2];
            int tref = bpRegs[0x28 + (s >>> 1)];
            int trefHalf = ((s & 1) == 0 ? (tref & 0xFFF) : ((tref >>> 12) & 0xFFF)) & 0x3C7;
            int ksel = bpRegs[0xF6 + (s >>> 1)];
            int ks = (s & 1) == 0 ? ((ksel >>> 4) & 0x3FF) : ((ksel >>> 14) & 0x3FF);
            h = (h ^ Integer.toUnsignedLong(ce)) * 0x100000001b3L;
            h = (h ^ Integer.toUnsignedLong(ae)) * 0x100000001b3L;
            h = (h ^ ((long) trefHalf << 16) ^ ks) * 0x100000001b3L;
        }
        return h == 0L ? 1L : h;
    }

    /** Computes a deterministic key identifying the active Flipper TEV stage + swap + fog configuration. */
    public static String stateKey(int numStages, int[] bpRegs, int texPresentMask) {
        int fogType = (bpRegs[0xEE] >>> 21) & 7;
        long swapBits = 0L;
        for (int k = 0; k < 8; k++) {
            swapBits |= ((long) (bpRegs[0xF6 + k] & 0xF)) << (k * 4);
        }
        StringBuilder sb = new StringBuilder(128);
        sb.append("v4_s").append(numStages).append("_t").append(texPresentMask)
                .append("_f").append(fogType).append("_w").append(Long.toHexString(swapBits));
        for (int s = 0; s < numStages; s++) {
            int ce = bpRegs[0xC0 + s * 2];
            int ae = bpRegs[0xC1 + s * 2];
            int tref = bpRegs[0x28 + (s >>> 1)];
            int trefHalf = (s & 1) == 0 ? (tref & 0xFFF) : ((tref >>> 12) & 0xFFF);
            int ksel = bpRegs[0xF6 + (s >>> 1)];
            int ks = (s & 1) == 0 ? ((ksel >>> 4) & 0x3FF) : ((ksel >>> 14) & 0x3FF);
            sb.append('_').append(Integer.toHexString(ce))
                    .append('.').append(Integer.toHexString(ae))
                    .append('.').append(Integer.toHexString(trefHalf & 0x3C7))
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
        StringBuilder sb = new StringBuilder(2048);
        sb.append("#version 330 core\n")
                .append("in vec4 vColor;\n")
                .append("in vec2 vUv;\n")
                .append("out vec4 fragColor;\n")
                .append("uniform vec4 uTevReg[4];\n")
                .append("uniform vec4 uKonst[4];\n")
                .append("uniform vec2 uUvScale[8];\n")
                .append("uniform int uAlphaComp;\n")
                .append("uniform int uFogType;\n")
                .append("uniform vec3 uFogColor;\n")
                .append("uniform vec2 uFogParams;\n");
        for (int m = 0; m < 8; m++) {
            sb.append("uniform sampler2D uTex").append(m).append(";\n");
        }
        sb.append("bool evalAC(int a8, int r8, int op) {\n")
                .append("  if (op == 0) return false;\n")
                .append("  if (op == 1) return a8 < r8;\n")
                .append("  if (op == 2) return a8 == r8;\n")
                .append("  if (op == 3) return a8 <= r8;\n")
                .append("  if (op == 4) return a8 > r8;\n")
                .append("  if (op == 5) return a8 != r8;\n")
                .append("  if (op == 6) return a8 >= r8;\n")
                .append("  return true;\n")
                .append("}\n")
                .append("void main() {\n")
                .append("  vec4 prev = uTevReg[0];\n")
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
            int rasChan = (tref >>> 7) & 7;
            String rasVar = "ras" + s;
            String rasSwap = swapSwizzle(kselRegs, ae & 3);
            sb.append("  vec4 ").append(rasVar).append(" = ")
                    .append(rasChan == 7 ? "vec4(0.0)" : ("vColor" + rasSwap)).append(";\n");
            boolean texEnabled = (tref & 0x40) != 0;
            int map = tref & 7;
            String texSwap = swapSwizzle(kselRegs, (ae >>> 2) & 3);
            if (texEnabled && (texPresentMask & (1 << map)) != 0) {
                sb.append("  vec4 tex").append(s).append(" = texture(uTex").append(map)
                        .append(", vUv * uUvScale[").append(map).append("])").append(texSwap).append(";\n");
            } else {
                sb.append("  vec4 tex").append(s).append(" = vec4(1.0);\n");
            }
            int ksel = (kselRegs != null && (s >>> 1) < kselRegs.length) ? kselRegs[s >>> 1] : 0;
            int kc = (s & 1) == 0 ? ((ksel >>> 4) & 31) : ((ksel >>> 14) & 31);
            int ka = (s & 1) == 0 ? ((ksel >>> 9) & 31) : ((ksel >>> 19) & 31);
            String texVar = "tex" + s;
            String a = selExpr((ce >>> 12) & 15, texVar, rasVar, kc);
            String b = selExpr((ce >>> 8) & 15, texVar, rasVar, kc);
            String c = selExpr((ce >>> 4) & 15, texVar, rasVar, kc);
            String d = selExpr(ce & 15, texVar, rasVar, kc);
            int bias = (ce >>> 16) & 3;
            boolean sub = ((ce >>> 18) & 1) != 0;
            boolean clamp = ((ce >>> 19) & 1) != 0;
            int sh = (ce >>> 20) & 3;
            int dst = (ce >>> 22) & 3;

            if (bias == 3) {
                appendSpecializedCompareColor(sb, s, a, b, c, d, sh, sub);
            } else {
                sb.append("  vec3 v").append(s).append(" = ").append(d)
                        .append(sub ? " - " : " + ")
                        .append("mix(").append(a).append(", ").append(b).append(", ").append(c).append(");\n");
                if (bias == 1) sb.append("  v").append(s).append(" += vec3(0.5);\n");
                else if (bias == 2) sb.append("  v").append(s).append(" -= vec3(0.5);\n");
                if (sh == 1) sb.append("  v").append(s).append(" *= 2.0;\n");
                else if (sh == 2) sb.append("  v").append(s).append(" *= 4.0;\n");
                else if (sh == 3) sb.append("  v").append(s).append(" *= 0.5;\n");
            }
            if (clamp) sb.append("  v").append(s).append(" = clamp(v").append(s).append(", 0.0, 1.0);\n");
            else sb.append("  v").append(s).append(" = clamp(v").append(s).append(", -4.0, 1023.0 / 255.0);\n");

            int adst = (ae >>> 22) & 3;
            if (ae != 0) {
                String aa = selAlphaExpr((ae >>> 13) & 7, texVar, rasVar, ka);
                String ab = selAlphaExpr((ae >>> 10) & 7, texVar, rasVar, ka);
                String ac = selAlphaExpr((ae >>> 7) & 7, texVar, rasVar, ka);
                String ad = selAlphaExpr((ae >>> 4) & 7, texVar, rasVar, ka);
                int abias = (ae >>> 16) & 3;
                boolean aSub = ((ae >>> 18) & 1) != 0;
                boolean aClamp = ((ae >>> 19) & 1) != 0;
                int ash = (ae >>> 20) & 3;
                if (abias == 3) {
                    appendSpecializedCompareAlpha(sb, s, a, b, aa, ab, ac, ad, ash, aSub);
                } else {
                    sb.append("  float a").append(s).append(" = ").append(ad)
                            .append(aSub ? " - " : " + ")
                            .append("mix(").append(aa).append(", ").append(ab).append(", ").append(ac).append(");\n");
                    if (abias == 1) sb.append("  a").append(s).append(" += 0.5;\n");
                    else if (abias == 2) sb.append("  a").append(s).append(" -= 0.5;\n");
                    if (ash == 1) sb.append("  a").append(s).append(" *= 2.0;\n");
                    else if (ash == 2) sb.append("  a").append(s).append(" *= 4.0;\n");
                    else if (ash == 3) sb.append("  a").append(s).append(" *= 0.5;\n");
                }
                if (aClamp) sb.append("  a").append(s).append(" = clamp(a").append(s).append(", 0.0, 1.0);\n");
                else sb.append("  a").append(s).append(" = clamp(a").append(s).append(", -4.0, 1023.0 / 255.0);\n");
            } else {
                sb.append("  float a").append(s).append(" = ").append(rasVar).append(".a;\n");
            }
            String dstVar = switch (dst) { case 1 -> "c1"; case 2 -> "c2"; case 3 -> "c3"; default -> "prev"; };
            String adstVar = switch (adst) { case 1 -> "c1"; case 2 -> "c2"; case 3 -> "c3"; default -> "prev"; };
            sb.append("  ").append(dstVar).append(".rgb = v").append(s).append(";\n");
            sb.append("  ").append(adstVar).append(".a = a").append(s).append(";\n");
        }
        sb.append("  vec4 outCol = ").append(anyCfg ? "prev" : "vColor").append(";\n")
                .append("  {\n")
                .append("    int ac0 = (uAlphaComp >> 16) & 7;\n")
                .append("    int ac1 = (uAlphaComp >> 19) & 7;\n")
                .append("    int alog = (uAlphaComp >> 22) & 3;\n")
                .append("    if (!(ac0 == 7 && ac1 == 7 && alog == 0)) {\n")
                .append("      int a8 = int(clamp(outCol.a, 0.0, 1.0) * 255.0 + 0.5);\n")
                .append("      bool r0 = evalAC(a8, uAlphaComp & 255, ac0);\n")
                .append("      bool r1 = evalAC(a8, (uAlphaComp >> 8) & 255, ac1);\n")
                .append("      bool pass = (alog == 0) ? (r0 && r1) : ((alog == 1) ? (r0 || r1) : ((alog == 2) ? (r0 != r1) : (r0 == r1)));\n")
                .append("      if (!pass) discard;\n")
                .append("    }\n")
                .append("  }\n")
                .append("  if (uFogType != 0) {\n")
                .append("    float fz = clamp(uFogParams.x * clamp(gl_FragCoord.z, 0.0, 1.0) - uFogParams.y, 0.0, 1.0);\n")
                .append("    if (uFogType == 4) fz = 1.0 - exp2(-8.0 * fz);\n")
                .append("    else if (uFogType == 5) fz = 1.0 - exp2(-8.0 * fz * fz);\n")
                .append("    else if (uFogType == 6) fz = exp2(-8.0 * (1.0 - fz));\n")
                .append("    else if (uFogType == 7) { float fi = 1.0 - fz; fz = exp2(-8.0 * fi * fi); }\n")
                .append("    outCol.rgb = mix(outCol.rgb, uFogColor, clamp(fz, 0.0, 1.0));\n")
                .append("  }\n")
                .append("  fragColor = vec4(clamp(outCol.rgb, 0.0, 1.0), clamp(outCol.a, 0.0, 1.0));\n")
                .append("}\n");
        return sb.toString();
    }

    /**
     * Generates a branch-free specialized GLSL 450 (Vulkan SPIR-V) fragment shader matching
     * {@code GameCubeVulkanBackend}'s {@code GcUbo} std140 layout and {@code uTex[8]} array,
     * folding away inactive TEV stages, KONST lookups, and fog branches for RADV/Vulkan speed.
     */
    public static String generateSpecializedVulkanFragment(int numStages, int[] bpRegs, int texPresentMask) {
        int fogType = (bpRegs[0xEE] >>> 21) & 7;
        StringBuilder sb = new StringBuilder(2048);
        sb.append("#version 450\n")
                .append("layout(location = 0) in vec4 vColor;\n")
                .append("layout(location = 1) in vec2 vUv;\n")
                .append("layout(location = 0) out vec4 fragColor;\n")
                .append("layout(std140, set = 0, binding = 0) uniform GcUbo {\n")
                .append("  ivec4 uHeader;\n")
                .append("  ivec4 uColEnv[4];\n")
                .append("  ivec4 uAlpEnv[4];\n")
                .append("  ivec4 uTref[4];\n")
                .append("  ivec4 uKsel[2];\n")
                .append("  vec4  uTevReg[4];\n")
                .append("  vec4  uKonst[4];\n")
                .append("  vec4  uUvScale[4];\n")
                .append("  vec4  uFogColor;\n")
                .append("  vec4  uFogParams;\n")
                .append("} ubo;\n")
                .append("layout(set = 0, binding = 1) uniform sampler2D uTex[8];\n")
                .append("bool evalAC(int a8, int r8, int op) {\n")
                .append("  if (op == 0) return false;\n")
                .append("  if (op == 1) return a8 < r8;\n")
                .append("  if (op == 2) return a8 == r8;\n")
                .append("  if (op == 3) return a8 <= r8;\n")
                .append("  if (op == 4) return a8 > r8;\n")
                .append("  if (op == 5) return a8 != r8;\n")
                .append("  if (op == 6) return a8 >= r8;\n")
                .append("  return true;\n")
                .append("}\n")
                .append("void main() {\n")
                .append("  vec4 prev = ubo.uTevReg[0];\n")
                .append("  vec4 c1 = ubo.uTevReg[1];\n")
                .append("  vec4 c2 = ubo.uTevReg[2];\n")
                .append("  vec4 c3 = ubo.uTevReg[3];\n");

        boolean anyCfg = false;
        int stages = Math.max(1, Math.min(16, numStages));
        int[] kselSlice = new int[8];
        System.arraycopy(bpRegs, 0xF6, kselSlice, 0, 8);
        for (int s = 0; s < stages; s++) {
            int ce = bpRegs[0xC0 + s * 2];
            int ae = bpRegs[0xC1 + s * 2];
            if (ce == 0 && ae == 0) continue;
            anyCfg = true;
            int trWord = bpRegs[0x28 + (s >>> 1)];
            int tref = (s & 1) == 0 ? (trWord & 0xFFF) : ((trWord >>> 12) & 0xFFF);
            int rasChan = (tref >>> 7) & 7;
            String rasVar = "ras" + s;
            String rasSwap = swapSwizzle(kselSlice, ae & 3);
            sb.append("  vec4 ").append(rasVar).append(" = ")
                    .append(rasChan == 7 ? "vec4(0.0)" : ("vColor" + rasSwap)).append(";\n");
            boolean texEnabled = (tref & 0x40) != 0;
            int map = tref & 7;
            String texSwap = swapSwizzle(kselSlice, (ae >>> 2) & 3);
            if (texEnabled && (texPresentMask & (1 << map)) != 0) {
                String sc = "ubo.uUvScale[" + (map >>> 1) + "]." + ((map & 1) == 0 ? "xy" : "zw");
                sb.append("  vec4 tex").append(s).append(" = texture(uTex[").append(map)
                        .append("], vUv * ").append(sc).append(")").append(texSwap).append(";\n");
            } else {
                sb.append("  vec4 tex").append(s).append(" = vec4(1.0);\n");
            }
            int ksel = bpRegs[0xF6 + (s >>> 1)];
            int kc = (s & 1) == 0 ? ((ksel >>> 4) & 31) : ((ksel >>> 14) & 31);
            int ka = (s & 1) == 0 ? ((ksel >>> 9) & 31) : ((ksel >>> 19) & 31);
            String texVar = "tex" + s;
            String a = selExprVk((ce >>> 12) & 15, texVar, rasVar, kc);
            String b = selExprVk((ce >>> 8) & 15, texVar, rasVar, kc);
            String c = selExprVk((ce >>> 4) & 15, texVar, rasVar, kc);
            String d = selExprVk(ce & 15, texVar, rasVar, kc);
            int bias = (ce >>> 16) & 3;
            boolean sub = ((ce >>> 18) & 1) != 0;
            boolean clamp = ((ce >>> 19) & 1) != 0;
            int sh = (ce >>> 20) & 3;
            int dst = (ce >>> 22) & 3;

            if (bias == 3) {
                appendSpecializedCompareColor(sb, s, a, b, c, d, sh, sub);
            } else {
                sb.append("  vec3 v").append(s).append(" = ").append(d)
                        .append(sub ? " - " : " + ")
                        .append("mix(").append(a).append(", ").append(b).append(", ").append(c).append(");\n");
                if (bias == 1) sb.append("  v").append(s).append(" += vec3(0.5);\n");
                else if (bias == 2) sb.append("  v").append(s).append(" -= vec3(0.5);\n");
                if (sh == 1) sb.append("  v").append(s).append(" *= 2.0;\n");
                else if (sh == 2) sb.append("  v").append(s).append(" *= 4.0;\n");
                else if (sh == 3) sb.append("  v").append(s).append(" *= 0.5;\n");
            }
            if (clamp) sb.append("  v").append(s).append(" = clamp(v").append(s).append(", 0.0, 1.0);\n");
            else sb.append("  v").append(s).append(" = clamp(v").append(s).append(", -4.0, 1023.0 / 255.0);\n");

            int adst = (ae >>> 22) & 3;
            if (ae != 0) {
                String aa = selAlphaExprVk((ae >>> 13) & 7, texVar, rasVar, ka);
                String ab = selAlphaExprVk((ae >>> 10) & 7, texVar, rasVar, ka);
                String ac = selAlphaExprVk((ae >>> 7) & 7, texVar, rasVar, ka);
                String ad = selAlphaExprVk((ae >>> 4) & 7, texVar, rasVar, ka);
                int abias = (ae >>> 16) & 3;
                boolean aSub = ((ae >>> 18) & 1) != 0;
                boolean aClamp = ((ae >>> 19) & 1) != 0;
                int ash = (ae >>> 20) & 3;
                if (abias == 3) {
                    appendSpecializedCompareAlpha(sb, s, a, b, aa, ab, ac, ad, ash, aSub);
                } else {
                    sb.append("  float a").append(s).append(" = ").append(ad)
                            .append(aSub ? " - " : " + ")
                            .append("mix(").append(aa).append(", ").append(ab).append(", ").append(ac).append(");\n");
                    if (abias == 1) sb.append("  a").append(s).append(" += 0.5;\n");
                    else if (abias == 2) sb.append("  a").append(s).append(" -= 0.5;\n");
                    if (ash == 1) sb.append("  a").append(s).append(" *= 2.0;\n");
                    else if (ash == 2) sb.append("  a").append(s).append(" *= 4.0;\n");
                    else if (ash == 3) sb.append("  a").append(s).append(" *= 0.5;\n");
                }
                if (aClamp) sb.append("  a").append(s).append(" = clamp(a").append(s).append(", 0.0, 1.0);\n");
                else sb.append("  a").append(s).append(" = clamp(a").append(s).append(", -4.0, 1023.0 / 255.0);\n");
            } else {
                sb.append("  float a").append(s).append(" = ").append(rasVar).append(".a;\n");
            }
            String dstVar = switch (dst) { case 1 -> "c1"; case 2 -> "c2"; case 3 -> "c3"; default -> "prev"; };
            String adstVar = switch (adst) { case 1 -> "c1"; case 2 -> "c2"; case 3 -> "c3"; default -> "prev"; };
            sb.append("  ").append(dstVar).append(".rgb = v").append(s).append(";\n");
            sb.append("  ").append(adstVar).append(".a = a").append(s).append(";\n");
        }
        sb.append("  vec4 outCol = ").append(anyCfg ? "prev" : "vColor").append(";\n")
                .append("  int ac = ubo.uHeader.z;\n")
                .append("  int ac0 = (ac >> 16) & 7;\n")
                .append("  int ac1 = (ac >> 19) & 7;\n")
                .append("  int alog = (ac >> 22) & 3;\n")
                .append("  if (!(ac0 == 7 && ac1 == 7 && alog == 0)) {\n")
                .append("    int a8 = int(clamp(outCol.a, 0.0, 1.0) * 255.0 + 0.5);\n")
                .append("    bool r0 = evalAC(a8, ac & 255, ac0);\n")
                .append("    bool r1 = evalAC(a8, (ac >> 8) & 255, ac1);\n")
                .append("    bool pass = (alog == 0) ? (r0 && r1) : ((alog == 1) ? (r0 || r1) : ((alog == 2) ? (r0 != r1) : (r0 == r1)));\n")
                .append("    if (!pass) discard;\n")
                .append("  }\n");
        if (fogType != 0) {
            sb.append("  float fz = clamp(ubo.uFogParams.x * clamp(gl_FragCoord.z, 0.0, 1.0) - ubo.uFogParams.y, 0.0, 1.0);\n");
            if (fogType == 4) sb.append("  fz = 1.0 - exp2(-8.0 * fz);\n");
            else if (fogType == 5) sb.append("  fz = 1.0 - exp2(-8.0 * fz * fz);\n");
            else if (fogType == 6) sb.append("  fz = exp2(-8.0 * (1.0 - fz));\n");
            else if (fogType == 7) sb.append("  { float fi = 1.0 - fz; fz = exp2(-8.0 * fi * fi); }\n");
            sb.append("  outCol.rgb = mix(outCol.rgb, ubo.uFogColor.rgb, clamp(fz, 0.0, 1.0));\n");
        }
        sb.append("  fragColor = vec4(clamp(outCol.rgb, 0.0, 1.0), clamp(outCol.a, 0.0, 1.0));\n}\n");
        return sb.toString();
    }

    private static String swapSwizzle(int[] kselRegs, int tableIdx) {
        if (kselRegs == null || tableIdx * 2 + 1 >= kselRegs.length) return "";
        int k0 = kselRegs[tableIdx * 2];
        int k1 = kselRegs[tableIdx * 2 + 1];
        int sr = k0 & 3;
        int sg = (k0 >>> 2) & 3;
        int sb = k1 & 3;
        int sa = (k1 >>> 2) & 3;
        if (sr == 0 && sg == 1 && sb == 2 && sa == 3) return "";
        final char[] ch = { 'r', 'g', 'b', 'a' };
        return "." + ch[sr] + ch[sg] + ch[sb] + ch[sa];
    }

    private static void appendSpecializedCompareColor(StringBuilder sb, int s, String a, String b,
                                                      String c, String d, int cmpMode, boolean eq) {
        sb.append("  ivec3 ai").append(s).append(" = ivec3(clamp(").append(a).append(", 0.0, 1.0) * 255.0 + 0.5);\n");
        sb.append("  ivec3 bi").append(s).append(" = ivec3(clamp(").append(b).append(", 0.0, 1.0) * 255.0 + 0.5);\n");
        if (cmpMode == 3) {
            sb.append("  bvec3 cp").append(s).append(" = ").append(eq ? "equal" : "greaterThan")
                    .append("(ai").append(s).append(", bi").append(s).append(");\n");
            sb.append("  vec3 v").append(s).append(" = ").append(d)
                    .append(" + vec3(cp").append(s).append(".x ? (").append(c).append(").x : 0.0, cp")
                    .append(s).append(".y ? (").append(c).append(").y : 0.0, cp")
                    .append(s).append(".z ? (").append(c).append(").z : 0.0);\n");
        } else {
            String lhs, rhs;
            if (cmpMode == 0) {
                lhs = "ai" + s + ".r";
                rhs = "bi" + s + ".r";
            } else if (cmpMode == 1) {
                lhs = "((ai" + s + ".g << 8) | ai" + s + ".r)";
                rhs = "((bi" + s + ".g << 8) | bi" + s + ".r)";
            } else {
                lhs = "((ai" + s + ".b << 16) | (ai" + s + ".g << 8) | ai" + s + ".r)";
                rhs = "((bi" + s + ".b << 16) | (bi" + s + ".g << 8) | bi" + s + ".r)";
            }
            sb.append("  vec3 v").append(s).append(" = ").append(d)
                    .append(" + ((").append(lhs).append(eq ? " == " : " > ").append(rhs)
                    .append(") ? ").append(c).append(" : vec3(0.0));\n");
        }
    }

    private static void appendSpecializedCompareAlpha(StringBuilder sb, int s, String ca, String cb,
                                                      String aa, String ab, String ac, String ad,
                                                      int cmpMode, boolean eq) {
        if (cmpMode == 3) {
            sb.append("  int aai").append(s).append(" = int(clamp(").append(aa).append(", 0.0, 1.0) * 255.0 + 0.5);\n");
            sb.append("  int abi").append(s).append(" = int(clamp(").append(ab).append(", 0.0, 1.0) * 255.0 + 0.5);\n");
            sb.append("  float a").append(s).append(" = ").append(ad)
                    .append(" + ((aai").append(s).append(eq ? " == " : " > ").append("abi").append(s)
                    .append(") ? ").append(ac).append(" : 0.0);\n");
        } else {
            sb.append("  ivec3 cai").append(s).append(" = ivec3(clamp(").append(ca).append(", 0.0, 1.0) * 255.0 + 0.5);\n");
            sb.append("  ivec3 cbi").append(s).append(" = ivec3(clamp(").append(cb).append(", 0.0, 1.0) * 255.0 + 0.5);\n");
            String lhs, rhs;
            if (cmpMode == 0) {
                lhs = "cai" + s + ".r";
                rhs = "cbi" + s + ".r";
            } else if (cmpMode == 1) {
                lhs = "((cai" + s + ".g << 8) | cai" + s + ".r)";
                rhs = "((cbi" + s + ".g << 8) | cbi" + s + ".r)";
            } else {
                lhs = "((cai" + s + ".b << 16) | (cai" + s + ".g << 8) | cai" + s + ".r)";
                rhs = "((cbi" + s + ".b << 16) | (cbi" + s + ".g << 8) | cbi" + s + ".r)";
            }
            sb.append("  float a").append(s).append(" = ").append(ad)
                    .append(" + ((").append(lhs).append(eq ? " == " : " > ").append(rhs)
                    .append(") ? ").append(ac).append(" : 0.0);\n");
        }
    }

    private static String selExprVk(int sel, String texVar, String rasVar, int kc) {
        if (sel == 14) {
            if (kc < 8) return "vec3(" + ((8 - kc) / 8.0f) + ")";
            if (kc >= 12 && kc <= 15) return "ubo.uKonst[" + (kc - 12) + "].rgb";
            if (kc >= 16 && kc <= 19) return "vec3(ubo.uKonst[" + (kc - 16) + "].r)";
            if (kc >= 20 && kc <= 23) return "vec3(ubo.uKonst[" + (kc - 20) + "].g)";
            if (kc >= 24 && kc <= 27) return "vec3(ubo.uKonst[" + (kc - 24) + "].b)";
            if (kc >= 28 && kc <= 31) return "vec3(ubo.uKonst[" + (kc - 28) + "].a)";
            return "vec3(1.0)";
        }
        return selExpr(sel, texVar, rasVar, kc);
    }

    private static String selAlphaExprVk(int sel, String texVar, String rasVar, int ka) {
        if (sel == 6) {
            if (ka < 8) return Float.toString((8 - ka) / 8.0f);
            if (ka >= 16 && ka <= 19) return "ubo.uKonst[" + (ka - 16) + "].r";
            if (ka >= 20 && ka <= 23) return "ubo.uKonst[" + (ka - 20) + "].g";
            if (ka >= 24 && ka <= 27) return "ubo.uKonst[" + (ka - 24) + "].b";
            if (ka >= 28 && ka <= 31) return "ubo.uKonst[" + (ka - 28) + "].a";
            return "1.0";
        }
        return selAlphaExpr(sel, texVar, rasVar, ka);
    }

    private static String selExpr(int sel, String texVar, String rasVar, int kc) {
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
            case 10 -> rasVar + ".rgb";
            case 11 -> "vec3(" + rasVar + ".a)";
            case 12 -> "vec3(1.0)";
            case 13 -> "vec3(0.5)";
            case 14 -> konstColorExpr(kc);
            default -> "vec3(0.0)";
        };
    }

    private static String selAlphaExpr(int sel, String texVar, String rasVar, int ka) {
        return switch (sel) {
            case 0 -> "prev.a";
            case 1 -> "c1.a";
            case 2 -> "c2.a";
            case 3 -> "c3.a";
            case 4 -> texVar + ".a";
            case 5 -> rasVar + ".a";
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
