package com.winlator.cmod.xserver.extensions;

import static com.winlator.cmod.xserver.XClientRequestHandler.RESPONSE_CODE_SUCCESS;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xconnector.XStreamLock;
import com.winlator.cmod.xserver.Drawable;
import com.winlator.cmod.xserver.GraphicsContext;
import com.winlator.cmod.xserver.XClient;
import com.winlator.cmod.xserver.XLock;
import com.winlator.cmod.xserver.XServer;
import com.winlator.cmod.xserver.errors.BadDrawable;
import com.winlator.cmod.xserver.errors.BadGraphicsContext;
import com.winlator.cmod.xserver.errors.BadImplementation;
import com.winlator.cmod.xserver.errors.BadSHMSegment;
import com.winlator.cmod.xserver.errors.BadValue;
import com.winlator.cmod.xserver.errors.XRequestError;
import com.winlator.cmod.xserver.events.ShmCompletion;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class MITSHMExtension implements Extension {
    public static final byte MAJOR_OPCODE = -101;
    private int putImageCount = 0;

    private static abstract class ClientOpcodes {
        private static final byte QUERY_VERSION = 0;
        private static final byte ATTACH = 1;
        private static final byte DETACH = 2;
        private static final byte PUT_IMAGE = 3;
    }

    @Override
    public String getName() {
        return "MIT-SHM";
    }

    @Override
    public byte getMajorOpcode() {
        return MAJOR_OPCODE;
    }

    @Override
    public byte getFirstErrorId() {
        return Byte.MIN_VALUE;
    }

    @Override
    public byte getFirstEventId() {
        return 64;
    }

    public static void writeQueryVersionReply(short sequenceNumber, XOutputStream outputStream) throws IOException {
        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(RESPONSE_CODE_SUCCESS);
            outputStream.writeByte((byte)0);
            outputStream.writeShort(sequenceNumber);
            outputStream.writeInt(0);
            outputStream.writeShort((short)1);
            outputStream.writeShort((short)1);
            outputStream.writeShort((short)0);
            outputStream.writeShort((short)0);
            outputStream.writeByte((byte)0);
            outputStream.writePad(15);
        }
    }

    private static void queryVersion(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        XServerTelemetry.log("MIT-SHM", "queryVersion seq=" + (client.getSequenceNumber() & 0xFFFF) + " -> 1.1 sharedPixmaps=false");
        writeQueryVersionReply(client.getSequenceNumber(), outputStream);
    }

    private static void attach(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int xid = inputStream.readInt();
        int shmid = inputStream.readInt();
        inputStream.skip(4);
        client.xServer.getSHMSegmentManager().attach(xid, shmid);
        ByteBuffer mapped = client.xServer.getSHMSegmentManager().getData(xid);
        XServerTelemetry.log("MIT-SHM", "attach xid=0x" + Integer.toHexString(xid) +
            " shmid=" + shmid + " size=" + (mapped != null ? mapped.capacity() : -1));
    }

    private static void detach(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int xid = inputStream.readInt();
        client.xServer.getSHMSegmentManager().detach(xid);
        XServerTelemetry.log("MIT-SHM", "detach xid=0x" + Integer.toHexString(xid));
    }

    private void putImage(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int drawableId = inputStream.readInt();
        int gcId = inputStream.readInt();
        short totalWidth = inputStream.readShort();
        short totalHeight = inputStream.readShort();
        short srcX = inputStream.readShort();
        short srcY = inputStream.readShort();
        short srcWidth = inputStream.readShort();
        short srcHeight = inputStream.readShort();
        short dstX = inputStream.readShort();
        short dstY = inputStream.readShort();
        byte depth = inputStream.readByte();
        byte format = inputStream.readByte();
        boolean sendEvent = inputStream.readByte() != 0;
        inputStream.skip(1);
        int shmseg = inputStream.readInt();
        int offset = inputStream.readInt();

        Drawable drawable = client.xServer.drawableManager.getDrawable(drawableId);
        if (drawable == null) throw new BadDrawable(drawableId);

        GraphicsContext graphicsContext = client.xServer.graphicsContextManager.getGraphicsContext(gcId);
        if (graphicsContext == null) throw new BadGraphicsContext(gcId);

        ByteBuffer data = client.xServer.getSHMSegmentManager().getData(shmseg);
        if (data == null) throw new BadSHMSegment(shmseg);

        if (offset < 0 || offset >= data.capacity()) {
            XServerTelemetry.log("MIT-SHM", "putImage BadValue offset=" + offset +
                " capacity=" + data.capacity() + " shmseg=" + shmseg);
            throw new BadValue(offset);
        }

        if (totalWidth <= 0 || totalHeight <= 0 || srcWidth <= 0 || srcHeight <= 0 ||
            srcX < 0 || srcY < 0 || srcX + srcWidth > totalWidth || srcY + srcHeight > totalHeight) {
            XServerTelemetry.log("MIT-SHM", "putImage BadValue rect total=" + totalWidth + "x" + totalHeight +
                " src=(" + srcX + "," + srcY + "," + srcWidth + "x" + srcHeight + ")");
            throw new BadValue(srcWidth);
        }

        int availableBytes = data.capacity() - offset;
        if (depth == 24 || depth == 32) {
            long requiredBytes = ((long)(srcY + srcHeight - 1) * totalWidth + (srcX + srcWidth)) * 4L;
            if (requiredBytes > availableBytes) {
                XServerTelemetry.log("MIT-SHM", "putImage BadValue OOB required=" + requiredBytes +
                    " available=" + availableBytes + " offset=" + offset);
                throw new BadValue(offset);
            }
        } else if (depth == 1) {
            long rowBytes = (((long)srcWidth + 31L) >> 5) << 2;
            long requiredBytes = rowBytes * srcHeight;
            if (requiredBytes > availableBytes) {
                XServerTelemetry.log("MIT-SHM", "putImage BadValue bitmap OOB required=" + requiredBytes +
                    " available=" + availableBytes + " offset=" + offset);
                throw new BadValue(offset);
            }
        }

        if (graphicsContext.getFunction() != GraphicsContext.Function.COPY) {
            throw new UnsupportedOperationException("GC Function other than COPY is not supported.");
        }

        ByteBuffer imageData = data;
        if (offset > 0) {
            ByteBuffer dup = data.duplicate();
            dup.position(offset);
            imageData = dup.slice().order(ByteOrder.LITTLE_ENDIAN);
        }

        drawable.drawImage(srcX, srcY, dstX, dstY, srcWidth, srcHeight, depth, imageData, totalWidth, totalHeight);

        putImageCount++;
        if (putImageCount <= 5 || putImageCount % 120 == 0) {
            XServerTelemetry.log("MIT-SHM", "putImage #" + putImageCount +
                " drawable=" + drawableId + " total=" + totalWidth + "x" + totalHeight +
                " src=(" + srcX + "," + srcY + "," + srcWidth + "x" + srcHeight + ")" +
                " dst=(" + dstX + "," + dstY + ") depth=" + depth + " fmt=" + format +
                " shmseg=" + shmseg + " offset=" + offset + " sendEvent=" + sendEvent);
        }

        if (sendEvent) {
            client.sendEvent(new ShmCompletion(getFirstEventId(), drawableId, ClientOpcodes.PUT_IMAGE, MITSHMExtension.MAJOR_OPCODE, shmseg, offset));
        }
    }

    @Override
    public void handleRequest(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int opcode = client.getRequestData();
        switch (opcode) {
            case ClientOpcodes.QUERY_VERSION :
                queryVersion(client, inputStream, outputStream);
                break;
            case ClientOpcodes.ATTACH :
                try (XLock lock = client.xServer.lock(XServer.Lockable.SHMSEGMENT_MANAGER)) {
                    attach(client, inputStream, outputStream);
                }
                break;
            case ClientOpcodes.DETACH :
                try (XLock lock = client.xServer.lock(XServer.Lockable.SHMSEGMENT_MANAGER)) {
                    detach(client, inputStream, outputStream);
                }
                break;
            case ClientOpcodes.PUT_IMAGE :
                try (XLock lock = client.xServer.lock(XServer.Lockable.SHMSEGMENT_MANAGER, XServer.Lockable.DRAWABLE_MANAGER, XServer.Lockable.GRAPHIC_CONTEXT_MANAGER)) {
                    putImage(client, inputStream, outputStream);
                }
                break;
            default:
                throw new BadImplementation();
        }
    }
}
