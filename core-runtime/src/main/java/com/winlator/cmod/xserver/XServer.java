package com.winlator.cmod.xserver;

import android.util.SparseArray;

import com.winlator.cmod.core.CursorLocker;
import com.winlator.cmod.renderer.GLRenderer;
import com.winlator.cmod.renderer.Texture;
import com.winlator.cmod.winhandler.WinHandler;
import com.winlator.cmod.xserver.extensions.BigReqExtension;
import com.winlator.cmod.xserver.extensions.DRI3Extension;
import com.winlator.cmod.xserver.extensions.Extension;
import com.winlator.cmod.xserver.extensions.MITSHMExtension;
import com.winlator.cmod.xserver.extensions.PresentExtension;
import com.winlator.cmod.xserver.extensions.SyncExtension;

import java.nio.charset.Charset;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

public class XServer {
    public enum Lockable {WINDOW_MANAGER, PIXMAP_MANAGER, DRAWABLE_MANAGER, GRAPHIC_CONTEXT_MANAGER, INPUT_DEVICE, CURSOR_MANAGER, SHMSEGMENT_MANAGER}
    public static final short VERSION = 11;
    public static final String VENDOR_NAME = "Elbrus Technologies, LLC";
    public static final Charset LATIN1_CHARSET = Charset.forName("latin1");
    public final SparseArray<Extension> extensions = new SparseArray<>();
    public final ScreenInfo screenInfo;
    public final PixmapManager pixmapManager;
    public final ResourceIDs resourceIDs = new ResourceIDs(128);
    public final GraphicsContextManager graphicsContextManager = new GraphicsContextManager();
    public final SelectionManager selectionManager;
    public final DrawableManager drawableManager;
    public final WindowManager windowManager;
    public final CursorManager cursorManager;
    public final Keyboard keyboard = Keyboard.createKeyboard(this);
    public final Pointer pointer = new Pointer(this);
    public final InputDeviceManager inputDeviceManager;
    public final GrabManager grabManager;
    public final CursorLocker cursorLocker;
    private SHMSegmentManager shmSegmentManager;
    private GLRenderer renderer;
    private WinHandler winHandler;
    private final EnumMap<Lockable, ReentrantLock> locks = new EnumMap<>(Lockable.class);
    private static final int MAX_WINDOW_TREE_DUMP_NODES = 128;
    private static final int MAX_WINDOW_TREE_DUMP_DEPTH = 64;
    private boolean relativeMouseMovement = false;
    private boolean simulateTouchScreen = false;
    private volatile boolean isGrabbed = false;
    private XClient grabbingClient = null;

    public XServer(ScreenInfo screenInfo) {
        this.screenInfo = screenInfo;
        cursorLocker = new CursorLocker(this);
        for (Lockable lockable : Lockable.values()) locks.put(lockable, new ReentrantLock());

        pixmapManager = new PixmapManager();
        drawableManager = new DrawableManager(this);
        cursorManager = new CursorManager(drawableManager);
        windowManager = new WindowManager(screenInfo, drawableManager);
        selectionManager = new SelectionManager(windowManager);
        inputDeviceManager = new InputDeviceManager(this);
        grabManager = new GrabManager(this);

        DesktopHelper.attachTo(this);
        setupExtensions();
    }

    public boolean isRelativeMouseMovement() {
        return relativeMouseMovement;
    }

    public void setRelativeMouseMovement(boolean relativeMouseMovement) {
        cursorLocker.setEnabled(!relativeMouseMovement);
        this.relativeMouseMovement = relativeMouseMovement;
    }

    public boolean isSimulateTouchScreen() { return simulateTouchScreen; }

    public void setSimulateTouchScreen(boolean simulateTouchScreen) {
        this.simulateTouchScreen = simulateTouchScreen;
    }

    public GLRenderer getRenderer() {
        return renderer;
    }

    public void setRenderer(GLRenderer renderer) {
        this.renderer = renderer;
    }

    public WinHandler getWinHandler() {
        return winHandler;
    }

    public void setWinHandler(WinHandler winHandler) {
        this.winHandler = winHandler;
    }

    public SHMSegmentManager getSHMSegmentManager() {
        return shmSegmentManager;
    }

    public void setSHMSegmentManager(SHMSegmentManager shmSegmentManager) {
        this.shmSegmentManager = shmSegmentManager;
    }

    private class SingleXLock implements XLock {
        private final ReentrantLock lock;

        private SingleXLock(Lockable lockable) {
            this.lock = locks.get(lockable);
            lock.lock();
        }

        @Override
        public void close() {
            lock.unlock();
        }
    }

    private class MultiXLock implements XLock {
        private final Lockable[] lockables;

        private MultiXLock(Lockable[] lockables) {
            this.lockables = lockables;
            for (Lockable lockable : lockables) locks.get(lockable).lock();
        }

        @Override
        public void close() {
            for (int i = lockables.length - 1; i >= 0; i--) {
                locks.get(lockables[i]).unlock();
            }
        }
    }

    public XLock lock(Lockable lockable) {
        return new SingleXLock(lockable);
    }

    public XLock lock(Lockable... lockables) {
        return new MultiXLock(lockables);
    }

    public XLock lockAll() {
        return new MultiXLock(Lockable.values());
    }

    /**
     * Attempts to acquire all requested locks within {@code timeoutMs}. Returns {@code null} and
     * releases any partially acquired locks if the deadline expires or the thread is interrupted.
     */
    public XLock tryLock(long timeoutMs, Lockable... lockables) {
        if (lockables == null || lockables.length == 0) {
            return () -> {};
        }
        final long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        final ReentrantLock[] acquired = new ReentrantLock[lockables.length];
        int count = 0;
        try {
            for (Lockable lockable : lockables) {
                ReentrantLock l = locks.get(lockable);
                if (l == null) continue;
                long remainingNs = deadlineNs - System.nanoTime();
                boolean ok = remainingNs > 0L ? l.tryLock(remainingNs, TimeUnit.NANOSECONDS) : l.tryLock();
                if (!ok) {
                    for (int i = count - 1; i >= 0; i--) acquired[i].unlock();
                    return null;
                }
                acquired[count++] = l;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            for (int i = count - 1; i >= 0; i--) acquired[i].unlock();
            return null;
        }
        final int acquiredCount = count;
        return () -> {
            for (int i = acquiredCount - 1; i >= 0; i--) {
                acquired[i].unlock();
            }
        };
    }

    public Extension getExtensionByName(String name) {
        for (int i = 0; i < extensions.size(); i++) {
            Extension extension = extensions.valueAt(i);
            if (extension.getName().equals(name)) return extension;
        }
        return null;
    }

    public void injectPointerMove(int x, int y) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setPosition(x, y);
        }
    }

    public void injectPointerMoveDelta(int dx, int dy) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setPosition(pointer.getX() + dx, pointer.getY() + dy);
        }
    }

    public void injectPointerButtonPress(Pointer.Button buttonCode) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setButton(buttonCode, true);
        }
    }

    public void injectPointerButtonRelease(Pointer.Button buttonCode) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setButton(buttonCode, false);
        }
    }

    public void injectKeyPress(XKeycode xKeycode) {
        injectKeyPress(xKeycode, 0);
    }

    public void injectKeyPress(XKeycode xKeycode, int keysym) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            keyboard.setKeyPress(xKeycode.id, keysym);
        }
    }

    public void injectKeyRelease(XKeycode xKeycode) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            keyboard.setKeyRelease(xKeycode.id);
        }
    }

    private void setupExtensions() {
        extensions.put(BigReqExtension.MAJOR_OPCODE, new BigReqExtension());
        extensions.put(MITSHMExtension.MAJOR_OPCODE, new MITSHMExtension());
        extensions.put(DRI3Extension.MAJOR_OPCODE, new DRI3Extension());
        extensions.put(PresentExtension.MAJOR_OPCODE, new PresentExtension());
        extensions.put(SyncExtension.MAJOR_OPCODE, new SyncExtension());
    }

    public <T extends Extension> T getExtension(int opcode) {
        return (T)extensions.get(opcode);
    }

    public synchronized void setGrabbed(boolean grabbed, XClient client) {
        this.isGrabbed = grabbed;
        this.grabbingClient = client;
    }

    public synchronized boolean isGrabbedBy(XClient client) {
        return isGrabbed && grabbingClient == client;
    }

    public String dumpWindowTreeAndFocus() {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER)) {
            return formatWindowTreeAndFocusLocked();
        }
    }

    public String dumpWindowTreeAndFocusBounded(long timeoutMs) {
        long clampedMs = Math.max(10L, timeoutMs);
        try (XLock lock = tryLock(clampedMs, Lockable.WINDOW_MANAGER)) {
            if (lock == null) {
                return "# x11_window_tree_timeout (" + clampedMs + "ms)";
            }
            return formatWindowTreeAndFocusLocked();
        }
    }

    private String formatWindowTreeAndFocusLocked() {
            StringBuilder sb = new StringBuilder(512);
            String screenStr = screenInfo != null ? (screenInfo.width + "x" + screenInfo.height) : "null";
            int focusWinId = windowManager != null ? windowManager.getFocusWindowId() : 0;
            WindowManager.FocusRevertTo revertTo = windowManager != null ? windowManager.getFocusRevertTo() : null;
            boolean serverGrab = this.isGrabbed;
            Window ptrGrabWin = grabManager != null ? grabManager.getWindow() : null;
            int ptrGrabWinId = ptrGrabWin != null ? ptrGrabWin.id : 0;
            String ptrStr = pointer != null ? ("(" + pointer.getX() + "," + pointer.getY() + ")") : "(?,?)";
            Window pointWin = inputDeviceManager != null ? inputDeviceManager.getPointWindow() : null;
            int pointWinId = pointWin != null ? pointWin.id : 0;

            sb.append("screen=").append(screenStr)
                .append(" focusWinId=").append(focusWinId)
                .append(" focusRevertTo=").append(revertTo != null ? revertTo.name() : "NONE")
                .append(" grabbed=").append(serverGrab || ptrGrabWin != null)
                .append(" serverGrab=").append(serverGrab)
                .append(" ptrGrabWinId=").append(ptrGrabWinId)
                .append(" pointer=").append(ptrStr)
                .append(" pointWindowId=").append(pointWinId);

            if (windowManager != null && windowManager.rootWindow != null) {
                int[] visited = new int[]{0};
                boolean[] truncated = new boolean[]{false};
                dumpWindowSubtree(windowManager.rootWindow, 0, visited, truncated, sb);
                if (truncated[0]) {
                    sb.append("\n... (truncated at ").append(MAX_WINDOW_TREE_DUMP_NODES).append(" windows)");
                }
            }
            return sb.toString();
    }

    private static void dumpWindowSubtree(Window window, int depth, int[] visited, boolean[] truncated, StringBuilder sb) {
        if (window == null || depth > MAX_WINDOW_TREE_DUMP_DEPTH) return;
        if (visited[0] >= MAX_WINDOW_TREE_DUMP_NODES) {
            truncated[0] = true;
            return;
        }
        visited[0]++;
        sb.append('\n');
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
        boolean mapped = window.attributes != null && window.attributes.isMapped();
        Window.MapState mapState = null;
        try {
            mapState = window.getMapState();
        } catch (Throwable ignored) {}
        boolean io = window.isInputOutput();
        int pid = 0;
        long hwnd = 0L;
        int transientFor = 0;
        String cls = "";
        String name = "";
        String netName = "";
        try { pid = window.getProcessId(); } catch (Throwable ignored) {}
        try { hwnd = window.getHandle(); } catch (Throwable ignored) {}
        try { transientFor = window.getTransientFor(); } catch (Throwable ignored) {}
        try { cls = sanitizeTreeField(window.getClassName()); } catch (Throwable ignored) {}
        try { name = sanitizeTreeField(window.getName()); } catch (Throwable ignored) {}
        try { netName = sanitizeTreeField(window.getNetWmName()); } catch (Throwable ignored) {}

        Drawable content = window.getContent();
        String drawableDesc;
        if (content != null) {
            Texture tex = content.getTexture();
            String texName = tex != null ? tex.getClass().getSimpleName() : "null";
            drawableDesc = "(" + content.width + "x" + content.height + "," + texName + ")";
        } else {
            drawableDesc = "null";
        }

        sb.append("win id=").append(window.id)
            .append(" mapped=").append(mapped)
            .append(" mapState=").append(mapState != null ? mapState.name() : "UNKNOWN")
            .append(" io=").append(io)
            .append(" geom=(").append(window.getX()).append(',').append(window.getY())
            .append(',').append(window.getWidth()).append('x').append(window.getHeight()).append(')')
            .append(" pid=").append(pid)
            .append(" hwnd=0x").append(Long.toHexString(hwnd))
            .append(" transientFor=").append(transientFor)
            .append(" class=\"").append(cls).append('"')
            .append(" name=\"").append(name).append('"')
            .append(" netName=\"").append(netName).append('"')
            .append(" drawable=").append(drawableDesc);

        List<Window> children = window.getChildren();
        if (children != null) {
            for (Window child : children) {
                if (visited[0] >= MAX_WINDOW_TREE_DUMP_NODES) {
                    truncated[0] = true;
                    break;
                }
                dumpWindowSubtree(child, depth + 1, visited, truncated, sb);
            }
        }
    }

    private static String sanitizeTreeField(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int limit = Math.min(raw.length(), 120);
        StringBuilder out = new StringBuilder(limit);
        for (int i = 0; i < limit; i++) {
            char c = raw.charAt(i);
            if (c == '\0') {
                out.append('|');
            } else if (c == '\r' || c == '\n' || c == '\t') {
                out.append(' ');
            } else if (c == '"') {
                out.append('\'');
            } else if (c >= 0x20) {
                out.append(c);
            }
        }
        if (raw.length() > limit) {
            out.append("...");
        }
        return out.toString();
    }
}
