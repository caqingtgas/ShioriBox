package com.winlator.cmod.xserver;

import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;
import com.winlator.cmod.xserver.errors.BadMatch;
import com.winlator.cmod.xserver.errors.BadValue;
import com.winlator.cmod.xserver.errors.BadWindow;
import com.winlator.cmod.xserver.events.ClientMessage;
import com.winlator.cmod.xserver.events.Event;
import com.winlator.cmod.xserver.events.FocusEvent;
import com.winlator.cmod.xserver.events.FocusIn;
import com.winlator.cmod.xserver.events.FocusOut;
import com.winlator.cmod.xserver.requests.WindowRequests;

import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class WindowFocusProtocolTest {
    private static final ByteOrder WIRE_ORDER = ByteOrder.LITTLE_ENDIAN;
    private static final short SEQUENCE = (short)0xB123;
    private static final int IN = 9;
    private static final int OUT = 10;

    @Test public void setAndGetInputFocusDistinguishWindowNonePointerRootAndExplicitRoot() throws Exception {
        Fixture f = new Fixture();
        Window app = f.window(f.root());
        f.request(1, app.id, 0);
        assertSame(app, f.manager.getFocusedWindow());
        f.assertFocusReply(1, app.id);

        f.request(2, 0, 0);
        assertNull(f.manager.getFocusedWindow());
        f.assertFocusReply(2, 0);

        f.request(0, 1, 0);
        assertSame(f.root(), f.manager.getFocusedWindow());
        f.assertFocusReply(0, 1);

        f.request(1, f.root().id, 0);
        assertSame(f.root(), f.manager.getFocusedWindow());
        f.assertFocusReply(1, f.root().id);
    }

    @Test public void invalidFocusRequestsLeavePreviousFocusIntact() throws Exception {
        Fixture f = new Fixture();
        Window app = f.window(f.root());
        Window unmapped = f.window(f.root());
        Window unviewable = f.window(unmapped);
        unmapped.attributes.setMapped(false);
        f.request(0, app.id, 0);
        f.listen(app);

        assertEquals(3, assertThrows(BadValue.class, () -> f.request(3, app.id, 0)).getData());
        assertEquals(255, assertThrows(BadValue.class, () -> f.request(255, app.id, 0)).getData());
        assertEquals(0x0BADF00D,
            assertThrows(BadWindow.class, () -> f.request(1, 0x0BADF00D, 0)).getData());
        assertThrows(BadMatch.class, () -> f.request(2, unmapped.id, 0));
        assertThrows(BadMatch.class, () -> f.request(2, unviewable.id, 0));

        assertTrue(f.output.frames.isEmpty());
        assertSame(app, f.manager.getFocusedWindow());
        f.assertFocusReply(0, app.id);
    }

    @Test public void staleAndFutureFocusTimestampsDoNotChangeStateOrEmitEvents() throws Exception {
        Fixture f = new Fixture();
        Window old = f.window(f.root());
        Window target = f.window(f.root());
        f.listen(old, target);
        long now = XServerClock.nowMillis();
        f.request(1, old.id, 0);
        f.output.frames.clear();
        f.request(2, target.id, XServerClock.toX11Timestamp(now - 60_000));
        f.request(2, target.id, XServerClock.toX11Timestamp(now + 60_000));
        assertTrue(f.output.frames.isEmpty());
        f.assertFocusReply(1, old.id);
        int validTimestamp = XServerClock.currentTimestamp();
        assertTrue(validTimestamp != 0);
        f.request(2, target.id, validTimestamp);
        assertSame(target, f.manager.getFocusedWindow());
    }

    @Test public void focusEventWireFormatIsExactly32BytesInBothByteOrders() throws Exception {
        Window window = new Window(0x23456789, null, 0, 0, 2, 2, null);
        for (ByteOrder order : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            assertArrayEquals(expectedFocus(order, SEQUENCE, IN, 6, window.id, 3),
                serialize(new FocusIn(FocusEvent.Detail.POINTER_ROOT, window, FocusEvent.Mode.WHILE_GRABBED), order));
            assertArrayEquals(expectedFocus(order, SEQUENCE, OUT, 4, window.id, 2),
                serialize(new FocusOut(FocusEvent.Detail.NONLINEAR_VIRTUAL, window, FocusEvent.Mode.UNGRAB), order));
        }
    }

    @Test public void clientMessageDataHas20BytesAndUsesRecipientByteOrder() throws Exception {
        int windowId = 0x23456789;
        int atom = 0x456789AB;
        byte[] bytes = new byte[20];
        short[] shorts = new short[10];
        int[] ints = {0x10203040, 0xA1B2C3D4, 0, -1, 0x01020304};
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte)(0x80 + i);
        for (int i = 0; i < shorts.length; i++) shorts[i] = (short)(0xA100 + i);

        for (ByteOrder order : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            ByteBuffer format8 = clientMessageHeader(order, SEQUENCE, 8, windowId, atom).put(bytes);
            ByteBuffer format16 = clientMessageHeader(order, SEQUENCE, 16, windowId, atom);
            ByteBuffer format32 = clientMessageHeader(order, SEQUENCE, 32, windowId, atom);
            for (short value : shorts) format16.putShort(value);
            for (int value : ints) format32.putInt(value);
            assertArrayEquals(format8.array(), serialize(new ClientMessage(windowId, atom, bytes), order));
            assertArrayEquals(format16.array(), serialize(new ClientMessage(windowId, atom, shorts), order));
            assertArrayEquals(format32.array(), serialize(new ClientMessage(windowId, atom, ints), order));
        }
        assertThrows(IllegalArgumentException.class, () -> new ClientMessage(windowId, atom, new int[6]));
    }

    @Test public void siblingAndCrossSubtreeFocusEventsExcludeTheCommonAncestor() throws Exception {
        Fixture f = new Fixture();
        Window common = f.window(f.root());
        Window left = f.window(common);
        Window leftInner = f.window(left);
        Window old = f.window(leftInner);
        Window sibling = f.window(leftInner);
        Window right = f.window(common);
        Window rightInner = f.window(right);
        Window target = f.window(rightInner);
        f.listen(f.root(), common, left, leftInner, old, sibling, right, rightInner, target);
        f.request(1, old.id, 0);

        f.output.frames.clear();
        f.request(1, sibling.id, 0);
        f.assertEvents(new int[][]{{OUT, 3, old.id}, {IN, 3, sibling.id}});

        f.output.frames.clear();
        f.request(1, target.id, 0);
        f.assertEvents(new int[][]{{OUT, 3, sibling.id}, {OUT, 4, leftInner.id}, {OUT, 4, left.id},
            {IN, 4, right.id}, {IN, 4, rightInner.id}, {IN, 3, target.id}});
    }

    @Test public void ancestorAndInferiorTransitionsHaveOrderedVirtualEventsAndNoDuplicate() throws Exception {
        Fixture f = new Fixture();
        Window ancestor = f.window(f.root());
        Window middle = f.window(ancestor);
        Window leaf = f.window(middle);
        f.listen(f.root(), ancestor, middle, leaf);
        f.request(1, ancestor.id, 0);

        f.output.frames.clear();
        f.request(1, leaf.id, 0);
        f.assertEvents(new int[][]{{OUT, 2, ancestor.id}, {IN, 1, middle.id}, {IN, 0, leaf.id}});

        f.output.frames.clear();
        f.request(2, ancestor.id, 0);
        f.assertEvents(new int[][]{{OUT, 0, leaf.id}, {OUT, 1, middle.id}, {IN, 2, ancestor.id}});

        f.output.frames.clear();
        f.request(0, ancestor.id, 0);
        assertTrue(f.output.frames.isEmpty());
        f.assertFocusReply(0, ancestor.id);
    }

    @Test public void specialTargetsEmitCorrectEventsEvenWhenBothRouteKeysThroughRoot() throws Exception {
        Fixture f = new Fixture();
        Window root = f.root();
        Window app = f.window(root);
        f.listen(root, app);
        f.request(1, app.id, 0);
        f.assertEvents(new int[][]{{OUT, 7, root.id}, {IN, 4, root.id}, {IN, 3, app.id}});

        f.output.frames.clear();
        f.request(1, 1, 0);
        f.assertEvents(new int[][]{{OUT, 3, app.id}, {OUT, 4, root.id}, {IN, 6, root.id}, {IN, 5, root.id}});

        f.output.frames.clear();
        f.request(0, 0, 0);
        f.assertEvents(new int[][]{{OUT, 5, root.id}, {OUT, 6, root.id}, {IN, 7, root.id}});

        f.output.frames.clear();
        f.request(0, 1, 0);
        f.assertEvents(new int[][]{{OUT, 7, root.id}, {IN, 6, root.id}, {IN, 5, root.id}});

        f.output.frames.clear();
        f.request(0, root.id, 0);
        f.assertEvents(new int[][]{{OUT, 5, root.id}, {OUT, 6, root.id}, {IN, 3, root.id}});
    }

    @Test public void pointerFocusDetailsFollowTheActualPointerWindowPath() throws Exception {
        Fixture f = new Fixture();
        Window left = f.window(f.root());
        Window surface = f.window(left);
        Window right = f.window(f.root());
        right.setX((short)500);
        f.manager.attachFocusPointer(f.server.pointer);
        f.server.pointer.setPosition(15, 15);
        f.listen(f.root(), left, surface, right);
        f.request(0, 1, 0);

        f.output.frames.clear();
        f.request(0, left.id, 0);
        f.assertEvents(new int[][]{{OUT, 5, surface.id}, {OUT, 5, left.id}, {OUT, 5, f.root().id},
            {OUT, 6, f.root().id}, {IN, 4, f.root().id}, {IN, 3, left.id}, {IN, 5, surface.id}});

        f.output.frames.clear();
        f.request(0, right.id, 0);
        f.assertEvents(new int[][]{{OUT, 5, surface.id}, {OUT, 3, left.id}, {IN, 3, right.id}});
    }

    @Test public void unmapRevertsToNearestViewableAncestorAfterUnmapNotifyOnlyOnce() throws Exception {
        Fixture f = new Fixture();
        Window ancestor = f.window(f.root());
        Window unmapped = f.window(ancestor);
        Window middle = f.window(unmapped);
        Window leaf = f.window(middle);
        f.listen(f.root(), ancestor, middle, leaf);
        f.client.setEventListenerForWindow(unmapped, new Bitmask(Event.STRUCTURE_NOTIFY | Event.FOCUS_CHANGE));
        f.request(2, leaf.id, 0);

        f.output.frames.clear();
        f.manager.unmapWindow(unmapped);
        assertEquals(18, f.output.frames.remove(0)[0]);
        f.assertEvents(new int[][]{{OUT, 0, leaf.id}, {OUT, 1, middle.id}, {OUT, 1, unmapped.id},
            {IN, 2, ancestor.id}});
        assertSame(ancestor, f.manager.getFocusedWindow());
        f.assertFocusReply(0, ancestor.id);

        f.output.frames.clear();
        f.manager.destroyWindow(unmapped.id);
        assertSame(ancestor, f.manager.getFocusedWindow());
        assertEquals(List.of(17), f.output.frames.stream().map(frame -> (int)frame[0]).toList());
    }

    @Test public void destroyingFocusedSubtreeRevertsBeforeDestroyNotification() throws Exception {
        Fixture f = new Fixture();
        Window parent = f.window(f.root());
        Window leaf = f.window(parent);
        f.listen(f.root(), leaf);
        f.client.setEventListenerForWindow(parent, new Bitmask(Event.STRUCTURE_NOTIFY | Event.FOCUS_CHANGE));
        f.request(1, leaf.id, 0);

        f.output.frames.clear();
        f.manager.destroyWindow(parent.id);
        assertEquals(18, f.output.frames.remove(0)[0]);
        assertEquals(17, f.output.frames.remove(f.output.frames.size() - 1)[0]);
        f.assertEvents(new int[][]{{OUT, 3, leaf.id}, {OUT, 4, parent.id}, {OUT, 4, f.root().id},
            {IN, 6, f.root().id}, {IN, 5, f.root().id}});
        assertSame(f.root(), f.manager.getFocusedWindow());
        f.assertFocusReply(1, 1);
    }

    @Test public void unmappingWithRevertToNoneClearsKeyboardFocus() throws Exception {
        Fixture f = new Fixture();
        Window app = f.window(f.root());
        f.listen(f.root(), app);
        f.request(0, app.id, 0);
        f.output.frames.clear();

        f.manager.unmapWindow(app);
        f.assertEvents(new int[][]{{OUT, 3, app.id}, {OUT, 4, f.root().id}, {IN, 7, f.root().id}});
        assertNull(f.manager.getFocusedWindow());
        f.assertFocusReply(0, 0);
    }

    @Test public void desktopClickAndMapResolveVulkanChildrenAndClosingPopupRestoresTopmostApp() throws Exception {
        Fixture f = new Fixture();
        DesktopHelper.attachTo(f.server);
        int protocols = Atom.internAtom("WM_PROTOCOLS");
        int takeFocus = Atom.internAtom("WM_TAKE_FOCUS");
        int deleteWindow = Atom.internAtom("WM_DELETE_WINDOW");
        TestWindow other = f.window(f.root(), true, true, f.client);
        TestWindow main = f.window(f.root(), true, true, f.client);
        int windowGroupIndex = Window.WMHints.WINDOW_GROUP.ordinal();
        int hints = Atom.getId("WM_HINTS");
        byte[] hintData = ByteBuffer.allocate((windowGroupIndex + 1) * Integer.BYTES).order(WIRE_ORDER)
            .putInt(0, 1 << 6).putInt(windowGroupIndex * Integer.BYTES, main.id).array();
        main.addProperty(new Property(hints, hints, Property.Format.INT_ARRAY, hintData));
        main.addProperty(new Property(protocols, Atom.getId("ATOM"), Property.Format.INT_ARRAY,
            ByteBuffer.allocate(8).order(WIRE_ORDER).putInt(deleteWindow).putInt(takeFocus).array()));
        TestWindow surface = f.window(main, true, true, f.client);
        TestWindow excluded = f.window(f.root(), true, true, f.client);
        setField(WindowAttributes.class, excluded.attributes, "overrideRedirect", true);
        excluded.setX((short)500);
        TestWindow dummy = f.window(f.root(), true, true, f.client);
        dummy.setWidth((short)1);

        RecordingOutput observerWire = new RecordingOutput();
        XClient observer = new XClient(f.server, new XInputStream(8), observerWire);
        observer.setEventListenerForWindow(main, new Bitmask(Event.FOCUS_CHANGE));
        f.server.pointer.setPosition(20, 20);
        assertSame(surface, f.manager.findPointWindow((short)20, (short)20));
        f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, true);
        f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, false);
        assertSame(main, f.manager.getFocusedWindow());
        assertEquals(1, f.output.frames.size());
        int takeFocusTs = assertTakeFocusMessage(f.output.frames.get(0), f.client.getSequenceNumber(), main.id, protocols, takeFocus);
        assertTrue("ICCCM WM_TAKE_FOCUS must carry a non-zero server timestamp", takeFocusTs != 0);
        assertEquals(List.of(IN), observerWire.frames.stream().map(frame -> (int)frame[0]).toList());

        // Client honoring WM_TAKE_FOCUS with the received timestamp must be accepted (prove via revertTo change).
        f.request(2, main.id, takeFocusTs);
        assertSame(main, f.manager.getFocusedWindow());
        f.assertFocusReply(2, main.id);

        f.output.frames.clear();
        f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, true);
        assertTrue(f.output.frames.isEmpty());
        f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, false);

        TestWindow popup = f.window(f.root(), false, true, f.client);
        f.manager.mapWindow(popup);
        assertSame(popup, f.manager.getFocusedWindow()); // No WM_HINTS window group.
        assertTrue(f.output.frames.isEmpty());

        f.manager.unmapWindow(popup);
        assertSame(main, f.manager.getFocusedWindow());
        assertEquals(1, f.output.frames.size());
        assertTakeFocusMessage(f.output.frames.get(0), f.client.getSequenceNumber(), main.id, protocols, takeFocus);

        f.request(0, 0, 0);
        f.output.frames.clear();
        f.manager.unmapWindow(other);
        assertNull(f.manager.getFocusedWindow()); // An unrelated unmap must not override None.
        TestWindow secondSurface = f.window(main, false, true, f.client);
        f.manager.mapWindow(secondSurface);
        assertSame(main, f.manager.getFocusedWindow());
        assertEquals(1, f.output.frames.size());
        assertTakeFocusMessage(f.output.frames.get(0), f.client.getSequenceNumber(), main.id, protocols, takeFocus);
    }

    @Test public void reparentingFocusedWindowUnderUnmappedParentRevertsAndDestroyLeavesNoStaleId() throws Exception {
        Fixture f = new Fixture();
        Window app = f.window(f.root());
        Window unmappedHolder = f.window(f.root(), false, false, f.client);
        f.listen(f.root(), app);
        f.request(1, app.id, 0);
        f.output.frames.clear();

        f.manager.reparentWindow(app, unmappedHolder, (short)0, (short)0);
        assertSame(f.root(), f.manager.getFocusedWindow());
        f.assertFocusReply(1, 1);
        assertTrue(f.output.frames.stream().anyMatch(frame -> frame[0] == OUT));

        f.manager.destroyWindow(unmappedHolder.id);
        assertSame(f.root(), f.manager.getFocusedWindow());
        f.assertFocusReply(1, 1);
    }

    @Test public void ownedWinePopupWithWindowGroupGainsFocusAndRestoresOwnerOverHigherSibling() throws Exception {
        Fixture f = new Fixture();
        DesktopHelper.attachTo(f.server);
        int hints = Atom.getId("WM_HINTS");
        int transientAtom = Atom.internAtom("WM_TRANSIENT_FOR");
        int windowGroupIndex = Window.WMHints.WINDOW_GROUP.ordinal();

        TestWindow main = f.window(f.root(), true, true, f.client);
        byte[] mainHints = ByteBuffer.allocate((windowGroupIndex + 1) * Integer.BYTES).order(WIRE_ORDER)
            .putInt(0, 1 << 6).putInt(windowGroupIndex * Integer.BYTES, main.id).array();
        main.addProperty(new Property(hints, hints, Property.Format.INT_ARRAY, mainHints));

        // Another unrelated app window sits higher in Z-order than main.
        TestWindow higherSibling = f.window(f.root(), true, true, f.client);
        byte[] higherHints = ByteBuffer.allocate((windowGroupIndex + 1) * Integer.BYTES).order(WIRE_ORDER)
            .putInt(0, 1 << 6).putInt(windowGroupIndex * Integer.BYTES, higherSibling.id).array();
        higherSibling.addProperty(new Property(hints, hints, Property.Format.INT_ARRAY, higherHints));

        // Case 1: Dialog with WM_TRANSIENT_FOR = main.id (no window_group) restores main over higherSibling.
        TestWindow transientDialog = f.window(f.root(), false, true, f.client);
        transientDialog.addProperty(new Property(transientAtom, Atom.getId("WINDOW"), Property.Format.INT_ARRAY,
            ByteBuffer.allocate(4).order(WIRE_ORDER).putInt(main.id).array()));
        f.manager.mapWindow(transientDialog);
        assertSame(transientDialog, f.manager.getFocusedWindow());
        f.manager.unmapWindow(transientDialog);
        assertSame(main, f.manager.getFocusedWindow());

        // Case 2: Dialog with only WM_HINTS.window_group = main.id (no WM_TRANSIENT_FOR) also gains focus and restores main.
        TestWindow groupedDialog = f.window(f.root(), false, true, f.client);
        groupedDialog.addProperty(new Property(hints, hints, Property.Format.INT_ARRAY, mainHints.clone()));
        f.manager.mapWindow(groupedDialog);
        assertSame(groupedDialog, f.manager.getFocusedWindow());
        f.manager.unmapWindow(groupedDialog);
        assertSame(main, f.manager.getFocusedWindow());
    }

    @Test public void buttonsSendPreTransitionStateOnTheWireIncludingOtherButtonsAndModifiers() throws Exception {
        Fixture f = new Fixture();
        f.wireInput(Event.BUTTON_PRESS | Event.BUTTON_RELEASE);
        for (ByteOrder order : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            f.output.setByteOrder(order);
            f.server.keyboard.getModifiersMask().set(0x05); // Shift + Control
            f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, true);
            f.server.pointer.setButton(Pointer.Button.BUTTON_RIGHT, true);
            f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, false);
            f.server.pointer.setButton(Pointer.Button.BUTTON_RIGHT, false);
            assertEquals(4, f.output.frames.size());
            int[][] expected = {{4, 1, 0x005}, {4, 3, 0x105}, {5, 1, 0x505}, {5, 3, 0x405}};
            for (int i = 0; i < expected.length; i++) {
                byte[] frame = f.output.frames.get(i);
                assertEquals(32, frame.length);
                assertEquals(expected[i][0], frame[0]);
                assertEquals(expected[i][1], frame[1]);
                assertEquals(expected[i][2], ByteBuffer.wrap(frame).order(order).getShort(28));
            }
            f.output.frames.clear();
        }
    }

    @Test public void releaseSelectionDoesNotRequireOrMatchPointerMotion() throws Exception {
        for (int selection : new int[]{0x0008, 0x0040}) {
            Fixture f = new Fixture();
            f.wireInput(selection);
            f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, true);
            f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, false);
            assertEquals(selection == 8 ? 1 : 0, f.output.frames.size());
            if (selection == 8) {
                byte[] frame = f.output.frames.get(0);
                assertEquals(5, frame[0]);
                assertEquals(0x0100, ByteBuffer.wrap(frame).order(WIRE_ORDER).getShort(28));
            }
        }
    }

    @Test public void explicitGrabUsesGrabSelectionForPressAndRelease() throws Exception {
        Fixture f = new Fixture();
        f.wireInput(Event.POINTER_MOTION);
        f.server.grabManager.activatePointerGrab(f.root(), false,
            new Bitmask(Event.BUTTON_PRESS | Event.BUTTON_RELEASE), f.client);
        f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, true);
        f.server.pointer.setButton(Pointer.Button.BUTTON_LEFT, false);
        assertEquals(2, f.output.frames.size());
        assertEquals(4, f.output.frames.get(0)[0]);
        assertEquals(5, f.output.frames.get(1)[0]);
        assertEquals(0, ByteBuffer.wrap(f.output.frames.get(0)).order(WIRE_ORDER).getShort(28));
        assertEquals(0x0100, ByteBuffer.wrap(f.output.frames.get(1)).order(WIRE_ORDER).getShort(28));
    }

    private static int assertTakeFocusMessage(byte[] frame, short sequence, int windowId, int protocolsAtom, int takeFocusAtom) {
        assertEquals(32, frame.length);
        ByteBuffer buf = ByteBuffer.wrap(frame).order(WIRE_ORDER);
        assertEquals((byte)33, buf.get());
        assertEquals((byte)32, buf.get());
        assertEquals(sequence, buf.getShort());
        assertEquals(windowId, buf.getInt());
        assertEquals(protocolsAtom, buf.getInt());
        assertEquals(takeFocusAtom, buf.getInt());
        int timestamp = buf.getInt();
        assertEquals(0, buf.getInt());
        assertEquals(0, buf.getInt());
        assertEquals(0, buf.getInt());
        return timestamp;
    }

    private static byte[] serialize(Event event, ByteOrder order) throws Exception {
        XOutputStream output = new XOutputStream(32);
        output.setByteOrder(order);
        event.send(SEQUENCE, output);
        assertEquals(32, output.buffer.remaining());
        byte[] wire = new byte[32];
        output.buffer.get(wire);
        return wire;
    }

    private static byte[] expectedFocus(ByteOrder order, short sequence, int code, int detail, int window, int mode) {
        return ByteBuffer.allocate(32).order(order).put((byte)code).put((byte)detail).putShort(sequence)
            .putInt(window).put((byte)mode).array();
    }

    private static ByteBuffer clientMessageHeader(ByteOrder order, short sequence, int format, int window, int atom) {
        return ByteBuffer.allocate(32).order(order).put((byte)33).put((byte)format).putShort(sequence)
            .putInt(window).putInt(atom);
    }

    private static void setField(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class RecordingOutput extends XOutputStream {
        final List<byte[]> frames = new ArrayList<>();

        RecordingOutput() {
            super(32);
            setByteOrder(WIRE_ORDER);
        }

        @Override public XStreamLock lock() {
            return () -> {
                buffer.flip();
                byte[] frame = new byte[buffer.remaining()];
                buffer.get(frame);
                frames.add(frame);
                buffer.clear();
            };
        }
    }

    // Android's SparseArray is a stub in local JVM tests. Use test maps for lookup/properties.
    private static final class TestWindowManager extends WindowManager {
        final Map<Integer, Window> byId = new HashMap<>();

        TestWindowManager(ScreenInfo screen, DrawableManager drawableManager) {
            super(screen, drawableManager);
            byId.put(rootWindow.id, rootWindow);
        }

        @Override public Window getWindow(int id) {
            return byId.get(id);
        }
    }

    private static final class TestWindow extends Window {
        private final boolean inputOutput;
        private final Map<Integer, Property> properties = new HashMap<>();

        TestWindow(int id, boolean inputOutput, XClient owner) {
            super(id, null, 0, 0, 200, 200, owner);
            this.inputOutput = inputOutput;
        }

        @Override public boolean isInputOutput() {
            return inputOutput;
        }

        @Override public Property getProperty(int id) {
            return properties.get(id);
        }

        @Override public void addProperty(Property property) {
            properties.put(property.name, property);
        }
    }

    private static final class Fixture {
        final XServer server;
        final TestWindowManager manager;
        final RecordingOutput output = new RecordingOutput();
        final XClient client;
        private int nextWindowId = 0x12340000;

        Fixture() throws Exception {
            // The real XServer constructor creates the root's native drawable. Wire only the JVM services.
            // Resolve the JVM-only allocator at runtime; it is not part of the Android compile API.
            Class<?> allocator = Class.forName("sun.misc.Unsafe");
            Field field = allocator.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            server = (XServer)allocator.getMethod("allocateInstance", Class.class)
                .invoke(field.get(null), XServer.class);
            ScreenInfo screen = new ScreenInfo(800, 600);
            PixmapManager pixmaps = new PixmapManager();
            setField(XServer.class, server, "screenInfo", screen);
            setField(XServer.class, server, "pixmapManager", pixmaps);
            DrawableManager drawables = new DrawableManager(server) {
                @Override public Drawable createDrawable(int id, short width, short height, Visual visual) {
                    return null;
                }
            };
            manager = new TestWindowManager(screen, drawables);
            setField(XServer.class, server, "windowManager", manager);
            setField(XServer.class, server, "pointer", new Pointer(server));
            setField(XServer.class, server, "resourceIDs", new ResourceIDs(128));
            setField(XServer.class, server, "cursorManager", new CursorManager(drawables));
            setField(XServer.class, server, "graphicsContextManager", new GraphicsContextManager());
            EnumMap<XServer.Lockable, ReentrantLock> locks = new EnumMap<>(XServer.Lockable.class);
            for (XServer.Lockable lockable : XServer.Lockable.values()) locks.put(lockable, new ReentrantLock());
            setField(XServer.class, server, "locks", locks);
            client = new XClient(server, new XInputStream(8), output);
            client.generateSequenceNumber();
        }

        Window root() {
            return manager.rootWindow;
        }

        TestWindow window(Window parent) {
            return window(parent, true, false, client);
        }

        TestWindow window(Window parent, boolean mapped, boolean inputOutput, XClient owner) {
            TestWindow window = new TestWindow(nextWindowId++, inputOutput, owner);
            window.attributes.setMapped(mapped);
            parent.addChild(window);
            manager.byId.put(window.id, window);
            return window;
        }

        void wireInput(int mask) throws Exception {
            // KeyEvent.getMaxKeyCode() is a zero-returning Android stub on this JVM.
            Class<?> allocator = Class.forName("sun.misc.Unsafe");
            Field field = allocator.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            Keyboard keyboard = (Keyboard)allocator.getMethod("allocateInstance", Class.class)
                .invoke(field.get(null), Keyboard.class);
            setField(Keyboard.class, keyboard, "modifiersMask", new Bitmask());
            setField(Keyboard.class, keyboard, "onKeyboardListeners", new ArrayList<Keyboard.OnKeyboardListener>());
            setField(XServer.class, server, "keyboard", keyboard);
            setField(XServer.class, server, "inputDeviceManager", new InputDeviceManager(server));
            setField(XServer.class, server, "grabManager", new GrabManager(server));
            root().attributes.setEnabled(true);
            client.setEventListenerForWindow(root(), new Bitmask(mask));
        }

        void listen(Window... windows) {
            for (Window window : windows) client.setEventListenerForWindow(window, new Bitmask(Event.FOCUS_CHANGE));
        }

        void request(int revertTo, int windowId, int timestamp) throws Exception {
            XInputStream input = new XInputStream(8);
            ByteBuffer request = ByteBuffer.allocate(8).order(WIRE_ORDER);
            request.putInt(windowId).putInt(timestamp).flip();
            setField(XInputStream.class, input, "activeBuffer", request);
            client.setRequestData((byte)revertTo);
            WindowRequests.setInputFocus(client, input, output);
            assertEquals(0, input.available());
        }

        void assertFocusReply(int revertTo, int windowId) throws Exception {
            WindowRequests.getInputFocus(client, null, output);
            byte[] expected = ByteBuffer.allocate(32).order(WIRE_ORDER).put((byte)1).put((byte)revertTo)
                .putShort(client.getSequenceNumber()).putInt(0).putInt(windowId).array();
            assertArrayEquals(expected, output.frames.get(output.frames.size() - 1));
        }

        void assertEvents(int[][] expected) {
            assertEquals(expected.length, output.frames.size());
            for (int i = 0; i < expected.length; i++) {
                int[] event = expected[i];
                assertArrayEquals("event " + i, expectedFocus(WIRE_ORDER, client.getSequenceNumber(),
                    event[0], event[1], event[2], 0), output.frames.get(i));
            }
        }
    }
}
