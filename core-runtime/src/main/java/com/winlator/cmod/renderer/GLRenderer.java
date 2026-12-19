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
import com.winlator.cmod.xserver.Bitmask;
import com.winlator.cmod.xserver.Cursor;
import com.winlator.cmod.xserver.Drawable;
import com.winlator.cmod.xserver.Pointer;
import com.winlator.cmod.xserver.Window;
import com.winlator.cmod.xserver.WindowAttributes;
import com.winlator.cmod.xserver.WindowManager;
import com.winlator.cmod.xserver.XLock;
import com.winlator.cmod.xserver.XServer;

import java.nio.ByteBuffer;
import java.util.ArrayList;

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
    private boolean fullscreen = false;
    private boolean toggleFullscreen = false;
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
        viewTransformation.update(width, height, xServer.screenInfo.width, xServer.screenInfo.height);
        viewportNeedsUpdate = true;
        XServerTelemetry.log("GL", "onSurfaceChanged surface=" + width + "x" + height +
            " screen=" + xServer.screenInfo.width + "x" + xServer.screenInfo.height +
            " viewport=(" + viewTransformation.viewOffsetX + "," + viewTransformation.viewOffsetY + "," +
            viewTransformation.viewWidth + "x" + viewTransformation.viewHeight + ") aspect=" + viewTransformation.aspect);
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
            viewportNeedsUpdate = true;

        }

        drawFrame();
    }

    public void drawFrame() {
        // Update the viewport if necessary
        if (viewportNeedsUpdate && magnifierEnabled) {
            if (fullscreen) {
                GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight);
            }
            else {
                GLES20.glViewport(viewTransformation.viewOffsetX, viewTransformation.viewOffsetY, viewTransformation.viewWidth, viewTransformation.viewHeight);
            }
            viewportNeedsUpdate = false;
        }

        // Clear the screen before drawing
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        // Apply basic transformations and draw windows
        if (magnifierEnabled) {
            // Apply magnifier transformations if enabled
            float pointerX = 0;
            float pointerY = 0;
            float magnifierZoom = !screenOffsetYRelativeToCursor ? this.magnifierZoom : 1.0f;

            if (magnifierZoom != 1.0f) {
                pointerX = Mathf.clamp(xServer.pointer.getX() * magnifierZoom - xServer.screenInfo.width * 0.5f, 0, xServer.screenInfo.width * Math.abs(1.0f - magnifierZoom));
            }

            if (screenOffsetYRelativeToCursor || magnifierZoom != 1.0f) {
                float scaleY = magnifierZoom != 1.0f ? Math.abs(1.0f - magnifierZoom) : 0.5f;
                float offsetY = xServer.screenInfo.height * (screenOffsetYRelativeToCursor ? 0.25f : 0.5f);
                pointerY = Mathf.clamp(xServer.pointer.getY() * magnifierZoom - offsetY, 0, xServer.screenInfo.height * scaleY);
            }

            XForm.makeTransform(tmpXForm2, -pointerX, -pointerY, magnifierZoom, magnifierZoom, 0);
        } else {
            if (!fullscreen) {
                int pointerY = 0;
                if (screenOffsetYRelativeToCursor) {
                    short halfScreenHeight = (short)(xServer.screenInfo.height / 2);
                    pointerY = Mathf.clamp(xServer.pointer.getY() - halfScreenHeight / 2, 0, halfScreenHeight);
                }

                XForm.makeTransform(tmpXForm2, viewTransformation.sceneOffsetX, viewTransformation.sceneOffsetY - pointerY, viewTransformation.sceneScaleX, viewTransformation.sceneScaleY, 0);

                GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
                GLES20.glScissor(viewTransformation.viewOffsetX, viewTransformation.viewOffsetY, viewTransformation.viewWidth, viewTransformation.viewHeight);
            } else {
                XForm.identity(tmpXForm2);
            }
        }

        renderWindows();

        // Render cursor if enabled
        if (cursorVisible) renderCursor();

        // Disable scissor test if magnifier is disabled and not in fullscreen mode
        if (!magnifierEnabled && !fullscreen) {
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        }

        // Apply all the effects using EffectComposer
        if (effectComposer.hasEffects()) {
            effectComposer.render();
        }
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
        if (resized) {
            xServerView.queueEvent(this::updateScene);
        }
        else {
        	xServerView.queueEvent(() -> updateWindowPosition(window));
        	xServerView.queueEvent(this::updateScene);
        }
        if (surfaceActive) xServerView.requestRender();
    }

    @Override
    public void onUpdateWindowAttributes(Window window, Bitmask mask) {
        if (mask.isSet(WindowAttributes.FLAG_CURSOR) && surfaceActive) xServerView.requestRender();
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

    private void renderWindows() {
        windowMaterial.use();
        GLES20.glUniform2f(windowMaterial.getUniformLocation("viewSize"), xServer.screenInfo.width, xServer.screenInfo.height);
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

    private void renderCursor() {
        cursorMaterial.use();
        GLES20.glUniform2f(cursorMaterial.getUniformLocation("viewSize"), xServer.screenInfo.width, xServer.screenInfo.height);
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
        try (XLock lock = xServer.lock(XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.DRAWABLE_MANAGER)) {
            renderableWindows.clear();
            StringBuilder sb = new StringBuilder();
            collectRenderableWindows(xServer.windowManager.rootWindow, xServer.windowManager.rootWindow.getX(), xServer.windowManager.rootWindow.getY(), sb);
            XServerTelemetry.log("GL", "updateScene count=" + renderableWindows.size() + " [" + sb + "]");
        }
    }

    private void collectRenderableWindows(Window window, int x, int y, StringBuilder sb) {
        if (!window.attributes.isMapped()) return;
        if (window != xServer.windowManager.rootWindow) {
            boolean viewable = true;

            if (unviewableWMClasses != null) {
                String wmClass = window.getClassName();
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
            collectRenderableWindows(child, child.getX() + x, child.getY() + y, sb);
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

    private void updateWindowPosition(Window window) {
        for (RenderableWindow renderableWindow : renderableWindows) {
            if (renderableWindow.content == window.getContent()) {
                renderableWindow.rootX = window.getRootX();
                renderableWindow.rootY = window.getRootY();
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
