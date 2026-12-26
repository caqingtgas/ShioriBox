package com.winlator.cmod.xserver.extensions;

import com.winlator.cmod.core.Callback;
import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.renderer.GPUImage;

import static com.winlator.cmod.xserver.XClientRequestHandler.RESPONSE_CODE_SUCCESS;

import com.winlator.cmod.sysvshm.SysVSharedMemory;
import com.winlator.cmod.xconnector.XConnectorEpoll;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;
import com.winlator.cmod.xserver.Drawable;
import com.winlator.cmod.xserver.Pixmap;
import com.winlator.cmod.xserver.Visual;
import com.winlator.cmod.xserver.Window;
import com.winlator.cmod.xserver.XClient;
import com.winlator.cmod.xserver.XLock;
import com.winlator.cmod.xserver.XServer;
import com.winlator.cmod.xserver.errors.BadAlloc;
import com.winlator.cmod.xserver.errors.BadDrawable;
import com.winlator.cmod.xserver.errors.BadIdChoice;
import com.winlator.cmod.xserver.errors.BadImplementation;
import com.winlator.cmod.xserver.errors.BadWindow;
import com.winlator.cmod.xserver.errors.XRequestError;

import java.io.IOException;
import java.nio.ByteBuffer;

public class DRI3Extension implements Extension {
    public static final byte MAJOR_OPCODE = -102;
    private final Callback<Drawable> onDestroyDrawableListener = (drawable) -> {
        ByteBuffer data = drawable.getData();
        if (data != null) SysVSharedMemory.unmapSHMSegment(data, data.capacity());
    };

    private static abstract class ClientOpcodes {
        private static final byte QUERY_VERSION = 0;
        private static final byte OPEN = 1;
        private static final byte PIXMAP_FROM_BUFFER = 2;
        private static final byte PIXMAP_FROM_BUFFERS = 7;
    }

    @Override
    public String getName() {
        return "DRI3";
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

    private void queryVersion(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        inputStream.skip(8);
        XServerTelemetry.log("DRI3", "queryVersion seq=" + (client.getSequenceNumber() & 0xFFFF) + " -> 1.0");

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

    private void open(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int drawableId = inputStream.readInt();
        inputStream.skip(4);
        XServerTelemetry.log("DRI3", "open drawableId=" + drawableId);

        Drawable drawable = client.xServer.drawableManager.getDrawable(drawableId);
        if (drawable == null) throw new BadDrawable(drawableId);

        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(RESPONSE_CODE_SUCCESS);
            outputStream.writeByte((byte)0);
            outputStream.writeShort(client.getSequenceNumber());
            outputStream.writeInt(0);
            outputStream.writePad(24);
        }
    }

    private void pixmapFromBuffer(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int pixmapId = inputStream.readInt();
        int windowId = inputStream.readInt();
        int size = inputStream.readInt();
        short width = inputStream.readShort();
        short height = inputStream.readShort();
        short stride = inputStream.readShort();
        byte depth = inputStream.readByte();
        inputStream.skip(1);
        int fd = inputStream.getAncillaryFd();

        XServerTelemetry.log("DRI3", "pixmapFromBuffer pixmapId=" + pixmapId + " winId=" + windowId +
            " size=" + width + "x" + height + " stride=" + stride + " offset=0" +
            " depth=" + depth + " modifiers=0 fd=" + fd + " bufSize=" + size);

        Window window = client.xServer.windowManager.getWindow(windowId);
        if (window == null) {
            if (fd >= 0) XConnectorEpoll.closeFd(fd);
            throw new BadWindow(windowId);
        }

        Pixmap pixmap = client.xServer.pixmapManager.getPixmap(pixmapId);
        if (pixmap != null) {
            if (fd >= 0) XConnectorEpoll.closeFd(fd);
            throw new BadIdChoice(pixmapId);
        }

        pixmapFromFd(client, pixmapId, width, height, stride, 0, depth, fd, size);
    }

    private void pixmapFromBuffers(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int pixmapId = inputStream.readInt();
        int windowId = inputStream.readInt();
        inputStream.skip(4);
        short width = inputStream.readShort();
        short height = inputStream.readShort();
        int stride = inputStream.readInt();
        int offset = inputStream.readInt();
        inputStream.skip(24);
        byte depth = inputStream.readByte();
        inputStream.skip(3);
        long modifiers = inputStream.readLong();
        int fd = inputStream.getAncillaryFd();

        XServerTelemetry.log("DRI3", "pixmapFromBuffers pixmapId=" + pixmapId + " winId=" + windowId +
            " size=" + width + "x" + height + " stride=" + stride + " offset=" + offset +
            " depth=" + depth + " modifiers=" + modifiers + " fd=" + fd);

        Window window = client.xServer.windowManager.getWindow(windowId);
        if (window == null) {
            if (fd >= 0) XConnectorEpoll.closeFd(fd);
            throw new BadWindow(windowId);
        }
        Pixmap pixmap = client.xServer.pixmapManager.getPixmap(pixmapId);
        if (pixmap != null) {
            if (fd >= 0) XConnectorEpoll.closeFd(fd);
            throw new BadIdChoice(pixmapId);
        }

        long size = (long)stride * height;

        if (modifiers == GPUImage.DRI3_AHB) {
            pixmapFromHardwareBuffer(client, pixmapId, width, height, depth, fd);
        }
        else if (modifiers == 1274) {
            pixmapFromFd(client, pixmapId, width, height, stride, offset, depth, fd, size);
        }
        else {
            XServerTelemetry.log("DRI3", "WARN unknown modifiers=" + modifiers +
                " pixmapId=" + pixmapId + " winId=" + windowId +
                " size=" + width + "x" + height + " fd=" + fd + " (closing fd)");
            if (fd >= 0) XConnectorEpoll.closeFd(fd);
            throw new BadAlloc();
        }
    }

    private Visual resolveVisual(XClient client, byte depth) {
        Visual visual = client.xServer.pixmapManager.getVisualForDepth(depth);
        if (visual == null && (depth == 24 || depth == 32)) {
            visual = client.xServer.drawableManager.getVisual();
        }
        return visual;
    }

    private void pixmapFromHardwareBuffer(XClient client, int pixmapId, short width, short height, byte depth, int fd) throws IOException, XRequestError {
        try {
            if (fd < 0 || width <= 0 || height <= 0) {
                XServerTelemetry.log("DRI3", "pixmapFromHardwareBuffer invalid params pixmapId=" + pixmapId +
                    " size=" + width + "x" + height + " fd=" + fd);
                throw new BadAlloc();
            }
            GPUImage gpuImage = new GPUImage(fd, GPUImage.DRI3_AHB);
            if (!gpuImage.isValid() || gpuImage.getStride() <= 0 ||
                gpuImage.getWidth() < width || gpuImage.getHeight() < height) {
                XServerTelemetry.log("DRI3", "pixmapFromHardwareBuffer failed pixmapId=" + pixmapId +
                    " reqSize=" + width + "x" + height +
                    " ahbSize=" + gpuImage.getWidth() + "x" + gpuImage.getHeight() +
                    " stride=" + gpuImage.getStride() +
                    " valid=" + gpuImage.isValid() + " fd=" + fd);
                gpuImage.destroy();
                throw new BadAlloc();
            }
            Visual visual = resolveVisual(client, depth);
            // X11 geometry is logical. The descriptor's pitch is used only for CPU rows.
            Drawable drawable = client.xServer.drawableManager.createImportedDrawable(pixmapId, width, height, visual);
            if (drawable == null) {
                XServerTelemetry.log("DRI3", "pixmapFromHardwareBuffer createDrawable null pixmapId=" + pixmapId);
                gpuImage.destroy();
                throw new BadIdChoice(pixmapId);
            }
            drawable.setTexture(gpuImage);
            XServerTelemetry.logFirst("DRI3-AHB", "logical=" + width + "x" + height
                + " ahb=" + gpuImage.getWidth() + "x" + gpuImage.getHeight()
                + " stride=" + gpuImage.getStride() + " modifier=" + gpuImage.getModifier()
                + " format=" + gpuImage.getBufferFormat() + " usage=0x" + Long.toHexString(gpuImage.getUsage()), 8);
            Pixmap pixmap = client.xServer.pixmapManager.createPixmap(drawable);
            if (pixmap != null) {
                client.registerAsOwnerOfResource(pixmap);
            } else {
                client.xServer.drawableManager.removeDrawable(pixmapId);
                throw new BadIdChoice(pixmapId);
            }
        }
        finally {
            if (fd >= 0) XConnectorEpoll.closeFd(fd);
        }
    }

    private void pixmapFromFd(XClient client, int pixmapId, short width, short height, int stride, int offset, byte depth, int fd, long size) throws IOException, XRequestError {
        try {
            if (fd < 0 || width <= 0 || height <= 0 || stride < width * 4 || (stride & 3) != 0
                    || stride / 4 > Short.MAX_VALUE || size < (long)stride * height || size > Integer.MAX_VALUE) {
                XServerTelemetry.log("DRI3", "pixmapFromFd invalid params pixmapId=" + pixmapId +
                    " size=" + width + "x" + height + " stride=" + stride + " bufSize=" + size + " fd=" + fd);
                throw new BadAlloc();
            }
            ByteBuffer buffer = SysVSharedMemory.mapSHMSegment(fd, size, offset, true);
            if (buffer == null) {
                XServerTelemetry.log("DRI3", "pixmapFromFd mapSHMSegment failed pixmapId=" + pixmapId +
                    " bufSize=" + size + " offset=" + offset + " fd=" + fd);
                throw new BadAlloc();
            }

            Visual visual = resolveVisual(client, depth);
            Drawable drawable = client.xServer.drawableManager.createImportedDrawable(pixmapId, width, height, visual);
            if (drawable == null) {
                SysVSharedMemory.unmapSHMSegment(buffer, buffer.capacity());
                throw new BadIdChoice(pixmapId);
            }
            drawable.setData(buffer, (short)(stride / 4));
            drawable.setTexture(null);
            drawable.setOnDestroyListener(onDestroyDrawableListener);
            Pixmap pixmap = client.xServer.pixmapManager.createPixmap(drawable);
            if (pixmap != null) {
                client.registerAsOwnerOfResource(pixmap);
            } else {
                client.xServer.drawableManager.removeDrawable(pixmapId);
                throw new BadIdChoice(pixmapId);
            }
        }
        finally {
            if (fd >= 0) XConnectorEpoll.closeFd(fd);
        }
    }

    @Override
    public void handleRequest(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int opcode = client.getRequestData();
        switch (opcode) {
            case ClientOpcodes.QUERY_VERSION :
                queryVersion(client, inputStream, outputStream);
                break;
            case ClientOpcodes.OPEN :
                try (XLock lock = client.xServer.lock(XServer.Lockable.DRAWABLE_MANAGER)) {
                    open(client, inputStream, outputStream);
                }
                break;
            case ClientOpcodes.PIXMAP_FROM_BUFFER:
                try (XLock lock = client.xServer.lock(XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.PIXMAP_MANAGER, XServer.Lockable.DRAWABLE_MANAGER)) {
                    pixmapFromBuffer(client, inputStream, outputStream);
                }
                break;
            case ClientOpcodes.PIXMAP_FROM_BUFFERS:
                try (XLock lock = client.xServer.lock(XServer.Lockable.WINDOW_MANAGER, XServer.Lockable.PIXMAP_MANAGER, XServer.Lockable.DRAWABLE_MANAGER)) {
                    pixmapFromBuffers(client, inputStream, outputStream);
                }
                break;
            default:
                throw new BadImplementation();
        }
    }
}
