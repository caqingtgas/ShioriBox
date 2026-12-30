package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.xserver.Pointer.Button
import com.winlator.cmod.xserver.XKeycode
import io.github.caqingtgas.shioribox.runtime.VnGestureState.Finish
import io.github.caqingtgas.shioribox.runtime.VnGestureState.Motion
import org.junit.Assert.*
import org.junit.Test

class VnDirectTouchViewTest {
    private val config = TouchGestureConfig()
    private val state = VnGestureState(1f)

    private fun down(time: Long = 0L, settings: TouchGestureConfig = config, inViewport: Boolean = true) =
        state.down(100f, 100f, time, inViewport, settings)

    private fun up(time: Long = 100L) = state.up(100f, 100f, time, true)

    @Test fun frozenDefaultsAndOptInLongPressThreshold() {
        assertFalse(config.longPressCtrlSkip)
        assertEquals(600L, config.longPressThresholdMs)
        assertEquals(140L, config.tapDebounceMs)
        assertTrue(config.enableSliderDrag)
        down()
        assertFalse(state.longPress(1200))
        down(2000, config.copy(longPressCtrlSkip = true))
        assertFalse(state.longPress(2599))
        assertTrue(state.longPress(2600))
        assertFalse(state.longPress(2700))
        assertEquals(Motion.NONE, state.move(140f, 130f))
        assertEquals(Finish.NONE, up(2750))
    }

    @Test fun backlogUsesUpForDecreasingYAndDownForIncreasingYAt28Dp() {
        val wheel = mutableListOf<Button>()
        down()
        state.pointerDown(2, 80f, 200f)
        state.scroll(80f, 173f, wheel::add)
        assertTrue(wheel.isEmpty())
        state.scroll(80f, 172f, wheel::add)
        assertEquals(listOf(Button.BUTTON_SCROLL_UP), wheel)
        state.scroll(80f, 200f, wheel::add)
        assertEquals(listOf(Button.BUTTON_SCROLL_UP, Button.BUTTON_SCROLL_DOWN), wheel)
        assertEquals(Finish.NONE, up())
    }

    @Test fun denseViewportRetainsPartialStepsWithoutOverScrolling() {
        val highDpi = VnGestureState(2f)
        val wheel = mutableListOf<Button>()
        highDpi.down(100f, 150f, 0, true, config)
        highDpi.pointerDown(2, 100f, 400f)
        highDpi.scroll(100f, 200f, wheel::add)
        assertEquals(List(3) { Button.BUTTON_SCROLL_UP }, wheel)
        highDpi.scroll(100f, 176f, wheel::add)
        assertEquals(4, wheel.size)
        highDpi.scroll(100f, 232f, wheel::add)
        assertEquals(Button.BUTTON_SCROLL_DOWN, wheel.last())
    }

    @Test fun debounceCountsOnlyAcceptedSingleTapsAndCanBeDisabled() {
        down()
        assertEquals(Finish.LEFT, up(30))
        down(40)
        assertEquals(Finish.NONE, up(60))
        down(120)
        assertEquals(Finish.NONE, up(169))
        down(169)
        assertEquals(Finish.LEFT, up(170))
        down(171, config.copy(tapDebounceMs = 0))
        assertEquals(Finish.LEFT, up(178))
    }

    @Test fun twoFingerRightClickIgnoresDebounceButThreeFingersAndSwipesDoNotClick() {
        down()
        assertEquals(Finish.LEFT, up(10))
        down(12)
        state.pointerDown(2, 50f, 50f)
        assertEquals(Finish.RIGHT, up(30))
        down(45)
        state.pointerDown(2, 50f, 50f)
        state.pointerDown(3, 50f, 50f)
        state.scroll(50f, 5f) { fail("three fingers") }
        assertEquals(Finish.NONE, up(90))
        down()
        state.pointerDown(2, 50f, 50f)
        state.scroll(80f, 49f) { fail("horizontal") }
        assertEquals(Finish.NONE, up())
    }

    @Test fun sliderPressAtOriginMovesThenReleasesOnceWithoutExtraClick() {
        down(settings = config.copy(longPressCtrlSkip = true))
        assertEquals(Motion.NONE, state.move(110f, 100f))
        assertEquals(Motion.START_DRAG, state.move(113f, 100f))
        assertEquals(100f, state.startX, 0f)
        assertFalse(state.longPress(650L))
        assertEquals(Motion.DRAG, state.move(150f, 100f))
        assertEquals(Motion.DRAG, state.move(100f, 100f))
        assertEquals(Finish.RELEASE_DRAG, state.up(0f, 0f, 800, false))
        assertFalse(state.cancel())
        assertEquals(Finish.NONE, up(900))
    }

    @Test fun sliderCancelsOnSecondFingerAndDoesNotReenterAfterLiftingOne() {
        down()
        assertEquals(Motion.START_DRAG, state.move(140f, 100f))
        assertTrue(state.pointerDown(2, 120f, 100f))
        assertEquals(Motion.NONE, state.move(170f, 100f))
        assertEquals(Finish.NONE, up())
        down()
        state.move(130f, 100f)
        assertTrue(state.cancel())
        assertFalse(state.cancel())
        assertEquals(Finish.NONE, up())
    }

    @Test fun smallTapDisabledDragAndBlackBarsStayDistinct() {
        down()
        assertEquals(Motion.NONE, state.move(107f, 103f))
        assertEquals(Finish.LEFT, state.up(107f, 103f, 50, true))
        down(300, config.copy(enableSliderDrag = false))
        assertEquals(Motion.HOVER, state.move(140f, 120f))
        assertEquals(Finish.NONE, up(400))
        down(500, config.copy(longPressCtrlSkip = true), inViewport = false)
        assertFalse(state.longPress(1100))
        assertEquals(Motion.NONE, state.move(130f, 100f))
        assertEquals(Finish.NONE, up(555))
    }

    @Test fun trackpadPreservesSignedSubpixelRemaindersAndResetsAtSessionEnd() {
        val pad = config.copy(precisionTrackpadMode = true)
        down(settings = pad)
        var dx = 0
        var dy = 0
        for (i in 1..64) {
            state.move(100f + i * 0.125f, 100f - i * 0.25f)
            dx += state.deltaX
            dy += state.deltaY
        }
        assertEquals(10, dx)
        assertEquals(-20, dy)
        assertEquals(Finish.NONE, up())
        down(settings = pad)
        assertEquals(Motion.NONE, state.move(100.5f, 100f))
        state.cancel(resetHistory = true)
        down(settings = pad)
        assertEquals(Motion.NONE, state.move(100.5f, 100f))
        assertEquals(Motion.TRACKPAD, state.move(101f, 100f))
        assertEquals(1, state.deltaX)
    }

    @Test fun trackpadHoverSwipeSuppressesClickWhileJitteredTapStillClicks() {
        val pad = config.copy(precisionTrackpadMode = true, directTouchEnabled = false, longPressCtrlSkip = true)
        // Intentional hover swipe past 4dp trackpad slop suppresses click and long press.
        down(settings = pad, inViewport = false)
        assertEquals(Motion.TRACKPAD, state.move(100f, 94f, false))
        assertEquals(-7, state.deltaY)
        assertFalse(state.canLongPress)
        assertEquals(Finish.NONE, state.up(100f, 94f, 80, false))

        // Prior fractional remainder is cleared on down(); 1-2px capacitive finger jitter still clicks left.
        down(250, pad, inViewport = false)
        assertEquals(Motion.TRACKPAD, state.move(102f, 101f, false))
        assertEquals(2, state.deltaX)
        assertEquals(1, state.deltaY)
        assertEquals(Finish.LEFT, state.up(102f, 101f, 300, false))

        // Stationary tap, two-finger right click, and two-finger wheel scroll still work cleanly.
        down(500, pad, inViewport = false)
        assertEquals(Finish.LEFT, state.up(100f, 100f, 540, false))
        down(700, pad)
        state.pointerDown(2, 120f, 200f)
        assertEquals(Finish.RIGHT, up(780))
        down(900, pad)
        state.pointerDown(2, 120f, 200f)
        val wheel = mutableListOf<Button>()
        state.scroll(120f, 172f, wheel::add)
        state.scroll(120f, 200f, wheel::add)
        assertEquals(listOf(Button.BUTTON_SCROLL_UP, Button.BUTTON_SCROLL_DOWN), wheel)
        assertEquals(Motion.NONE, state.move(101f, 100f))
        assertEquals(Finish.NONE, up(1000))
    }

    @Test fun trackpadRemainderClearsBetweenTapsAndDirectFastFlickPastSlopDoesNotClick() {
        val pad = config.copy(precisionTrackpadMode = true, directTouchEnabled = false, tapDebounceMs = 0)
        // Leave a 0.8125px remainder at the end of a swipe.
        down(0, pad)
        assertEquals(Motion.TRACKPAD, state.move(106.25f, 100f))
        assertEquals(Finish.NONE, state.up(106.25f, 100f, 40, true))

        // Next tap starts with zero remainder: 0.5px micro-jitter emits no delta and cleanly clicks left.
        down(100, pad)
        assertEquals(Motion.NONE, state.move(100.5f, 100f))
        assertEquals(Finish.LEFT, state.up(100.5f, 100f, 130, true))

        // Fast DOWN->UP flick exceeding 4dp without intermediate MOVE never synthesizes a left click.
        down(200, pad)
        assertEquals(Finish.NONE, state.up(105f, 100f, 230, true))
    }

    @Test fun asciiAllPrintableCharactersAndEditingKeysMapToX11() {
        val keys = mutableListOf<VnImeKeys.Stroke>()
        assertTrue(VnImeKeys.commit((' '..'~').joinToString(""), keys::add, null))
        assertEquals(95, keys.distinct().size)
        keys.clear()
        assertTrue(VnImeKeys.commit("aZ!\\|\b\r\n\t", keys::add, null))
        assertEquals(listOf(
            XKeycode.KEY_A, XKeycode.KEY_Z, XKeycode.KEY_1, XKeycode.KEY_BACKSLASH, XKeycode.KEY_BACKSLASH,
            XKeycode.KEY_BKSP, XKeycode.KEY_ENTER, XKeycode.KEY_TAB,
        ), keys.map { it.key })
        assertEquals(listOf(false, true, true, false, true, false, false, false), keys.map { it.shift })
    }

    @Test fun mixedImeCommitPreservesUnicodeRunsAndOrderWithoutPartialFallback() {
        val events = mutableListOf<String>()
        val send: (VnImeKeys.Stroke) -> Unit = { events.add(it.key.name) }
        assertFalse(VnImeKeys.commit("A栞", send, null))
        assertTrue(events.isEmpty())
        assertTrue(VnImeKeys.commit("A栞匣📕!かな", send, events::add))
        assertEquals(listOf("KEY_A", "栞匣📕", "KEY_1", "かな"), events)
    }

    @Test fun wineGetsTheWholeMixedCommitOnceWithoutAsciiOvertakingThePaste() {
        val events = mutableListOf<String>()
        val send: (VnImeKeys.Stroke) -> Unit = { events.add(it.key.name) }
        assertTrue(VnImeKeys.commitToWine("ABC你好123", send, events::add))
        assertTrue(VnImeKeys.commitToWine("栞A📕Bかな", send, events::add))
        assertTrue(VnImeKeys.commitToWine("1\r\n", send, events::add))
        assertFalse(VnImeKeys.commitToWine("X中文Y", send) { false })
        assertEquals(listOf("ABC你好123", "栞A📕Bかな", "KEY_1", "KEY_ENTER"), events)
    }
}
