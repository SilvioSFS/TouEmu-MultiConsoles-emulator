// SPDX-License-Identifier: MIT
package org.emu.nds;

/**
 * Clean-room GLSL 330 Core shader generator for Nintendo DS 3D hardware (modulation, decal,
 * toon/highlight, alpha test, alpha blending, and 3D depth fog per GBATEK).
 */
public final class DsShaderGen {
    private DsShaderGen() {}

    public static String vertexShader() {
        return """
                #version 330 core
                layout(location = 0) in vec4 aPosW;   // x(0..256), y(0..192), z(-1..1), wNorm (>0)
                layout(location = 1) in vec4 aColor;  // r, g, b, polyAlpha (0..1)
                layout(location = 2) in vec2 aUv;     // normalized texture UV (0..1)

                out vec4 vColor;
                out vec2 vUv;
                out float vNdcZ;

                void main() {
                    float ndcX = (aPosW.x / 256.0) * 2.0 - 1.0;
                    float ndcY = 1.0 - (aPosW.y / 192.0) * 2.0;
                    float ndcZ = clamp(aPosW.z, -1.0, 1.0);
                    float w = max(aPosW.w, 1e-5);
                    gl_Position = vec4(ndcX * w, ndcY * w, ndcZ * w, w);
                    vColor = aColor;
                    vUv = aUv;
                    vNdcZ = ndcZ;
                }
                """;
    }

    public static String fragmentShader() {
        return """
                #version 330 core
                in vec4 vColor;
                in vec2 vUv;
                in float vNdcZ;

                uniform sampler2D uTex0;
                uniform int uTextured;
                uniform int uPolyMode;    // 0=Modulation, 1=Decal, 2=Toon/Highlight, 3=Shadow
                uniform int uAlphaTest;
                uniform float uAlphaRef;
                uniform int uFogEnabled;
                uniform vec3 uFogColor;
                uniform float uFogStart;
                uniform float uFogScale;

                out vec4 fragColor;

                void main() {
                    float polyAlpha = vColor.a;
                    vec4 outCol;
                    if (uTextured != 0) {
                        vec4 texCol = texture(uTex0, vUv);
                        if (uPolyMode != 1 && texCol.a < 0.01) discard;
                        float effAlpha = uPolyMode == 1 ? polyAlpha : (texCol.a * polyAlpha);
                        if (uAlphaTest != 0 && effAlpha <= uAlphaRef) discard;
                        if (uPolyMode == 1) {
                            outCol = vec4(mix(vColor.rgb, texCol.rgb, texCol.a), polyAlpha);
                        } else {
                            outCol = vec4(texCol.rgb * vColor.rgb, effAlpha);
                        }
                    } else {
                        if (uAlphaTest != 0 && polyAlpha <= uAlphaRef) discard;
                        outCol = vec4(vColor.rgb, polyAlpha);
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
