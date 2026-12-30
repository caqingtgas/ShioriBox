package com.winlator.cmod.xserver;

import android.util.Log;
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
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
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
    private volatile GLRenderer renderer;
    private WinHandler winHandler;
    private final EnumMap<Lockable, ReentrantLock> locks = new EnumMap<>(Lockable.class);
    private static final int MAX_WINDOW_TREE_DUMP_NODES = 128;
    private static final int MAX_WINDOW_TREE_DUMP_DEPTH = 64;
    private static final int MAX_PENDING_INPUT_EVENTS = 256;
    private boolean relativeMouseMovement = false;
    private boolean simulateTouchScreen = false;
    private volatile boolean isGrabbed = false;
    private XClient grabbingClient = null;
    private volatile Object inputQueueLock = new Object();
    private ArrayDeque<PendingInputEvent> pendingInputEvents = new ArrayDeque<>(32);
    private Thread inputDispatcherThread;
    private volatile boolean inputDispatcherShutdown = false;
    private boolean inputDispatching = false;
    private CountDownLatch previousPasteRead;
    private long previousPasteDeadlineMs;

    private static final class PendingInputEvent {
        static final int MOVE = 1;
        static final int MOVE_DELTA = 2;
        static final int BUTTON_PRESS = 3;
        static final int BUTTON_RELEASE = 4;
        static final int KEY_PRESS = 5;
        static final int KEY_RELEASE = 6;
        static final int PASTE = 7;

        final int type;
        int arg1;
        int arg2;
        int minX, minY, maxX, maxY; // Inclusive bounds for MOVE_DELTA, captured with the gesture.
        final Pointer.Button button;
        final XKeycode keycode;
        final String text;

        PendingInputEvent(int type, int arg1, int arg2, Pointer.Button button, XKeycode keycode, String text) {
            this.text = text;
            this.type = type;
            this.arg1 = arg1;
            this.arg2 = arg2;
            this.button = button;
            this.keycode = keycode;
        }
    }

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
        GLRenderer previous = this.renderer;
        this.renderer = renderer;
        if (previous != null && previous != renderer) {
            previous.onSurfaceDetached();
            windowManager.removeOnWindowModificationListener(previous);
            try (XLock ignored = lock(Lockable.INPUT_DEVICE)) {
                pointer.removeOnPointerMotionListener(previous);
            }
        }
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
        enqueueInputEvent(PendingInputEvent.MOVE, x, y, null, null);
    }

    public void injectPointerMoveDelta(int dx, int dy) {
        injectPointerMoveDeltaClamped(dx, dy, 0, 0, screenInfo.width - 1, screenInfo.height - 1);
    }

    /** Read the current pointer only on the input thread, after all preceding moves. */
    public void injectPointerMoveDeltaClamped(int dx, int dy, int minX, int minY, int maxX, int maxY) {
        PendingInputEvent move = new PendingInputEvent(PendingInputEvent.MOVE_DELTA, dx, dy, null, null, null);
        move.minX = clamp(minX, 0, screenInfo.width - 1);
        move.minY = clamp(minY, 0, screenInfo.height - 1);
        move.maxX = clamp(maxX, move.minX, screenInfo.width - 1);
        move.maxY = clamp(maxY, move.minY, screenInfo.height - 1);
        enqueueInputEvent(move);
    }

    private static int clamp(long value, int min, int max) {
        return (int)Math.max(min, Math.min(max, value));
    }

    public void injectPointerButtonPress(Pointer.Button buttonCode) {
        if (buttonCode == null) return;
        enqueueInputEvent(PendingInputEvent.BUTTON_PRESS, 0, 0, buttonCode, null);
    }

    public void injectPointerButtonRelease(Pointer.Button buttonCode) {
        if (buttonCode == null) return;
        enqueueInputEvent(PendingInputEvent.BUTTON_RELEASE, 0, 0, buttonCode, null);
    }

    public void injectKeyPress(XKeycode xKeycode) {
        injectKeyPress(xKeycode, 0);
    }

    public void injectKeyPress(XKeycode xKeycode, int keysym) {
        if (xKeycode == null) return;
        enqueueInputEvent(PendingInputEvent.KEY_PRESS, keysym, 0, null, xKeycode);
    }

    public void injectKeyRelease(XKeycode xKeycode) {
        if (xKeycode == null) return;
        enqueueInputEvent(PendingInputEvent.KEY_RELEASE, 0, 0, null, xKeycode);
    }

    /** Queue one immutable IME commit. True means queued, not that the game accepted Ctrl+V. */
    public boolean sendUnicodeText(String text) {
        if (text == null || text.isEmpty()) return false;
        return enqueueInputEvent(new PendingInputEvent(PendingInputEvent.PASTE, 0, 0, null, null, text));
    }

    public void shutdownInputDispatcher() {
        final Object qLock = getInputQueueLock();
        final Thread worker;
        synchronized (qLock) {
            inputDispatcherShutdown = true;
            pendingInputEvents.clear();
            worker = inputDispatcherThread;
            qLock.notifyAll();
        }
        if (worker != null && worker != Thread.currentThread()) {
            worker.interrupt();
            try {
                worker.join(150L);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Repeating controls skip a beat instead of queuing a burst behind a busy Wine client. */
    public boolean isInputIdle() {
        synchronized (getInputQueueLock()) {
            return !inputDispatcherShutdown && !inputDispatching && pendingInputEvents.isEmpty();
        }
    }

    public boolean awaitInputIdleForTest(long timeoutMs) throws InterruptedException {
        final Object qLock = getInputQueueLock();
        final long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        synchronized (qLock) {
            while (!pendingInputEvents.isEmpty() || inputDispatching) {
                if (inputDispatcherShutdown && !inputDispatching) {
                    return pendingInputEvents.isEmpty();
                }
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) return false;
                long waitMs = remainingNs / 1_000_000L;
                int waitNanos = (int)(remainingNs % 1_000_000L);
                qLock.wait(waitMs, waitNanos);
            }
            return true;
        }
    }

    private Object getInputQueueLock() {
        Object lock = inputQueueLock;
        if (lock != null) return lock;
        synchronized (this) {
            if (inputQueueLock == null) {
                pendingInputEvents = new ArrayDeque<>(32);
                inputQueueLock = new Object();
            }
            return inputQueueLock;
        }
    }

    private void enqueueInputEvent(int type, int arg1, int arg2, Pointer.Button button, XKeycode keycode) {
        enqueueInputEvent(new PendingInputEvent(type, arg1, arg2, button, keycode, null));
    }

    private boolean enqueueInputEvent(PendingInputEvent event) {
        final int type = event.type;
        final Object qLock = getInputQueueLock();
        synchronized (qLock) {
            if (inputDispatcherShutdown) return false;

            PendingInputEvent tail = pendingInputEvents.peekLast();
            if (type == PendingInputEvent.MOVE && tail != null && tail.type == PendingInputEvent.MOVE) {
                tail.arg1 = event.arg1;
                tail.arg2 = event.arg2;
                return true;
            }
            // Preserve the edge on reversal: clamping (-300, +1) as a single -299 loses the return pixel.
            if (type == PendingInputEvent.MOVE_DELTA && tail != null && tail.type == type
                    && tail.minX == event.minX && tail.minY == event.minY
                    && tail.maxX == event.maxX && tail.maxY == event.maxY
                    && (long)tail.arg1 * event.arg1 >= 0 && (long)tail.arg2 * event.arg2 >= 0) {
                tail.arg1 = clamp((long)tail.arg1 + event.arg1, Integer.MIN_VALUE, Integer.MAX_VALUE);
                tail.arg2 = clamp((long)tail.arg2 + event.arg2, Integer.MIN_VALUE, Integer.MAX_VALUE);
                return true;
            }

            if (pendingInputEvents.size() >= MAX_PENDING_INPUT_EVENTS) {
                boolean isMove = (type == PendingInputEvent.MOVE || type == PendingInputEvent.MOVE_DELTA);
                if (!evictOldestMoveLocked()) {
                    if (isMove || type == PendingInputEvent.PASTE) {
                        // Queue is filled solely with discrete button/key edges: drop incoming move
                        // rather than evicting a press/release edge and leaving stuck input state.
                        return false;
                    }
                    evictOldestNonReleaseOrHeadLocked();
                }
            }

            pendingInputEvents.addLast(event);
            ensureInputDispatcherStartedLocked(qLock);
            qLock.notifyAll();
            return true;
        }
    }

    private boolean evictOldestMoveLocked() {
        for (Iterator<PendingInputEvent> it = pendingInputEvents.iterator(); it.hasNext(); ) {
            PendingInputEvent candidate = it.next();
            if (candidate.type == PendingInputEvent.MOVE || candidate.type == PendingInputEvent.MOVE_DELTA) {
                it.remove();
                return true;
            }
        }
        return false;
    }

    private void evictOldestNonReleaseOrHeadLocked() {
        for (Iterator<PendingInputEvent> it = pendingInputEvents.iterator(); it.hasNext(); ) {
            PendingInputEvent candidate = it.next();
            if (candidate.type != PendingInputEvent.BUTTON_RELEASE && candidate.type != PendingInputEvent.KEY_RELEASE
                    && candidate.type != PendingInputEvent.PASTE) {
                it.remove();
                return;
            }
        }
        pendingInputEvents.pollFirst();
    }

    private void ensureInputDispatcherStartedLocked(Object qLock) {
        if (inputDispatcherThread != null || inputDispatcherShutdown) return;
        Thread worker = new Thread(() -> runInputDispatcherLoop(qLock), "shiori-x11-input");
        worker.setDaemon(true);
        inputDispatcherThread = worker;
        worker.start();
    }

    private void runInputDispatcherLoop(Object qLock) {
        while (true) {
            final PendingInputEvent event;
            final int arg1;
            final int arg2;
            synchronized (qLock) {
                while (!inputDispatcherShutdown && pendingInputEvents.isEmpty()) {
                    if (inputDispatching) {
                        inputDispatching = false;
                        qLock.notifyAll();
                    }
                    try {
                        qLock.wait();
                    }
                    catch (InterruptedException e) {
                        if (inputDispatcherShutdown) break;
                    }
                }
                if (inputDispatcherShutdown) {
                    inputDispatching = false;
                    qLock.notifyAll();
                    return;
                }
                event = pendingInputEvents.pollFirst();
                if (event == null) continue;
                arg1 = event.arg1;
                arg2 = event.arg2;
                inputDispatching = true;
            }

            try {
                dispatchInputEvent(event, arg1, arg2);
            }
            catch (InterruptedException interrupted) {
                // Shutdown interrupts any clipboard handoff without waiting for a Wine client.
            }
            catch (Throwable t) {
                Log.w("XServer", "Async input dispatch failed (type=" + event.type + "): " + t.getMessage());
            }
            finally {
                synchronized (qLock) {
                    inputDispatching = false;
                    if (pendingInputEvents.isEmpty() || inputDispatcherShutdown) {
                        qLock.notifyAll();
                    }
                }
            }
        }
    }

    private void dispatchPaste(String text) throws InterruptedException {
        // Do not replace an unconsumed selection on back-to-back IME commits. An application
        // without paste support must not stall ordinary key releases or leave Ctrl pressed.
        if (previousPasteRead != null) {
            previousPasteRead.await(previousPasteDeadlineMs - XServerClock.nowMillis(), TimeUnit.MILLISECONDS);
        }
        SelectionManager.Clipboard paste;
        try (XLock ignored = lock(Lockable.WINDOW_MANAGER)) {
            if (inputDispatcherShutdown) return;
            paste = selectionManager.publishClipboard(text);
        }
        // Let Wine refresh its delayed clipboard formats. On a cold clipboard, Ctrl+V itself
        // triggers the query. If no client polls, the cache deadline still bounds the wait.
        if (paste.targetsRead.await(paste.refreshDeadlineMs - XServerClock.nowMillis(), TimeUnit.MILLISECONDS)) {
            Thread.sleep(20L); // Allow the desktop process to finish importing the returned TARGETS.
        }
        try (XLock ignored = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            if (inputDispatcherShutdown || !selectionManager.ownsClipboard(paste)) return;
            keyboard.paste();
            previousPasteRead = paste.textRead;
            previousPasteDeadlineMs = XServerClock.nowMillis() + 1000L;
        }
    }

    private void dispatchInputEvent(PendingInputEvent event, int arg1, int arg2) throws InterruptedException {
        if (event.type == PendingInputEvent.PASTE) {
            dispatchPaste(event.text);
            return;
        }
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            if (inputDispatcherShutdown) return;
            switch (event.type) {
                case PendingInputEvent.MOVE:
                    pointer.setPosition(clamp(arg1, 0, screenInfo.width - 1), clamp(arg2, 0, screenInfo.height - 1));
                    break;
                case PendingInputEvent.MOVE_DELTA:
                    // A fitted window may have moved away from the old pointer between gestures.
                    int x = clamp(pointer.getX(), event.minX, event.maxX);
                    int y = clamp(pointer.getY(), event.minY, event.maxY);
                    // A zero delta confines an existing cursor after a crop change without a spurious hover.
                    if (arg1 != 0 || arg2 != 0 || x != pointer.getX() || y != pointer.getY()) {
                        pointer.setPosition(clamp((long)x + arg1, event.minX, event.maxX),
                                clamp((long)y + arg2, event.minY, event.maxY));
                    }
                    break;
                case PendingInputEvent.BUTTON_PRESS:
                    pointer.setButton(event.button, true);
                    break;
                case PendingInputEvent.BUTTON_RELEASE:
                    pointer.setButton(event.button, false);
                    break;
                case PendingInputEvent.KEY_PRESS:
                    keyboard.setKeyPress(event.keycode.id, arg1);
                    break;
                case PendingInputEvent.KEY_RELEASE:
                    keyboard.setKeyRelease(event.keycode.id);
                    break;
                default:
                    break;
            }
        }
    }

    private void setupExtensions() {
        extensions.put(BigReqExtension.MAJOR_OPCODE, new BigReqExtension());
        extensions.put(MITSHMExtension.MAJOR_OPCODE, new MITSHMExtension());
        extensions.put(DRI3Extension.MAJOR_OPCODE, new DRI3Extension());
        PresentExtension present = new PresentExtension();
        extensions.put(PresentExtension.MAJOR_OPCODE, present);
        windowManager.addOnResourceLifecycleListener(present);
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
            Texture tex = content.getDisplayTexture();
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
