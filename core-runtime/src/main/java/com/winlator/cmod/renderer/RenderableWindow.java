package com.winlator.cmod.renderer;

import com.winlator.cmod.xserver.Drawable;

final class RenderableWindow {
    final Drawable content;
    final int rootX, rootY;
    final int left, top, right, bottom;
    final boolean desktop;

    public RenderableWindow(Drawable content, int rootX, int rootY) {
        this(content, rootX, rootY, rootX, rootY, rootX + content.width, rootY + content.height, false);
    }

    RenderableWindow(Drawable content, int x, int y, int x1, int y1, int x2, int y2, boolean desktop) {
        this.content = content;
        rootX = x;
        rootY = y;
        left = Math.max(x, x1);
        top = Math.max(y, y1);
        right = Math.min(x + content.width, x2);
        bottom = Math.min(y + content.height, y2);
        this.desktop = desktop;
    }

    boolean coversViewport(GLRenderer.ActiveViewportSnapshot s) {
        // WindowMaterial forces alpha=1 for both true-color visuals (including Wine's
        // 32-bit windows). CursorMaterial is separate and is never an occluder here.
        return !desktop && content.visual != null && content.visual.displayable
            && (content.visual.depth == 24 || content.visual.depth == 32) && !content.isRemoved()
            && left <= s.regionX && top <= s.regionY && right >= s.regionX + s.regionWidth
            && bottom >= s.regionY + s.regionHeight;
    }

    /** Same transform as WindowMaterial, then convert top-left X coordinates to GL bottom-left.
     * Map pixel centers at each edge; abutting windows must never leave a gap at fractional scale.
     */
    boolean scissor(GLRenderer.ActiveViewportSnapshot s, float[] transform, int[] out) {
        float sx = (float)s.viewWidth / s.regionWidth, sy = (float)s.viewHeight / s.regionHeight;
        int x1 = Math.max(0, edge((left * transform[0] + transform[4]) * sx));
        int y1 = Math.max(0, edge((top * transform[3] + transform[5]) * sy));
        int x2 = Math.min(s.viewWidth, edge((right * transform[0] + transform[4]) * sx));
        int y2 = Math.min(s.viewHeight, edge((bottom * transform[3] + transform[5]) * sy));
        if (x2 <= x1 || y2 <= y1) return false;
        out[0] = s.viewOffsetX + x1;
        out[1] = s.surfaceHeight - s.viewOffsetY - y2;
        out[2] = x2 - x1;
        out[3] = y2 - y1;
        return true;
    }

    private static int edge(float value) { return (int)Math.ceil(value - 0.5); }
}
