package com.winlator.cmod.xserver;

import androidx.collection.ArrayMap;

import com.winlator.cmod.xserver.events.ClientMessage;

import java.util.List;
import java.util.Map;

public abstract class DesktopHelper {
    public static void attachTo(final XServer xServer) {
        setupXResources(xServer);
        xServer.windowManager.attachFocusPointer(xServer.pointer);

        xServer.pointer.addOnPointerMotionListener(new Pointer.OnPointerMotionListener() {
            @Override
            public void onPointerButtonPress(Pointer.Button button) {
                updateFocusedWindow(xServer);
            }
        });

        xServer.windowManager.addOnWindowModificationListener(new WindowManager.OnWindowModificationListener() {
            @Override
            public void onMapWindow(Window window) {
                setFocusedWindow(xServer, findFocusableWindow(xServer.windowManager, window));
            }

            @Override
            public void onUnmapWindow(Window window, boolean focusReverted) {
                WindowManager manager = xServer.windowManager;
                Window focused = manager.getFocusedWindow();
                if (!focusReverted || (focused != null && focused != manager.rootWindow)) return;

                Window ownerCandidate = resolveOwnerWindow(manager, window);
                if (ownerCandidate != null) {
                    setFocusedWindow(xServer, ownerCandidate);
                    return;
                }

                List<Window> windows = manager.rootWindow.getChildren();
                for (int i = windows.size() - 1; i >= 0; i--) {
                    Window candidate = findFocusableWindow(manager, windows.get(i));
                    if (candidate != null) {
                        setFocusedWindow(xServer, candidate);
                        return;
                    }
                }
            }
        });
    }

    private static void updateFocusedWindow(XServer xServer) {
        try (XLock lock = xServer.lock(XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.INPUT_DEVICE)) {
            WindowManager manager = xServer.windowManager;
            Window child = manager.findPointWindow(xServer.pointer.getClampedX(), xServer.pointer.getClampedY());
            setFocusedWindow(xServer, findFocusableWindow(manager, child));
        }
    }

    private static Window resolveOwnerWindow(WindowManager manager, Window window) {
        int transientFor = window.getTransientFor();
        if (transientFor != 0 && transientFor != window.id) {
            Window candidate = findFocusableWindow(manager, manager.getWindow(transientFor));
            if (candidate != null && candidate != window) return candidate;
        }
        int windowGroup = window.getWMHintsValue(Window.WMHints.WINDOW_GROUP);
        if (windowGroup != 0 && windowGroup != window.id) {
            Window candidate = findFocusableWindow(manager, manager.getWindow(windowGroup));
            if (candidate != null && candidate != window) return candidate;
        }
        return null;
    }

    private static Window findFocusableWindow(WindowManager manager, Window window) {
        for (; window != null && window != manager.rootWindow; window = window.getParent()) {
            if (window.getMapState() != Window.MapState.VIEWABLE || !window.isInputOutput() ||
                window.attributes.isOverrideRedirect() || window.getWidth() <= 1 || window.getHeight() <= 1) {
                continue;
            }
            if (window.isApplicationWindow() || window.getParent() == manager.rootWindow) {
                return window;
            }
        }
        return null;
    }

    private static void setFocusedWindow(XServer xServer, Window window) {
        WindowManager manager = xServer.windowManager;
        if (window == null || window == manager.getFocusedWindow()) return;

        int protocolsAtom = Atom.getId("WM_PROTOCOLS");
        int takeFocusAtom = Atom.getId("WM_TAKE_FOCUS");
        boolean takeFocus = window.originClient != null && window.hasWmProtocol(protocolsAtom, takeFocusAtom);
        WindowManager.FocusRevertTo revertTo = window.getParent() == manager.rootWindow
            ? WindowManager.FocusRevertTo.POINTER_ROOT : WindowManager.FocusRevertTo.PARENT;
        long now = XServerClock.nowMillis();
        manager.setFocus(window, revertTo, takeFocus, now);
        if (takeFocus) {
            int timestamp = XServerClock.toX11Timestamp(now);
            window.originClient.sendEvent(new ClientMessage(window.id, protocolsAtom, new int[]{takeFocusAtom, timestamp, 0, 0, 0}));
        }
        if (xServer.getWinHandler() != null) {
            xServer.getWinHandler().bringToFront(window.getClassName(), window.getHandle());
        }
    }

    private static void setupXResources(XServer xServer) {
        int atom = Atom.getId("RESOURCE_MANAGER");
        int type = Atom.getId("STRING");

        ArrayMap<String, String> values = new ArrayMap<>();
        values.put("size", "20");
        values.put("theme", "dmz");
        values.put("theme_core", "true");

        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            sb.append("Xcursor")
              .append('.')
              .append(entry.getKey())
              .append(':')
              .append('\t')
              .append(entry.getValue())
              .append('\n');
        }

        byte[] data = sb.toString().getBytes(XServer.LATIN1_CHARSET);
        xServer.windowManager.rootWindow.modifyProperty(atom, type, Property.Format.BYTE_ARRAY, Property.Mode.APPEND, data);
    }
}