package com.winlator.cmod.renderer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.opengl.EGL14;
import android.opengl.EGLContext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.util.Log;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.math.Mathf;
import com.winlator.cmod.math.XForm;
import com.winlator.cmod.renderer.material.CursorMaterial;
import com.winlator.cmod.renderer.material.ShaderMaterial;
import com.winlator.cmod.renderer.material.WindowMaterial;
import com.winlator.cmod.widget.XServerView;
import com.winlator.cmod.xserver.Atom;
import com.winlator.cmod.xserver.Bitmask;
import com.winlator.cmod.xserver.Cursor;
import com.winlator.cmod.xserver.Drawable;
import com.winlator.cmod.xserver.Pointer;
import com.winlator.cmod.xserver.Property;
import com.winlator.cmod.xserver.Window;
import com.winlator.cmod.xserver.WindowAttributes;
import com.winlator.cmod.xserver.WindowManager;
import com.winlator.cmod.xserver.XLock;
import com.winlator.cmod.xserver.XServer;
import com.winlator.cmod.xserver.extensions.PresentExtension;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

public class GLRenderer implements GLSurfaceView.Renderer, WindowManager.OnWindowModificationListener, Pointer.OnPointerMotionListener, PresentExtension.Display {
    public final XServerView xServerView;
    private final XServer xServer;
    private final PresentExtension present;
    public final VertexAttribute quadVertices = new VertexAttribute("position", 2);
    private final int[] scissor = new int[4];
    private final float[] tmpXForm1 = XForm.getInstance();
    private final float[] tmpXForm2 = XForm.getInstance();
    private final CursorMaterial cursorMaterial = new CursorMaterial();
    private final WindowMaterial windowMaterial = new WindowMaterial();
    public final ViewTransformation viewTransformation = new ViewTransformation();
    private final Drawable rootCursorDrawable;
    private final ArrayList<RenderableWindow> renderableWindows = new ArrayList<>();
    private volatile boolean fullscreen = false;
    private volatile boolean toggleFullscreen = false;
    private volatile boolean autoFitActiveWindow = true;
    private ActiveRegion activeRegion;
    private volatile ActiveViewportSnapshot activeViewportSnapshot;
    private volatile ViewportChangeListener viewportChangeListener;
    public boolean viewportNeedsUpdate = true;
    private volatile boolean cursorVisible = true;
    private boolean screenOffsetYRelativeToCursor = false;
    private String[] unviewableWMClasses = null;
    private float magnifierZoom = 1.0f;
    private boolean magnifierEnabled = true;
    public int surfaceWidth;
    public int surfaceHeight;
    private final EffectComposer effectComposer;
    private int drawnFrameCount = 0;
    private int lastLoggedWindowCount = -1;
    private volatile boolean surfaceActive = false;
    private volatile boolean resumeRequested;
    private volatile Thread glThread = null;
    private long contextGeneration;
    private final AtomicReference<PendingFrameCapture> pendingFrameCapture = new AtomicReference<>(null);
    private static final int CAPTURE_JPEG_QUALITY = 72;
    private static final long MAX_GL_READ_PIXELS = 16L * 1024L * 1024L;

    public static final class FrameCaptureResult {
        public final byte[] jpegBytes;
        public final int width;
        public final int height;
        public final String source;
        public final float blackRatio;
        public final float meanLuma;
        public final long captureMs;
        public final String error;

        public FrameCaptureResult(byte[] jpegBytes, int width, int height, String source,
                float blackRatio, float meanLuma, long captureMs, String error) {
            this.jpegBytes = jpegBytes;
            this.width = width;
            this.height = height;
            this.source = source;
            this.blackRatio = blackRatio;
            this.meanLuma = meanLuma;
            this.captureMs = captureMs;
            this.error = error;
        }
    }

    public static final class LayerCapture {
        public final int windowId, x, y, width, height, stride, bufferFormat;
        public final long modifier, usage;
        public final boolean desktop, direct;
        public final int nonBlack; // 3x3 samples of this layer, never the brightest sibling.
        public final FrameCaptureResult frame;

        private LayerCapture(LayerPixels p, FrameCaptureResult frame) {
            windowId = p.id;
            x = p.x;
            y = p.y;
            width = p.width;
            height = p.height;
            desktop = p.desktop;
            direct = p.direct;
            modifier = p.modifier;
            usage = p.usage;
            stride = p.stride;
            bufferFormat = p.format;
            nonBlack = sampleNonBlack(p.rgba, p.w, p.h, p.w);
            this.frame = frame;
        }
    }

    // Only owned pixel copies cross threads, never a live drawable, AHB mapping or GL handle.
    private static final class LayerPixels {
        final int id, x, y, width, height, w, h, stride, format;
        final boolean desktop, direct;
        final long modifier, usage;
        final ByteBuffer rgba;

        LayerPixels(RenderableWindow layer, int w, int h, ByteBuffer rgba) {
            Drawable d = layer.content;
            id = d.id;
            x = layer.left;
            y = layer.top;
            width = layer.right - x;
            height = layer.bottom - y;
            desktop = layer.desktop;
            direct = d.hasDirectDisplay();
            Texture texture = d.getDisplayTexture();
            GPUImage gpu = texture instanceof GPUImage ? ((GPUImage)texture).getFrontBuffer() : null;
            stride = gpu == null ? d.getStride() : gpu.getStride();
            modifier = gpu == null ? 0 : gpu.getModifier();
            usage = gpu == null ? 0 : gpu.getUsage();
            format = gpu == null ? 0 : gpu.getBufferFormat();
            this.w = w;
            this.h = h;
            this.rgba = rgba;
        }
    }

    public static final class DrawableLayer {
        public final int absX, absY, width, height, stride;
        public final int clipX1, clipY1, clipX2, clipY2;
        public final String className, title;
        public final ByteBuffer bgraData;

        public DrawableLayer(int absX, int absY, int width, int height, int stride,
                int clipX1, int clipY1, int clipX2, int clipY2,
                String className, String title, ByteBuffer bgraData) {
            this.absX = absX;
            this.absY = absY;
            this.width = width;
            this.height = height;
            this.stride = stride;
            this.clipX1 = clipX1;
            this.clipY1 = clipY1;
            this.clipX2 = clipX2;
            this.clipY2 = clipY2;
            this.className = className;
            this.title = title;
            this.bgraData = bgraData;
        }
    }

    public static final class CompositedFrame {
        public final int[] argbPixels;
        public final int width, height;

        public CompositedFrame(int[] argbPixels, int width, int height) {
            this.argbPixels = argbPixels;
            this.width = width;
            this.height = height;
        }
    }

    public static boolean isDesktopShellWindow(String className, String netName, String name) {
        if (className != null && !className.isEmpty()) {
            String lower = className.toLowerCase(Locale.ROOT);
            if (lower.contains("explorer.exe") || lower.contains("desktop")) {
                return true;
            }
            String[] tokens = lower.split("[\u0000\\s]+");
            for (String token : tokens) {
                if ("explorer.exe".equals(token)
                        || "desktop".equals(token)
                        || "progman".equals(token)
                        || "workerw".equals(token)
                        || "shell_traywnd".equals(token)
                        || "shell_secondarytraywnd".equals(token)) {
                    return true;
                }
            }
        }
        return endsWithWineDesktop(netName) || endsWithWineDesktop(name);
    }

    private static boolean endsWithWineDesktop(String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        int suffixLen = "Wine desktop".length();
        return trimmed.length() >= suffixLen
            && trimmed.regionMatches(true, trimmed.length() - suffixLen, "Wine desktop", 0, suffixLen);
    }

    private static final class LayerCandidate {
        final int absX, absY, width, height;
        final int effX1, effY1, effX2, effY2;
        final boolean desktopShell;
        final DrawableLayer staticLayer;
        final Drawable liveDrawable;

        LayerCandidate(int absX, int absY, int width, int height,
                int effX1, int effY1, int effX2, int effY2,
                boolean desktopShell, DrawableLayer staticLayer, Drawable liveDrawable) {
            this.absX = absX;
            this.absY = absY;
            this.width = width;
            this.height = height;
            this.effX1 = effX1;
            this.effY1 = effY1;
            this.effX2 = effX2;
            this.effY2 = effY2;
            this.desktopShell = desktopShell;
            this.staticLayer = staticLayer;
            this.liveDrawable = liveDrawable;
        }
    }

    private static final class SelectedComposition {
        final List<LayerCandidate> layers;
        final int minX, minY, bboxW, bboxH, dstW, dstH;

        SelectedComposition(List<LayerCandidate> layers, int minX, int minY,
                int bboxW, int bboxH, int dstW, int dstH) {
            this.layers = layers;
            this.minX = minX;
            this.minY = minY;
            this.bboxW = bboxW;
            this.bboxH = bboxH;
            this.dstW = dstW;
            this.dstH = dstH;
        }
    }

    private static SelectedComposition selectLayersAndBbox(List<LayerCandidate> candidates,
            int screenWidth, int screenHeight, int maxDim) {
        if (candidates == null || candidates.isEmpty()
                || screenWidth <= 0 || screenHeight <= 0 || maxDim <= 0) {
            return null;
        }
        boolean hasGameLayer = false;
        for (LayerCandidate c : candidates) {
            if (!c.desktopShell && c.width >= 48 && c.height >= 32) {
                hasGameLayer = true;
                break;
            }
        }
        List<LayerCandidate> selected = new ArrayList<>(candidates.size());
        int minX = screenWidth;
        int minY = screenHeight;
        int maxX = 0;
        int maxY = 0;
        for (LayerCandidate c : candidates) {
            if (hasGameLayer && (c.desktopShell || c.width < 48 || c.height < 32)) {
                continue;
            }
            selected.add(c);
            if (c.effX1 < minX) minX = c.effX1;
            if (c.effY1 < minY) minY = c.effY1;
            if (c.effX2 > maxX) maxX = c.effX2;
            if (c.effY2 > maxY) maxY = c.effY2;
        }
        if (selected.isEmpty()) return null;
        minX = Math.max(0, minX);
        minY = Math.max(0, minY);
        maxX = Math.min(screenWidth, maxX);
        maxY = Math.min(screenHeight, maxY);
        int bboxW = maxX - minX;
        int bboxH = maxY - minY;
        if (bboxW <= 0 || bboxH <= 0) return null;
        int[] scaled = computeScaledSize(bboxW, bboxH, maxDim);
        int dstW = scaled[0];
        int dstH = scaled[1];
        if (dstW <= 0 || dstH <= 0) return null;
        return new SelectedComposition(selected, minX, minY, bboxW, bboxH, dstW, dstH);
    }

    public static CompositedFrame compositeDrawableLayers(List<DrawableLayer> layers,
            int screenWidth, int screenHeight, int maxDim) {
        if (layers == null || layers.isEmpty()
                || screenWidth <= 0 || screenHeight <= 0 || maxDim <= 0) {
            return null;
        }
        List<LayerCandidate> candidates = new ArrayList<>(layers.size());
        for (DrawableLayer l : layers) {
            if (l == null || l.bgraData == null || l.bgraData.capacity() < 4
                    || l.width <= 0 || l.height <= 0
                    || l.clipX2 <= l.clipX1 || l.clipY2 <= l.clipY1) {
                continue;
            }
            int effX1 = (int) Math.max(0L, Math.max((long) l.clipX1, (long) l.absX));
            int effY1 = (int) Math.max(0L, Math.max((long) l.clipY1, (long) l.absY));
            int effX2 = (int) Math.min((long) screenWidth, Math.min((long) l.clipX2, (long) l.absX + l.width));
            int effY2 = (int) Math.min((long) screenHeight, Math.min((long) l.clipY2, (long) l.absY + l.height));
            if (effX2 <= effX1 || effY2 <= effY1) continue;
            boolean desktopShell = isDesktopShellWindow(l.className, l.title, l.title);
            candidates.add(new LayerCandidate(
                l.absX, l.absY, l.width, l.height, effX1, effY1, effX2, effY2, desktopShell, l, null));
        }
        SelectedComposition comp = selectLayersAndBbox(candidates, screenWidth, screenHeight, maxDim);
        if (comp == null) return null;
        int[] dstArgb = new int[comp.dstW * comp.dstH];
        Arrays.fill(dstArgb, 0xFF000000);
        for (LayerCandidate c : comp.layers) {
            DrawableLayer layer = c.staticLayer;
            paintBgraLayerOntoArgb(
                dstArgb, comp.dstW, comp.dstH,
                comp.minX, comp.minY, comp.bboxW, comp.bboxH,
                layer.bgraData, layer.absX, layer.absY, layer.width, layer.height, layer.stride,
                c.effX1, c.effY1, c.effX2, c.effY2);
        }
        return new CompositedFrame(dstArgb, comp.dstW, comp.dstH);
    }

    private static void paintBgraLayerOntoArgb(int[] dstArgb, int dstW, int dstH,
            int minX, int minY, int bboxW, int bboxH,
            ByteBuffer bgraData, int absX, int absY, int layerW, int layerH, int stride,
            int clipX1, int clipY1, int clipX2, int clipY2) {
        if (bgraData == null || layerW <= 0 || layerH <= 0 || bboxW <= 0 || bboxH <= 0) return;
        int cap = bgraData.capacity();
        if (cap < 4) return;
        int overlapX1 = Math.max(minX, clipX1);
        int overlapY1 = Math.max(minY, clipY1);
        int overlapX2 = Math.min(minX + bboxW, clipX2);
        int overlapY2 = Math.min(minY + bboxH, clipY2);
        if (overlapX2 <= overlapX1 || overlapY2 <= overlapY1) return;

        int effectiveStride = Math.max(stride, layerW);
        long relX1 = (long) overlapX1 - minX;
        long relX2 = (long) overlapX2 - minX;
        long relY1 = (long) overlapY1 - minY;
        long relY2 = (long) overlapY2 - minY;

        int dxStart = Math.max(0, (int) ((relX1 * dstW) / bboxW) - 1);
        int dxEnd = Math.min(dstW, (int) ((relX2 * dstW + bboxW - 1L) / bboxW) + 1);
        int dyStart = Math.max(0, (int) ((relY1 * dstH) / bboxH) - 1);
        int dyEnd = Math.min(dstH, (int) ((relY2 * dstH + bboxH - 1L) / bboxH) + 1);

        for (int dy = dyStart; dy < dyEnd; dy++) {
            long syOff = ((2L * dy + 1L) * bboxH) / (2L * dstH);
            if (syOff >= bboxH) syOff = bboxH - 1L;
            long sy = (long) minY + syOff;
            if (sy < overlapY1 || sy >= overlapY2) continue;
            long srcY = sy - absY;
            if (srcY < 0L || srcY >= layerH) continue;
            long rowBase = srcY * (long) effectiveStride;
            int dstRow = dy * dstW;
            for (int dx = dxStart; dx < dxEnd; dx++) {
                long sxOff = ((2L * dx + 1L) * bboxW) / (2L * dstW);
                if (sxOff >= bboxW) sxOff = bboxW - 1L;
                long sx = (long) minX + sxOff;
                if (sx < overlapX1 || sx >= overlapX2) continue;
                long srcX = sx - absX;
                if (srcX < 0L || srcX >= layerW) continue;
                long offset = (rowBase + srcX) * 4L;
                if (offset >= 0L && offset + 4L <= cap) {
                    int idx = (int) offset;
                    int b = bgraData.get(idx) & 0xFF;
                    int g = bgraData.get(idx + 1) & 0xFF;
                    int r = bgraData.get(idx + 2) & 0xFF;
                    dstArgb[dstRow + dx] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }
    }

    private static final class PendingFrameCapture {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile ByteBuffer rgbaBuffer;
        volatile int width;
        volatile int height;
        volatile String error;

        void complete(ByteBuffer rgbaBuffer, int width, int height) {
            this.width = width;
            this.height = height;
            this.error = null;
            this.rgbaBuffer = rgbaBuffer;
            latch.countDown();
        }

        void fail(String reason) {
            this.width = 0;
            this.height = 0;
            this.error = reason;
            this.rgbaBuffer = null;
            latch.countDown();
        }
    }

    public static int[] computeScaledSize(int srcW, int srcH, int maxDim) {
        if (srcW <= 0 || srcH <= 0 || maxDim <= 0) {
            return new int[]{0, 0};
        }
        int longest = Math.max(srcW, srcH);
        if (longest <= maxDim) {
            return new int[]{srcW, srcH};
        }
        if (srcW >= srcH) {
            int dstW = maxDim;
            int dstH = Math.max(1, Math.round((float) srcH * maxDim / (float) srcW));
            return new int[]{dstW, dstH};
        } else {
            int dstH = maxDim;
            int dstW = Math.max(1, Math.round((float) srcW * maxDim / (float) srcH));
            return new int[]{dstW, dstH};
        }
    }

    public static float[] computePixelLumaStats(int[] argbPixels) {
        if (argbPixels == null || argbPixels.length == 0) {
            return new float[]{-1f, -1f};
        }
        int blackCount = 0;
        long lumaSum = 0L;
        for (int px : argbPixels) {
            int r = (px >> 16) & 0xFF;
            int g = (px >> 8) & 0xFF;
            int b = px & 0xFF;
            int luma = (77 * r + 150 * g + 29 * b) >> 8;
            if (luma < 12) {
                blackCount++;
            }
            lumaSum += luma;
        }
        float blackRatio = (float) blackCount / (float) argbPixels.length;
        float meanLuma = (float) lumaSum / (float) argbPixels.length;
        return new float[]{blackRatio, meanLuma};
    }

    public static final class WindowRect {
        public final int x, y, width, height;
        public final String className;

        public WindowRect(int x, int y, int width, int height, String className) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.className = className;
        }

        private boolean isCandidate() {
            return width >= 200 && height >= 150;
        }

        private boolean isDesktopShell() {
            if (className == null) return false;
            String normalized = className.toLowerCase(Locale.ROOT);
            return normalized.contains("explorer.exe") || normalized.contains("desktop");
        }
    }

    public static final class ActiveRegion {
        public final int x, y, width, height;
        public final boolean fitted;

        public ActiveRegion(int x, int y, int width, int height, boolean fitted) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.fitted = fitted;
        }

        private boolean sameAs(ActiveRegion other) {
            return other != null && x == other.x && y == other.y
                && width == other.width && height == other.height && fitted == other.fitted;
        }
    }

    public interface ViewportChangeListener {
        void onViewportChanged(ActiveViewportSnapshot snapshot);
    }

    public static final class ActiveViewportSnapshot {
        public final int surfaceWidth, surfaceHeight;
        public final int viewOffsetX, viewOffsetY, viewWidth, viewHeight;
        public final int regionX, regionY, regionWidth, regionHeight;
        public final boolean autoFitActive, fullscreen;
        private final int screenWidth, screenHeight;

        private ActiveViewportSnapshot(int surfaceWidth, int surfaceHeight, int screenWidth, int screenHeight,
                ViewTransformation transform, ActiveRegion region, boolean fullscreen) {
            this.surfaceWidth = surfaceWidth;
            this.surfaceHeight = surfaceHeight;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.fullscreen = fullscreen;
            viewOffsetX = fullscreen ? 0 : transform.viewOffsetX;
            viewOffsetY = fullscreen ? 0 : transform.viewOffsetY;
            viewWidth = fullscreen ? surfaceWidth : transform.viewWidth;
            viewHeight = fullscreen ? surfaceHeight : transform.viewHeight;
            regionX = region.x;
            regionY = region.y;
            regionWidth = region.width;
            regionHeight = region.height;
            autoFitActive = region.fitted;
        }

        boolean sameViewBounds(ActiveViewportSnapshot other) {
            return other != null && surfaceWidth == other.surfaceWidth && surfaceHeight == other.surfaceHeight
                && viewOffsetX == other.viewOffsetX && viewOffsetY == other.viewOffsetY
                && viewWidth == other.viewWidth && viewHeight == other.viewHeight;
        }
    }

    public static ActiveRegion computeActiveRegion(List<WindowRect> windows, int screenWidth,
            int screenHeight, boolean autoFitEnabled) {
        if (!autoFitEnabled || screenWidth <= 0 || screenHeight <= 0) {
            return new ActiveRegion(0, 0, screenWidth, screenHeight, false);
        }

        List<WindowRect> visibleWindows = new ArrayList<>(windows.size());
        boolean hasGameWindow = false;
        for (WindowRect window : windows) {
            int ix1 = Math.max(0, window.x);
            int iy1 = Math.max(0, window.y);
            long ix2 = Math.min(screenWidth, (long)window.x + window.width);
            long iy2 = Math.min(screenHeight, (long)window.y + window.height);
            if (ix2 <= ix1 || iy2 <= iy1) continue;

            WindowRect visible = new WindowRect(ix1, iy1, (int)ix2 - ix1, (int)iy2 - iy1, window.className);
            visibleWindows.add(visible);
            if (visible.isCandidate() && !visible.isDesktopShell()) hasGameWindow = true;
        }

        int minX = screenWidth, minY = screenHeight, maxX = 0, maxY = 0;
        for (WindowRect window : visibleWindows) {
            if (hasGameWindow) {
                // Include visible dialogs, but not the desktop shell or Wine's tiny probes.
                if (window.isDesktopShell() || window.width < 48 || window.height < 32) continue;
            }
            else if (!window.isCandidate()) continue;

            minX = Math.min(minX, window.x);
            minY = Math.min(minY, window.y);
            maxX = Math.max(maxX, window.x + window.width);
            maxY = Math.max(maxY, window.y + window.height);
        }

        int width = maxX - minX, height = maxY - minY;
        return width >= 200 && height >= 150
            ? new ActiveRegion(minX, minY, width, height, true)
            : new ActiveRegion(0, 0, screenWidth, screenHeight, false);
    }

    public static ActiveViewportSnapshot computeViewportSnapshot(int surfaceWidth, int surfaceHeight,
            int screenWidth, int screenHeight, ActiveRegion region, boolean fullscreen) {
        return computeViewportSnapshot(surfaceWidth, surfaceHeight, screenWidth, screenHeight, region,
            fullscreen, new ViewTransformation());
    }

    private static ActiveViewportSnapshot computeViewportSnapshot(int surfaceWidth, int surfaceHeight,
            int screenWidth, int screenHeight, ActiveRegion region, boolean fullscreen, ViewTransformation transform) {
        if (surfaceWidth > 0 && surfaceHeight > 0 && region.width > 0 && region.height > 0) {
            transform.update(surfaceWidth, surfaceHeight, region.width, region.height);
        }
        return new ActiveViewportSnapshot(surfaceWidth, surfaceHeight, screenWidth, screenHeight,
            transform, region, fullscreen);
    }

    public static int[] mapViewPointToX(ActiveViewportSnapshot snap, float viewX, float viewY) {
        if (snap == null || snap.viewWidth <= 0 || snap.viewHeight <= 0
                || snap.regionWidth <= 0 || snap.regionHeight <= 0
                || snap.screenWidth <= 0 || snap.screenHeight <= 0
                || !Float.isFinite(viewX) || !Float.isFinite(viewY)) return null;

        float relativeX = viewX - snap.viewOffsetX;
        float relativeY = viewY - snap.viewOffsetY;
        if (relativeX < 0 || relativeY < 0 || relativeX > snap.viewWidth || relativeY > snap.viewHeight) {
            return null;
        }

        int minX = Math.max(0, snap.regionX), minY = Math.max(0, snap.regionY);
        long maxX = Math.min(snap.screenWidth - 1L, (long)snap.regionX + snap.regionWidth - 1);
        long maxY = Math.min(snap.screenHeight - 1L, (long)snap.regionY + snap.regionHeight - 1);
        if (maxX < minX || maxY < minY) return null;

        long x = (long)snap.regionX + Math.round((relativeX / snap.viewWidth) * snap.regionWidth);
        long y = (long)snap.regionY + Math.round((relativeY / snap.viewHeight) * snap.regionHeight);
        return new int[]{(int)Math.max(minX, Math.min(maxX, x)), (int)Math.max(minY, Math.min(maxY, y))};
    }

    public void setAutoFitActiveWindow(boolean enabled) {
        if (autoFitActiveWindow == enabled) return;
        autoFitActiveWindow = enabled;
        xServerView.queueEvent(this::updateScene);
        xServerView.requestRender();
    }

    public boolean isAutoFitActiveWindow() {
        return autoFitActiveWindow;
    }

    public ActiveViewportSnapshot getActiveViewportSnapshot() {
        return activeViewportSnapshot;
    }

    /** Runs on the GL thread. Read getActiveViewportSnapshot() for the initial value when attaching. */
    public void setViewportChangeListener(ViewportChangeListener listener) {
        viewportChangeListener = listener;
    }

    private void updateActiveViewportSnapshot() {
        ActiveViewportSnapshot previous = activeViewportSnapshot;
        ActiveViewportSnapshot next = computeViewportSnapshot(surfaceWidth, surfaceHeight, xServer.screenInfo.width,
            xServer.screenInfo.height, activeRegion, fullscreen, viewTransformation);
        activeViewportSnapshot = next;
        viewportNeedsUpdate = true;
        // The fitted X11 region can move without changing the surface-space letterbox.
        if (cursorVisible && (previous == null || previous.regionX != next.regionX || previous.regionY != next.regionY
                || previous.regionWidth != next.regionWidth || previous.regionHeight != next.regionHeight)) {
            confineCursor(next);
        }
        ViewportChangeListener listener = viewportChangeListener;
        if (listener != null && !next.sameViewBounds(previous)) listener.onViewportChanged(next);
    }

    public GLRenderer(XServerView xServerView, XServer xServer) {
        this.xServerView = xServerView;
        this.xServer = xServer;
        this.present = xServer.getExtension(PresentExtension.MAJOR_OPCODE);
        this.effectComposer = new EffectComposer(this);
        rootCursorDrawable = createRootCursorDrawable();

        quadVertices.put(new float[]{
            0.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 0.0f,
            1.0f, 1.0f
        });

        xServer.windowManager.addOnWindowModificationListener(this);
        try (XLock ignored = xServer.lock(XServer.Lockable.INPUT_DEVICE)) {
            xServer.pointer.addOnPointerMotionListener(this);
        }
    }

    private void activateGlContext(boolean created) {
        if (created) Texture.onGlContextCreated();
        else Texture.onGlContextActive();
        contextGeneration = Texture.getActiveContextGeneration();
        // A preserved context may have been temporarily unbound during fence recovery.
        present.onGlContextChanged();
        surfaceActive = true;
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        glThread = Thread.currentThread();
        activateGlContext(true);
        GPUImage.checkIsSupported();
        String vendor = GLES20.glGetString(GLES20.GL_VENDOR);
        String rendererStr = GLES20.glGetString(GLES20.GL_RENDERER);
        String version = GLES20.glGetString(GLES20.GL_VERSION);
        String exts = GLES20.glGetString(GLES20.GL_EXTENSIONS);
        boolean hasBgra = exts != null && (exts.contains("GL_EXT_texture_format_BGRA8888") || exts.contains("GL_APPLE_texture_format_BGRA8888"));
        XServerTelemetry.log("GL", "onSurfaceCreated vendor=" + vendor + " renderer=" + rendererStr +
            " version=" + version + " gpuImageSupported=" + GPUImage.isSupported() + " hasBGRA=" + hasBgra);

        GLES20.glFrontFace(GLES20.GL_CCW);
        GLES20.glDisable(GLES20.GL_CULL_FACE);

        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthMask(false);

        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
        glThread = Thread.currentThread();
        surfaceWidth = width;
        surfaceHeight = height;
        activateGlContext(false);
        if (activeRegion == null) updateScene();
        else updateActiveViewportSnapshot();
        ActiveViewportSnapshot snap = activeViewportSnapshot;
        XServerTelemetry.log("GL", "onSurfaceChanged surface=" + width + "x" + height +
            " screen=" + xServer.screenInfo.width + "x" + xServer.screenInfo.height +
            " viewport=(" + snap.viewOffsetX + "," + snap.viewOffsetY + "," +
            snap.viewWidth + "x" + snap.viewHeight + ") aspect=" + viewTransformation.aspect);
    }

    public boolean isSurfaceActive() {
        return surfaceActive;
    }

    public String getPresentationMetricsSummary() {
        return present.getMetrics().summary();
    }

    @Override public void requestPresentation() { xServerView.requestRender(); }
    @Override public void queuePresentationEvent(Runnable action) { xServerView.queueEvent(action); }

    public void onResumeRequested() {
        resumeRequested = true;
    }

    public void onGlContextDestroyed() {
        Texture.onGlContextDestroyed(contextGeneration);
        present.onGlContextChanged();
    }

    public void onSurfaceDetached() {
        resumeRequested = false;
        if (!surfaceActive) return;
        surfaceActive = false;
        present.onSurfaceDetached(this);
        PendingFrameCapture pending = pendingFrameCapture.getAndSet(null);
        if (pending != null) {
            pending.fail("surface_detached");
        }
        XServerTelemetry.log("GL", "onSurfaceDetached");
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        glThread = Thread.currentThread();
        if (resumeRequested) {
            // Preserved EGLContexts can resume without another onSurfaceCreated callback.
            resumeRequested = false;
            activateGlContext(false);
            viewportNeedsUpdate = true;
        }
        if (!surfaceActive || surfaceWidth <= 0 || surfaceHeight <= 0) {
            PendingFrameCapture pending = pendingFrameCapture.getAndSet(null);
            if (pending != null) pending.fail("surface_inactive");
            return;
        }
        Texture.drainPendingDeletionsOnGlThread();
        if (toggleFullscreen) {
            fullscreen = !fullscreen;
            toggleFullscreen = false;
            updateActiveViewportSnapshot();
        }

        present.onGlFrame(this);
        drawFrame();
        fulfillPendingFrameCaptureIfAny(activeViewportSnapshot);
    }

    /** Call from a worker. Topmost first, including covered desktops. No per-frame readback. */
    public List<LayerCapture> capturePresentationLayers(int maxDimension, long timeoutMs) {
        return capturePresentationLayers(maxDimension, 8, timeoutMs);
    }

    public List<LayerCapture> capturePresentationLayers(int maxDimension, int maxLayers, long timeoutMs) {
        List<LayerCapture> result = new ArrayList<>();
        if (!surfaceActive || maxLayers <= 0 || timeoutMs <= 0) return result;
        long start = System.nanoTime();
        long deadline = start + TimeUnit.MILLISECONDS.toNanos(Math.min(5000L, timeoutMs));
        int dimension = Math.max(16, Math.min(512, maxDimension));
        FutureTask<List<LayerPixels>> read = new FutureTask<>(
            () -> readLayersOnGlThread(dimension, Math.min(16, maxLayers), deadline));
        if (Thread.currentThread() == glThread) read.run();
        else xServerView.queueEvent(read);
        try {
            for (LayerPixels layer : read.get(remainingMs(deadline), TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() >= deadline) break;
                int[] argb = sampleRgbaBottomUpToArgb(layer.rgba, layer.w, layer.h, layer.w, layer.h);
                FrameCaptureResult frame = encodeArgbPixelsToJpeg(argb, layer.w, layer.h, "gl_layer",
                    start, deadline, null);
                result.add(new LayerCapture(layer, frame));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException failure) {
            XServerTelemetry.logFirst("GL-layers", failure.toString(), 3);
        } finally {
            read.cancel(false);
        }
        return result;
    }

    private List<LayerPixels> readLayersOnGlThread(int dimension, int count, long deadline) {
        List<LayerPixels> layers = new ArrayList<>();
        if (!surfaceActive || EGL14.EGL_NO_CONTEXT.equals(EGL14.eglGetCurrentContext())) return layers;
        RenderTarget target = new RenderTarget();
        float[] saved = tmpXForm2.clone();
        try {
            windowMaterial.use();
            quadVertices.bind(windowMaterial.programId);
            for (int i = renderableWindows.size() - 1; i >= 0 && layers.size() < count; i--) {
                if (!surfaceActive || System.nanoTime() >= deadline) break;
                RenderableWindow layer = renderableWindows.get(i);
                int width = layer.right - layer.left, height = layer.bottom - layer.top;
                if (width <= 0 || height <= 0) continue;
                int[] size = computeScaledSize(width, height, dimension);
                target.allocateFramebuffer(size[0], size[1]);
                if (target.getFramebuffer() == 0) break;
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.getFramebuffer());
                GLES20.glViewport(0, 0, size[0], size[1]);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                windowMaterial.setUniformVec2("viewSize", width, height);
                XForm.makeTranslation(tmpXForm2, -layer.left, -layer.top);
                ByteBuffer rgba = ByteBuffer.allocateDirect(size[0] * size[1] * 4);
                LayerPixels pixels;
                synchronized (layer.content.renderLock) {
                    if (!renderDrawable(layer.content, layer.rootX, layer.rootY, windowMaterial)) continue;
                    pixels = new LayerPixels(layer, size[0], size[1], rgba);
                }
                // A real sample was submitted above, so its fence participates in Present Idle.
                GLES20.glReadPixels(0, 0, size[0], size[1], GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgba);
                if (GLES20.glGetError() == GLES20.GL_NO_ERROR) layers.add(pixels);
            }
        } finally {
            System.arraycopy(saved, 0, tmpXForm2, 0, saved.length);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            quadVertices.disable();
            target.destroy();
            viewportNeedsUpdate = true;
        }
        return layers;
    }

    public FrameCaptureResult captureFrameThumbnail(int maxDimension, long timeoutMs) {
        long startNs = System.nanoTime();
        int clampedMaxDim = Math.max(64, Math.min(1024, maxDimension));
        long clampedTimeoutMs = Math.max(50L, Math.min(500L, timeoutMs));
        long deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(clampedTimeoutMs);
        String glFailure = null;

        try {
            if (surfaceActive) {
                if (Thread.currentThread() == glThread) {
                    EGLContext ctx = EGL14.eglGetCurrentContext();
                    ActiveViewportSnapshot snap = activeViewportSnapshot;
                    if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT && snap != null && drawnFrameCount > 0) {
                        PendingFrameCapture direct = new PendingFrameCapture();
                        readGlPixelsInto(snap, direct);
                        if (direct.rgbaBuffer != null && direct.width > 0 && direct.height > 0) {
                            if (System.nanoTime() < deadlineNs) {
                                FrameCaptureResult glResult = encodeRgbaBottomUpToJpeg(
                                    direct.rgbaBuffer, direct.width, direct.height, clampedMaxDim, startNs, deadlineNs);
                                if (glResult != null) return glResult;
                            }
                            glFailure = System.nanoTime() >= deadlineNs ? "gl_deadline_exceeded" : "gl_encode_failed";
                        } else {
                            glFailure = direct.error != null ? direct.error : "gl_direct_read_failed";
                        }
                    } else {
                        glFailure = "gl_thread_no_context";
                    }
                } else if (xServerView != null) {
                    PendingFrameCapture pending = new PendingFrameCapture();
                    if (pendingFrameCapture.compareAndSet(null, pending)) {
                        try {
                            xServerView.requestRender();
                            long remainingForGl = remainingMs(deadlineNs);
                            // Reserve a small tail for fallback/encoding when total budget permits.
                            long glWaitMs = Math.min(Math.max(10L, remainingForGl - 60L), Math.min(clampedTimeoutMs, 260L));
                            boolean signaled = glWaitMs > 0L && pending.latch.await(glWaitMs, TimeUnit.MILLISECONDS);
                            if (!signaled && pending.rgbaBuffer == null && pending.error == null) {
                                glFailure = "gl_timeout";
                            }
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            glFailure = "gl_interrupted";
                        } finally {
                            pendingFrameCapture.compareAndSet(pending, null);
                        }
                        if (pending.rgbaBuffer != null && pending.width > 0 && pending.height > 0) {
                            if (System.nanoTime() < deadlineNs) {
                                FrameCaptureResult glResult = encodeRgbaBottomUpToJpeg(
                                    pending.rgbaBuffer, pending.width, pending.height, clampedMaxDim, startNs, deadlineNs);
                                if (glResult != null) return glResult;
                            }
                            glFailure = System.nanoTime() >= deadlineNs ? "gl_deadline_exceeded" : "gl_encode_failed";
                        } else if (glFailure == null) {
                            glFailure = pending.error != null ? pending.error : "gl_no_pixels";
                        }
                    } else {
                        glFailure = "gl_capture_busy";
                    }
                } else {
                    glFailure = "no_xserver_view";
                }
            } else {
                glFailure = "surface_inactive";
            }
        } catch (Throwable t) {
            glFailure = "gl_exception:" + t.getClass().getSimpleName();
        }

        if (remainingMs(deadlineNs) < 20L) {
            return new FrameCaptureResult(
                null, 0, 0, "timeout", -1f, -1f, elapsedCaptureMs(startNs),
                combineErrors(glFailure, "capture_deadline_exceeded"));
        }

        try {
            return captureFromCompositedDrawables(clampedMaxDim, startNs, deadlineNs, glFailure);
        } catch (Throwable t) {
            return new FrameCaptureResult(
                null, 0, 0, "none", -1f, -1f, elapsedCaptureMs(startNs),
                combineErrors(glFailure, "drawable_exception:" + t.getClass().getSimpleName()));
        }
    }

    private void fulfillPendingFrameCaptureIfAny(ActiveViewportSnapshot snap) {
        PendingFrameCapture pending = pendingFrameCapture.getAndSet(null);
        if (pending == null) return;
        try {
            readGlPixelsInto(snap, pending);
        } catch (Throwable t) {
            pending.fail("gl_read_exception:" + t.getClass().getSimpleName());
        }
    }

    private static void readGlPixelsInto(ActiveViewportSnapshot snap, PendingFrameCapture target) {
        if (snap == null || snap.surfaceWidth <= 0 || snap.surfaceHeight <= 0
                || snap.viewWidth <= 0 || snap.viewHeight <= 0) {
            target.fail("no_active_viewport");
            return;
        }
        int readX = Math.max(0, snap.viewOffsetX);
        int glYRaw = snap.surfaceHeight - snap.viewOffsetY - snap.viewHeight;
        int readY = Math.max(0, glYRaw);
        int readW = Math.min(snap.viewWidth - (readX - snap.viewOffsetX), snap.surfaceWidth - readX);
        int readH = Math.min(snap.viewHeight - (readY - glYRaw), snap.surfaceHeight - readY);
        if (readW <= 0 || readH <= 0) {
            target.fail("empty_gl_viewport");
            return;
        }
        long pixelCount = (long) readW * (long) readH;
        if (pixelCount > MAX_GL_READ_PIXELS) {
            target.fail("gl_viewport_too_large");
            return;
        }
        ByteBuffer rgba = ByteBuffer.allocateDirect((int) (pixelCount * 4L));
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4);
        GLES20.glReadPixels(readX, readY, readW, readH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgba);
        int glErr = GLES20.glGetError();
        if (glErr != GLES20.GL_NO_ERROR) {
            target.fail("glReadPixels_err_0x" + Integer.toHexString(glErr));
            return;
        }
        rgba.rewind();
        target.complete(rgba, readW, readH);
    }

    private FrameCaptureResult captureFromCompositedDrawables(int maxDim, long startNs, long deadlineNs, String glFailure) {
        if (xServer == null || xServer.windowManager == null || xServer.screenInfo == null) {
            return new FrameCaptureResult(null, 0, 0, "none", -1f, -1f, elapsedCaptureMs(startNs),
                combineErrors(glFailure, "no_xserver"));
        }

        long lockBudgetMs = Math.min(remainingMs(deadlineNs), 120L);
        if (lockBudgetMs <= 0L) {
            return new FrameCaptureResult(null, 0, 0, "timeout", -1f, -1f, elapsedCaptureMs(startNs),
                combineErrors(glFailure, "drawable_deadline_exceeded"));
        }

        int[] sampledArgb = null;
        int dstW = 0;
        int dstH = 0;
        String drawableErr = null;

        int screenW = xServer.screenInfo.width;
        int screenH = xServer.screenInfo.height;
        List<LayerCandidate> candidates = new ArrayList<>();
        try (XLock lock = xServer.tryLock(lockBudgetMs, XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.DRAWABLE_MANAGER)) {
            if (lock == null) {
                return new FrameCaptureResult(null, 0, 0, "timeout", -1f, -1f, elapsedCaptureMs(startNs),
                    combineErrors(glFailure, "xserver_lock_timeout"));
            }
            if (System.nanoTime() >= deadlineNs) {
                return new FrameCaptureResult(null, 0, 0, "timeout", -1f, -1f, elapsedCaptureMs(startNs),
                    combineErrors(glFailure, "drawable_deadline_exceeded"));
            }
            Window root = xServer.windowManager.rootWindow;
            collectLiveDrawableLayers(root, root, root != null ? root.getX() : 0, root != null ? root.getY() : 0,
                0, 0, screenW, screenH, 0, deadlineNs, candidates);
        }
        // Only the scene snapshot needs the manager locks. A removed drawable is skipped
        // under its renderLock, which also protects mapped storage through the last read.


        if (System.nanoTime() >= deadlineNs) {
            return new FrameCaptureResult(null, 0, 0, "timeout", -1f, -1f, elapsedCaptureMs(startNs),
                combineErrors(glFailure, "drawable_deadline_exceeded"));
        }

        SelectedComposition comp = selectLayersAndBbox(candidates, screenW, screenH, maxDim);
        if (comp == null) {
            drawableErr = candidates.isEmpty() ? "no_visible_drawable" : "invalid_drawable_scale";
        } else {
            int[] dstArgb = new int[comp.dstW * comp.dstH];
            Arrays.fill(dstArgb, 0xFF000000);
            int paintedLayers = 0;
            for (LayerCandidate c : comp.layers) {
                if (System.nanoTime() >= deadlineNs) {
                    return new FrameCaptureResult(null, 0, 0, "timeout", -1f, -1f, elapsedCaptureMs(startNs),
                        combineErrors(glFailure, "drawable_deadline_exceeded"));
                }
                Drawable content = c.liveDrawable;
                if (content == null) continue;
                synchronized (content.renderLock) {
                    if (content.isRemoved() || content.width <= 0 || content.height <= 0) {
                        continue;
                    }
                    Texture tex = content.getDisplayTexture();
                    GPUImage frontGpu = (tex instanceof GPUImage) ? ((GPUImage) tex).getFrontBuffer() : null;
                    ByteBuffer data = frontGpu != null ? frontGpu.lockForRead() : content.getData();
                    if (data == null || data.capacity() < 4) {
                        if (frontGpu != null && data != null) frontGpu.unlock();
                        continue;
                    }
                    try {
                        int gpuStride = frontGpu != null ? (frontGpu.getStride() & 0xFFFF) : 0;
                        int stride = gpuStride > 0 ? gpuStride : content.getStride();
                        paintBgraLayerOntoArgb(
                            dstArgb, comp.dstW, comp.dstH,
                            comp.minX, comp.minY, comp.bboxW, comp.bboxH,
                            data, c.absX, c.absY, content.width, content.height, stride,
                            c.effX1, c.effY1, c.effX2, c.effY2);
                        paintedLayers++;
                    } finally {
                        if (frontGpu != null) frontGpu.unlock();
                    }
                }
            }
            if (paintedLayers > 0) {
                sampledArgb = dstArgb;
                dstW = comp.dstW;
                dstH = comp.dstH;
            } else {
                drawableErr = "empty_drawable_data";
            }
        }

        if (sampledArgb == null || dstW <= 0 || dstH <= 0) {
            return new FrameCaptureResult(null, 0, 0, "none", -1f, -1f, elapsedCaptureMs(startNs),
                combineErrors(glFailure, drawableErr != null ? drawableErr : "drawable_capture_failed"));
        }

        if (System.nanoTime() >= deadlineNs) {
            return new FrameCaptureResult(null, 0, 0, "timeout", -1f, -1f, elapsedCaptureMs(startNs),
                combineErrors(glFailure, "encode_deadline_exceeded"));
        }

        return encodeArgbPixelsToJpeg(sampledArgb, dstW, dstH, "drawable", startNs, deadlineNs, glFailure);
    }

    private static void collectLiveDrawableLayers(Window window, Window root, int absX, int absY,
            int clipX1, int clipY1, int clipX2, int clipY2, int depth, long deadlineNs,
            List<LayerCandidate> out) {
        if (window == null || depth > 64 || System.nanoTime() >= deadlineNs) return;
        if (window.attributes == null || !window.attributes.isMapped()) return;

        int nextClipX1;
        int nextClipY1;
        int nextClipX2;
        int nextClipY2;
        if (window == root) {
            nextClipX1 = clipX1;
            nextClipY1 = clipY1;
            nextClipX2 = clipX2;
            nextClipY2 = clipY2;
        } else {
            nextClipX1 = (int) Math.max((long) clipX1, (long) absX);
            nextClipY1 = (int) Math.max((long) clipY1, (long) absY);
            nextClipX2 = (int) Math.min((long) clipX2, (long) absX + window.getWidth());
            nextClipY2 = (int) Math.min((long) clipY2, (long) absY + window.getHeight());
            if (nextClipX2 <= nextClipX1 || nextClipY2 <= nextClipY1) return;

            Drawable content = window.getContent();
            if (content != null && content.width > 0 && content.height > 0) {
                int effX1 = (int) Math.max((long) nextClipX1, (long) absX);
                int effY1 = (int) Math.max((long) nextClipY1, (long) absY);
                int effX2 = (int) Math.min((long) nextClipX2, (long) absX + content.width);
                int effY2 = (int) Math.min((long) nextClipY2, (long) absY + content.height);
                if (effX2 > effX1 && effY2 > effY1) {
                    if (!content.isRemoved()) {
                        boolean desktopShell = isDesktopShellWindow(
                            window.getClassName(), window.getNetWmName(), window.getName());
                        out.add(new LayerCandidate(
                            absX, absY, content.width, content.height,
                            effX1, effY1, effX2, effY2, desktopShell, null, content));
                    }
                }
            }
        }

        List<Window> children = window.getChildren();
        if (children != null) {
            for (Window child : children) {
                if (child == null) continue;
                collectLiveDrawableLayers(
                    child, root, absX + child.getX(), absY + child.getY(),
                    nextClipX1, nextClipY1, nextClipX2, nextClipY2,
                    depth + 1, deadlineNs, out);
            }
        }
    }

    private static FrameCaptureResult encodeRgbaBottomUpToJpeg(ByteBuffer rgba, int srcW, int srcH,
            int maxDim, long startNs, long deadlineNs) {
        if (System.nanoTime() >= deadlineNs) return null;
        int[] scaled = computeScaledSize(srcW, srcH, maxDim);
        int dstW = scaled[0];
        int dstH = scaled[1];
        if (dstW <= 0 || dstH <= 0) return null;
        int[] argb = sampleRgbaBottomUpToArgb(rgba, srcW, srcH, dstW, dstH);
        if (System.nanoTime() >= deadlineNs) return null;
        FrameCaptureResult result = encodeArgbPixelsToJpeg(argb, dstW, dstH, "gl", startNs, deadlineNs, null);
        return result.jpegBytes != null ? result : null;
    }

    private static int[] sampleRgbaBottomUpToArgb(ByteBuffer data, int srcW, int srcH, int dstW, int dstH) {
        int[] argb = new int[dstW * dstH];
        int cap = data.capacity();
        for (int dy = 0; dy < dstH; dy++) {
            int srcYTopDown = (int) (((2L * dy + 1L) * srcH) / (2L * dstH));
            if (srcYTopDown >= srcH) srcYTopDown = srcH - 1;
            int srcYGl = (srcH - 1) - srcYTopDown;
            long rowBase = (long) srcYGl * (long) srcW;
            int dstRow = dy * dstW;
            for (int dx = 0; dx < dstW; dx++) {
                int srcX = (int) (((2L * dx + 1L) * srcW) / (2L * dstW));
                if (srcX >= srcW) srcX = srcW - 1;
                long offset = (rowBase + srcX) * 4L;
                if (offset >= 0L && offset + 4L <= cap) {
                    int idx = (int) offset;
                    int r = data.get(idx) & 0xFF;
                    int g = data.get(idx + 1) & 0xFF;
                    int b = data.get(idx + 2) & 0xFF;
                    argb[dstRow + dx] = 0xFF000000 | (r << 16) | (g << 8) | b;
                } else {
                    argb[dstRow + dx] = 0xFF000000;
                }
            }
        }
        return argb;
    }

    private static FrameCaptureResult encodeArgbPixelsToJpeg(int[] argb, int width, int height,
            String source, long startNs, long deadlineNs, String priorError) {
        float[] stats = computePixelLumaStats(argb);
        if (System.nanoTime() >= deadlineNs) {
            return new FrameCaptureResult(null, 0, 0, "timeout", stats[0], stats[1],
                elapsedCaptureMs(startNs), combineErrors(priorError, "encode_deadline_exceeded"));
        }
        Bitmap bitmap = null;
        try {
            bitmap = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(16 * 1024);
            boolean ok = bitmap.compress(Bitmap.CompressFormat.JPEG, CAPTURE_JPEG_QUALITY, baos);
            byte[] jpeg = ok ? baos.toByteArray() : null;
            if (!ok || jpeg == null || jpeg.length == 0) {
                return new FrameCaptureResult(null, 0, 0, "none", stats[0], stats[1],
                    elapsedCaptureMs(startNs), combineErrors(priorError, "jpeg_compress_failed"));
            }
            return new FrameCaptureResult(jpeg, width, height, source, stats[0], stats[1],
                elapsedCaptureMs(startNs), null);
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
    }

    private static long remainingMs(long deadlineNs) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
    }

    private static long elapsedCaptureMs(long startNs) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
    }

    private static String combineErrors(String first, String second) {
        if (first == null || first.isEmpty()) return second;
        if (second == null || second.isEmpty()) return first;
        return first + "; " + second;
    }

    public void drawFrame() {
        if (effectComposer.hasEffects()) effectComposer.render();
        else drawScene();
    }

    void drawScene() {
        ActiveViewportSnapshot snap = activeViewportSnapshot;
        if (snap == null || snap.viewWidth <= 0 || snap.viewHeight <= 0
                || snap.regionWidth <= 0 || snap.regionHeight <= 0) return;

        if (viewportNeedsUpdate) {
            // The shared snapshot is top-left based; OpenGL's viewport origin is bottom-left.
            int glY = snap.surfaceHeight - snap.viewOffsetY - snap.viewHeight;
            GLES20.glViewport(snap.viewOffsetX, glY, snap.viewWidth, snap.viewHeight);
            viewportNeedsUpdate = false;
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        float zoom = magnifierEnabled && !screenOffsetYRelativeToCursor ? magnifierZoom : 1.0f;
        float panX = 0, panY = 0;
        if (zoom != 1.0f) {
            float cursorX = xServer.pointer.getX() - snap.regionX;
            panX = Mathf.clamp(cursorX * zoom - snap.regionWidth * 0.5f, 0,
                snap.regionWidth * Math.abs(1.0f - zoom));
        }
        if (screenOffsetYRelativeToCursor || zoom != 1.0f) {
            float cursorY = xServer.pointer.getY() - snap.regionY;
            float scaleY = zoom != 1.0f ? Math.abs(1.0f - zoom) : 0.5f;
            float offsetY = snap.regionHeight * (screenOffsetYRelativeToCursor ? 0.25f : 0.5f);
            panY = Mathf.clamp(cursorY * zoom - offsetY, 0, snap.regionHeight * scaleY);
        }
        // Shift into active-region coordinates first, then apply the legacy magnifier.
        XForm.makeTransform(tmpXForm2, -snap.regionX * zoom - panX, -snap.regionY * zoom - panY,
            zoom, zoom, 0);

        renderWindows(snap);
        if (cursorVisible) renderCursor(snap);
    }

    @Override
    public void onMapWindow(Window window) {
        XServerTelemetry.log("X11-WM", "onMapWindow id=" + window.id +
            " name=" + window.getName() +
            " netName=" + window.getNetWmName() +
            " class=" + window.getClassName() +
            " parentId=" + window.getParentId() +
            " transientFor=" + window.getTransientFor() +
            " pid=" + window.getProcessId() +
            " hwnd=0x" + Long.toHexString(window.getHandle()) +
            " geom=(" + window.getX() + "," + window.getY() + "," +
            window.getWidth() + "x" + window.getHeight() + ")");
        xServerView.queueEvent(this::updateScene);
        if (surfaceActive) xServerView.requestRender();
    }

    @Override
    public void onUnmapWindow(Window window) {
        XServerTelemetry.log("X11-WM", "onUnmapWindow id=" + window.id + " name=" + window.getName());
        xServerView.queueEvent(this::updateScene);
        if (surfaceActive) xServerView.requestRender();
    }

    @Override
    public void onChangeWindowZOrder(Window window) {
        xServerView.queueEvent(this::updateScene);
        if (surfaceActive) xServerView.requestRender();
    }

    @Override
    public void onUpdateWindowContent(Window window) {
        // Direct presents have already been adopted by this draw. Diagnostics must not CPU-map
        // a Vulkan buffer on the hot path or request a second frame for the same submission.
        Drawable content = window.getContent();
        if (surfaceActive && (content == null || !content.hasDirectDisplay())) xServerView.requestRender();
    }

    @Override
    public void onUpdateWindowGeometry(final Window window, boolean resized) {
        xServerView.queueEvent(this::updateScene);
        if (surfaceActive) xServerView.requestRender();
    }

    @Override
    public void onUpdateWindowAttributes(Window window, Bitmask mask) {
        if (mask.isSet(WindowAttributes.FLAG_CURSOR) && surfaceActive) xServerView.requestRender();
    }

    @Override
    public void onModifyWindowProperty(Window window, Property property) {
        if (autoFitActiveWindow && property.name == Atom.getId("WM_CLASS") && window.attributes.isMapped()) {
            xServerView.queueEvent(this::updateScene);
            if (surfaceActive) xServerView.requestRender();
        }
    }

    @Override
    public void onPointerMove(short x, short y) {
        if (surfaceActive) xServerView.requestRender();
    }

    private static int sampleNonBlackPixels(Drawable content) {
        if (content == null || content.width <= 0 || content.height <= 0 || content.hasDirectDisplay()) return -1;
        Texture texture = content.getDisplayTexture();
        GPUImage frontGpu = (texture instanceof GPUImage) ? ((GPUImage) texture).getFrontBuffer() : null;
        ByteBuffer data = frontGpu != null ? frontGpu.lockForRead() : content.getData();
        if (data == null) return -1;
        try {
            return sampleNonBlack(data, content.width, content.height,
                frontGpu == null ? content.getStride() : frontGpu.getStride());
        } finally {
            if (frontGpu != null) frontGpu.unlock();
        }
    }

    static int sampleNonBlack(ByteBuffer data, int width, int height, int stride) {
        if (data == null || width <= 0 || height <= 0 || stride < width) return -1;
        int count = 0;
        for (int gy = 0; gy < 3; gy++) {
            int py = ((gy * 2 + 1) * height) / 6;
            for (int gx = 0; gx < 3; gx++) {
                int px = ((gx * 2 + 1) * width) / 6;
                long offset = ((long)py * stride + px) * 4;
                if (offset + 4 > data.limit()) return -1;
                int idx = (int)offset;
                if ((data.get(idx) | data.get(idx + 1) | data.get(idx + 2)) != 0) count++;
            }
        }
        return count;
    }

    private boolean renderDrawable(Drawable drawable, int x, int y, ShaderMaterial material) {
        if (drawable == null) return false;
        synchronized (drawable.renderLock) {
            if (drawable.isRemoved()) return false;
            final Texture renderTex = drawable.resolveDisplayTextureOnGlThread();
            if (renderTex == null) {
                // A previously adopted import can fail to rebind after a context loss.
                if (drawable.hasDirectDisplay()) present.bindingFailed(drawable);
                return false;
            }
            final GPUImage displayGpu;
            final boolean serializeWithCpuWrite;
            if (renderTex instanceof GPUImage) {
                displayGpu = (GPUImage)renderTex;
                // A slot may have switched from back to front while recovering a failed bind.
                // Serialize only that writable slot, never the read-only Vulkan display path.
                serializeWithCpuWrite = !displayGpu.isDisplayOnly();
            } else {
                displayGpu = null;
                renderTex.updateFromDrawable(drawable);
                serializeWithCpuWrite = false;
            }
            if (!renderTex.isAllocated()) return false;

            XForm.set(tmpXForm1, x, y, drawable.width, drawable.height);

            XForm.multiply(tmpXForm1, tmpXForm1, tmpXForm2);

            Runnable submitDraw = () -> {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, renderTex.getTextureId());
                GLES20.glUniform1i(material.getUniformLocation("texture"), 0);
                if (material == windowMaterial) {
                    // The EGLImage covers the AHB's described width, never its CPU stride.
                    float u = displayGpu == null ? 1f : (float)drawable.width / displayGpu.getWidth();
                    float v = displayGpu == null ? 1f : (float)drawable.height / displayGpu.getHeight();
                    GLES20.glUniform2f(material.getUniformLocation("uvScale"), u, v);
                }
                GLES20.glUniform1fv(material.getUniformLocation("xform"), tmpXForm1.length, tmpXForm1, 0);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, quadVertices.count());
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
                drawable.markDisplayedOnGlThread(displayGpu);
            };
            if (serializeWithCpuWrite) {
                displayGpu.runWithCpuAccessLock(submitDraw);
            } else {
                submitDraw.run();
            }
            return true;
        }
    }

    private void renderWindows(ActiveViewportSnapshot snap) {
        windowMaterial.use();
        GLES20.glUniform2f(windowMaterial.getUniformLocation("viewSize"), snap.regionWidth, snap.regionHeight);
        quadVertices.bind(windowMaterial.programId);

        int nextFrameNum = drawnFrameCount + 1;
        boolean shouldLogFrame = nextFrameNum <= 5 || renderableWindows.size() != lastLoggedWindowCount || nextFrameNum % 120 == 0;
        StringBuilder layers = shouldLogFrame ? new StringBuilder() : null;
        int occluder = -1;
        for (int i = renderableWindows.size() - 1; i > 0; i--) {
            RenderableWindow w = renderableWindows.get(i);
            if (w.coversViewport(snap) && w.scissor(snap, tmpXForm2, scissor)
                    && scissor[2] == snap.viewWidth && scissor[3] == snap.viewHeight) {
                synchronized (w.content.renderLock) {
                    Texture texture = w.content.getDisplayTexture();
                    if (texture != null && texture.isAllocated()) {
                        occluder = i;
                        break;
                    }
                }
            }
        }
        // Scene membership is owned by the GL thread. Drawable removal invalidates it before
        // destroying storage under renderLock, so no X11 resource lock is needed while drawing.
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        try {
            for (int i = 0; i < renderableWindows.size(); i++) {
                RenderableWindow window = renderableWindows.get(i);
                if ((window.desktop && i < occluder) || !window.scissor(snap, tmpXForm2, scissor)) continue;
                GLES20.glScissor(scissor[0], scissor[1], scissor[2], scissor[3]);
                renderDrawable(window.content, window.rootX, window.rootY, windowMaterial);
                if (layers != null) {
                    if (layers.length() != 0) layers.append(',');
                    layers.append(window.content.id).append('=');
                    synchronized (window.content.renderLock) {
                        if (window.content.hasDirectDisplay()) layers.append("direct");
                        else {
                            int count = sampleNonBlackPixels(window.content);
                            if (count < 0) layers.append("n/a");
                            else layers.append(count).append("/9");
                        }
                    }
                }
            }
        } finally {
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
            quadVertices.disable();
        }

        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) {
            Log.e("GLRenderer", "OpenGL Error: " + error);
            XServerTelemetry.logFirst("GL-ERR", "glGetError=0x" + Integer.toHexString(error) + " frame=" + drawnFrameCount, 5);
        }
        drawnFrameCount++;
        if (shouldLogFrame) {
            lastLoggedWindowCount = renderableWindows.size();
            XServerTelemetry.log("GL", "drawFrame #" + drawnFrameCount + " renderableWindows=" + renderableWindows.size() +
                " surface=" + surfaceWidth + "x" + surfaceHeight +
                " nonBlackByWindow=[" + layers + "]");
        }

    }

    private void renderCursor(ActiveViewportSnapshot snap) {
        cursorMaterial.use();
        GLES20.glUniform2f(cursorMaterial.getUniformLocation("viewSize"), snap.regionWidth, snap.regionHeight);
        quadVertices.bind(cursorMaterial.programId);

        try (XLock lock = xServer.lock(XServer.Lockable.DRAWABLE_MANAGER)) {
            Window pointWindow = xServer.inputDeviceManager.getPointWindow();
            Cursor cursor = pointWindow != null ? pointWindow.attributes.getCursor() : null;
            short x = xServer.pointer.getClampedX();
            short y = xServer.pointer.getClampedY();

            if (cursor != null) {
                if (cursor.isVisible()) renderDrawable(cursor.cursorImage, x - cursor.hotSpotX, y - cursor.hotSpotY, cursorMaterial);
            }
            else renderDrawable(rootCursorDrawable, x, y, cursorMaterial);
        }

        quadVertices.disable();
    }

    public void toggleFullscreen() {
        toggleFullscreen = true;
        if (surfaceActive) xServerView.requestRender();
    }

    private Drawable createRootCursorDrawable() {
        Bitmap bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Path arrow = new Path();
        arrow.moveTo(2f, 2f);
        arrow.lineTo(2f, 20f);
        arrow.lineTo(7.5f, 15.5f);
        arrow.lineTo(11.5f, 22f);
        arrow.lineTo(14.5f, 20.5f);
        arrow.lineTo(10.5f, 14f);
        arrow.lineTo(17f, 14f);
        arrow.close();
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(Color.WHITE);
        fill.setStyle(Paint.Style.FILL);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(Color.BLACK);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.5f);
        canvas.drawPath(arrow, fill);
        canvas.drawPath(arrow, stroke);
        return Drawable.fromBitmap(bitmap);
    }

    private void updateScene() {
        List<WindowRect> windows = new ArrayList<>();
        try (XLock lock = xServer.lock(XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.DRAWABLE_MANAGER)) {
            renderableWindows.clear();
            StringBuilder sb = new StringBuilder();
            Window root = xServer.windowManager.rootWindow;
            collectRenderableWindows(root, root.getX(), root.getY(), windows, sb, 0, 0,
                xServer.screenInfo.width, xServer.screenInfo.height);
            XServerTelemetry.log("GL", "updateScene count=" + renderableWindows.size() + " [" + sb + "]");
        }
        ActiveRegion next = computeActiveRegion(windows, xServer.screenInfo.width, xServer.screenInfo.height,
            autoFitActiveWindow);
        if (!next.sameAs(activeRegion)) {
            activeRegion = next;
            updateActiveViewportSnapshot();
        }
    }

    private void collectRenderableWindows(Window window, int x, int y, List<WindowRect> windows, StringBuilder sb,
            int left, int top, int right, int bottom) {
        if (!window.attributes.isMapped()) return;
        if (window != xServer.windowManager.rootWindow) {
            left = Math.max(left, x);
            top = Math.max(top, y);
            right = Math.min(right, x + window.getWidth());
            bottom = Math.min(bottom, y + window.getHeight());
            if (right <= left || bottom <= top) return;
            boolean viewable = true;

            String wmClass = window.getClassName();
            if (unviewableWMClasses != null && wmClass != null) {
                for (String unviewableWMClass : unviewableWMClasses) {
                    if (wmClass.contains(unviewableWMClass)) {
                        if (window.attributes.isEnabled()) window.disableAllDescendants();
                        viewable = false;
                        break;
                    }
                }
            }

            if (viewable) {
                Drawable content = window.getContent();
                if (content != null) {
                    RenderableWindow layer = new RenderableWindow(content, x, y, left, top, right, bottom,
                        isDesktopShellWindow(wmClass, window.getNetWmName(), window.getName()));
                    renderableWindows.add(layer);
                    windows.add(new WindowRect(layer.left, layer.top, layer.right - layer.left,
                        layer.bottom - layer.top, wmClass));
                }
                if (sb.length() > 0) sb.append("; ");
                sb.append("id=").append(window.id)
                    .append(" name=").append(window.getName())
                    .append(" netName=").append(window.getNetWmName())
                    .append(" parentId=").append(window.getParentId())
                    .append(" transientFor=").append(window.getTransientFor())
                    .append(" pid=").append(window.getProcessId())
                    .append(" hwnd=0x").append(Long.toHexString(window.getHandle()))
                    .append(" (").append(x).append(",").append(y).append(",")
                    .append(content != null ? content.width + "x" + content.height : "null")
                    .append(" tex=").append(content != null && content.getTexture() != null
                        ? content.getTexture().getClass().getSimpleName() : "null")
                    .append(")");
            }
        }

        for (Window child : window.getChildren()) {
            collectRenderableWindows(child, child.getX() + x, child.getY() + y, windows, sb, left, top, right, bottom);
        }
    }

    private void removeRenderableWindow(Window window) {
        for (int i = 0; i < renderableWindows.size(); i++) {
            if (renderableWindows.get(i).content == window.getContent()) {
                renderableWindows.remove(i);
                break;
            }
        }
    }

    private void confineCursor(ActiveViewportSnapshot snap) {
        if (snap == null || !snap.autoFitActive || snap.regionWidth <= 0 || snap.regionHeight <= 0) return;
        xServer.injectPointerMoveDeltaClamped(0, 0, snap.regionX, snap.regionY,
            snap.regionX + snap.regionWidth - 1, snap.regionY + snap.regionHeight - 1);
    }

    public void setCursorVisible(boolean cursorVisible) {
        boolean showing = cursorVisible && !this.cursorVisible;
        this.cursorVisible = cursorVisible;
        if (showing) confineCursor(activeViewportSnapshot);
        if (surfaceActive) xServerView.requestRender();
    }

    public boolean isCursorVisible() {
        return cursorVisible;
    }

    public boolean isScreenOffsetYRelativeToCursor() {
        return screenOffsetYRelativeToCursor;
    }

    public void setScreenOffsetYRelativeToCursor(boolean screenOffsetYRelativeToCursor) {
        this.screenOffsetYRelativeToCursor = screenOffsetYRelativeToCursor;
        if (surfaceActive) xServerView.requestRender();
    }

    public boolean isFullscreen() {
        return fullscreen;
    }

    public float getMagnifierZoom() {
        return magnifierZoom;
    }

    public void setMagnifierZoom(float magnifierZoom) {
        this.magnifierZoom = magnifierZoom;
        if (surfaceActive) xServerView.requestRender();
    }

    public int getSurfaceWidth() {
        return surfaceWidth;
    }

    public int getSurfaceHeight() {
        return surfaceHeight;
    }

    public boolean isViewportNeedsUpdate() {
        return viewportNeedsUpdate;
    }

    public void setViewportNeedsUpdate(boolean viewportNeedsUpdate) {
        this.viewportNeedsUpdate = viewportNeedsUpdate;
    }

    public VertexAttribute getQuadVertices() {
        return quadVertices;
    }

    public EffectComposer getEffectComposer (){
        return effectComposer;
    }

    public void setUnviewableWMClasses(String... unviewableWMNames) {
        this.unviewableWMClasses = unviewableWMNames;
    }
}
