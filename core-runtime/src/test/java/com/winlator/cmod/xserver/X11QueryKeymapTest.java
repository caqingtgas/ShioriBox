package com.winlator.cmod.xserver;

import com.winlator.cmod.xconnector.Client;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static com.winlator.cmod.xserver.WindowFocusProtocolTest.setField;
import static org.junit.Assert.*;

public class X11QueryKeymapTest {
    private final XClientRequestHandler handler = new XClientRequestHandler();
    private final XOutputStream output = new XOutputStream(8);
    private WindowFocusProtocolTest.Fixture fixture;
    private XServer server;
    private Client connection;

    @Before public void setup() throws Exception {
        fixture = new WindowFocusProtocolTest.Fixture();
        server = fixture.server;
        setField(XServer.class, server, "keyboard", Keyboard.createKeyboard(server));
        connection = new Client(null, null) {
            @Override public XInputStream getInputStream() { return fixture.client.getInputStream(); }
            @Override public XOutputStream getOutputStream() { return output; }
        };
        connection.setTag(fixture.client);
        fixture.client.setAuthenticated(true);
    }

    @After public void close() {
        server.shutdownInputDispatcher();
    }

    private void assertReply(ByteOrder order, byte[] bitmap) throws Exception {
        assertTrue(server.awaitInputIdleForTest(2000));
        try (XLock ignored = server.lock(XServer.Lockable.INPUT_DEVICE)) {
            assertArrayEquals(bitmap, server.keyboard.getKeymap());
        }
        ByteBuffer request = ByteBuffer.allocate(4).order(order);
        request.put((byte)44).put((byte)0).putShort((short)1).flip();
        setField(XInputStream.class, connection.getInputStream(), "activeBuffer", request);
        output.buffer.clear();
        output.setByteOrder(order);
        short sequence = (short)(fixture.client.getSequenceNumber() + 1);
        assertTrue(handler.handleRequest(connection));
        assertEquals(0, connection.getInputStream().available());
        // XOutputStream.lock().close() flushes (flips) the real output buffer even without a socket.
        assertEquals(0, output.buffer.position());
        assertEquals(40, output.buffer.remaining());
        byte[] expected = ByteBuffer.allocate(40).order(order).put((byte)1).put((byte)0)
            .putShort(sequence).putInt(2).put(bitmap).array();
        byte[] reply = new byte[40];
        output.buffer.get(reply);
        assertArrayEquals(expected, reply);
    }

    @Test public void queuedHoldsAndReleasesChangeOnlyTheExpectedWireBits() throws Exception {
        byte[] bitmap = new byte[32];
        for (ByteOrder order : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            assertReply(order, bitmap);
            server.injectKeyPress(XKeycode.KEY_CTRL_L);
            bitmap[4] = 0x20; // 37
            assertReply(order, bitmap);
            server.injectKeyPress(XKeycode.KEY_SHIFT_L);
            bitmap[6] = 0x04; // 50
            assertReply(order, bitmap);
            server.injectKeyPress(XKeycode.KEY_TAB);
            bitmap[2] = (byte)0x80; // 23
            assertReply(order, bitmap);
            server.injectKeyRelease(XKeycode.KEY_CTRL_L);
            bitmap[4] = 0;
            assertReply(order, bitmap);
            server.injectKeyRelease(XKeycode.KEY_SHIFT_L);
            bitmap[6] = 0;
            assertReply(order, bitmap);
            server.injectKeyRelease(XKeycode.KEY_TAB);
            bitmap[2] = 0;
            assertReply(order, bitmap);
        }
    }

    @Test public void keyboardMappingAdvertisesPcKeysymsIncludingAltInsteadOfMeta() throws Exception {
        ByteBuffer request = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        request.put((byte)101).put((byte)0).putShort((short)2)
            .put((byte)8).put((byte)248).putShort((short)0).flip();
        setField(XInputStream.class, connection.getInputStream(), "activeBuffer", request);
        output.setByteOrder(ByteOrder.LITTLE_ENDIAN);
        assertTrue(handler.handleRequest(connection));
        assertEquals(0, connection.getInputStream().available());
        assertEquals(1, output.buffer.get(0));
        assertEquals(2, output.buffer.get(1));
        assertEquals(248 * 2, output.buffer.getInt(4));
        assertEquals(32 + 248 * 8, output.buffer.remaining());
        int[][] symbols = {
            {9, 0xff1b}, {36, 0xff0d}, {65, 0x20}, {23, 0xff09}, {22, 0xff08},
            {37, 0xffe3}, {50, 0xffe1}, {64, 0xffe9}, {108, 0xffea},
            {111, 0xff52}, {116, 0xff54}, {113, 0xff51}, {114, 0xff53}, {112, 0xff55}, {117, 0xff56},
            {95, 0xffc8}, {96, 0xffc9}
        };
        for (int[] pair : symbols) {
            assertEquals("keycode " + pair[0], pair[1], output.buffer.getInt(32 + (pair[0] - 8) * 8));
        }
        for (int i = 0; i < 10; i++) {
            assertEquals("F" + (i + 1), 0xffbe + i, output.buffer.getInt(32 + (67 + i - 8) * 8));
        }
    }

    @Test public void unsignedCodesAndReservedBitsRespectTheFullProtocolRange() throws Exception {
        try (XLock ignored = server.lock(XServer.Lockable.INPUT_DEVICE)) {
            for (int code : new int[]{0, 7, 8, 9, 128, 255}) server.keyboard.setKeyPress((byte)code, 0);
        }
        byte[] bitmap = new byte[32];
        bitmap[1] = 3;
        bitmap[16] = 1;
        bitmap[31] = (byte)0x80;
        assertReply(ByteOrder.LITTLE_ENDIAN, bitmap);
    }

    @Test public void releasingOneSidePreservesTheOtherModifierAndItsMask() throws Exception {
        server.injectKeyPress(XKeycode.KEY_SHIFT_L);
        server.injectKeyPress(XKeycode.KEY_SHIFT_R);
        server.injectKeyRelease(XKeycode.KEY_SHIFT_R);
        byte[] shift = new byte[32];
        shift[6] = 4;
        assertReply(ByteOrder.LITTLE_ENDIAN, shift);
        assertEquals(1, server.keyboard.getModifiersMask().getBits());
        server.injectKeyRelease(XKeycode.KEY_SHIFT_L);
        assertReply(ByteOrder.LITTLE_ENDIAN, new byte[32]);
        assertTrue(server.keyboard.getModifiersMask().isEmpty());
    }
}
