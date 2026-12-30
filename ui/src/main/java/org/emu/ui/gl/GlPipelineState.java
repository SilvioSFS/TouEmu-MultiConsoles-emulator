// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.util.Arrays;

/**
 * Clean-room OpenGL 3.3 Core pipeline state cache eliminating redundant driver state transitions
 * ({@code glUseProgram}, {@code glBindVertexArray}, {@code glBindTexture}, {@code glEnable/Disable},
 * {@code glDepthFunc}, {@code glDepthMask}, {@code glBlendFunc}, {@code glBlendEquation},
 * {@code glScissor}, {@code glPolygonOffset}) across world/map draw calls.
 *
 * <p>Mutated exclusively on the owning {@link GlContext}'s dedicated GL thread.</p>
 */
public final class GlPipelineState {
    private int program = -1;
    private int vao = -1;
    private int activeTexUnit = -1;
    private final int[] boundTex2D = new int[8];

    private int depthTest = -1;
    private int depthFunc = -1;
    private int depthMask = -1;

    private int blend = -1;
    private int blendSrc = -1;
    private int blendDst = -1;
    private int blendSrcA = -1;
    private int blendDstA = -1;
    private int blendEq = -1;

    private int cullFace = -1;
    private int scissorTest = -1;
    private int scissorX = -1, scissorY = -1, scissorW = -1, scissorH = -1;
    private int polyOffset = -1;

    private long savedStateCalls;

    public GlPipelineState() {
        invalidate();
    }

    /** Invalidates cached state (call after external FBO blits or resets). */
    public void invalidate() {
        program = -1;
        vao = -1;
        activeTexUnit = -1;
        Arrays.fill(boundTex2D, -1);
        depthTest = depthFunc = depthMask = -1;
        blend = blendSrc = blendDst = blendSrcA = blendDstA = blendEq = -1;
        cullFace = scissorTest = polyOffset = -1;
        scissorX = scissorY = scissorW = scissorH = -1;
    }

    public long savedStateCalls() { return savedStateCalls; }

    public void useProgram(int prog) {
        if (this.program == prog) {
            savedStateCalls++;
            return;
        }
        this.program = prog;
        GL20.glUseProgram(prog);
    }

    public void bindVertexArray(int targetVao) {
        if (this.vao == targetVao) {
            savedStateCalls++;
            return;
        }
        this.vao = targetVao;
        GL30.glBindVertexArray(targetVao);
    }

    public void bindTexture2D(int unit, int texId) {
        int u = unit & 7;
        if (boundTex2D[u] == texId) {
            savedStateCalls++;
            return;
        }
        if (activeTexUnit != u) {
            activeTexUnit = u;
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
        }
        boundTex2D[u] = texId;
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
    }

    /** Call when external texture cache uploads directly modified the active unit binding. */
    public void markTextureUnitDirty(int unit) {
        int u = unit & 7;
        boundTex2D[u] = -1;
        activeTexUnit = -1;
    }

    public void setDepth(boolean enable, int func, boolean mask) {
        int en = enable ? 1 : 0;
        if (depthTest != en) {
            depthTest = en;
            if (enable) GL11.glEnable(GL11.GL_DEPTH_TEST);
            else GL11.glDisable(GL11.GL_DEPTH_TEST);
        } else {
            savedStateCalls++;
        }
        if (enable) {
            if (depthFunc != func) {
                depthFunc = func;
                GL11.glDepthFunc(func);
            } else {
                savedStateCalls++;
            }
        }
        int m = mask ? 1 : 0;
        if (depthMask != m) {
            depthMask = m;
            GL11.glDepthMask(mask);
        } else {
            savedStateCalls++;
        }
    }

    public void setBlend(boolean enable, int src, int dst, int equation) {
        setBlendSeparate(enable, src, dst, src, dst, equation);
    }

    public void setBlendSeparate(boolean enable, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha, int equation) {
        int en = enable ? 1 : 0;
        if (blend != en) {
            blend = en;
            if (enable) GL11.glEnable(GL11.GL_BLEND);
            else GL11.glDisable(GL11.GL_BLEND);
        } else {
            savedStateCalls++;
        }
        if (enable) {
            if (blendEq != equation) {
                blendEq = equation;
                GL14.glBlendEquation(equation);
            } else {
                savedStateCalls++;
            }
            if (blendSrc != srcRgb || blendDst != dstRgb || blendSrcA != srcAlpha || blendDstA != dstAlpha) {
                blendSrc = srcRgb;
                blendDst = dstRgb;
                blendSrcA = srcAlpha;
                blendDstA = dstAlpha;
                if (srcRgb == srcAlpha && dstRgb == dstAlpha) {
                    GL11.glBlendFunc(srcRgb, dstRgb);
                } else {
                    GL14.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
                }
            } else {
                savedStateCalls++;
            }
        }
    }

    public void setCullFace(boolean enable) {
        int en = enable ? 1 : 0;
        if (cullFace != en) {
            cullFace = en;
            if (enable) GL11.glEnable(GL11.GL_CULL_FACE);
            else GL11.glDisable(GL11.GL_CULL_FACE);
        } else {
            savedStateCalls++;
        }
    }

    public void setScissor(boolean enable, int x, int y, int w, int h) {
        int en = enable ? 1 : 0;
        if (scissorTest != en) {
            scissorTest = en;
            if (enable) GL11.glEnable(GL11.GL_SCISSOR_TEST);
            else GL11.glDisable(GL11.GL_SCISSOR_TEST);
        } else {
            savedStateCalls++;
        }
        if (enable) {
            if (scissorX != x || scissorY != y || scissorW != w || scissorH != h) {
                scissorX = x;
                scissorY = y;
                scissorW = w;
                scissorH = h;
                GL11.glScissor(x, y, w, h);
            } else {
                savedStateCalls++;
            }
        }
    }

    public void setPolygonOffset(boolean enable, float factor, float units) {
        int en = enable ? 1 : 0;
        if (polyOffset != en) {
            polyOffset = en;
            if (enable) {
                GL11.glEnable(GL11.GL_POLYGON_OFFSET_FILL);
                GL11.glPolygonOffset(factor, units);
            } else {
                GL11.glDisable(GL11.GL_POLYGON_OFFSET_FILL);
            }
        } else {
            savedStateCalls++;
        }
    }
}
