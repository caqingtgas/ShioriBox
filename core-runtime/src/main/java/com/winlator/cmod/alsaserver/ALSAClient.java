package com.winlator.cmod.alsaserver;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.sysvshm.SysVSharedMemory;

import java.nio.ByteBuffer;
import java.util.Arrays;

public class ALSAClient {
    public enum DataType {
        U8(1), S16LE(2), S16BE(2), FLOATLE(4), FLOATBE(4);
        public final byte byteCount;

        DataType(int byteCount) {
            this.byteCount = (byte)byteCount;
        }
    }
    private DataType dataType = DataType.U8;
    private byte channelCount = 2;
    private int sampleRate = 0;
    private int position;
    private int bufferSize;
    private int frameBytes;
    private ByteBuffer sharedBuffer;
    private boolean playing = false;
    private long streamPtr = 0;

    private static final int MAX_WRITES = 16;
    private static final int MAX_STALLS = 3;
    private ByteBuffer pending;
    private boolean prepared, resumeAfterDrain, overflow;
    private int reopens, drainFailures;
    private long acceptedFrames;
    // Last configuration + counters from closed streams, including disconnect/reopen.
    private final long[] totals = new long[6];

    public ALSAClient() {
        this(true);
    }

    ALSAClient(boolean loadNative) {
        if (loadNative) System.loadLibrary("winlator");
    }

    public synchronized void release() {
        closeStream();
        unmapBuffer();
        if (prepared) XServerTelemetry.log("ALSA", getAudioMetricsSummary());
        prepared = playing = resumeAfterDrain = false;
        pending = null;
    }

    private void unmapBuffer() {
        if (sharedBuffer == null) return;
        SysVSharedMemory.unmapSHMSegment(sharedBuffer, sharedBuffer.capacity());
        sharedBuffer = null;
    }

    private void closeStream() {
        if (streamPtr == 0) return;
        if (playing) stop(streamPtr);
        collect(totals);
        close(streamPtr);
        streamPtr = 0;
    }

    private void collect(long[] summary) {
        if (streamPtr == 0) return;
        long[] live = metrics(streamPtr);
        if (live == null) return;
        for (int i = 0; i < 3; i++) summary[i] = live[i];
        for (int i = 3; i < 6; i++) summary[i] += live[i];
    }

    public synchronized String getAudioMetricsSummary() {
        long[] snapshot = totals.clone();
        collect(snapshot);
        return "rate=" + snapshot[0] + " capacityFrames=" + snapshot[1] + " burstFrames=" + snapshot[2]
            + " shortWrites=" + snapshot[3] + " zeroWrites=" + snapshot[4] + " xruns=" + snapshot[5]
            + " reopens=" + reopens + " drainFailures=" + drainFailures + " acceptedFrames=" + acceptedFrames
            + " pendingBytes=" + (pending == null ? 0 : pending.remaining()) + " overflow=" + overflow;
    }

    public synchronized void prepare() {
        if (!prepared) {
            Arrays.fill(totals, 0);
            acceptedFrames = reopens = drainFailures = 0;
        }
        closeStream();
        unmapBuffer();
        position = 0;
        frameBytes = channelCount * dataType.byteCount;
        pending = null;
        prepared = playing = resumeAfterDrain = overflow = false;
        if (!isValidBufferSize()) return;
        prepared = true;
        start();
    }

    public synchronized void start() {
        if (!prepared || playing) return;
        playing = true;
        resumeAfterDrain = false;
        if (streamPtr == 0) openStream();
        else start(streamPtr);
    }

    private void openStream() {
        streamPtr = create(dataType.ordinal(), channelCount, sampleRate, bufferSize);
        if (streamPtr != 0) start(streamPtr);
    }

    public synchronized void stop() {
        if (streamPtr != 0 && playing) stop(streamPtr);
        playing = resumeAfterDrain = false;
        pending = null;
    }

    public synchronized void pause() {
        if (streamPtr != 0 && playing) pause(streamPtr);
        playing = resumeAfterDrain = false;
    }

    public synchronized void drain() {
        if (!prepared || resumeAfterDrain) return;
        if (!playing) start();
        long deadline = System.nanoTime() + 2_000_000_000L;
        // A long series of positive short writes may span several normal write budgets.
        while (pending != null && System.nanoTime() < deadline) {
            int bytes = pending.remaining();
            retryPending();
            if (pending != null && pending.remaining() == bytes) break;
        }
        // requestStop on an AAudio output plays queued frames before reaching STOPPED.
        if (pending != null || streamPtr == 0 || !drainStream(streamPtr)) {
            drainFailures++;
            return;
        }
        playing = false;
        resumeAfterDrain = true;
    }

    public synchronized void writeDataToStream(ByteBuffer data) {
        if (resumeAfterDrain) start();
        if (!playing || !data.hasRemaining()) return;
        try {
            ByteBuffer src = data.slice();
            if (pending == null && src.isDirect()) {
                submit(src);
                if (!src.hasRemaining()) return;
                savePending(src); // Never retain a view into the client's reusable shared memory.
            } else {
                savePending(src);
                if (!overflow) retryPending();
            }
        } finally {
            data.rewind();
        }
    }

    private void savePending(ByteBuffer src) {
        int previous = pending != null ? pending.remaining() : 0;
        long required = previous + (long)src.remaining();
        // A disconnected device cannot apply unbounded back pressure. Close this connection
        // explicitly through ALSARequestHandler if two seconds of PCM cannot be delivered.
        long limit = Math.min(Integer.MAX_VALUE, Math.max(2L * sampleRate * frameBytes, 2L * getBufferSizeInBytes()));
        if (required > limit) {
            overflow = true;
            return;
        }
        if (pending != null && pending.capacity() >= required) {
            pending.compact();
        } else {
            long capacity = pending == null ? required : Math.max(required, 2L * pending.capacity());
            ByteBuffer combined = ByteBuffer.allocateDirect((int)Math.min(capacity, limit));
            if (pending != null) combined.put(pending);
            pending = combined;
        }
        pending.put(src).flip();
    }

    private void retryPending() {
        if (pending == null || !playing) return;
        submit(pending);
        if (!pending.hasRemaining()) pending = null;
    }

    private void submit(ByteBuffer pcm) {
        int stalls = 0;
        boolean retried = false;
        if (streamPtr == 0) openStream();
        for (int i = 0; i < MAX_WRITES && streamPtr != 0 && pcm.remaining() >= frameBytes; i++) {
            int frames = pcm.remaining() / frameBytes;
            // GetDirectBufferAddress ignores position. Each slice starts at the first unwritten frame.
            int written = write(streamPtr, pcm.slice(), frames);
            if (written < 0 || written > frames) {
                closeStream(); // Preserve the SHM mapping, queued bytes and ALSA pointer.
                if (retried) break;
                retried = true;
                reopens++;
                openStream();
            } else if (written == 0) {
                if (++stalls == MAX_STALLS) break;
            } else {
                stalls = 0;
                pcm.position(pcm.position() + written * frameBytes);
                position += written;
                acceptedFrames += written;
            }
        }
    }

    synchronized boolean hasOverflowed() {
        return overflow;
    }

    public synchronized int pointer() {
        retryPending();
        return position;
    }

    public void setDataType(DataType dataType) {
        this.dataType = dataType;
    }

    public void setChannelCount(int channelCount) {
        this.channelCount = (byte)channelCount;
    }

    public void setSampleRate(int sampleRate) {
        this.sampleRate = sampleRate;
    }

    public void setBufferSize(int bufferSize) {
        this.bufferSize = bufferSize;
    }

    public ByteBuffer getSharedBuffer() {
        return sharedBuffer;
    }

    public void setSharedBuffer(ByteBuffer sharedBuffer) {
        this.sharedBuffer = sharedBuffer;
    }

    public DataType getDataType() {
        return dataType;
    }

    public byte getChannelCount() {
        return channelCount;
    }

    public int getSampleRate() {
        return sampleRate;
    }

    public int getBufferSize() {
        return bufferSize;
    }

    public int getBufferSizeInBytes() {
        return bufferSize * frameBytes;
    }

    private boolean isValidBufferSize() {
        return frameBytes > 0 && sampleRate > 0 && bufferSize > 0
            && bufferSize <= Integer.MAX_VALUE / frameBytes;
    }

    public int computeLatencyMillis() {
        return (int)(((float)bufferSize / sampleRate) * 1000);
    }

    native long create(int format, byte channelCount, int sampleRate, int bufferSize);

    native int write(long streamPtr, ByteBuffer buffer, int numFrames);

    native void start(long streamPtr);

    native void stop(long streamPtr);

    native void pause(long streamPtr);

    native void flush(long streamPtr);

    native boolean drainStream(long streamPtr);

    native long[] metrics(long streamPtr);

    native void close(long streamPtr);
}
