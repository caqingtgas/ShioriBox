package com.winlator.cmod.alsaserver;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class ALSAClientTest {
    private static final class Sink extends ALSAClient {
        final ArrayDeque<Integer> writes = new ArrayDeque<>();
        final List<Integer> accepted = new ArrayList<>();
        int opens, closes, calls, drains, starts;
        boolean stalled;

        Sink(int... returns) {
            super(false);
            for (int value : returns) writes.add(value);
            setDataType(DataType.S16LE);
            setChannelCount(2);
            setSampleRate(48000);
            setBufferSize(256);
            prepare();
        }

        @Override long create(int format, byte channels, int rate, int size) { return ++opens; }
        @Override void start(long ptr) { starts++; }
        @Override void stop(long ptr) {}
        @Override void close(long ptr) { closes++; }
        @Override void flush(long ptr) { fail("Drain must not discard PCM"); }
        @Override boolean drainStream(long ptr) { drains++; return true; }
        @Override long[] metrics(long ptr) { return new long[]{44100, 512, 128, 3, 4, 5}; }
        @Override int write(long ptr, ByteBuffer b, int frames) {
            calls++;
            assertTrue(b.isDirect());
            assertEquals(0, b.position());
            assertEquals(frames * 4, b.remaining());
            int written = stalled ? 0 : writes.isEmpty() ? frames : writes.remove();
            for (int i = 0; i < written; i++) accepted.add(b.getInt());
            return written;
        }
    }

    private static ByteBuffer pcm(int... values) {
        ByteBuffer b = ByteBuffer.allocateDirect(values.length * 4);
        for (int v : values) b.putInt(v);
        b.flip();
        return b;
    }

    @Test public void shortWriteAndZeroWriteResumeAtFirstUnwrittenStereoFrame() {
        Sink sink = new Sink(2, 0, 1);
        ByteBuffer b = pcm(0, 11, 22, 33, 44);
        b.position(4);
        sink.writeDataToStream(b);
        assertEquals(List.of(11, 22, 33, 44), sink.accepted);
        assertEquals(4, sink.pointer());
        assertEquals(0, b.position());
    }

    @Test public void stalledSinkYieldsAndRetainsTailAcrossSharedBufferReuseAndDrain() {
        Sink sink = new Sink(1, 0, 0, 0);
        ByteBuffer b = pcm(11, 22, 33);
        sink.writeDataToStream(b);
        assertEquals(4, sink.calls);
        b.putInt(4, 999);
        sink.drain();
        assertEquals(1, sink.drains);
        assertEquals(List.of(11, 22, 33), sink.accepted);
        sink.writeDataToStream(pcm(44));
        assertEquals(2, sink.starts);
        assertEquals(4, sink.pointer());
    }

    @Test public void rebuildKeepsPositionAndAggregatesAllStreamsWithoutDoubleCounting() {
        Sink sink = new Sink(1, -899);
        sink.writeDataToStream(pcm(101, 102, 103));
        assertEquals(2, sink.opens);
        assertEquals(1, sink.closes);
        assertEquals(3, sink.pointer());
        assertEquals(List.of(101, 102, 103), sink.accepted);
        String summary = sink.getAudioMetricsSummary();
        assertTrue(summary.contains("rate=44100 capacityFrames=512 burstFrames=128"));
        assertTrue(summary.contains("shortWrites=6 zeroWrites=8 xruns=10 reopens=1"));
        sink.release();
        sink.release();
        assertEquals(2, sink.closes);
        assertEquals(summary, sink.getAudioMetricsSummary());
    }

    @Test public void persistentStallNeverSpinsOrDrainsBeforeQueuedFramesAreSubmitted() {
        Sink sink = new Sink();
        sink.stalled = true;
        sink.writeDataToStream(pcm(1));
        sink.writeDataToStream(pcm(2));
        sink.drain();
        assertEquals(9, sink.calls);
        assertEquals(0, sink.drains);
        sink.stalled = false;
        sink.writeDataToStream(pcm(3));
        sink.drain();
        assertEquals(List.of(1, 2, 3), sink.accepted);
        assertEquals(1, sink.drains);
    }

    @Test public void drainCompletesLongPositiveShortWriteSeriesWithoutPollingPointer() {
        int[] shortWrites = new int[65];
        java.util.Arrays.fill(shortWrites, 1);
        Sink sink = new Sink(shortWrites);
        int[] samples = new int[65];
        for (int i = 0; i < samples.length; i++) samples[i] = i;
        sink.writeDataToStream(pcm(samples));
        assertTrue(sink.calls < samples.length);
        sink.drain();
        assertEquals(1, sink.drains);
        assertEquals(65, sink.accepted.size());
        for (int i = 0; i < samples.length; i++) assertEquals(i, (int)sink.accepted.get(i));
    }
}
