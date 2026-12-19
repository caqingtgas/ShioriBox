package com.winlator.cmod.xserver.extensions;

import static com.winlator.cmod.xserver.XClientRequestHandler.RESPONSE_CODE_SUCCESS;

import android.util.SparseArray;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.renderer.GPUImage;
import com.winlator.cmod.renderer.Texture;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;
import com.winlator.cmod.xserver.Bitmask;
import com.winlator.cmod.xserver.Drawable;
import com.winlator.cmod.xserver.Pixmap;
import com.winlator.cmod.xserver.Window;
import com.winlator.cmod.xserver.XClient;
import com.winlator.cmod.xserver.XLock;
import com.winlator.cmod.xserver.XServer;
import com.winlator.cmod.xserver.errors.BadImplementation;
import com.winlator.cmod.xserver.errors.BadMatch;
import com.winlator.cmod.xserver.errors.BadPixmap;
import com.winlator.cmod.xserver.errors.BadWindow;
import com.winlator.cmod.xserver.errors.XRequestError;
import com.winlator.cmod.xserver.events.PresentCompleteNotify;
import com.winlator.cmod.xserver.events.PresentIdleNotify;

import java.io.IOException;

public class PresentExtension implements Extension {
    public static final byte MAJOR_OPCODE = -103;
    private static final int FAKE_INTERVAL = 1000000 / 60;
    public enum Kind {PIXMAP, MSC_NOTIFY}
    public enum Mode {COPY, FLIP, SKIP}
    private final SparseArray<Event> events = new SparseArray<>();
    private SyncExtension syncExtension;
    private int presentCount = 0;

    private static abstract class ClientOpcodes {
        private static final byte QUERY_VERSION = 0;
        private static final byte PRESENT_PIXMAP = 1;
        private static final byte SELECT_INPUT = 3;
        private static final byte QUERY_CAPABILITIES = 4;
    }

    private static class Event {
        private Window window;
        private XClient client;
        private int id;
        private Bitmask mask;
    }

    @Override
    public String getName() {
        return "Present";
    }

    @Override
    public byte getMajorOpcode() {
        return MAJOR_OPCODE;
    }

    @Override
    public byte getFirstErrorId() {
        return 0;
    }

    @Override
    public byte getFirstEventId() {
        return 0;
    }

    private void sendIdleNotify(Window window, Pixmap pixmap, int serial, int idleFence) {
        if (idleFence != 0 && syncExtension != null) syncExtension.setTriggered(idleFence);

        synchronized (events) {
            for (int i = 0; i < events.size(); i++) {
                Event event = events.valueAt(i);
                if (event.window == window && event.mask.isSet(PresentIdleNotify.getEventMask())) {
                    event.client.sendEvent(new PresentIdleNotify(event.id, window, pixmap, serial, idleFence));
                }
            }
        }
    }

    private void sendCompleteNotify(Window window, int serial, Kind kind, Mode mode, long ust, long msc) {
        synchronized (events) {
            for (int i = 0; i < events.size(); i++) {
                Event event = events.valueAt(i);
                if (event.window == window && event.mask.isSet(PresentCompleteNotify.getEventMask())) {
                    event.client.sendEvent(new PresentCompleteNotify(event.id, window, serial, kind, mode, ust, msc));
                }
            }
        }
    }

    private static void queryVersion(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        inputStream.skip(8);
        XServerTelemetry.log("Present", "queryVersion seq=" + (client.getSequenceNumber() & 0xFFFF) + " -> 1.0");

        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(RESPONSE_CODE_SUCCESS);
            outputStream.writeByte((byte)0);
            outputStream.writeShort(client.getSequenceNumber());
            outputStream.writeInt(0);
            outputStream.writeInt(1);
            outputStream.writeInt(0);
            outputStream.writePad(16);
        }
    }

    private static void queryCapabilities(XClient client, XInputStream inputStream, XOutputStream outputStream)
            throws IOException, XRequestError {
        int windowId = inputStream.readInt();
        inputStream.skip(client.getRemainingRequestLength());
        // The embedded server exposes window targets, not RandR CRTCs.
        try (XLock lock = client.xServer.lock(XServer.Lockable.WINDOW_MANAGER)) {
            if (client.xServer.windowManager.getWindow(windowId) == null) throw new BadWindow(windowId);
        }
        writeCapabilitiesReply(client.getSequenceNumber(), outputStream);
        XServerTelemetry.log("Present", "queryCapabilities winId=" + windowId +
            " seq=" + (client.getSequenceNumber() & 0xFFFF) + " capabilities=0");
    }

    static void writeCapabilitiesReply(short sequenceNumber, XOutputStream outputStream) throws IOException {
        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(RESPONSE_CODE_SUCCESS);
            outputStream.writeByte((byte)0);
            outputStream.writeShort(sequenceNumber);
            outputStream.writeInt(0);
            outputStream.writeInt(0);
            outputStream.writePad(20);
        }
    }

    private void presentPixmap(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int windowId = inputStream.readInt();
        int pixmapId = inputStream.readInt();
        int serial = inputStream.readInt();
        inputStream.skip(8);
        short xOff = inputStream.readShort();
        short yOff = inputStream.readShort();
        inputStream.skip(8);
        int idleFence = inputStream.readInt();
        inputStream.skip(client.getRemainingRequestLength());

        final Window window = client.xServer.windowManager.getWindow(windowId);
        if (window == null) throw new BadWindow(windowId);

        final Pixmap pixmap = client.xServer.pixmapManager.getPixmap(pixmapId);
        if (pixmap == null) throw new BadPixmap(pixmapId);

        Drawable content = window.getContent();
        if (content == null || pixmap.drawable == null) {
            XServerTelemetry.log("Present", "BadMatch null drawable winId=" + windowId + " pixmapId=" + pixmapId);
            throw new BadMatch();
        }
        int contentDepth = content.visual != null ? content.visual.depth : 24;
        int pixmapDepth = pixmap.drawable.visual != null ? pixmap.drawable.visual.depth : 24;
        boolean depthCompat = (contentDepth == pixmapDepth) ||
            ((contentDepth == 24 || contentDepth == 32) && (pixmapDepth == 24 || pixmapDepth == 32));
        if (!depthCompat) {
            XServerTelemetry.log("Present", "BadMatch depth mismatch winDepth=" + contentDepth + " pixmapDepth=" + pixmapDepth);
            throw new BadMatch();
        }

        long ust = System.nanoTime() / 1000;
        long msc = ust / FAKE_INTERVAL;

        synchronized (content.renderLock) {
            final Mode mode;
            if (content.getData() == null || pixmap.drawable.getData() == null) {
                mode = Mode.SKIP;
                XServerTelemetry.log("Present", "SKIP presentPixmap null data winId=" + windowId +
                    " pixmapId=" + pixmapId + " contentData=" + (content.getData() != null) +
                    " pixmapData=" + (pixmap.drawable.getData() != null));
            } else {
                mode = Mode.COPY;
                content.copyArea((short)0, (short)0, xOff, yOff, pixmap.drawable.width, pixmap.drawable.height, pixmap.drawable);
            }
            sendIdleNotify(window, pixmap, serial, idleFence);
            sendCompleteNotify(window, serial, Kind.PIXMAP, mode, ust, msc);
        }

        presentCount++;
        if (presentCount <= 10 || presentCount % 120 == 0) {
            String texType = content.getTexture() != null ? content.getTexture().getClass().getSimpleName() : "null";
            XServerTelemetry.log("Present", "presentPixmap #" + presentCount +
                " winId=" + windowId + " pixmapId=" + pixmapId +
                " size=" + pixmap.drawable.width + "x" + pixmap.drawable.height +
                " contentDepth=" + contentDepth + " pixmapDepth=" + pixmapDepth +
                " texType=" + texType);
        }
    }

    private void selectInput(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int eventId = inputStream.readInt();
        int windowId = inputStream.readInt();
        Bitmask mask = new Bitmask(inputStream.readInt());

        Window window = client.xServer.windowManager.getWindow(windowId);
        if (window == null) throw new BadWindow(windowId);

        Drawable content = window.getContent();
        boolean upgraded = false;
        if (GPUImage.isSupported() && !mask.isEmpty() && content != null && content.width > 0 && content.height > 0) {
            synchronized (content.renderLock) {
                final Texture oldTexture = content.getTexture();
                boolean alreadyMatchingGpuImage = (oldTexture instanceof GPUImage)
                    && ((GPUImage) oldTexture).getWidth() == content.width
                    && ((GPUImage) oldTexture).getHeight() == content.height
                    && ((GPUImage) oldTexture).getVirtualData() != null;
                if (!alreadyMatchingGpuImage) {
                    GPUImage gpuImage = new GPUImage(content.width, content.height);
                    if (gpuImage.getVirtualData() != null) {
                        content.setTexture(gpuImage);
                        upgraded = true;
                        if (oldTexture != null && client.xServer.getRenderer() != null && client.xServer.getRenderer().xServerView != null) {
                            client.xServer.getRenderer().xServerView.queueEvent(oldTexture::destroy);
                        }
                    } else {
                        XServerTelemetry.log("Present", "selectInput GPUImage alloc failed winId=" + windowId +
                            " size=" + content.width + "x" + content.height + ", keeping existing " +
                            (oldTexture != null ? oldTexture.getClass().getSimpleName() : "null"));
                        gpuImage.destroy();
                    }
                }
            }
        }

        XServerTelemetry.log("Present", "selectInput eventId=" + eventId + " winId=" + windowId +
            " mask=0x" + Integer.toHexString(mask.getBits()) +
            " size=" + (content != null ? content.width + "x" + content.height : "null") +
            " gpuUpgraded=" + upgraded +
            " tex=" + (content != null && content.getTexture() != null ? content.getTexture().getClass().getSimpleName() : "null"));

        synchronized (events) {
            Event event = events.get(eventId);
            if (event != null) {
                if (event.window != window || event.client != client) throw new BadMatch();

                if (!mask.isEmpty()) {
                    event.mask = mask;
                }
                else events.remove(eventId);
            }
            else {
                event = new Event();
                event.id = eventId;
                event.window = window;
                event.client = client;
                event.mask = mask;
                events.put(eventId, event);
            }
        }
    }

    @Override
    public void handleRequest(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int opcode = client.getRequestData();
        if (syncExtension == null) syncExtension = client.xServer.getExtension(SyncExtension.MAJOR_OPCODE);

        switch (opcode) {
            case ClientOpcodes.QUERY_VERSION :
                queryVersion(client, inputStream, outputStream);
                break;
            case ClientOpcodes.PRESENT_PIXMAP:
                try (XLock lock = client.xServer.lock(XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.PIXMAP_MANAGER)) {
                    presentPixmap(client, inputStream, outputStream);
                }
                break;
            case ClientOpcodes.SELECT_INPUT:
                try (XLock lock = client.xServer.lock(XServer.Lockable.WINDOW_MANAGER)) {
                    selectInput(client, inputStream, outputStream);
                }
                break;
            case ClientOpcodes.QUERY_CAPABILITIES:
                queryCapabilities(client, inputStream, outputStream);
                break;
            default:
                throw new BadImplementation();
        }
    }
}
