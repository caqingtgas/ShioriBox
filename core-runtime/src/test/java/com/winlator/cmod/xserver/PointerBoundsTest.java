package com.winlator.cmod.xserver;

import com.winlator.cmod.xserver.events.Event;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class PointerBoundsTest {
    private WindowFocusProtocolTest.Fixture fixture;
    private XServer server;

    @Before public void setup() throws Exception {
        fixture = new WindowFocusProtocolTest.Fixture();
        server = fixture.server; // 800 × 600
    }

    @After public void close() {
        server.shutdownInputDispatcher();
    }

    private void assertPosition(int x, int y) throws Exception {
        assertTrue(server.awaitInputIdleForTest(2000));
        assertEquals(x, server.pointer.getX());
        assertEquals(y, server.pointer.getY());
    }

    @Test public void absoluteAndRelativeMovesClampBeforeShortConversion() throws Exception {
        server.injectPointerMove(Integer.MIN_VALUE, Integer.MAX_VALUE);
        assertPosition(0, 599);
        server.injectPointerMove(Integer.MAX_VALUE, Integer.MIN_VALUE);
        assertPosition(799, 0);
        server.injectPointerMoveDelta(Integer.MAX_VALUE, -300);
        assertPosition(799, 0);
        server.injectPointerMoveDelta(-1, 1);
        assertPosition(798, 1);
        server.injectPointerMoveDelta(Integer.MIN_VALUE, Integer.MAX_VALUE);
        assertPosition(0, 599);
        server.injectPointerMoveDelta(1, -1);
        assertPosition(1, 598);
    }

    @Test public void queuedTrackpadReversalHitsEachEdgeAndReturnsByOnePixel() throws Exception {
        List<String> events = new ArrayList<>();
        server.pointer.addOnPointerMotionListener(new Pointer.OnPointerMotionListener() {
            @Override public void onPointerMove(short x, short y) { events.add(x + "," + y); }
            @Override public void onPointerButtonPress(Pointer.Button button) { events.add("down"); }
            @Override public void onPointerButtonRelease(Pointer.Button button) { events.add("up"); }
        });
        try (XLock ignored = server.lock(XServer.Lockable.WINDOW_MANAGER)) {
            server.injectPointerMove(220, 250);
            server.injectPointerMoveDeltaClamped(2, 3, 100, 50, 739, 529);
            server.injectPointerMoveDeltaClamped(-700, -700, 100, 50, 739, 529);
            server.injectPointerMoveDeltaClamped(1, 1, 100, 50, 739, 529);
            server.injectPointerMoveDeltaClamped(900, 900, 120, 60, 739, 529);
            server.injectPointerMoveDeltaClamped(-1, -1, 120, 60, 739, 529);
        }
        assertPosition(738, 528);
        assertEquals(Arrays.asList("220,250", "222,253", "100,50", "101,51", "739,529", "738,528"), events);
    }

    @Test public void cropIsIntersectedWithTheScreenAndCoalescingCannotOverflow() throws Exception {
        try (XLock ignored = server.lock(XServer.Lockable.WINDOW_MANAGER)) {
            server.injectPointerMove(10, 10);
            for (int i = 0; i < 3; i++) {
                server.injectPointerMoveDeltaClamped(Integer.MAX_VALUE, Integer.MIN_VALUE, -5, -7, 1200, 1200);
            }
        }
        assertPosition(799, 0);
        server.injectPointerMoveDeltaClamped(-1, 1, 5, 8, 630, 450);
        assertPosition(629, 9);
    }

    @Test public void fittingAWindowOnlySendsMotionNotifyWhenTheCursorNeedsMoving() throws Exception {
        fixture.wireInput(Event.POINTER_MOTION | Event.BUTTON_PRESS | Event.BUTTON_RELEASE);
        server.injectPointerMoveDeltaClamped(0, 0, 80, 40, 719, 519);
        assertPosition(80, 40);
        server.injectPointerMoveDeltaClamped(0, 0, 80, 40, 719, 519);
        assertPosition(80, 40);
        server.injectPointerMoveDeltaClamped(900, 900, 80, 40, 719, 519);
        assertPosition(719, 519);
        assertEquals(2, fixture.output.frames.size());
        for (byte[] frame : fixture.output.frames) {
            ByteBuffer event = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(6, event.get(0)); // MotionNotify
            assertEquals(0, event.getShort(28)); // No button mask
        }
    }
}
