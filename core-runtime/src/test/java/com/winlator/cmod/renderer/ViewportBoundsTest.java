package com.winlator.cmod.renderer;

import com.winlator.cmod.renderer.GLRenderer.ActiveRegion;
import com.winlator.cmod.renderer.GLRenderer.ActiveViewportSnapshot;

import org.junit.Test;

import static com.winlator.cmod.renderer.GLRenderer.computeViewportSnapshot;
import static com.winlator.cmod.renderer.GLRenderer.mapViewPointToX;
import static org.junit.Assert.*;

public class ViewportBoundsTest {
    @Test public void allFourEdgesMapInclusivelyWithEitherLetterboxOrientationAndFullscreen() {
        for (ActiveRegion region : new ActiveRegion[]{
                new ActiveRegion(0, 0, 1280, 720, false), new ActiveRegion(93, 77, 641, 481, true)}) {
            for (int width : new int[]{801, 2401}) {
                for (boolean full : new boolean[]{false, true}) {
                    ActiveViewportSnapshot snap = computeViewportSnapshot(width, 1001, 1280, 720, region, full);
                    int left = snap.viewOffsetX, top = snap.viewOffsetY;
                    int right = left + snap.viewWidth, bottom = top + snap.viewHeight;
                    int maxX = region.x + region.width - 1, maxY = region.y + region.height - 1;
                    assertArrayEquals(new int[]{region.x, region.y}, mapViewPointToX(snap, left, top));
                    assertArrayEquals(new int[]{maxX, region.y}, mapViewPointToX(snap, right, top));
                    assertArrayEquals(new int[]{region.x, maxY}, mapViewPointToX(snap, left, bottom));
                    assertArrayEquals(new int[]{maxX, maxY}, mapViewPointToX(snap, right, bottom));
                    assertNull(mapViewPointToX(snap, left - 1, top));
                    assertNull(mapViewPointToX(snap, right, bottom + 1));
                }
            }
        }
    }

    @Test public void viewBoundsIgnoreGameWindowTranslationButDetectSurfaceOrFitChanges() {
        ActiveRegion game = new ActiveRegion(10, 10, 640, 480, true);
        ActiveViewportSnapshot snap = computeViewportSnapshot(2400, 1080, 1280, 720, game, false);
        assertFalse(snap.sameViewBounds(null));
        assertTrue(snap.sameViewBounds(computeViewportSnapshot(2400, 1080, 1280, 720,
            new ActiveRegion(99, 40, 640, 480, true), false)));
        assertFalse(snap.sameViewBounds(computeViewportSnapshot(2400, 1080, 1280, 720, game, true)));
        assertFalse(snap.sameViewBounds(computeViewportSnapshot(2401, 1080, 1280, 720, game, false)));
    }
}
