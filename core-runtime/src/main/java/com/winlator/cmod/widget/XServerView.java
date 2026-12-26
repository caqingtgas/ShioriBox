package com.winlator.cmod.widget;

import android.annotation.SuppressLint;
import android.content.Context;
import android.opengl.GLSurfaceView;
import android.view.ViewGroup;
import android.view.SurfaceHolder;
import android.widget.FrameLayout;

import com.winlator.cmod.renderer.GLRenderer;
import com.winlator.cmod.xserver.XServer;

@SuppressLint("ViewConstructor")
public class XServerView extends GLSurfaceView {
    private final GLRenderer renderer;

    public XServerView(Context context, XServer xServer) {
        super(context);
        setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setEGLContextClientVersion(3);
        setEGLConfigChooser(8, 8, 8, 8, 0, 0);
        setPreserveEGLContextOnPause(true);
        renderer = new GLRenderer(this, xServer);
        setRenderer(renderer);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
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
