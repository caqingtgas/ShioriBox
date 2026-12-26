package com.winlator.cmod.xserver;

import android.graphics.Bitmap;

import java.nio.ByteBuffer;
import java.util.ArrayList;

public class Pixmap extends XResource {
    public final Drawable drawable;

    public Pixmap(Drawable drawable) {
        super(drawable.id);
        this.drawable = drawable;
    }

    private int presents;
    private final ArrayList<Runnable> idleEvents = new ArrayList<>();

    public synchronized void beginPresent() {
        presents++;
    }

    /** Multiple windows may display the same pixmap. No serial can return it prematurely. */
    public void finishPresent(Runnable idle) {
        Runnable[] ready;
        synchronized (this) {
            if (presents <= 0) throw new IllegalStateException("Unbalanced Present");
            idleEvents.add(idle);
            if (--presents != 0) return;
            ready = idleEvents.toArray(new Runnable[0]);
            idleEvents.clear();
        }
        for (Runnable event : ready) event.run();
    }

    public Bitmap toBitmap(Pixmap maskPixmap) {
        if (!drawable.hasPixelStorage() || drawable.width <= 0 || drawable.height <= 0) {
            return null;
        }
        ByteBuffer colorData = drawable.getData() != null && drawable.getStride() == drawable.width
            ? drawable.getData()
            : drawable.getImage((short) 0, (short) 0, drawable.width, drawable.height);
        ByteBuffer maskData = null;
        if (maskPixmap != null && maskPixmap.drawable != null && maskPixmap.drawable.hasPixelStorage()) {
            maskData = maskPixmap.drawable.getData() != null && maskPixmap.drawable.getStride() == maskPixmap.drawable.width
                ? maskPixmap.drawable.getData()
                : maskPixmap.drawable.getImage((short) 0, (short) 0, maskPixmap.drawable.width, maskPixmap.drawable.height);
        }
        Bitmap bitmap = Bitmap.createBitmap(drawable.width, drawable.height, Bitmap.Config.ARGB_8888);
        toBitmap(colorData, maskData, bitmap);
        return bitmap;
    }

    private static native void toBitmap(ByteBuffer colorData, ByteBuffer maskData, Bitmap bitmap);
}
