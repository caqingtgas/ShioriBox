package com.winlator.cmod.winhandler;

public class WinHandler {
    public void bringToFront(String className, long handle) {
        // Optional Wine window-focus hook; safely no-op when no UDP WinHandler daemon is active.
    }

    public void mouseEvent(int flags, int dx, int dy, int wheelDelta) {
        // Optional relative-mouse UDP hook; direct X11 pointer injection handles VN touch & mouse.
    }
}
