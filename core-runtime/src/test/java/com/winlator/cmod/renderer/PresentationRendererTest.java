package com.winlator.cmod.renderer;

import com.winlator.cmod.math.XForm;
import com.winlator.cmod.renderer.material.WindowMaterial;
import com.winlator.cmod.renderer.material.ShaderMaterial;
import com.winlator.cmod.xserver.Drawable;
import com.winlator.cmod.xserver.DrawableTestAccess;

import org.junit.After;
import org.junit.Test;

import java.nio.ByteBuffer;

import static org.junit.Assert.*;

public class PresentationRendererTest {
    @After public void resetContext() { GpuImageTestAccess.resetGlBridge(); }

    @Test public void unpackRowLengthOnlyOverridesTheDefaultForNonTightRows() {
        assertEquals(0, Texture.resolveUnpackRowLength(800, 800));
        assertEquals(800, Texture.resolveUnpackRowLength(120, 800));
        assertEquals(832, Texture.resolveUnpackRowLength(800, 832));
        assertEquals(0, Texture.resolveUnpackRowLength(800, 0));
        assertEquals(0, Texture.resolveUnpackRowLength(800, -1));
    }

    @Test public void dirtyUnionClipsToTextureAndClearsAfterUpload() {
        Texture.DirtyRect r = new Texture.DirtyRect();
        r.include(50, 55, 0, 10);
        assertTrue(r.empty());
        r.include(8, 10, 12, 20);
        r.include(-4, 15, 10, 5);
        r.include(7, 20, 3, 100);
        r.clip(800, 40);
        assertArrayEquals(new int[]{0, 10, 20, 40}, new int[]{r.left, r.top, r.right, r.bottom});
        r.clear();
        r.include(805, 0, 10, 20);
        r.clip(800, 600);
        assertTrue(r.empty());
    }

    @Test public void scissorUsesEffectiveAncestorClipAndBottomLeftWithLetterboxAndZoom() {
        Drawable d = DrawableTestAccess.window(8, 800, 600);
        RenderableWindow w = new RenderableWindow(d, -40, -20, 50, 40, 350, 240, false);
        GLRenderer.ActiveViewportSnapshot s = GLRenderer.computeViewportSnapshot(1600, 1400, 800, 600,
            new GLRenderer.ActiveRegion(0, 0, 800, 600, false), false);
        int[] out = new int[4];
        assertTrue(w.scissor(s, XForm.getInstance(), out));
        assertArrayEquals(new int[]{100, 820, 600, 400}, out);
        assertFalse(w.coversViewport(s));
        assertTrue(w.scissor(s, XForm.makeTransform(new float[6], -200, -100, 2, 2, 0), out));
        assertArrayEquals(new int[]{0, 540, 1000, 760}, out);
        assertFalse(w.scissor(s, XForm.makeTranslation(new float[6], -400, 0), out));
    }

    @Test public void desktopCullingRequiresFullOpaqueCoverageOfActiveRegion() {
        Drawable d = DrawableTestAccess.window(9, 800, 600);
        GLRenderer.ActiveViewportSnapshot s = GLRenderer.computeViewportSnapshot(1000, 700, 1000, 700,
            new GLRenderer.ActiveRegion(100, 50, 800, 600, true), false);
        assertTrue(new RenderableWindow(d, 100, 50).coversViewport(s));
        assertFalse(new RenderableWindow(d, 100, 50, 100, 50, 899, 650, false).coversViewport(s));
        assertFalse(new RenderableWindow(d, 100, 50, 100, 50, 900, 650, true).coversViewport(s));
        assertFalse(new RenderableWindow(DrawableTestAccess.drawable(10, 800, 600), 100, 50).coversViewport(s));
    }

    @Test public void layerSamplingIgnoresAlphaAndPaddedRowsIndependently() {
        ByteBuffer dark = ByteBuffer.allocate(6 * 8 * 4);
        for (int i = 0; i < dark.capacity(); i += 4) dark.put(i + 3, (byte)255);
        for (int i = 0; i < 6; i++) dark.put((i * 8 + 7) * 4, (byte)255);
        assertEquals(0, GLRenderer.sampleNonBlack(dark, 6, 6, 8));
        dark.put((3 * 8 + 3) * 4 + 1, (byte)64);
        assertEquals(1, GLRenderer.sampleNonBlack(dark, 6, 6, 8));
        assertEquals(-1, GLRenderer.sampleNonBlack(ByteBuffer.allocate(4), 6, 6, 8));
    }

    @Test public void timingsAreAggregatedOnlyAt120FramesAndOnDemand() {
        PresentationMetrics m = new PresentationMetrics();
        String periodic = null;
        for (int i = 1; i <= 120; i++) {
            m.arrived(i * 16000000L);
            m.lockWait(i * 1000L);
            m.fenceWait(5000L, i == 2 ? GPUImage.FENCE_TIMEOUT : GPUImage.FENCE_SIGNALED);
            if (i % 2 == 0) m.copy(3000L);
            periodic = m.completed(true, i % 2 != 0, 20000L);
            if (i < 120) assertNull(periodic);
        }
        assertEquals(m.summary(), periodic);
        assertTrue(periodic.contains("zeroCopy=60 copy=60 skip=0 fenceTimeout=1"));
        assertTrue(periodic.contains("interval=16000/16000/16000 lock=60/114/120"));
        assertTrue(periodic.contains("eglWait=5/5/5 copyTime=3/3/3 glAdopt=20/20/20"));
        m.glFinish();
        m.completed(false, false, 0);
        assertTrue(m.summary().contains("glFinish=1"));
        assertTrue(m.summary().contains("skip=1"));
    }

    @Test public void newContextInvalidatesTextureAndFboEvenIfHandleWasReused() throws Exception {
        GpuImageTestAccess.installFakeGlContext("recycled");
        RenderTarget old = new RenderTarget();
        old.textureId = 7;
        old.allocatedContextGeneration = Texture.getActiveContextGeneration();
        java.lang.reflect.Field fbo = RenderTarget.class.getDeclaredField("framebuffer");
        fbo.setAccessible(true);
        fbo.setInt(old, 8);
        assertEquals(8, old.getFramebuffer());
        Texture.onGlContextCreated();
        assertFalse(old.isAllocated());
        assertEquals(0, old.getFramebuffer());
        old.destroy();
        assertEquals(0, Texture.getPendingDeletionCountForTesting());
    }

    @Test public void recycledContextInvalidatesUniformProgramAndAttributeButRetainsQuadData() throws Exception {
        GpuImageTestAccess.installFakeGlContext("ctx");
        WindowMaterial shader = new WindowMaterial();
        shader.getUniformLocation("texture");
        shader.programId = 123;
        java.lang.reflect.Field uniforms = ShaderMaterial.class.getDeclaredField("uniforms");
        uniforms.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Map<String, Integer> locations = (java.util.Map<String, Integer>)uniforms.get(shader);
        locations.put("texture", 6);
        VertexAttribute quad = new VertexAttribute("position", 2);
        quad.put(new float[]{0, 0, 0, 1, 1, 0, 1, 1});
        quad.update();
        java.lang.reflect.Field location = VertexAttribute.class.getDeclaredField("location");
        location.setAccessible(true);
        location.setInt(quad, 4);
        assertEquals(6, shader.getUniformLocation("texture"));
        assertEquals(4, quad.getLocation());
        Texture.onGlContextCreated();
        assertEquals(-1, shader.getUniformLocation("texture"));
        assertEquals(0, shader.programId);
        assertEquals(-1, quad.getLocation());
        assertEquals(4, quad.count());
    }
}
