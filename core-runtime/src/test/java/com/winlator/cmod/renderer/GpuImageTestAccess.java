package com.winlator.cmod.renderer;

/** Test-only bridge exposing package-private constructors to xserver JVM tests. */
public final class GpuImageTestAccess {
    private GpuImageTestAccess() {}

    public static final class FakeBridgeHolder {
        final DoubleBufferedGPUImageTest.FakeNativeBridge bridge;

        FakeBridgeHolder(DoubleBufferedGPUImageTest.FakeNativeBridge bridge) {
            this.bridge = bridge;
        }

        public void setFailReadLock(boolean fail) {
            bridge.failReadLock = fail;
        }

        public void failCreateImageForAhb(long ahbPtr) {
            bridge.failCreateImageForAhbs.add(ahbPtr);
        }

        public void setWaitReturnStatus(int status) {
            bridge.waitReturnStatus = status;
        }

        public GPUImage imported() {
            return new GPUImage(9, GPUImage.DRI3_AHB, bridge);
        }

        public void onFenceWait(Runnable callback) {
            bridge.onWaitFenceEntered = callback;
        }

        public boolean mapped() {
            return bridge.ops.stream().anyMatch(op -> op.startsWith("lock"));
        }

        public boolean hasLiveHandles() {
            return !bridge.liveAhbs.isEmpty() || !bridge.liveImages.isEmpty() || !bridge.liveSyncs.isEmpty()
                || !bridge.lockedMode.isEmpty() || bridge.extraRefs.values().stream().anyMatch(refs -> refs != 0);
        }

        public int getDeletedGlTextureCount() {
            return bridge.deletedGlTextures.size();
        }
    }

    public static FakeBridgeHolder createFakeBridge(short width, short height, short stride) {
        DoubleBufferedGPUImageTest.FakeNativeBridge bridge = new DoubleBufferedGPUImageTest.FakeNativeBridge();
        bridge.widthOverride = width;
        bridge.heightOverride = height;
        bridge.strideOverride = stride;
        return new FakeBridgeHolder(bridge);
    }

    public static DoubleBufferedGPUImage createDoubleBuffered(short width, short height, FakeBridgeHolder holder) {
        return new DoubleBufferedGPUImage(width, height, holder.bridge);
    }

    public static void installFakeGlContext(Object token) {
        DoubleBufferedGPUImageTest.FakeGlBridge gl = new DoubleBufferedGPUImageTest.FakeGlBridge();
        gl.currentCtx = token;
        Texture.setGlBridgeForTesting(gl);
        if (token != null) {
            Texture.onGlContextActive();
        }
    }

    public static void destroyGlContext() {
        Texture.onGlContextDestroyed(Texture.getActiveContextGeneration());
    }

    public static void resetGlBridge() {
        Texture.setGlBridgeForTesting(null);
    }
}
