package com.winlator.cmod.xserver.events;

import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;
import com.winlator.cmod.xserver.Window;

import java.io.IOException;

public abstract class FocusEvent extends Event {
    // Core protocol wire values.
    public enum Detail {ANCESTOR, VIRTUAL, INFERIOR, NONLINEAR, NONLINEAR_VIRTUAL, POINTER, POINTER_ROOT, NONE}
    public enum Mode {NORMAL, GRAB, UNGRAB, WHILE_GRABBED}

    private final int eventWindowId;
    private final Detail detail;
    private final Mode mode;

    protected FocusEvent(int code, Detail detail, Window window, Mode mode) {
        super(code);
        this.eventWindowId = window.id;
        this.detail = detail;
        this.mode = mode;
    }

    @Override
    public final void send(short sequenceNumber, XOutputStream outputStream) throws IOException {
        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(code);
            outputStream.writeByte((byte)detail.ordinal());
            outputStream.writeShort(sequenceNumber);
            outputStream.writeInt(eventWindowId);
            outputStream.writeByte((byte)mode.ordinal());
            outputStream.writePad(23);
        }
    }
}
