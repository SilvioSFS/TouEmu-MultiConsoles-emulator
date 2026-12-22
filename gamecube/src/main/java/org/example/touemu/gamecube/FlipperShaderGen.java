package org.example.touemu.gamecube;

/**
 * Clean-room GLSL 330 Core shader generator for the Nintendo GameCube Flipper GPU:
 * provides both an immediate zero-stutter 16-stage TEV uber-shader and a specialized
 * per-TEV-configuration fragment shader generator for asynchronous compilation and disk caching.
 */
public final class FlipperShaderGen {
    public static final String VERTEX_SHADER = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec4 aColor;
            layout(location = 2) in vec2 aUv;
            out vec4 vColor;
            out vec2 vUv;
            void main() {
                float ndcX = (aPos.x / 320.0) - 1.0;
                float ndcY = 1.0 - (aPos.y / 264.0);
                float ndcZ = clamp(aPos.z, 0.0, 1.0) * 2.0 - 1.0;
                gl_Position = vec4(ndcX, ndcY, ndcZ, 1.0);
                vColor = aColor;
                vUv = aUv;
            }
            """;

    /**
     * Immediate 16-stage TEV uber-shader used on first draw of any new TEV state to guarantee
     * zero compilation stutter while specialized shaders link asynchronously and cache to disk.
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
            uniform vec4 uTevReg[4];
            uniform int uTexPresent;
            uniform sampler2D uTex0;
            uniform sampler2D uTex1;
            uniform sampler2D uTex2;
            uniform sampler2D uTex3;

            vec4 sampleMap(int m, vec2 uv) {
                int idx = m & 3;
                if ((uTexPresent & (1 << idx)) == 0) return vec4(1.0);
                if (idx == 0) return texture(uTex0, uv);
                if (idx == 1) return texture(uTex1, uv);
                if (idx == 2) return texture(uTex2, uv);
                return texture(uTex3, uv);
            }

            vec3 selColor(int sel, vec4 prev, vec4 c1, vec4 c2, vec4 c3, vec4 tex, vec4 ras) {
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
                if (sel == 14) return vec3(1.0);
                return vec3(0.0);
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
                    vec3 a = selColor((ce >> 12) & 15, prev, c1, c2, c3, tex, ras);
                    vec3 b = selColor((ce >> 8) & 15, prev, c1, c2, c3, tex, ras);
                    vec3 c = selColor((ce >> 4) & 15, prev, c1, c2, c3, tex, ras);
                    vec3 d = selColor(ce & 15, prev, c1, c2, c3, tex, ras);
                    vec3 blend = mix(a, b, c);
                    vec3 val = ((ce >> 18) & 1) != 0 ? (d - blend) : (d + blend);
                    int sh = (ce >> 20) & 3;
                    if (sh == 1) val *= 2.0;
                    else if (sh == 2) val *= 4.0;
                    else if (sh == 3) val *= 0.5;
                    if (((ce >> 19) & 1) != 0) val = clamp(val, 0.0, 1.0);
                    else val = fract(val);
                    vec4 res = vec4(val, ras.a);
                    int dst = (ce >> 22) & 3;
                    if (dst == 0) prev = res;
                    else if (dst == 1) c1 = res;
                    else if (dst == 2) c2 = res;
                    else c3 = res;
                }
                fragColor = anyCfg ? prev : ras;
            }
            """;

    private FlipperShaderGen() { }

    /** Computes a deterministic key identifying the active Flipper TEV stage configuration. */
    public static String stateKey(int numStages, int[] bpRegs, int texPresentMask) {
        StringBuilder sb = new StringBuilder(64);
        sb.append("s").append(numStages).append("_t").append(texPresentMask);
        for (int s = 0; s < numStages; s++) {
            int ce = bpRegs[0xC0 + s * 2];
            int ae = bpRegs[0xC1 + s * 2];
            int tref = bpRegs[0x28 + (s >>> 1)];
            int trefHalf = (s & 1) == 0 ? (tref & 0xFFF) : ((tref >>> 12) & 0xFFF);
            sb.append('_').append(Integer.toHexString(ce))
                    .append('.').append(Integer.toHexString(ae))
                    .append('.').append(Integer.toHexString(trefHalf & 0x47));
        }
        return sb.toString();
    }

    /** Generates a specialized branch-free GLSL 330 Core fragment shader for an exact TEV state. */
    public static String generateSpecializedFragment(int numStages, int[] colEnv, int[] alpEnv,
                                                     int[] trefHalf, int texPresentMask) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("#version 330 core\n")
                .append("in vec4 vColor;\n")
                .append("in vec2 vUv;\n")
                .append("out vec4 fragColor;\n")
                .append("uniform vec4 uTevReg[4];\n")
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
            String texVar = "tex" + s;
            String a = selExpr((ce >>> 12) & 15, texVar);
            String b = selExpr((ce >>> 8) & 15, texVar);
            String c = selExpr((ce >>> 4) & 15, texVar);
            String d = selExpr(ce & 15, texVar);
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
            String dstVar = switch (dst) { case 1 -> "c1"; case 2 -> "c2"; case 3 -> "c3"; default -> "prev"; };
            sb.append("  ").append(dstVar).append(" = vec4(v").append(s).append(", ras.a);\n");
        }
        sb.append("  fragColor = ").append(anyCfg ? "prev" : "ras").append(";\n")
                .append("}\n");
        return sb.toString();
    }

    private static String selExpr(int sel, String texVar) {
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
            case 12, 14 -> "vec3(1.0)";
            case 13 -> "vec3(0.5)";
            default -> "vec3(0.0)";
        };
    }
}
