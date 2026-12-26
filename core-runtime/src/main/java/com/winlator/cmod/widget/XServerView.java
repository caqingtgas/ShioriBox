package com.winlator.cmod.widget;

import android.annotation.SuppressLint;
import android.content.Context;
import android.opengl.EGL14;
import android.opengl.GLSurfaceView;
import android.view.ViewGroup;
import android.view.SurfaceHolder;
import android.widget.FrameLayout;

import com.winlator.cmod.renderer.GLRenderer;
import com.winlator.cmod.xserver.XServer;

import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLContext;
import javax.microedition.khronos.egl.EGLDisplay;

@SuppressLint("ViewConstructor")
public class XServerView extends GLSurfaceView {
    private static final int GLES_VERSION = 3;
    private final GLRenderer renderer;

    public XServerView(Context context, XServer xServer) {
        super(context);
        setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setEGLContextClientVersion(GLES_VERSION);
        setEGLConfigChooser(8, 8, 8, 8, 0, 0);
        setPreserveEGLContextOnPause(true);
        renderer = new GLRenderer(this, xServer);
        // A pause can keep its context. Only actual teardown invalidates pending GL reads.
        setEGLContextFactory(new EGLContextFactory() {
            @Override public EGLContext createContext(EGL10 egl, EGLDisplay display, EGLConfig config) {
                return egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, GLES_VERSION, EGL10.EGL_NONE});
            }

            @Override public void destroyContext(EGL10 egl, EGLDisplay display, EGLContext context) {
                if (!egl.eglDestroyContext(display, context)) {
                    throw new IllegalStateException("eglDestroyContext failed: " + egl.eglGetError());
                }
                renderer.onGlContextDestroyed();
            }
        });
        setRenderer(renderer);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    @Override
    protected void onDetachedFromWindow() {
        renderer.onSurfaceDetached();
        super.onDetachedFromWindow();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        // A Surface can disappear independently of the host Activity (e.g. view removal).
        if (renderer != null) renderer.onSurfaceDetached();
        super.surfaceDestroyed(holder);
    }

    @Override
    public void onResume() {
        renderer.onResumeRequested();
        super.onResume();
    }

    @Override
    public void onPause() {
        renderer.onSurfaceDetached();
        super.onPause();
    }

    public GLRenderer getRenderer() {
        return renderer;
    }
}
