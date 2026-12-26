package com.winlator.cmod.renderer;

import android.opengl.EGL14;
import android.opengl.EGLContext;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import com.winlator.cmod.xserver.Drawable;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

public class Texture {
    interface GlBridge {
        Object currentContextToken();
        void deleteTexture(int id);
    }

    private static final GlBridge DEFAULT_GL_BRIDGE = new GlBridge() {
        @Override
        public Object currentContextToken() {
            EGLContext context = EGL14.eglGetCurrentContext();
            return (context != null && context != EGL14.EGL_NO_CONTEXT) ? context : null;
        }

        @Override
        public void deleteTexture(int id) {
            GLES20.glDeleteTextures(1, new int[]{id}, 0);
        }
    };

    private static final class PendingTextureDelete {
        final long generation;
        final int textureId;

        PendingTextureDelete(long generation, int textureId) {
            this.generation = generation;
            this.textureId = textureId;
        }
    }

    private static final Object GL_DELETE_LOCK = new Object();
    private static final int MAX_PENDING_TEXTURE_DELETIONS = 512;
    private static final ArrayDeque<PendingTextureDelete> PENDING_GL_DELETES = new ArrayDeque<>();
    private static volatile GlBridge glBridge = DEFAULT_GL_BRIDGE;
    private static Object activeGlContextToken = null;
    private static long activeContextGeneration = 0L;

    protected int textureId = 0;
    protected long allocatedContextGeneration = 0L;
    private int wrapS = GLES20.GL_CLAMP_TO_EDGE;
    private int wrapT = GLES20.GL_CLAMP_TO_EDGE;
    private int magFilter = GLES20.GL_LINEAR;
    private int minFilter = GLES20.GL_LINEAR;
    protected int format = GLES11Ext.GL_BGRA;
    protected boolean needsUpdate = true;
    protected byte unpackAlignment = 4;

    /** Package-private test hook for verifying context-generation deferred GL cleanup on JVM. */
    static void setGlBridgeForTesting(GlBridge bridge) {
        synchronized (GL_DELETE_LOCK) {
            glBridge = bridge != null ? bridge : DEFAULT_GL_BRIDGE;
            PENDING_GL_DELETES.clear();
            activeGlContextToken = null;
            activeContextGeneration = 0L;
        }
    }

    static int getPendingDeletionCountForTesting() {
        synchronized (GL_DELETE_LOCK) {
            return PENDING_GL_DELETES.size();
        }
    }

    /**
     * Must be called on the GL thread when an EGLContext becomes current (e.g. {@code onSurfaceCreated}).
     * If Android created a brand-new context, advances the generation and drops stale pending IDs so
     * they are never deleted from the new context. If a preserved context resumed, drains deferred
     * texture deletions immediately.
     */
    public static void onGlContextActive() {
        Object ctx = glBridge.currentContextToken();
        if (ctx == null) return;
        int[] toDelete = null;
        synchronized (GL_DELETE_LOCK) {
            if (activeGlContextToken == null || !activeGlContextToken.equals(ctx)) {
                activeGlContextToken = ctx;
                activeContextGeneration++;
                PENDING_GL_DELETES.clear();
            } else {
                toDelete = popPendingDeletionsLocked();
            }
        }
        deleteTextureArray(toDelete);
    }

    /** Drains any GL texture names deferred while the surface was paused with a preserved context. */
    public static void drainPendingDeletionsOnGlThread() {
        synchronized (GL_DELETE_LOCK) {
            if (PENDING_GL_DELETES.isEmpty()) return;
        }
        Object ctx = glBridge.currentContextToken();
        if (ctx == null) return;
        int[] toDelete = null;
        synchronized (GL_DELETE_LOCK) {
            if (activeGlContextToken == null || !activeGlContextToken.equals(ctx)) {
                activeGlContextToken = ctx;
                activeContextGeneration++;
                PENDING_GL_DELETES.clear();
            } else {
                toDelete = popPendingDeletionsLocked();
            }
        }
        deleteTextureArray(toDelete);
    }

    protected static long recordCurrentContextGeneration() {
        Object ctx = glBridge.currentContextToken();
        if (ctx == null) return 0L;
        synchronized (GL_DELETE_LOCK) {
            if (activeGlContextToken == null || !activeGlContextToken.equals(ctx)) {
                activeGlContextToken = ctx;
                activeContextGeneration++;
                PENDING_GL_DELETES.clear();
            }
            return activeContextGeneration;
        }
    }

    protected static long getActiveContextGeneration() {
        synchronized (GL_DELETE_LOCK) {
            return activeContextGeneration;
        }
    }

    private static int[] popPendingDeletionsLocked() {
        if (PENDING_GL_DELETES.isEmpty()) return null;
        int[] ids = new int[PENDING_GL_DELETES.size()];
        int count = 0;
        while (!PENDING_GL_DELETES.isEmpty()) {
            PendingTextureDelete pending = PENDING_GL_DELETES.pollFirst();
            if (pending != null && pending.generation == activeContextGeneration && pending.textureId > 0) {
                ids[count++] = pending.textureId;
            }
        }
        if (count == 0) return null;
        if (count == ids.length) return ids;
        int[] trimmed = new int[count];
        System.arraycopy(ids, 0, trimmed, 0, count);
        return trimmed;
    }

    private static void deleteTextureArray(int[] ids) {
        if (ids == null) return;
        GlBridge bridge = glBridge;
        for (int id : ids) {
            if (id > 0) bridge.deleteTexture(id);
        }
    }

    public void allocateTexture(short width, short height, ByteBuffer data) {
        int[] textureIds = new int[1];
        GLES20.glGenTextures(1, textureIds, 0);
        textureId = textureIds[0];
        allocatedContextGeneration = textureId > 0 ? recordCurrentContextGeneration() : 0L;

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);

        if (data != null) {
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, format, width, height, 0, format, GLES20.GL_UNSIGNED_BYTE, data);
        }

        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, wrapS);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, wrapT);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, magFilter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, minFilter);

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    public int getWrapS() {
        return wrapS;
    }

    public void setWrapS(int wrapS) {
        this.wrapS = wrapS;
    }

    public int getWrapT() {
        return wrapT;
    }

    public void setWrapT(int wrapT) {
        this.wrapT = wrapT;
    }

    public int getMagFilter() {
        return magFilter;
    }

    public void setMagFilter(int magFilter) {
        this.magFilter = magFilter;
    }

    public int getMinFilter() {
        return minFilter;
    }

    public void setMinFilter(int minFilter) {
        this.minFilter = minFilter;
    }

    public int getFormat() {
        return format;
    }

    public void setFormat(int format) {
        this.format = format;
    }

    public boolean isNeedsUpdate() {
        return needsUpdate;
    }

    public void setNeedsUpdate(boolean needsUpdate) {
        this.needsUpdate = needsUpdate;
    }

    public void updateFromDrawable(Drawable drawable) {
        ByteBuffer data = drawable.getData();
        if (data == null) return;

        if (!isAllocated()) {
            allocateTexture(drawable.width, drawable.height, data);
        }
        else if (needsUpdate) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, drawable.width, drawable.height, format, GLES20.GL_UNSIGNED_BYTE, data);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            needsUpdate = false;
        }
    }

    public boolean isAllocated() {
        if (textureId <= 0) return false;
        long activeGen = getActiveContextGeneration();
        return activeGen == 0L || allocatedContextGeneration == activeGen;
    }

    public int getTextureId() {
        return textureId;
    }

    public void copyFromFramebuffer(int framebuffer, short width, short height) {
        if (!isAllocated()) allocateTexture(width, height, null);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        GLES20.glCopyTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 0, 0, width, height, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    public void destroy() {
        final int id;
        final long gen;
        synchronized (this) {
            id = textureId;
            gen = allocatedContextGeneration;
            textureId = 0;
            allocatedContextGeneration = 0L;
        }
        if (id <= 0) return;

        Object ctx = glBridge.currentContextToken();
        boolean deleteNow = false;
        synchronized (GL_DELETE_LOCK) {
            if (ctx != null) {
                if (activeGlContextToken != null && activeGlContextToken.equals(ctx) &&
                    (gen == 0L || gen == activeContextGeneration)) {
                    deleteNow = true;
                }
            } else if (gen > 0L && gen == activeContextGeneration &&
                       PENDING_GL_DELETES.size() < MAX_PENDING_TEXTURE_DELETIONS) {
                PENDING_GL_DELETES.addLast(new PendingTextureDelete(gen, id));
            }
        }
        if (deleteNow) {
            deleteTexture(id);
        }
    }

    protected void deleteTexture(int id) {
        glBridge.deleteTexture(id);
    }

    protected void generateTextureId() {
        int[] textureIds = new int[1];
        GLES20.glGenTextures(1, textureIds, 0);
        textureId = textureIds[0];
        allocatedContextGeneration = textureId > 0 ? recordCurrentContextGeneration() : 0L;
    }

    protected void setTextureParameters() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, wrapS);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, wrapT);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, magFilter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, minFilter);
    }
}
