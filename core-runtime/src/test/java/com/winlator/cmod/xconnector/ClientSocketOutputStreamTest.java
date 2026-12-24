package com.winlator.cmod.xconnector;

import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ClientSocketOutputStreamTest {

    private static final class FakeClientSocket extends ClientSocket {
        final AtomicInteger writeCalls = new AtomicInteger();
        final AtomicInteger ancillaryCalls = new AtomicInteger();
        int nextWriteReturn;
        int nextAncillaryReturn;

        FakeClientSocket(int fd, int nextWriteReturn, int nextAncillaryReturn) {
            super(fd, false);
            this.nextWriteReturn = nextWriteReturn;
            this.nextAncillaryReturn = nextAncillaryReturn;
        }

        @Override
        protected int writeNative(int fd, ByteBuffer data, int length) {
            writeCalls.incrementAndGet();
            return nextWriteReturn;
        }

        @Override
        protected int sendAncillaryMsgNative(int clientFd, ByteBuffer data, int length, int ancillaryFd) {
            ancillaryCalls.incrementAndGet();
            return nextAncillaryReturn;
        }
    }

    @Test
    public void writeFailureMarksSocketFailedAndFastFailsSubsequentCalls() throws Exception {
        FakeClientSocket socket = new FakeClientSocket(7, -1, 4);
        assertFalse(socket.isWriteFailed());

        ByteBuffer buf = ByteBuffer.allocateDirect(8);
        buf.putInt(0x12345678).flip();

        assertThrows(IOException.class, () -> socket.write(buf));
        assertTrue(socket.isWriteFailed());
        assertEquals(1, socket.writeCalls.get());

        // Subsequent writes and ancillary sends must fast-fail without calling native I/O again.
        assertThrows(IOException.class, () -> socket.write(buf));
        assertThrows(IOException.class, () -> socket.sendAncillaryMsg(buf, 9));
        assertEquals(1, socket.writeCalls.get());
        assertEquals(0, socket.ancillaryCalls.get());
    }

    @Test
    public void ancillarySendFailureMarksSocketFailedAndFastFails() {
        FakeClientSocket socket = new FakeClientSocket(8, 4, -1);
        ByteBuffer buf = ByteBuffer.allocateDirect(8);
        buf.putInt(0x11223344).flip();

        assertThrows(IOException.class, () -> socket.sendAncillaryMsg(buf, 11));
        assertTrue(socket.isWriteFailed());
        assertEquals(1, socket.ancillaryCalls.get());

        assertThrows(IOException.class, () -> socket.write(buf));
        assertEquals(0, socket.writeCalls.get());
    }

    @Test
    public void outputStreamFlushClearsBufferAndResetsAncillaryFdOnFailure() throws Exception {
        FakeClientSocket failingSocket = new FakeClientSocket(9, -1, -1);
        XOutputStream out = new XOutputStream(failingSocket, 64);

        out.setAncillaryFd(42);
        assertThrows(IOException.class, () -> {
            try (XStreamLock ignored = out.lock()) {
                out.writeInt(0x01020304);
                out.writePad(28);
            }
        });

        assertEquals(0, out.buffer.position());
        assertEquals(out.buffer.capacity(), out.buffer.limit());
        Field ancillaryField = XOutputStream.class.getDeclaredField("ancillaryFd");
        ancillaryField.setAccessible(true);
        assertEquals(-1, ancillaryField.getInt(out));

        // Successful write also leaves the buffer cleanly reset.
        FakeClientSocket okSocket = new FakeClientSocket(10, 32, 32);
        XOutputStream okOut = new XOutputStream(okSocket, 64);
        try (XStreamLock ignored = okOut.lock()) {
            okOut.writePad(32);
        }
        assertFalse(okSocket.isWriteFailed());
        assertEquals(1, okSocket.writeCalls.get());
        assertEquals(0, okOut.buffer.position());
        assertEquals(okOut.buffer.capacity(), okOut.buffer.limit());
    }
}
