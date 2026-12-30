package io.github.caqingtgas.shioribox.ui.game

import android.app.Application
import android.os.Looper
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], application = Application::class)
class WebVnInputDispatcherTest {
    private val scripts = mutableListOf<String>()
    private val input = WebVnInputDispatcher { scripts += it }

    @After fun stop() = input.releaseAll()

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun take(vararg expected: String): String {
        val script = scripts.removeAt(0)
        for (part in expected) assertTrue("Missing $part in $script", part in script)
        return script
    }

    @Test fun everyPcKeySendsTheCorrectDomIdentityAndExactlyOneDownAndUp() {
        assertEquals(26, VirtualPcKey.entries.size)
        for (key in VirtualPcKey.entries) {
            input.sendVirtualKeyTap(key)
            val down = take(
                "document.activeElement", "document.querySelector('canvas')", "document.body || window",
                "key: '${key.domKey}'", "code: '${key.domCode}'", "keyCode: ${key.domKeyCode}",
                "which: ${key.domKeyCode}", "new KeyboardEvent('keydown'", "bubbles: true", "cancelable: true",
            )
            if (key.isModifier) {
                assertFalse("'keyup'" in down)
                assertEquals(setOf(key), input.getLockedVirtualModifiers())
                input.toggleVirtualModifier(key)
                take("new KeyboardEvent('keyup'", "code: '${key.domCode}'", "ctrlKey: false, shiftKey: false, altKey: false")
            } else {
                assertTrue(down.indexOf("'keyup'") > down.indexOf("'keydown'"))
            }
            assertTrue(scripts.isEmpty())
        }
    }

    @Test fun modifierCombinationsApplyToKeyboardAndMouseAndReleaseInReverseOrder() {
        val observed = mutableListOf<Set<VirtualPcKey>>()
        input.setOnLockedModifiersChangedListener { observed += it }
        input.setVirtualModifierLocked(VirtualPcKey.F1, true)
        input.setVirtualModifierLocked(VirtualPcKey.CTRL, true)
        input.setVirtualModifierLocked(VirtualPcKey.CTRL, true)
        input.toggleVirtualModifier(VirtualPcKey.SHIFT)
        input.toggleVirtualModifier(VirtualPcKey.ALT)
        take("ControlLeft", "ctrlKey: true, shiftKey: false, altKey: false")
        take("ShiftLeft", "ctrlKey: true, shiftKey: true, altKey: false")
        take("AltLeft", "ctrlKey: true, shiftKey: true, altKey: true")
        input.sendVirtualKeyTap(VirtualPcKey.F12)
        input.sendVirtualMouseAction(VirtualMouseAction.SCROLL_UP)
        take("F12", "ctrlKey: true, shiftKey: true, altKey: true")
        take("WheelEvent", "ctrlKey: true, shiftKey: true, altKey: true")
        input.releaseAll()
        take("'keyup'", "AltLeft", "ctrlKey: true, shiftKey: true, altKey: false")
        take("'keyup'", "ShiftLeft", "ctrlKey: true, shiftKey: false, altKey: false")
        take("'keyup'", "ControlLeft", "ctrlKey: false, shiftKey: false, altKey: false")
        assertEquals(listOf(0, 1, 2, 3, 0), observed.map { it.size })
        assertTrue(input.getLockedVirtualModifiers().isEmpty())
        assertTrue(scripts.isEmpty())
    }

    @Test fun mouseUsesCssViewportCenterCorrectButtonsContextMenuAndSignedWheel() {
        for (action in VirtualMouseAction.entries) {
            input.sendVirtualMouseAction(action)
            val script = take("window.innerWidth / 2", "window.innerHeight / 2", "document.elementFromPoint(x, y)")
            val button = when (action) {
                VirtualMouseAction.LEFT_CLICK -> "button: 0, buttons: 1"
                VirtualMouseAction.MIDDLE_CLICK -> "button: 1, buttons: 4"
                VirtualMouseAction.RIGHT_CLICK -> "button: 2, buttons: 2"
                else -> null
            }
            if (button != null) {
                assertTrue(button in script)
                assertTrue("new PointerEvent('pointerdown'" in script && "new PointerEvent('pointerup'" in script)
                assertTrue("new MouseEvent('mousedown'" in script && "new MouseEvent('mouseup'" in script)
                assertTrue("options.buttons = 0" in script)
                assertEquals(action == VirtualMouseAction.RIGHT_CLICK, "'contextmenu'" in script)
                assertEquals(action == VirtualMouseAction.LEFT_CLICK, "'click'" in script)
            } else {
                assertTrue("new WheelEvent('wheel'" in script && "deltaMode: 0" in script)
                assertTrue((if (action == VirtualMouseAction.SCROLL_UP) "deltaY: -120" else "deltaY: 120") in script)
                assertFalse("MouseEvent" in script)
            }
        }
    }

    @Test fun activeModeChangesBalanceHoldsAndUseOneTimerAtTheChosenInterval() {
        val playing = mutableListOf<Boolean>()
        input.setOnFastForwardStateChangedListener { playing += it }
        input.setFastForwardActive(true)
        input.setFastForwardActive(true)
        for ((mode, key) in listOf(
            FastForwardMode.CTRL to VirtualPcKey.CTRL,
            FastForwardMode.SHIFT to VirtualPcKey.SHIFT,
            FastForwardMode.TAB to VirtualPcKey.TAB,
        )) {
            input.setFastForwardMode(mode)
            take("'keydown'", key.domCode, "repeat: false")
            advance(139)
            assertTrue(scripts.isEmpty())
            advance(1)
            take("'keydown'", key.domCode, "repeat: true")
            input.setFastForwardMode(FastForwardMode.entries[mode.ordinal + 1])
            take("'keyup'", key.domCode, "repeat: false")
        }
        take("Enter", "'keydown'", "'keyup'")
        advance(119)
        assertTrue(scripts.isEmpty())
        advance(1)
        take("Enter", "'keydown'", "'keyup'")
        input.setFastForwardMode(FastForwardMode.RAPID_TAP)
        take("'click'", "button: 0")
        advance(139)
        assertTrue(scripts.isEmpty())
        advance(1)
        take("'click'", "button: 0")
        input.releaseAll()
        advance(1000)
        assertTrue(scripts.isEmpty())
        assertEquals(listOf(false, true, false), playing)
    }

    @Test fun sharedCtrlIsNeverLiftedPrematurelyAndFocusLossClearsEverySource() {
        input.toggleVirtualModifier(VirtualPcKey.CTRL)
        input.setFastForwardActive(true)
        input.toggleVirtualModifier(VirtualPcKey.CTRL)
        take("'keydown'", "ControlLeft", "ctrlKey: true")
        assertTrue(scripts.isEmpty())
        input.sendVirtualKeyTap(VirtualPcKey.SPACE)
        take("Space", "ctrlKey: true")
        input.toggleVirtualModifier(VirtualPcKey.CTRL)
        input.setFastForwardMode(FastForwardMode.TAB)
        take("'keydown'", "Tab", "ctrlKey: true")
        input.sendVirtualKeyTap(VirtualPcKey.TAB)
        input.onWindowFocusChanged(true)
        assertTrue(scripts.isEmpty())
        input.onWindowFocusChanged(false)
        take("'keyup'", "Tab", "ctrlKey: true")
        take("'keyup'", "ControlLeft", "ctrlKey: false")
        assertFalse(input.isFastForwardActive)
        assertTrue(input.getLockedVirtualModifiers().isEmpty())
        input.releaseAll()
        advance(1000)
        assertTrue(scripts.isEmpty())
    }
}
