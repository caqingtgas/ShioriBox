package com.winlator.cmod.xserver.events;

import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;
import com.winlator.cmod.xserver.Window;

import java.io.IOException;

/** SelectionRequest (30) goes to the owner. SelectionNotify (31) omits the owner field. */
public final class SelectionEvent extends Event {
    private final Window owner;
    private final int requestor, selection, target, property, timestamp;

    public SelectionEvent(Window owner, int requestor, int selection, int target, int property, int timestamp) {
        super(owner != null ? 30 : 31);
        this.owner = owner;
        this.requestor = requestor;
        this.selection = selection;
        this.target = target;
        this.property = property;
        this.timestamp = timestamp;
    }

    @Override
    public void send(short sequenceNumber, XOutputStream output) throws IOException {
        try (XStreamLock ignored = output.lock()) {
            output.writeByte(code);
            output.writeByte((byte)0);
            output.writeShort(sequenceNumber);
            output.writeInt(timestamp);
            if (owner != null) output.writeInt(owner.id);
            output.writeInt(requestor);
            output.writeInt(selection);
            output.writeInt(target);
            output.writeInt(property);
            output.writePad(owner != null ? 4 : 8);
        }
    }
}
