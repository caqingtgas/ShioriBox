package com.winlator.cmod.xserver.events;

import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;

import java.io.IOException;

public final class ClientMessage extends Event {
    private final int windowId;
    private final int typeAtom;
    private final byte format;
    private final byte[] bytes;
    private final short[] shorts;
    private final int[] ints;

    public ClientMessage(int windowId, int typeAtom, byte[] data) {
        this(windowId, typeAtom, 8, requireLength(data.clone(), data.length, 20), null, null);
    }

    public ClientMessage(int windowId, int typeAtom, short[] data) {
        this(windowId, typeAtom, 16, null, requireLength(data.clone(), data.length, 10), null);
    }

    public ClientMessage(int windowId, int typeAtom, int[] data) {
        this(windowId, typeAtom, 32, null, null, requireLength(data.clone(), data.length, 5));
    }

    private ClientMessage(int windowId, int typeAtom, int format, byte[] bytes, short[] shorts, int[] ints) {
        super(33);
        this.windowId = windowId;
        this.typeAtom = typeAtom;
        this.format = (byte)format;
        this.bytes = bytes;
        this.shorts = shorts;
        this.ints = ints;
    }

    private static <T> T requireLength(T data, int length, int expected) {
        if (length != expected) throw new IllegalArgumentException("ClientMessage data must be 20 bytes");
        return data;
    }

    @Override
    public void send(short sequenceNumber, XOutputStream outputStream) throws IOException {
        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(code);
            outputStream.writeByte(format);
            outputStream.writeShort(sequenceNumber);
            outputStream.writeInt(windowId);
            outputStream.writeInt(typeAtom);
            switch (format) {
                case 8:
                    outputStream.write(bytes);
                    break;
                case 16:
                    for (short value : shorts) outputStream.writeShort(value);
                    break;
                case 32:
                    for (int value : ints) outputStream.writeInt(value);
                    break;
            }
        }
    }
}
