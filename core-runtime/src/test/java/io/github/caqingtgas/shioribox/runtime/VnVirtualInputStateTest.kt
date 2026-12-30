package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.xserver.Pointer.Button
import com.winlator.cmod.xserver.XKeycode
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey
import org.junit.Assert.*
import org.junit.Test

class VnVirtualInputStateTest {
    private var now = 0L
    private val timers = mutableMapOf<Runnable, Long>()
    private var manual = false
    private var idle = true
    private val events = mutableListOf<String>()
    private val playing = mutableListOf<Boolean>()
    private val locks = mutableListOf<Set<VirtualPcKey>>()
    private val state = VnVirtualInputState(
        postDelayed = { task, delay -> assertNull(timers.put(task, now + delay)); true },
        cancel = { timers.remove(it) },
        sendKey = { key, down, _ -> events += (if (down) "+" else "-") + key.name },
        sendButton = { button, down -> events += (if (down) "+" else "-") + button.name },
        moveToCenter = { events += "center" },
        manualTouch = { manual },
        canRepeat = { idle },
    ).apply {
        onFastForwardChanged = { playing += it }
        onLockedChanged = { locks += it }
    }

    private fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = timers.minByOrNull { it.value } ?: break
            if (next.value > end) break
            now = next.value
            timers.remove(next.key)
            next.key.run()
        }
        now = end
    }

    private fun expect(vararg expected: String) {
        assertEquals(expected.toList(), events)
        events.clear()
    }

    @Test fun allKeysHaveDistinctX11MappingsAndRespectTheTapDuration() {
        val codes = listOf(9, 36, 65, 23, 22, 37, 50, 64, 111, 116, 113, 114, 112, 117) + (67..76) + listOf(95, 96)
        assertEquals(codes, VirtualPcKey.entries.map { it.xKeycode.id.toInt() })
        for (key in VirtualPcKey.entries) {
            state.keyTap(key)
            advance(54)
            expect("+${key.xKeycode}")
            advance(1)
            if (key.isModifier) {
                expect()
                assertEquals(setOf(key), state.lockedModifiers)
                state.keyTap(key)
            }
            expect("-${key.xKeycode}")
        }
        assertTrue(timers.isEmpty())
    }

    @Test fun changingActiveModeReleasesOldHoldOrPulseBeforeStartingTheNextWithoutFlickering() {
        state.setActive(true)
        state.setActive(true)
        state.setMode(FastForwardMode.SHIFT)
        state.setMode(FastForwardMode.TAB)
        state.setMode(FastForwardMode.TAB)
        state.setMode(FastForwardMode.ENTER)
        expect("+KEY_CTRL_L", "-KEY_CTRL_L", "+KEY_SHIFT_L", "-KEY_SHIFT_L", "+KEY_TAB", "-KEY_TAB", "+KEY_ENTER")
        advance(55)
        expect("-KEY_ENTER")
        advance(55)
        expect("+KEY_ENTER")
        state.setMode(FastForwardMode.RAPID_TAP)
        expect("-KEY_ENTER", "center", "+BUTTON_LEFT")
        advance(75)
        expect("-BUTTON_LEFT")
        advance(55)
        expect("center", "+BUTTON_LEFT")
        state.setMode(FastForwardMode.CTRL)
        state.setActive(false)
        advance(500)
        expect("-BUTTON_LEFT", "+KEY_CTRL_L", "-KEY_CTRL_L")
        assertEquals(listOf(true, false), playing)
        assertTrue(timers.isEmpty())
    }

    @Test fun virtualModifiersFastForwardAndHardwareShareOnePressAcrossReleaseOrders() {
        state.setActive(true)
        state.setModifier(VirtualPcKey.CTRL, true)
        state.setModifier(VirtualPcKey.CTRL, true)
        state.setModifier(VirtualPcKey.CTRL, false)
        state.setModifier(VirtualPcKey.F1, true)
        expect("+KEY_CTRL_L")
        state.toggleModifier(VirtualPcKey.CTRL)
        state.hardwareDown(1L, XKeycode.KEY_CTRL_L, 0, false)
        state.setActive(false)
        state.toggleModifier(VirtualPcKey.CTRL)
        expect()
        assertTrue(state.hardwareUp(1L))
        assertFalse(state.hardwareUp(1L))
        expect("-KEY_CTRL_L")
        assertEquals(listOf(setOf(VirtualPcKey.CTRL), emptySet(), setOf(VirtualPcKey.CTRL), emptySet()), locks)

        state.toggleModifier(VirtualPcKey.SHIFT)
        state.setMode(FastForwardMode.SHIFT)
        state.setActive(true)
        state.setActive(false)
        state.imeStroke(XKeycode.KEY_A, shift = true)
        state.hardwareDown(2L, XKeycode.KEY_B, 66, true)
        state.hardwareUp(2L)
        expect("+KEY_SHIFT_L", "+KEY_A", "-KEY_A", "+KEY_B", "-KEY_B")
        state.releaseAll()
        expect("-KEY_SHIFT_L")
    }

    @Test fun physicalKeysTakeOverPendingTapsWithoutSpuriousUpsOrDuplicateDowns() {
        state.hardwareDown(1L, XKeycode.KEY_ENTER, 0, false)
        state.hardwareDown(1L, XKeycode.KEY_ENTER, 0, false)
        state.keyTap(VirtualPcKey.ENTER)
        state.setMode(FastForwardMode.ENTER)
        state.setActive(true)
        advance(330)
        expect("+KEY_ENTER")
        state.hardwareUp(1L)
        advance(110)
        expect("-KEY_ENTER", "+KEY_ENTER")
        state.hardwareDown(2L, XKeycode.KEY_ENTER, 0, false)
        state.setActive(false)
        advance(200)
        expect()
        state.hardwareUp(2L)
        expect("-KEY_ENTER")
        state.keyTap(VirtualPcKey.F12)
        state.hardwareDown(3L, XKeycode.KEY_F12, 0, false)
        advance(55)
        expect("+KEY_F12")
        state.hardwareUp(3L)
        expect("-KEY_F12")
    }

    @Test fun optInLongPressUsesEachSelectedModeAndEndsOnLiftUnlessLocked() {
        for (mode in FastForwardMode.entries) {
            state.setMode(mode)
            state.setActive(true, fromLongPress = true)
            state.endLongPress()
            assertFalse(state.fastForwardActive)
            assertTrue(timers.isEmpty())
        }
        expect(
            "+KEY_CTRL_L", "-KEY_CTRL_L", "+KEY_SHIFT_L", "-KEY_SHIFT_L", "+KEY_TAB", "-KEY_TAB",
            "+KEY_ENTER", "-KEY_ENTER", "center", "+BUTTON_LEFT", "-BUTTON_LEFT",
        )
        state.setMode(FastForwardMode.TAB)
        state.setActive(true, fromLongPress = true)
        state.setActive(true)
        state.endLongPress()
        assertTrue(state.fastForwardActive)
        state.releaseAll()
        expect("+KEY_TAB", "-KEY_TAB")
    }

    @Test fun rapidTapYieldsToFingerManualClicksDragAndHardwareAndSkipsBusyFrames() {
        manual = true
        state.setMode(FastForwardMode.RAPID_TAP)
        state.setActive(true)
        advance(130)
        expect()
        manual = false
        advance(130)
        state.interruptRapidTap()
        expect("center", "+BUTTON_LEFT", "-BUTTON_LEFT")
        state.setSlider(true)
        advance(260)
        state.setSlider(false)
        state.hardwareButton(Button.BUTTON_RIGHT, true)
        advance(130)
        state.hardwareButton(Button.BUTTON_RIGHT, false)
        expect("+BUTTON_LEFT", "-BUTTON_LEFT", "+BUTTON_RIGHT", "-BUTTON_RIGHT")
        advance(100)
        state.pointerClick(Button.BUTTON_MIDDLE)
        advance(30)
        expect("+BUTTON_MIDDLE")
        idle = false
        advance(1300)
        expect("-BUTTON_MIDDLE")
        assertEquals(1, timers.size)
        idle = true
        advance(130)
        expect("center", "+BUTTON_LEFT")
        state.releaseAll()
        expect("-BUTTON_LEFT")
    }

    @Test fun mouseButtonsClickInPlaceOnTrackpadAndAtCenterOnDirectTouchWhileWheelNeverMoves() {
        for (pad in listOf(true, false)) {
            for (action in VirtualMouseAction.entries) {
                val button = when (action) {
                    VirtualMouseAction.LEFT_CLICK -> Button.BUTTON_LEFT
                    VirtualMouseAction.MIDDLE_CLICK -> Button.BUTTON_MIDDLE
                    VirtualMouseAction.RIGHT_CLICK -> Button.BUTTON_RIGHT
                    VirtualMouseAction.SCROLL_UP -> Button.BUTTON_SCROLL_UP
                    VirtualMouseAction.SCROLL_DOWN -> Button.BUTTON_SCROLL_DOWN
                }
                state.mouseAction(action, pad)
                val wheel = action in setOf(VirtualMouseAction.SCROLL_UP, VirtualMouseAction.SCROLL_DOWN)
                if (wheel) expect("+$button", "-$button")
                else {
                    if (pad) expect("+$button") else expect("center", "+$button")
                    advance(75)
                    expect("-$button")
                }
            }
        }
    }

    @Test fun focusLossReleasesEverythingAndInvalidatesEvenAlreadyDequeuedCallbacks() {
        state.toggleModifier(VirtualPcKey.ALT)
        state.setMode(FastForwardMode.ENTER)
        state.setActive(true)
        state.keyTap(VirtualPcKey.SPACE)
        state.keyTap(VirtualPcKey.F1)
        state.hardwareDown(7L, XKeycode.KEY_SHIFT_R, 0, false)
        state.pointerClick(Button.BUTTON_LEFT)
        val stale = timers.keys.toList()
        state.releaseAll()
        assertFalse(state.fastForwardActive)
        assertTrue(state.lockedModifiers.isEmpty())
        assertEquals(emptySet<VirtualPcKey>(), locks.last())
        assertEquals(listOf(true, false), playing)
        assertTrue(timers.isEmpty())
        assertFalse(state.hardwareUp(7L))
        expect(
            "+KEY_ALT_L", "+KEY_ENTER", "+KEY_SPACE", "+KEY_F1", "+KEY_SHIFT_R", "+BUTTON_LEFT",
            "-KEY_ENTER", "-BUTTON_LEFT", "-KEY_SHIFT_R", "-KEY_F1", "-KEY_SPACE", "-KEY_ALT_L",
        )
        state.keyTap(VirtualPcKey.SPACE)
        state.pointerClick(Button.BUTTON_LEFT)
        stale.forEach { it.run() }
        expect("+KEY_SPACE", "+BUTTON_LEFT")
        state.hardwareButton(Button.BUTTON_LEFT, true)
        state.hardwareButton(Button.BUTTON_RIGHT, true)
        state.releaseAll()
        state.releaseAll()
        advance(1000)
        expect("-BUTTON_LEFT", "+BUTTON_LEFT", "+BUTTON_RIGHT", "-BUTTON_LEFT", "-BUTTON_RIGHT", "-KEY_SPACE")
        assertTrue(timers.isEmpty())
    }
}
