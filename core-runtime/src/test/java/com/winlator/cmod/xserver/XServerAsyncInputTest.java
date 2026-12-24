package com.winlator.cmod.xserver;

import com.winlator.cmod.xconnector.ClientSocket;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xserver.events.FocusEvent;
import com.winlator.cmod.xserver.events.FocusIn;

import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class XServerAsyncInputTest {

    @Test
    public void injectMethodsNeverBlockWhileWindowLockHeldAndPreserveCoalescingAndOrder() throws Exception {
        XServer server = createJvmXServer();
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger moveCount = new AtomicInteger();

        server.pointer.addOnPointerMotionListener(new Pointer.OnPointerMotionListener() {
            @Override
            public void onPointerMove(short x, short y) {
                moveCount.incrementAndGet();
                events.add("MOVE:" + x + "," + y);
            }

            @Override
            public void onPointerButtonPress(Pointer.Button button) {
                events.add("BTN_DOWN:" + button.name());
            }

            @Override
            public void onPointerButtonRelease(Pointer.Button button) {
                events.add("BTN_UP:" + button.name());
            }
        });
        server.keyboard.addOnKeyboardListener(new Keyboard.OnKeyboardListener() {
            @Override
            public void onKeyPress(byte keycode, int keysym) {
                events.add("KEY_DOWN:" + keycode + ":" + keysym);
            }

            @Override
            public void onKeyRelease(byte keycode) {
                events.add("KEY_UP:" + keycode);
            }
        });

        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        Thread blocker = new Thread(() -> {
            try (XLock ignored = server.lock(XServer.Lockable.WINDOW_MANAGER)) {
                lockHeld.countDown();
                releaseLock.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "test-wm-lock-blocker");
        blocker.start();

        try {
            assertTrue(lockHeld.await(2, TimeUnit.SECONDS));

            long t0 = System.nanoTime();
            for (int i = 1; i <= 200; i++) {
                server.injectPointerMove(i, i);
            }
            server.injectPointerButtonPress(Pointer.Button.BUTTON_LEFT);
            for (int i = 0; i < 10; i++) {
                server.injectPointerMoveDelta(2, -1);
            }
            server.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT);
            server.injectKeyPress(XKeycode.KEY_SPACE, 32);
            server.injectKeyRelease(XKeycode.KEY_SPACE);
            long enqueueMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertTrue("Async input enqueue must not block caller while WM lock is held, took " + enqueueMs + "ms",
                enqueueMs < 300L);

            releaseLock.countDown();
            blocker.join(2000L);
            assertTrue("Input dispatcher should drain promptly", server.awaitInputIdleForTest(2000L));

            // Coalescing collapses consecutive moves and deltas dramatically.
            assertTrue("Expected coalesced moves << 200, observed " + moveCount.get(), moveCount.get() <= 5);
            assertEquals(220, server.pointer.getX());
            assertEquals(190, server.pointer.getY());

            int move200Idx = events.indexOf("MOVE:200,200");
            int btnDownIdx = events.indexOf("BTN_DOWN:BUTTON_LEFT");
            int moveDeltaIdx = events.indexOf("MOVE:220,190");
            int btnUpIdx = events.indexOf("BTN_UP:BUTTON_LEFT");
            int keyDownIdx = events.indexOf("KEY_DOWN:" + XKeycode.KEY_SPACE.id + ":32");
            int keyUpIdx = events.indexOf("KEY_UP:" + XKeycode.KEY_SPACE.id);

            assertTrue("Missing coalesced move (200,200): " + events, move200Idx >= 0);
            assertTrue("Expected MOVE:200,200 before BTN_DOWN: " + events, move200Idx < btnDownIdx);
            assertTrue("Expected delta MOVE:220,190 between BTN_DOWN and BTN_UP: " + events,
                btnDownIdx < moveDeltaIdx && moveDeltaIdx < btnUpIdx);
            assertTrue("Expected KEY_DOWN before KEY_UP after BTN_UP: " + events,
                btnUpIdx < keyDownIdx && keyDownIdx < keyUpIdx);
        } finally {
            releaseLock.countDown();
            blocker.join(2000L);
            server.shutdownInputDispatcher();
        }
    }

    @Test
    public void queueOverflowEvictsOldestMoveFirstAndNeverBlocks() throws Exception {
        XServer server = createJvmXServer();
        AtomicInteger buttonPresses = new AtomicInteger();
        AtomicInteger buttonReleases = new AtomicInteger();
        server.pointer.addOnPointerMotionListener(new Pointer.OnPointerMotionListener() {
            @Override
            public void onPointerButtonPress(Pointer.Button button) {
                buttonPresses.incrementAndGet();
            }

            @Override
            public void onPointerButtonRelease(Pointer.Button button) {
                buttonReleases.incrementAndGet();
            }
        });

        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        Thread blocker = new Thread(() -> {
            try (XLock ignored = server.lock(XServer.Lockable.WINDOW_MANAGER)) {
                lockHeld.countDown();
                releaseLock.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "test-wm-overflow-blocker");
        blocker.start();

        try {
            assertTrue(lockHeld.await(2, TimeUnit.SECONDS));

            long t0 = System.nanoTime();
            // Fill queue with 128 balanced press+release pairs (256 discrete edges), then flood with moves.
            for (int i = 0; i < 128; i++) {
                server.injectPointerButtonPress(Pointer.Button.BUTTON_RIGHT);
                server.injectPointerButtonRelease(Pointer.Button.BUTTON_RIGHT);
            }
            for (int i = 0; i < 100; i++) {
                server.injectPointerMove(i, i);
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue("Overflow enqueue must never block caller, took " + elapsedMs + "ms", elapsedMs < 400L);

            releaseLock.countDown();
            blocker.join(2000L);
            assertTrue(server.awaitInputIdleForTest(2000L));
            assertEquals("Incoming moves must not evict queued button press/release edges (no stuck button)",
                buttonPresses.get(), buttonReleases.get());
            assertTrue("Balanced button presses must be preserved", buttonPresses.get() >= 120);
        } finally {
            releaseLock.countDown();
            blocker.join(2000L);
            server.shutdownInputDispatcher();
        }
    }

    @Test
    public void listenerExceptionDoesNotKillDispatcherAndShutdownStopsProcessing() throws Exception {
        XServer server = createJvmXServer();
        server.pointer.addOnPointerMotionListener(new Pointer.OnPointerMotionListener() {
            @Override
            public void onPointerMove(short x, short y) {
                if (x == 13) throw new RuntimeException("simulated listener failure");
            }
        });

        try {
            server.injectPointerMove(13, 13);
            assertTrue(server.awaitInputIdleForTest(2000L));

            server.injectPointerMove(77, 88);
            assertTrue(server.awaitInputIdleForTest(2000L));
            assertEquals(77, server.pointer.getX());
            assertEquals(88, server.pointer.getY());
        } finally {
            server.shutdownInputDispatcher();
        }

        // Subsequent events after shutdown must be safely ignored.
        server.injectPointerMove(333, 444);
        assertTrue(server.awaitInputIdleForTest(500L));
        assertEquals(77, server.pointer.getX());
        assertEquals(88, server.pointer.getY());
    }

    @Test
    public void xClientSendEventTriggersDisconnectAndResetsOutputBufferOnWriteFailure() throws Exception {
        XServer server = createJvmXServer();
        FailingClientSocket socket = new FailingClientSocket(19);
        XOutputStream outputStream = new XOutputStream(socket, 64);
        AtomicInteger disconnectCount = new AtomicInteger();

        XClient client = new XClient(server, new XInputStream(8), outputStream, null) {
            @Override
            protected void disconnectConnectionClient() {
                disconnectCount.incrementAndGet();
            }
        };

        Window win = new Window(0x100001, null, 0, 0, 100, 100, client);
        client.sendEvent(new FocusIn(FocusEvent.Detail.ANCESTOR, win, FocusEvent.Mode.NORMAL));

        assertEquals(1, disconnectCount.get());
        assertTrue(socket.isWriteFailed());
        assertEquals(0, outputStream.buffer.position());
        assertEquals(outputStream.buffer.capacity(), outputStream.buffer.limit());

        // Second sendEvent fast-fails via writeFailed without throwing.
        client.sendEvent(new FocusIn(FocusEvent.Detail.ANCESTOR, win, FocusEvent.Mode.NORMAL));
        assertEquals(2, disconnectCount.get());
        assertEquals(1, socket.writeNativeCalls.get());
        assertFalse(server.windowManager == null);
    }

    private static final class FailingClientSocket extends ClientSocket {
        final AtomicInteger writeNativeCalls = new AtomicInteger();

        FailingClientSocket(int fd) {
            super(fd, false);
        }

        @Override
        protected int writeNative(int fd, ByteBuffer data, int length) {
            writeNativeCalls.incrementAndGet();
            return -1;
        }
    }

    private static XServer createJvmXServer() throws Exception {
        Class<?> allocator = Class.forName("sun.misc.Unsafe");
        Field field = allocator.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        java.lang.reflect.Method allocate = allocator.getMethod("allocateInstance", Class.class);
        XServer server = (XServer)allocate.invoke(unsafe, XServer.class);

        ScreenInfo screen = new ScreenInfo(1280, 720);
        PixmapManager pixmaps = new PixmapManager();
        setField(XServer.class, server, "screenInfo", screen);
        setField(XServer.class, server, "pixmapManager", pixmaps);

        DrawableManager drawables = new DrawableManager(server) {
            @Override
            public Drawable createDrawable(int id, short width, short height, Visual visual) {
                return null;
            }
        };
        WindowManager wm = new WindowManager(screen, drawables);
        EnumMap<XServer.Lockable, ReentrantLock> locks = new EnumMap<>(XServer.Lockable.class);
        for (XServer.Lockable lockable : XServer.Lockable.values()) {
            locks.put(lockable, new ReentrantLock());
        }

        // Allocate Keyboard without invoking Android KeyEvent.getMaxKeyCode() stub (returns 0 on JVM).
        Keyboard keyboard = (Keyboard)allocate.invoke(unsafe, Keyboard.class);
        setField(Keyboard.class, keyboard, "xServer", server);
        setField(Keyboard.class, keyboard, "modifiersMask", new Bitmask());
        setField(Keyboard.class, keyboard, "pressedKeys", new androidx.collection.ArraySet<Byte>());
        setField(Keyboard.class, keyboard, "onKeyboardListeners", new ArrayList<Keyboard.OnKeyboardListener>());
        setField(Keyboard.class, keyboard, "keysyms", new int[Keyboard.KEYS_COUNT]);

        setField(XServer.class, server, "drawableManager", drawables);
        setField(XServer.class, server, "windowManager", wm);
        setField(XServer.class, server, "pointer", new Pointer(server));
        setField(XServer.class, server, "keyboard", keyboard);
        setField(XServer.class, server, "resourceIDs", new ResourceIDs(128));
        setField(XServer.class, server, "cursorManager", new CursorManager(drawables));
        setField(XServer.class, server, "graphicsContextManager", new GraphicsContextManager());
        setField(XServer.class, server, "locks", locks);
        return server;
    }

    private static void setField(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
