package com.winlator.cmod.xserver.events;

import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;

import java.io.IOException;

public class ShmCompletion extends Event {
    private final int drawable;
    private final short minorEvent;
    private final byte majorEvent;
    private final int shmseg;
    private final int offset;

    public ShmCompletion(int code, int drawable, short minorEvent, byte majorEvent, int shmseg, int offset) {
        super(code);
        this.drawable = drawable;
        this.minorEvent = minorEvent;
        this.majorEvent = majorEvent;
        this.shmseg = shmseg;
        this.offset = offset;
    }

    @Override
    public void send(short sequenceNumber, XOutputStream outputStream) throws IOException {
        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(code);
            outputStream.writeByte((byte)0);
            outputStream.writeShort(sequenceNumber);
            outputStream.writeInt(drawable);
            outputStream.writeShort(minorEvent);
            outputStream.writeByte(majorEvent);
            outputStream.writeByte((byte)0);
            outputStream.writeInt(shmseg);
            outputStream.writeInt(offset);
            outputStream.writePad(12);
        }
    }
}
