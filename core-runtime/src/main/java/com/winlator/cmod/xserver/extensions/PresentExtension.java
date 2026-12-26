package com.winlator.cmod.xserver.extensions;

import static com.winlator.cmod.xserver.XClientRequestHandler.RESPONSE_CODE_SUCCESS;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.renderer.PresentationMetrics;
import com.winlator.cmod.xconnector.Client;
import com.winlator.cmod.xconnector.XConnectorEpoll;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;
import com.winlator.cmod.xserver.Bitmask;
import com.winlator.cmod.xserver.Drawable;
import com.winlator.cmod.xserver.Pixmap;
import com.winlator.cmod.xserver.Window;
import com.winlator.cmod.xserver.XResource;
import com.winlator.cmod.xserver.XResourceManager;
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
import java.util.HashMap;
import java.util.Map;

public class PresentExtension implements Extension, XResourceManager.OnResourceLifecycleListener {
    public static final byte MAJOR_OPCODE = -103;
    private static final int FAKE_INTERVAL = 1000000 / 60;
    public enum Kind {PIXMAP, MSC_NOTIFY}
    public enum Mode {COPY, FLIP, SKIP}
    private final Map<Integer, Event> events = new HashMap<>();
    private volatile Event[] subscriptions = new Event[0];
    private final PresentPipeline pipeline = new PresentPipeline();
    private static final int OPTION_COPY = 1 << 1;

    public interface Display {
        boolean isSurfaceActive();
        void requestPresentation();
        void queuePresentationEvent(Runnable action);
    }

    public void onGlFrame(Display display) { pipeline.onGlFrame(display); }
    public void bindingFailed(Drawable target) { pipeline.bindingFailed(target); }
    public void onSurfaceDetached(Display display) { pipeline.onDetach(display); }
    public void onGlContextChanged() { pipeline.retryFaultedRetirements(); }
    public PresentationMetrics getMetrics() { return pipeline.metrics; }
    public static void executeCopy(Runnable work) { PresentPipeline.COPIES.execute(work); }

    public void removeClient(XClient client) {
        synchronized (events) {
            if (events.values().removeIf(event -> event.client == client)) refreshSubscriptions();
        }
    }

    @Override public void onFreeResource(XResource resource) {
        synchronized (events) {
            if (events.values().removeIf(event -> event.window == resource)) refreshSubscriptions();
        }
    }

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

    // Allocate only when the subscription set changes, never per frame or during socket I/O.
    private void refreshSubscriptions() {
        subscriptions = events.values().toArray(new Event[0]);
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

    private void presentPixmap(XClient client, XInputStream inputStream) throws XRequestError {
        long arrival = System.nanoTime();
        int windowId = inputStream.readInt();
        int pixmapId = inputStream.readInt();
        int serial = inputStream.readInt();
        int validRegion = inputStream.readInt();
        int updateRegion = inputStream.readInt();
        short xOff = inputStream.readShort();
        short yOff = inputStream.readShort();
        inputStream.skip(4); // target CRTC
        int waitFence = inputStream.readInt();
        int idleFence = inputStream.readInt();
        int options = inputStream.readInt();
        inputStream.skip(client.getRemainingRequestLength());
        boolean whole = validRegion == 0 && updateRegion == 0 && (options & OPTION_COPY) == 0;

        XServer server = client.xServer;
        SyncExtension sync = server.getExtension(SyncExtension.MAJOR_OPCODE);
        Runnable trigger = idleFence == 0 || sync == null ? null : sync.idleTrigger(idleFence);
        Client connection = client.getConnectionClient();
        XConnectorEpoll connector = connection == null ? null : connection.getEpollConnector();
        PresentPipeline.Frame frame;
        long lockStart = System.nanoTime();
        try (XLock ignored = server.lock(XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.PIXMAP_MANAGER)) {
            pipeline.metrics.lockWait(System.nanoTime() - lockStart);
            Window window = server.windowManager.getWindow(windowId);
            if (window == null) throw new BadWindow(windowId);
            Pixmap pixmap = server.pixmapManager.getPixmap(pixmapId);
            if (pixmap == null) throw new BadPixmap(pixmapId);
            Drawable content = window.getContent();
            if (content == null || pixmap.drawable == null) throw new BadMatch();
            int dst = content.visual != null ? content.visual.depth : 24;
            int src = pixmap.drawable.visual != null ? pixmap.drawable.visual.depth : 24;
            if (dst != src && !((dst == 24 || dst == 32) && (src == 24 || src == 32))) throw new BadMatch();

            Event[] listeners = subscriptions;
            // A client may itself send TriggerFence after Present. Keep that connection readable.
            boolean paused = waitFence == 0 && connector != null && connector.pauseClient(connection, () -> {});
            pipeline.metrics.arrived(arrival);
            frame = pipeline.new Frame(content, pixmap, server.getRenderer(), xOff, yOff, arrival, mode -> {
                try {
                    long ust = System.nanoTime() / 1000;
                    for (Event e : listeners) {
                        if (e.window != window || !e.mask.isSet(PresentCompleteNotify.getEventMask())) continue;
                        e.client.sendEvent(new PresentCompleteNotify(e.id, window, serial, Kind.PIXMAP, mode,
                            ust, ust / FAKE_INTERVAL));
                    }
                } finally {
                    if (paused) connector.resumeClient(connection);
                }
                Runnable listener = content.getOnDrawListener();
                if (mode == Mode.FLIP && listener != null) listener.run();
            }, () -> {
                if (trigger != null) trigger.run();
                for (Event e : listeners) {
                    if (e.window != window || !e.mask.isSet(PresentIdleNotify.getEventMask())) continue;
                    e.client.sendEvent(new PresentIdleNotify(e.id, window, pixmap, serial, idleFence));
                }
            });
        }

        if (waitFence != 0 && sync != null) {
            try {
                sync.afterPresentFence(waitFence, () -> frame.submit(whole), frame::skip);
            } catch (XRequestError e) {
                frame.skip();
                throw e;
            }
        } else frame.submit(whole);
    }

    private void selectInput(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int eventId = inputStream.readInt();
        int windowId = inputStream.readInt();
        Bitmask mask = new Bitmask(inputStream.readInt());

        try (XLock ignored = client.xServer.lock(XServer.Lockable.WINDOW_MANAGER)) {
            Window window = client.xServer.windowManager.getWindow(windowId);
            if (window == null) throw new BadWindow(windowId);
            synchronized (events) {
                Event event = events.get(eventId);
                if (event != null && (event.window != window || event.client != client)) throw new BadMatch();
                if (mask.isEmpty()) events.remove(eventId);
                else {
                    Event next = new Event();
                    next.id = eventId;
                    next.window = window;
                    next.client = client;
                    next.mask = mask;
                    events.put(eventId, next);
                }
                refreshSubscriptions();
            }
        }
        // Allocate/migrate the writable backing lazily on the copy worker. A pure scan-out
        // window needs neither two extra AHBs nor a full-frame migration on SelectInput.
    }

    @Override
    public void handleRequest(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int opcode = client.getRequestData();

        switch (opcode) {
            case ClientOpcodes.QUERY_VERSION :
                queryVersion(client, inputStream, outputStream);
                break;
            case ClientOpcodes.PRESENT_PIXMAP:
                presentPixmap(client, inputStream);
                break;
            case ClientOpcodes.SELECT_INPUT:
                selectInput(client, inputStream, outputStream);
                break;
            case ClientOpcodes.QUERY_CAPABILITIES:
                queryCapabilities(client, inputStream, outputStream);
                break;
            default:
                throw new BadImplementation();
        }
    }
}
