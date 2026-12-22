package org.example.touemu.nds;

/**
 * Clean-room GLSL 330 Core shader generator for Nintendo DS 3D hardware (modulation, decal,
 * toon/highlight, alpha test, alpha blending, and 3D depth fog per GBATEK).
 */
public final class DsShaderGen {
    private DsShaderGen() {}

    public static String vertexShader() {
        return """
                #version 330 core
                layout(location = 0) in vec4 aPosW;   // x(0..256), y(0..192), z(-1..1), invW
                layout(location = 1) in vec4 aColor;  // r, g, b, a (0..1)
                layout(location = 2) in vec2 aUv;     // s/w, t/w (perspective-weighted)

                out vec4 vColor;
                out vec2 vUv;
                out float vInvW;
                out float vNdcZ;

                void main() {
                    float ndcX = (aPosW.x / 256.0) * 2.0 - 1.0;
                    float ndcY = 1.0 - (aPosW.y / 192.0) * 2.0;
                    float ndcZ = clamp(aPosW.z, -1.0, 1.0);
                    gl_Position = vec4(ndcX, ndcY, ndcZ, 1.0);
                    vColor = aColor;
                    vUv = aUv;
                    vInvW = aPosW.w;
                    vNdcZ = ndcZ;
                }
                """;
    }

    public static String fragmentShader() {
        return """
                #version 330 core
                in vec4 vColor;
                in vec2 vUv;
                in float vInvW;
                in float vNdcZ;

                uniform sampler2D uTex0;
                uniform int uTextured;
                uniform int uPolyMode;    // 0=Modulation, 1=Decal, 2=Toon/Highlight, 3=Shadow
                uniform float uPolyAlpha; // 0..1
                uniform int uAlphaTest;
                uniform float uAlphaRef;
                uniform int uFogEnabled;
                uniform vec3 uFogColor;
                uniform float uFogStart;
                uniform float uFogScale;

                out vec4 fragColor;

                void main() {
                    vec4 outCol;
                    if (uTextured != 0) {
                        vec2 uv = vUv / max(vInvW, 1e-6);
                        vec4 texCol = texture(uTex0, uv);
                        if (texCol.a < 0.01) discard;
                        float effAlpha = texCol.a * uPolyAlpha;
                        if (uAlphaTest != 0 && effAlpha <= uAlphaRef) discard;
                        if (uPolyMode == 1) {
                            outCol = vec4(mix(vColor.rgb, texCol.rgb, texCol.a), uPolyAlpha);
                        } else {
                            outCol = vec4(texCol.rgb * vColor.rgb, effAlpha);
                        }
                    } else {
                        if (uAlphaTest != 0 && uPolyAlpha <= uAlphaRef) discard;
                        outCol = vec4(vColor.rgb, uPolyAlpha);
                    }
                    if (uFogEnabled != 0) {
                        float z01 = clamp((vNdcZ + 1.0) * 0.5, 0.0, 1.0);
                        float density = clamp((z01 - uFogStart) * uFogScale, 0.0, 1.0);
                        outCol.rgb = mix(outCol.rgb, uFogColor, density);
                    }
                    fragColor = outCol;
                }
                """;
    }
}
