package com.winlator.cmod.core;

import android.content.Context;

public abstract class AppUtils {
    public static String getNativeLibDir(Context context) {
        if (context == null) return "";
        return context.getApplicationInfo().nativeLibraryDir;
    }
}
