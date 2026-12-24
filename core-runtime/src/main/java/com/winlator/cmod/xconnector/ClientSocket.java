package com.winlator.cmod.xconnector;

import androidx.annotation.Keep;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;

public class ClientSocket {
    public final int fd;
    private final ArrayDeque<Integer> ancillaryFds = new ArrayDeque<>();
    private boolean ancillaryClosed;
    private volatile boolean writeFailed = false;

    private static final class NativeLibrary {
        static {
            System.loadLibrary("winlator");
        }

        private static void ensureLoaded() {}
    }

    public ClientSocket(int fd) {
        this(fd, true);
    }

    protected ClientSocket(int fd, boolean loadNativeLibrary) {
        if (loadNativeLibrary) NativeLibrary.ensureLoaded();
        this.fd = fd;
    }

    public boolean isWriteFailed() {
        return writeFailed;
    }

    public synchronized boolean hasAncillaryFds() {
        return !ancillaryFds.isEmpty();
    }

    public synchronized int getAncillaryFd() {
        return hasAncillaryFds() ? ancillaryFds.poll() : -1;
    }

    @Keep
    public synchronized void addAncillaryFd(int ancillaryFd) {
        if (ancillaryClosed) XConnectorEpoll.closeFd(ancillaryFd);
        else ancillaryFds.add(ancillaryFd);
    }

    synchronized void closeAncillaryFds() {
        ancillaryClosed = true;
        while (!ancillaryFds.isEmpty()) XConnectorEpoll.closeFd(ancillaryFds.remove());
    }

    public int read(ByteBuffer data) throws IOException {
        int position = data.position();
        int bytesRead = read(fd, data, position, data.remaining());
        if (bytesRead > 0) {
            data.position(position + bytesRead);
            return bytesRead;
        }
        else if (bytesRead == 0) {
            return -1;
        }
        else throw new IOException("Failed to read data.");
    }

    public void write(ByteBuffer data) throws IOException {
        if (writeFailed) {
            throw new IOException("Client socket previously failed write.");
        }
        int bytesWritten = writeNative(fd, data, data.limit());
        if (bytesWritten >= 0) {
            data.position(bytesWritten);
        }
        else {
            writeFailed = true;
            throw new IOException("Failed to write data (timeout or disconnected).");
        }
    }

    public int recvAncillaryMsg(ByteBuffer data) throws IOException {
        int position = data.position();
        int bytesRead = recvAncillaryMsg(fd, data, position, data.remaining());
        if (bytesRead > 0) {
            data.position(position + bytesRead);
            return bytesRead;
        }
        else if (bytesRead == 0) {
            return -1;
        }
        else throw new IOException("Failed to receive ancillary messages.");
    }

    public void sendAncillaryMsg(ByteBuffer data, int ancillaryFd) throws IOException {
        if (writeFailed) {
            throw new IOException("Client socket previously failed write.");
        }
        int bytesSent = sendAncillaryMsgNative(fd, data, data.limit(), ancillaryFd);
        if (bytesSent >= 0) {
            data.position(bytesSent);
        }
        else {
            writeFailed = true;
            throw new IOException("Failed to send ancillary messages.");
        }
    }

    protected int writeNative(int fd, ByteBuffer data, int length) {
        return write(fd, data, length);
    }

    protected int sendAncillaryMsgNative(int clientFd, ByteBuffer data, int length, int ancillaryFd) {
        return sendAncillaryMsg(clientFd, data, length, ancillaryFd);
    }

    private native int read(int fd, ByteBuffer data, int offset, int length);

    private native int write(int fd, ByteBuffer data, int length);

    private native int recvAncillaryMsg(int clientFd, ByteBuffer data, int offset, int length);

    private native int sendAncillaryMsg(int clientFd, ByteBuffer data, int length, int ancillaryFd);
}
