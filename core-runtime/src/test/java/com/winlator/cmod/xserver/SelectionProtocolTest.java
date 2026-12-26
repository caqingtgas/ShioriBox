package com.winlator.cmod.xserver;

import com.winlator.cmod.xconnector.Client;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xserver.events.Event;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static com.winlator.cmod.xserver.WindowFocusProtocolTest.setField;
import static org.junit.Assert.*;

/** Exercise Wine's core X11 clipboard requests, including the actual opcode and wire replies. */
public class SelectionProtocolTest {
    private final int clipboard = Atom.internAtom("CLIPBOARD");
    private final int targets = Atom.internAtom("TARGETS");
    private final int utf8 = Atom.internAtom("UTF8_STRING");
    private final int data = Atom.internAtom("SELECTION_DATA");
    private final LinkedBlockingQueue<SelectionManager.Clipboard> published = new LinkedBlockingQueue<>();
    private final XClientRequestHandler handler = new XClientRequestHandler();
    private WindowFocusProtocolTest.Fixture f;
    private Window requestor;
    private Client connection;

    @Before public void setup() throws Exception {
        f = new WindowFocusProtocolTest.Fixture();
        f.wireInput(Event.KEY_PRESS | Event.KEY_RELEASE);
        f.server.windowManager.setFocus(f.root(), WindowManager.FocusRevertTo.NONE);
        requestor = f.window(f.root(), false, false, f.client);
        setField(XServer.class, f.server, "selectionManager", new SelectionManager(f.server.windowManager) {
            @Override Clipboard publishClipboard(String text) {
                Clipboard value = super.publishClipboard(text);
                published.add(value);
                return value;
            }
        });
        connection = new Client(null, null) {
            @Override public XInputStream getInputStream() { return f.client.getInputStream(); }
            @Override public XOutputStream getOutputStream() { return f.output; }
        };
        connection.setTag(f.client);
        f.client.setAuthenticated(true);
        f.output.frames.clear();
    }

    @After public void close() {
        f.server.shutdownInputDispatcher();
    }

    private ByteBuffer request(int opcode, int... fields) throws Exception {
        ByteBuffer in = ByteBuffer.allocate(4 + fields.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        in.put((byte)opcode).put((byte)0).putShort((short)(fields.length + 1));
        for (int field : fields) in.putInt(field);
        setField(XInputStream.class, connection.getInputStream(), "activeBuffer", in.flip());
        try (XLock ignored = f.server.lock(XServer.Lockable.WINDOW_MANAGER)) {
            int before = f.output.frames.size();
            assertTrue(handler.handleRequest(connection));
            assertEquals(0, connection.getInputStream().available());
            if (before == f.output.frames.size()) return null;
            return ByteBuffer.wrap(f.output.frames.get(f.output.frames.size() - 1)).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private ByteBuffer convertAndRead(int target) throws Exception {
        ByteBuffer notify = request(24, requestor.id, clipboard, target, data, 71);
        assertEquals(32, notify.remaining());
        assertEquals(31, notify.get(0));
        assertEquals(71, notify.getInt(4));
        assertEquals(requestor.id, notify.getInt(8));
        assertEquals(clipboard, notify.getInt(12));
        assertEquals(target, notify.getInt(16));
        assertEquals(data, notify.getInt(20));
        ByteBuffer value = request(20, requestor.id, data, 0, 0, Integer.MAX_VALUE / 4);
        assertEquals(0, value.getInt(12));
        request(19, requestor.id, data);
        return value;
    }

    private void assertText(String text) throws Exception {
        ByteBuffer value = convertAndRead(utf8);
        assertEquals(8, value.get(1));
        assertEquals(utf8, value.getInt(8));
        byte[] bytes = new byte[value.getInt(16)];
        value.position(32);
        value.get(bytes);
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), bytes);
    }

    @Test public void mixedCommitProducesOneCtrlVAndACompleteUtf8Selection() throws Exception {
        String text = "ABC你好123📕";
        assertTrue(f.server.sendUnicodeText(text));
        assertTrue(f.server.awaitInputIdleForTest(1000));
        assertEquals(4, f.output.frames.size());
        int[] keys = {37, 55, 55, 37};
        for (int i = 0; i < keys.length; i++) {
            byte[] frame = f.output.frames.get(i);
            assertEquals(i < 2 ? 2 : 3, frame[0]);
            assertEquals(keys[i], frame[1]);
        }
        assertEquals(4, f.output.frames.get(1)[28] & 4);
        assertTrue(f.server.keyboard.getModifiersMask().isEmpty());
        assertEquals(f.root().id, request(23, clipboard).getInt(8));
        ByteBuffer formats = convertAndRead(targets);
        assertEquals(32, formats.get(1));
        assertEquals(Atom.getId("ATOM"), formats.getInt(8));
        assertEquals(targets, formats.getInt(32));
        assertEquals(utf8, formats.getInt(36));
        assertText(text);
    }

    @Test public void fastConsecutiveCommitsWaitForWineAndKeepHeldCtrl() throws Exception {
        f.server.injectKeyPress(XKeycode.KEY_CTRL_R);
        assertTrue(f.server.sendUnicodeText("甲1"));
        assertTrue(f.server.awaitInputIdleForTest(1000));
        SelectionManager.Clipboard first = published.remove();
        assertTrue(f.server.sendUnicodeText("乙2"));
        convertAndRead(targets);
        assertEquals(1L, first.textRead.getCount());
        assertTrue(published.isEmpty());
        assertText("甲1");
        SelectionManager.Clipboard second = published.poll(1, TimeUnit.SECONDS);
        assertNotNull(second);
        assertEquals(0L, first.textRead.getCount());
        convertAndRead(targets);
        assertTrue(f.server.awaitInputIdleForTest(1000));
        assertEquals(0L, second.targetsRead.getCount());
        assertText("乙2");
        assertEquals(4, f.server.keyboard.getModifiersMask().getBits());
        assertEquals(2, f.output.frames.stream().filter(frame -> frame[0] == 2 && frame[1] == 55).count());
    }

    @Test public void ownerTakeoverCancelsPendingPasteAndUnknownTargetRepliesNone() throws Exception {
        assertEquals(0, request(23, clipboard).getInt(8));
        assertTrue(f.server.sendUnicodeText("未粘贴"));
        assertNotNull(published.poll(1, TimeUnit.SECONDS));
        assertEquals(0, request(24, requestor.id, clipboard, Atom.internAtom("image/png"), data, 0).getInt(20));
        request(22, requestor.id, clipboard, 0);
        assertTrue(f.server.awaitInputIdleForTest(1000));
        assertFalse(f.output.frames.stream().anyMatch(frame -> frame[0] == 2));
        assertEquals(requestor.id, request(23, clipboard).getInt(8));
        assertEquals(30, request(24, requestor.id, clipboard, utf8, data, 0).get(0));
        ByteBuffer clear = request(22, 0, clipboard, 0);
        assertEquals(29, clear.get(0));
        assertEquals(requestor.id, clear.getInt(8));
        assertEquals(0, request(23, clipboard).getInt(8));
        f.server.shutdownInputDispatcher();
        assertFalse(f.server.sendUnicodeText("closed"));
    }

    @Test public void keyboardMapDeliversBothSymbolsForVAndBothCtrlModifiers() throws Exception {
        ByteBuffer map = request(101, 55 | (1 << 8));
        assertEquals(2, map.get(1));
        assertEquals(2, map.getInt(4));
        assertEquals('v', map.getInt(32));
        assertEquals('V', map.getInt(36));
        assertEquals(248 * 2, request(101, 8 | (248 << 8)).getInt(4));
        ByteBuffer modifiers = request(119);
        assertEquals(2, modifiers.get(1));
        assertEquals(37, modifiers.get(36));
        assertEquals(105, modifiers.get(37));
    }
}
