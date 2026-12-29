package com.winlator.cmod.renderer;

import android.opengl.EGL14;
import android.opengl.EGLContext;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLES30;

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
    private final DirtyRect dirtyRect = new DirtyRect();

    static final class DirtyRect {
        int left, top, right, bottom;

        boolean empty() { return right <= left || bottom <= top; }
        void clear() { left = top = right = bottom = 0; }

        void include(int x, int y, int w, int h) {
            if (w <= 0 || h <= 0) return;
            int x2 = (int)Math.min(Integer.MAX_VALUE, (long)x + w);
            int y2 = (int)Math.min(Integer.MAX_VALUE, (long)y + h);
            if (empty()) {
                left = x; top = y; right = x2; bottom = y2;
            } else {
                left = Math.min(left, x);
                top = Math.min(top, y);
                right = Math.max(right, x2);
                bottom = Math.max(bottom, y2);
            }
        }

        void clip(int width, int height) {
            left = Math.max(0, left);
            top = Math.max(0, top);
            right = Math.min(width, right);
            bottom = Math.min(height, bottom);
        }
    }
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

    /** onSurfaceCreated means a new context even when a driver recycled its native handle. */
    public static void onGlContextCreated() {
        Object ctx = glBridge.currentContextToken();
        if (ctx == null) return;
        synchronized (GL_DELETE_LOCK) {
            activeGlContextToken = ctx;
            activeContextGeneration++;
            PENDING_GL_DELETES.clear();
        }
    }

    /** Called after eglDestroyContext. A late teardown must not invalidate its replacement. */
    static void onGlContextDestroyed(long generation) {
        synchronized (GL_DELETE_LOCK) {
            if (generation == 0 || generation != activeContextGeneration) return;
            activeGlContextToken = null;
            activeContextGeneration++;
            PENDING_GL_DELETES.clear();
        }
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

    /** Read-only check for deferred work. A late callback must never reactivate an old context. */
    static long currentContextGeneration() {
        Object current = glBridge.currentContextToken();
        synchronized (GL_DELETE_LOCK) {
            return current != null && current.equals(activeGlContextToken) ? activeContextGeneration : 0L;
        }
    }

    public static long getActiveContextGeneration() {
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
        dirtyRect.clear(); // An explicit true invalidates the entire image.
    }

    public void markDirty(int x, int y, int width, int height) {
        if (width <= 0 || height <= 0 || (needsUpdate && dirtyRect.empty())) return;
        dirtyRect.include(x, y, width, height);
        needsUpdate = true;
    }

    static int resolveUnpackRowLength(int uploadWidth, int stride) {
        return stride > 0 && stride != uploadWidth ? stride : 0;
    }

    public void updateFromDrawable(Drawable drawable) {
        ByteBuffer data = drawable.getData();
        if (data == null) return;
        boolean allocate = !isAllocated();
        if (!allocate && !needsUpdate) return;

        int stride = drawable.getStride();
        if (allocate || dirtyRect.empty()) dirtyRect.include(0, 0, drawable.width, drawable.height);
        dirtyRect.clip(drawable.width, drawable.height);
        if (dirtyRect.empty()) {
            setNeedsUpdate(false);
            return;
        }
        int w = dirtyRect.right - dirtyRect.left, h = dirtyRect.bottom - dirtyRect.top;
        int offset = (dirtyRect.top * stride + dirtyRect.left) * 4;
        ByteBuffer pixels = data.duplicate();
        pixels.clear();
        pixels.position(offset);
        // Tight rows use the GL default. Only subregions and padded rows need an explicit pitch.
        int uploadWidth = allocate ? drawable.width : w;
        int rowLength = resolveUnpackRowLength(uploadWidth, stride);
        if (rowLength != 0) GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, rowLength);
        try {
            if (allocate) {
                allocateTexture(drawable.width, drawable.height, pixels);
            } else {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, dirtyRect.left, dirtyRect.top, w, h,
                    format, GLES20.GL_UNSIGNED_BYTE, pixels);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            }
            setNeedsUpdate(false);
        } finally {
            if (rowLength != 0) GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0);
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
