package com.winlator.cmod.renderer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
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

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

public class GLRenderer implements GLSurfaceView.Renderer, WindowManager.OnWindowModificationListener, Pointer.OnPointerMotionListener {
    public final XServerView xServerView;
    private final XServer xServer;
    public final VertexAttribute quadVertices = new VertexAttribute("position", 2);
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
    public boolean viewportNeedsUpdate = true;
    private boolean cursorVisible = true;
    private boolean screenOffsetYRelativeToCursor = false;
    private String[] unviewableWMClasses = null;
    private float magnifierZoom = 1.0f;
    private boolean magnifierEnabled = true;
    public int surfaceWidth;
    public int surfaceHeight;
    private final EffectComposer effectComposer;
    private int drawnFrameCount = 0;
    private int lastLoggedWindowCount = -1;
    private int updateContentCount = 0;
    private volatile boolean surfaceActive = false;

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

    private void updateActiveViewportSnapshot() {
        activeViewportSnapshot = computeViewportSnapshot(surfaceWidth, surfaceHeight, xServer.screenInfo.width,
            xServer.screenInfo.height, activeRegion, fullscreen, viewTransformation);
        viewportNeedsUpdate = true;
    }

    public GLRenderer(XServerView xServerView, XServer xServer) {
        this.xServerView = xServerView;
        this.xServer = xServer;
        this.effectComposer = new EffectComposer(this);
        rootCursorDrawable = createRootCursorDrawable();

        quadVertices.put(new float[]{
            0.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 0.0f,
            1.0f, 1.0f
        });

        xServer.windowManager.addOnWindowModificationListener(this);
        xServer.pointer.addOnPointerMotionListener(this);
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        surfaceActive = true;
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
        surfaceWidth = width;
        surfaceHeight = height;
        surfaceActive = true;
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

    public void onSurfaceDetached() {
        surfaceActive = false;
        XServerTelemetry.log("GL", "onSurfaceDetached");
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        if (!surfaceActive || surfaceWidth <= 0 || surfaceHeight <= 0) return;
        if (toggleFullscreen) {
            fullscreen = !fullscreen;
            toggleFullscreen = false;
            updateActiveViewportSnapshot();
        }

        drawFrame();
    }

    public void drawFrame() {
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
        if (effectComposer.hasEffects()) effectComposer.render();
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
        updateContentCount++;
        if (updateContentCount <= 10 || updateContentCount % 100 == 0) {
            Drawable content = window.getContent();
            String texType = (content != null && content.getTexture() != null)
                ? content.getTexture().getClass().getSimpleName() : "null";
            int nonBlack = -1;
            if (content != null) {
                synchronized (content.renderLock) {
                    nonBlack = sampleNonBlackPixels(content);
                }
            }
            XServerTelemetry.log("X11-WM", "onUpdateWindowContent #" + updateContentCount +
                " winId=" + window.id + " name=" + window.getName() +
                " drawable=" + (content != null ? (content.width + "x" + content.height) : "null") +
                " tex=" + texType +
                " nonBlack=" + (nonBlack >= 0 ? (nonBlack + "/9") : "n/a"));
        }
        if (surfaceActive) xServerView.requestRender();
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
        if (content == null || content.width <= 0 || content.height <= 0) return -1;
        ByteBuffer data = content.getData();
        if (data == null) return -1;
        int capacity = data.capacity();
        if (capacity < 4) return 0;

        Texture texture = content.getTexture();
        int stride = (texture instanceof GPUImage && ((GPUImage) texture).getStride() > 0)
            ? ((GPUImage) texture).getStride()
            : content.width;

        int nonBlack = 0;
        for (int gy = 0; gy < 3; gy++) {
            int py = ((gy * 2 + 1) * content.height) / 6;
            if (py >= content.height) py = content.height - 1;
            for (int gx = 0; gx < 3; gx++) {
                int px = ((gx * 2 + 1) * content.width) / 6;
                if (px >= content.width) px = content.width - 1;
                long offset = ((long) py * stride + px) * 4L;
                if (offset >= 0 && offset + 4 <= capacity) {
                    int idx = (int) offset;
                    int b0 = data.get(idx) & 0xFF;
                    int b1 = data.get(idx + 1) & 0xFF;
                    int b2 = data.get(idx + 2) & 0xFF;
                    if ((b0 | b1 | b2) != 0) {
                        nonBlack++;
                    }
                }
            }
        }
        return nonBlack;
    }

    private void renderDrawable(Drawable drawable, int x, int y, ShaderMaterial material) {
        if (drawable == null) return;
        synchronized (drawable.renderLock) {
            Texture texture = drawable.getTexture();
            if (texture == null) return;
            texture.updateFromDrawable(drawable);

            XForm.set(tmpXForm1, x, y, drawable.width, drawable.height);

            XForm.multiply(tmpXForm1, tmpXForm1, tmpXForm2);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.getTextureId());
            GLES20.glUniform1i(material.getUniformLocation("texture"), 0);
            GLES20.glUniform1fv(material.getUniformLocation("xform"), tmpXForm1.length, tmpXForm1, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, quadVertices.count());
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        }
    }

    private void renderWindows(ActiveViewportSnapshot snap) {
        windowMaterial.use();
        GLES20.glUniform2f(windowMaterial.getUniformLocation("viewSize"), snap.regionWidth, snap.regionHeight);
        quadVertices.bind(windowMaterial.programId);

        int nextFrameNum = drawnFrameCount + 1;
        boolean shouldLogFrame = nextFrameNum <= 5 || renderableWindows.size() != lastLoggedWindowCount || nextFrameNum % 120 == 0;
        int sampledNonBlack = -1;

        try (XLock lock = xServer.lock(XServer.Lockable.DRAWABLE_MANAGER)) {
            for (RenderableWindow window : renderableWindows) {
                renderDrawable(window.content, window.rootX, window.rootY, windowMaterial);
                if (shouldLogFrame && window.content != null) {
                    synchronized (window.content.renderLock) {
                        int k = sampleNonBlackPixels(window.content);
                        if (k > sampledNonBlack) sampledNonBlack = k;
                    }
                }
            }
        }

        quadVertices.disable();

        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) {
            Log.e("GLRenderer", "OpenGL Error: " + error);
            XServerTelemetry.log("GL-ERR", "glGetError=0x" + Integer.toHexString(error) + " frame=" + drawnFrameCount);
        }
        drawnFrameCount++;
        if (shouldLogFrame) {
            lastLoggedWindowCount = renderableWindows.size();
            XServerTelemetry.log("GL", "drawFrame #" + drawnFrameCount + " renderableWindows=" + renderableWindows.size() +
                " surface=" + surfaceWidth + "x" + surfaceHeight +
                " nonBlack=" + (sampledNonBlack >= 0 ? (sampledNonBlack + "/9") : "n/a"));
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
            collectRenderableWindows(root, root.getX(), root.getY(), windows, sb);
            XServerTelemetry.log("GL", "updateScene count=" + renderableWindows.size() + " [" + sb + "]");
        }
        ActiveRegion next = computeActiveRegion(windows, xServer.screenInfo.width, xServer.screenInfo.height,
            autoFitActiveWindow);
        if (!next.sameAs(activeRegion)) {
            activeRegion = next;
            updateActiveViewportSnapshot();
        }
    }

    private void collectRenderableWindows(Window window, int x, int y, List<WindowRect> windows, StringBuilder sb) {
        if (!window.attributes.isMapped()) return;
        if (window != xServer.windowManager.rootWindow) {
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
                renderableWindows.add(new RenderableWindow(content, x, y));
                if (content != null) windows.add(new WindowRect(x, y, content.width, content.height, wmClass));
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
            collectRenderableWindows(child, child.getX() + x, child.getY() + y, windows, sb);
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

    public void setCursorVisible(boolean cursorVisible) {
        this.cursorVisible = cursorVisible;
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

    private void renderWindowEffect(Drawable drawable, int x, int y, ShaderMaterial material) {
        // Implement the rendering effect logic here
        synchronized (drawable.renderLock) {
            Texture texture = drawable.getTexture();
            texture.updateFromDrawable(drawable);

            XForm.set(tmpXForm1, x, y, drawable.width, drawable.height);
            XForm.multiply(tmpXForm1, tmpXForm1, tmpXForm2);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.getTextureId());
            if (GLES20.glIsTexture(texture.getTextureId()) == false) {
                Log.e("GLRenderer", "Invalid texture binding!");
            }

            GLES20.glUniform1i(material.getUniformLocation("texture"), 0);
            GLES20.glUniform1fv(material.getUniformLocation("xform"), tmpXForm1.length, tmpXForm1, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, quadVertices.count());
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        }
    }

    public void setUnviewableWMClasses(String... unviewableWMNames) {
        this.unviewableWMClasses = unviewableWMNames;
    }
}
