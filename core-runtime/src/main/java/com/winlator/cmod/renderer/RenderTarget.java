package com.winlator.cmod.renderer;

import android.opengl.GLES20;

/** Color target. Both texture and FBO names belong to the same EGL context. */
public class RenderTarget extends Texture {
    private int framebuffer;
    private int width, height;

    public RenderTarget() {
        format = GLES20.GL_RGBA;
    }

    public void allocateFramebuffer(int width, int height) {
        if (getFramebuffer() != 0 && this.width == width && this.height == height) return;
        destroy();
        if (width <= 0 || height <= 0) return;
        int[] ids = new int[1];
        GLES20.glGenFramebuffers(1, ids, 0);
        framebuffer = ids[0];
        generateTextureId();
        if (framebuffer == 0 || textureId == 0) {
            destroy();
            return;
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, unpackAlignment);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, format, width, height, 0,
            format, GLES20.GL_UNSIGNED_BYTE, null);
        setTextureParameters();
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, textureId, 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            destroy();
            return;
        }
        this.width = width;
        this.height = height;
    }

    public int getFramebuffer() {
        return isAllocated() ? framebuffer : 0;
    }

    @Override public void destroy() {
        if (framebuffer != 0 && allocatedContextGeneration == getActiveContextGeneration()) {
            GLES20.glDeleteFramebuffers(1, new int[]{framebuffer}, 0);
        }
        framebuffer = 0;
        super.destroy();
    }
}
