package com.winlator.cmod.xserver;

import android.graphics.Bitmap;

import java.nio.ByteBuffer;

public class Pixmap extends XResource {
    public final Drawable drawable;

    public Pixmap(Drawable drawable) {
        super(drawable.id);
        this.drawable = drawable;
    }

    public Bitmap toBitmap(Pixmap maskPixmap) {
        if (!drawable.hasPixelStorage() || drawable.width <= 0 || drawable.height <= 0) {
            return null;
        }
        ByteBuffer colorData = drawable.getData() != null
            ? drawable.getData()
            : drawable.getImage((short) 0, (short) 0, drawable.width, drawable.height);
        ByteBuffer maskData = null;
        if (maskPixmap != null && maskPixmap.drawable != null && maskPixmap.drawable.hasPixelStorage()) {
            maskData = maskPixmap.drawable.getData() != null
                ? maskPixmap.drawable.getData()
                : maskPixmap.drawable.getImage((short) 0, (short) 0, maskPixmap.drawable.width, maskPixmap.drawable.height);
        }
        Bitmap bitmap = Bitmap.createBitmap(drawable.width, drawable.height, Bitmap.Config.ARGB_8888);
        toBitmap(colorData, maskData, bitmap);
        return bitmap;
    }

    private static native void toBitmap(ByteBuffer colorData, ByteBuffer maskData, Bitmap bitmap);
}
