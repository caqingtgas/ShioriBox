package com.winlator.cmod.xserver.requests;

import static com.winlator.cmod.xserver.Keyboard.KEYSYMS_PER_KEYCODE;
import static com.winlator.cmod.xserver.XClientRequestHandler.RESPONSE_CODE_SUCCESS;

import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;
import com.winlator.cmod.xserver.Keyboard;
import com.winlator.cmod.xserver.XClient;
import com.winlator.cmod.xserver.XKeycode;
import com.winlator.cmod.xserver.errors.BadValue;
import com.winlator.cmod.xserver.errors.XRequestError;

import java.io.IOException;

public abstract class KeyboardRequests {
    public static void getKeyboardMapping(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int firstKeycode = inputStream.readUnsignedByte();
        int count = inputStream.readUnsignedByte();
        inputStream.skip(2);
        if (firstKeycode < Keyboard.MIN_KEYCODE || firstKeycode + count > Keyboard.MAX_KEYCODE + 1) {
            throw new BadValue(firstKeycode);
        }
        int symbols = count * KEYSYMS_PER_KEYCODE;

        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(RESPONSE_CODE_SUCCESS);
            outputStream.writeByte(KEYSYMS_PER_KEYCODE);
            outputStream.writeShort(client.getSequenceNumber());
            outputStream.writeInt(symbols);
            outputStream.writePad(24);

            int first = (firstKeycode - Keyboard.MIN_KEYCODE) * KEYSYMS_PER_KEYCODE;
            for (int i = first; i < first + symbols; i++) {
                outputStream.writeInt(client.xServer.keyboard.keysyms[i]);
            }
        }
    }

    public static void getModifierMapping(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(RESPONSE_CODE_SUCCESS);
            outputStream.writeByte((byte)2);
            outputStream.writeShort(client.getSequenceNumber());
            outputStream.writeInt(4);
            outputStream.writePad(24);
            outputStream.write(new byte[] {
                XKeycode.KEY_SHIFT_L.id, XKeycode.KEY_SHIFT_R.id, XKeycode.KEY_CAPS_LOCK.id, 0,
                XKeycode.KEY_CTRL_L.id, XKeycode.KEY_CTRL_R.id, XKeycode.KEY_ALT_L.id, XKeycode.KEY_ALT_R.id,
                XKeycode.KEY_NUM_LOCK.id, 0, 0, 0, 0, 0, 0, 0
            });
        }
    }
}