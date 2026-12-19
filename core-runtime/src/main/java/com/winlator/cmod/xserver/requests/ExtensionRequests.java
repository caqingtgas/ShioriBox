package com.winlator.cmod.xserver.requests;

import static com.winlator.cmod.xserver.XClientRequestHandler.RESPONSE_CODE_SUCCESS;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;
import com.winlator.cmod.xserver.XClient;
import com.winlator.cmod.xserver.errors.XRequestError;
import com.winlator.cmod.xserver.extensions.Extension;

import java.io.IOException;

public abstract class ExtensionRequests {
    public static void queryExtension(XClient client, XInputStream inputStream, XOutputStream outputStream,
                                      int queryCount) throws IOException, XRequestError {
        short length = inputStream.readShort();
        inputStream.skip(2);
        String name = inputStream.readString8(length);
        Extension extension = client.xServer.getExtensionByName(name);
        if (queryCount <= 40 || isKeyGraphicsExtension(name)) {
            int majorOpcode = extension != null ? extension.getMajorOpcode() & 0xFF : 0;
            XServerTelemetry.log("X11-EXT", "queryExtension name=" + name + " present=" + (extension != null) +
                " majorOpcode=" + majorOpcode);
        }
        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(RESPONSE_CODE_SUCCESS);
            outputStream.writeByte((byte)0);
            outputStream.writeShort(client.getSequenceNumber());
            outputStream.writeInt(0);

            if (extension != null) {
                outputStream.writeByte((byte)1);
                outputStream.writeByte(extension.getMajorOpcode());
                outputStream.writeByte(extension.getFirstEventId());
                outputStream.writeByte(extension.getFirstErrorId());
                outputStream.writePad(20);
            }
            else {
                outputStream.writeByte((byte)0);
                outputStream.writePad(23);
            }
        }
    }

    private static boolean isKeyGraphicsExtension(String name) {
        switch (name) {
            case "DRI3":
            case "Present":
            case "MIT-SHM":
            case "GLX":
            case "BIG-REQUESTS":
            case "SYNC":
            case "RANDR":
            case "Composite":
            case "XInputExtension":
            case "SHAPE":
                return true;
            default:
                return false;
        }
    }
}
