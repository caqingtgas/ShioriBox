package com.winlator.cmod.renderer;

import android.opengl.GLES20;
import android.util.Log;

import com.winlator.cmod.renderer.effects.Effect;
import com.winlator.cmod.renderer.effects.ToonEffect;
import com.winlator.cmod.renderer.material.ShaderMaterial;

import java.util.ArrayList;
import java.util.List;

public class EffectComposer {
    private static final String TAG = "EffectComposer";
    private final List<Effect> effects = new ArrayList<>();
    private RenderTarget readBuffer = new RenderTarget();
    private RenderTarget writeBuffer = new RenderTarget();
    private final GLRenderer renderer;

    public EffectComposer(GLRenderer renderer) {
        this.renderer = renderer;
    }

    public synchronized void addEffect(Effect effect) {
        if (!effects.contains(effect)) {
            effects.add(effect);
        }
        renderer.xServerView.requestRender();
    }

    // Gets an effect by its class type
    public synchronized <T extends Effect> T getEffect(Class<T> effectClass) {

        for (Effect effect : effects) {
            if (effect.getClass() == effectClass) {
                return effectClass.cast(effect);
            }
        }
        return null;
    }

    // Checks if there are any effects present
    public synchronized boolean hasEffects() {
        return !effects.isEmpty();
    }

    // Removes a specific effect from the composer
    public synchronized void removeEffect(Effect effect) {
        effects.remove(effect);
        renderer.xServerView.requestRender();
    }

    public synchronized void render() {
        // Revalidate both targets on every pass; allocation is a no-op if size and EGL
        // generation match. Render the window scene once, even with multiple effects.
        if (!effects.isEmpty()) {
            readBuffer.allocateFramebuffer(renderer.surfaceWidth, renderer.surfaceHeight);
            writeBuffer.allocateFramebuffer(renderer.surfaceWidth, renderer.surfaceHeight);
        }
        if (effects.isEmpty() || readBuffer.getFramebuffer() == 0 || writeBuffer.getFramebuffer() == 0) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            renderer.drawScene();
            return;
        }
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, readBuffer.getFramebuffer());
            renderer.drawScene();
            for (int i = 0; i < effects.size(); i++) {
                int target = i == effects.size() - 1 ? 0 : writeBuffer.getFramebuffer();
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target);
                GLES20.glViewport(0, 0, renderer.surfaceWidth, renderer.surfaceHeight);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                renderEffect(effects.get(i));
                swapBuffers();
            }
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            renderer.setViewportNeedsUpdate(true);
        }
    }

    // Renders a single effect
    private void renderEffect(Effect effect) {

        ShaderMaterial material = effect.getMaterial();
        if (material == null) return;

        material.use();

        // Bind the quad vertices to the shader program
        renderer.getQuadVertices().bind(material.programId);

        // Set uniform values
        if (material.hasUniform("resolution")) material.setUniformVec2("resolution", renderer.surfaceWidth, renderer.surfaceHeight);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, readBuffer.getTextureId());
        material.setUniformInt("screenTexture", 0);

        // Draw the quad
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, renderer.quadVertices.count());

        renderer.getQuadVertices().disable();
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    // Swaps the read and write buffers
    private void swapBuffers() {
        RenderTarget tmp = writeBuffer;
        writeBuffer = readBuffer;
        readBuffer = tmp;
    }

    // Add a method to add the ToonEffect
    public synchronized void toggleToonEffect() {
        ToonEffect toonEffect = getEffect(ToonEffect.class);
        if (toonEffect != null) {
            removeEffect(toonEffect); // Remove if already present
            Log.d(TAG, "ToonEffect removed");
        } else {
            addEffect(new ToonEffect()); // Add if not present
            Log.d(TAG, "ToonEffect added");
        }
        renderer.xServerView.requestRender();
    }

}
