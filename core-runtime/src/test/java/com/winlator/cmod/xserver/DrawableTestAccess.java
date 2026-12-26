package com.winlator.cmod.xserver;

/** Package bridge for tests that drive the real Present dispatcher without Android JNI. */
public final class DrawableTestAccess {
    public static Drawable drawable(int id, int width, int height) {
        return new Drawable(id, width, height, null, false);
    }

    public static Drawable window(int id, int width, int height) {
        return new Drawable(id, width, height, new Visual(1, true, 32, 24, 0xff0000, 0xff00, 255), false);
    }

    public static void installCopier(boolean enabled) {
        Drawable.setPixelCopierForTesting(enabled ? DrawablePresentUpgradeTest.JAVA_COPIER : null);
    }

    public static void dispose(Drawable drawable) {
        drawable.dispose(Runnable::run);
    }
}
