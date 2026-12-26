package com.winlator.cmod.renderer;

import android.opengl.GLES20;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class VertexAttribute {
    private Buffer buffer;
    private int bufferId = 0;
    private long generation;
    private int locationProgram;
    private int location = -1;
    private final String name;
    private final byte itemSize;
    private boolean needsUpdate = true;

    public VertexAttribute(String name, int itemSize) {
        this.name = name;
        this.itemSize = (byte)itemSize;
    }

    public int getLocation() {
        return generation == Texture.getActiveContextGeneration() ? location : -1;
    }

    public void put(float[] array) {
        buffer = ByteBuffer.allocateDirect(array.length * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().put(array).flip();
        needsUpdate = true;
    }

    public void update() {
        long current = Texture.getActiveContextGeneration();
        if (current != generation) {
            generation = current;
            bufferId = locationProgram = 0;
            location = -1;
            needsUpdate = true;
        }
        if (!needsUpdate || buffer == null) return;
        if (bufferId == 0) {
            int[] bufferIds = new int[1];
            GLES20.glGenBuffers(1, bufferIds, 0);
            bufferId = bufferIds[0];
            if (bufferId == 0) return;
        }

        int size = buffer.limit() * 4;
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufferId);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, size, buffer, GLES20.GL_STATIC_DRAW);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        needsUpdate = false;
    }

    public void bind(int programId) {
        update();
        if (locationProgram != programId || location < 0) {
            location = GLES20.glGetAttribLocation(programId, name);
            locationProgram = programId;
        }
        if (bufferId == 0 || location < 0) return;
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufferId);
        GLES20.glEnableVertexAttribArray(location);
        GLES20.glVertexAttribPointer(location, itemSize, GLES20.GL_FLOAT, false, 0, 0);
    }

    public void disable() {
        if (location == -1) return;
        GLES20.glDisableVertexAttribArray(location);
    }

    public void destroy() {
        clear();

        location = -1;
        locationProgram = 0;
        if (bufferId > 0 && generation == Texture.getActiveContextGeneration()) {
            int[] bufferIds = new int[]{bufferId};
            GLES20.glDeleteBuffers(bufferIds.length, bufferIds, 0);
        }
        bufferId = 0;
    }

    public void clear() {
        if (buffer != null) {
            buffer.limit(0);
            buffer = null;
        }
    }

    public int count() {
        return buffer != null ? buffer.limit() / itemSize : 0;
    }
}
