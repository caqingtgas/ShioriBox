package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.xserver.Pointer.Button
import com.winlator.cmod.xserver.XKeycode
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey

internal val VirtualPcKey.xKeycode: XKeycode
    get() = when (this) {
        VirtualPcKey.ESC -> XKeycode.KEY_ESC
        VirtualPcKey.ENTER -> XKeycode.KEY_ENTER
        VirtualPcKey.SPACE -> XKeycode.KEY_SPACE
        VirtualPcKey.TAB -> XKeycode.KEY_TAB
        VirtualPcKey.BACKSPACE -> XKeycode.KEY_BKSP
        VirtualPcKey.CTRL -> XKeycode.KEY_CTRL_L
        VirtualPcKey.SHIFT -> XKeycode.KEY_SHIFT_L
        VirtualPcKey.ALT -> XKeycode.KEY_ALT_L
        VirtualPcKey.UP -> XKeycode.KEY_UP
        VirtualPcKey.DOWN -> XKeycode.KEY_DOWN
        VirtualPcKey.LEFT -> XKeycode.KEY_LEFT
        VirtualPcKey.RIGHT -> XKeycode.KEY_RIGHT
        VirtualPcKey.PAGE_UP -> XKeycode.KEY_PRIOR
        VirtualPcKey.PAGE_DOWN -> XKeycode.KEY_NEXT
        VirtualPcKey.F1 -> XKeycode.KEY_F1
        VirtualPcKey.F2 -> XKeycode.KEY_F2
        VirtualPcKey.F3 -> XKeycode.KEY_F3
        VirtualPcKey.F4 -> XKeycode.KEY_F4
        VirtualPcKey.F5 -> XKeycode.KEY_F5
        VirtualPcKey.F6 -> XKeycode.KEY_F6
        VirtualPcKey.F7 -> XKeycode.KEY_F7
        VirtualPcKey.F8 -> XKeycode.KEY_F8
        VirtualPcKey.F9 -> XKeycode.KEY_F9
        VirtualPcKey.F10 -> XKeycode.KEY_F10
        VirtualPcKey.F11 -> XKeycode.KEY_F11
        VirtualPcKey.F12 -> XKeycode.KEY_F12
    }

/** Main-thread input ownership. Only the first press and last release cross the X11 queue. */
internal class VnVirtualInputState(
    private val postDelayed: (Runnable, Long) -> Boolean,
    private val cancel: (Runnable) -> Unit,
    private val sendKey: (XKeycode, Boolean, Int) -> Unit,
    private val sendButton: (Button, Boolean) -> Unit,
    private val moveToCenter: () -> Unit,
    private val manualTouch: () -> Boolean,
    private val canRepeat: () -> Boolean,
) {
    private companion object {
        const val KEY_HOLD_MS = 55L
        const val CLICK_HOLD_MS = 75L
    }

    private data class PhysicalKey(val key: XKeycode, val syntheticShift: Boolean)
    private data class Tap(val release: Runnable, val automatic: Boolean)

    private val keyOwners = mutableMapOf<XKeycode, Int>()
    private val physicalKeys = mutableMapOf<Long, PhysicalKey>()
    private val keyTaps = mutableMapOf<XKeycode, Tap>()
    private val locked = mutableSetOf<VirtualPcKey>()
    private val hardwareButtons = mutableSetOf<Button>()
    private var pointerTap: Tap? = null
    private var repeatTask: Runnable? = null
    private var mode = FastForwardMode.CTRL
    private var longPressOnly = false

    var onFastForwardChanged: ((Boolean) -> Unit)? = null
    var onLockedChanged: ((Set<VirtualPcKey>) -> Unit)? = null
    var fastForwardActive = false
        private set
    var sliderHeld = false
        private set
    val hasHardwareButton get() = hardwareButtons.isNotEmpty()
    val hasPendingClick get() = pointerTap != null
    val lockedModifiers get() = locked.toSet()

    private fun press(key: XKeycode, keysym: Int = 0) {
        val count = keyOwners[key] ?: 0
        keyOwners[key] = count + 1
        if (count == 0) sendKey(key, true, keysym)
    }

    private fun release(key: XKeycode) {
        val count = keyOwners[key] ?: return
        if (count > 1) keyOwners[key] = count - 1
        else {
            keyOwners.remove(key)
            sendKey(key, false, 0)
        }
    }

    fun hardwareDown(id: Long, key: XKeycode, keysym: Int, shift: Boolean) {
        if (id in physicalKeys) return
        val syntheticShift = shift && key != XKeycode.KEY_SHIFT_L && key != XKeycode.KEY_SHIFT_R &&
            physicalKeys.values.none { it.key == XKeycode.KEY_SHIFT_L || it.key == XKeycode.KEY_SHIFT_R }
        physicalKeys[id] = PhysicalKey(key, syntheticShift)
        if (syntheticShift) press(XKeycode.KEY_SHIFT_L)
        press(key, keysym)
    }

    fun hardwareUp(id: Long): Boolean {
        val physical = physicalKeys.remove(id) ?: return false
        release(physical.key)
        if (physical.syntheticShift) release(XKeycode.KEY_SHIFT_L)
        return true
    }

    fun imeStroke(key: XKeycode, shift: Boolean) {
        keyTaps[key]?.let(::finish)
        val addShift = shift && XKeycode.KEY_SHIFT_R !in keyOwners
        if (addShift) press(XKeycode.KEY_SHIFT_L)
        press(key)
        release(key)
        if (addShift) release(XKeycode.KEY_SHIFT_L)
    }

    fun setModifier(key: VirtualPcKey, enabled: Boolean) {
        if (!key.isModifier || enabled == (key in locked)) return
        if (enabled) {
            locked.add(key)
            press(key.xKeycode)
        } else {
            locked.remove(key)
            release(key.xKeycode)
        }
        onLockedChanged?.invoke(lockedModifiers)
    }

    fun toggleModifier(key: VirtualPcKey) = setModifier(key, key !in locked)

    fun keyTap(key: VirtualPcKey) {
        if (key.isModifier) toggleModifier(key) else tap(key.xKeycode, automatic = false)
    }

    private fun tap(key: XKeycode, automatic: Boolean) {
        if (!automatic) keyTaps[key]?.let(::finish)
        if (key in keyOwners) return
        press(key)
        val up = object : Runnable {
            override fun run() {
                if (keyTaps[key]?.release !== this) return
                keyTaps.remove(key)
                release(key)
            }
        }
        keyTaps[key] = Tap(up, automatic)
        if (!postDelayed(up, KEY_HOLD_MS)) up.run()
    }

    private fun finish(tap: Tap) {
        cancel(tap.release)
        tap.release.run()
    }

    fun finishKeyTaps() {
        keyTaps.values.toList().forEach(::finish)
    }

    fun setMode(next: FastForwardMode) {
        if (next == mode) return
        if (fastForwardActive) stopMode()
        mode = next
        if (fastForwardActive) startMode()
    }

    fun setActive(active: Boolean, fromLongPress: Boolean = false) {
        longPressOnly = active && fromLongPress
        if (fastForwardActive == active) return
        fastForwardActive = active
        if (active) startMode() else stopMode()
        onFastForwardChanged?.invoke(fastForwardActive)
    }

    fun endLongPress() {
        if (longPressOnly) setActive(false)
    }

    private val holdKey: XKeycode?
        get() = when (mode) {
            FastForwardMode.CTRL -> XKeycode.KEY_CTRL_L
            FastForwardMode.SHIFT -> XKeycode.KEY_SHIFT_L
            FastForwardMode.TAB -> XKeycode.KEY_TAB
            FastForwardMode.ENTER, FastForwardMode.RAPID_TAP -> null
        }

    private fun startMode() {
        holdKey?.let {
            press(it)
            return
        }
        val enter = mode == FastForwardMode.ENTER
        val interval = if (enter) 110L else 130L
        val task = object : Runnable {
            var first = true
            override fun run() {
                if (repeatTask !== this) return
                if (first || canRepeat()) {
                    if (enter) tap(XKeycode.KEY_ENTER, automatic = true)
                    else if (!manualTouch() && !hasPendingClick) {
                        pointerClick(Button.BUTTON_LEFT, center = true, automatic = true)
                    }
                }
                first = false
                if (!postDelayed(this, interval)) setActive(false)
            }
        }
        repeatTask = task
        task.run()
    }

    private fun stopMode() {
        repeatTask?.let(cancel)
        repeatTask = null
        holdKey?.let(::release)
        keyTaps[XKeycode.KEY_ENTER]?.takeIf { it.automatic }?.let(::finish)
        interruptRapidTap()
    }

    fun mouseAction(action: VirtualMouseAction, trackpad: Boolean) {
        when (action) {
            VirtualMouseAction.LEFT_CLICK -> pointerClick(Button.BUTTON_LEFT, center = !trackpad)
            VirtualMouseAction.MIDDLE_CLICK -> pointerClick(Button.BUTTON_MIDDLE, center = !trackpad)
            VirtualMouseAction.RIGHT_CLICK -> pointerClick(Button.BUTTON_RIGHT, center = !trackpad)
            VirtualMouseAction.SCROLL_UP -> scroll(Button.BUTTON_SCROLL_UP)
            VirtualMouseAction.SCROLL_DOWN -> scroll(Button.BUTTON_SCROLL_DOWN)
        }
    }

    fun scroll(button: Button) {
        interruptRapidTap()
        sendButton(button, true)
        sendButton(button, false)
    }

    fun pointerClick(button: Button, center: Boolean = false, automatic: Boolean = false) {
        if (sliderHeld || hardwareButtons.isNotEmpty()) return
        finishPointerTap()
        if (center) moveToCenter()
        sendButton(button, true)
        val up = object : Runnable {
            override fun run() {
                if (pointerTap?.release !== this) return
                pointerTap = null
                sendButton(button, false)
            }
        }
        pointerTap = Tap(up, automatic)
        if (!postDelayed(up, CLICK_HOLD_MS)) up.run()
    }

    fun finishPointerTap() {
        pointerTap?.let(::finish)
    }

    fun interruptRapidTap() {
        if (pointerTap?.automatic == true) finishPointerTap()
    }

    fun setSlider(held: Boolean) {
        if (sliderHeld == held) return
        sliderHeld = held
        if (Button.BUTTON_LEFT !in hardwareButtons) sendButton(Button.BUTTON_LEFT, held)
    }

    fun hardwareButton(button: Button, down: Boolean) {
        if (down) finishPointerTap()
        val changed = if (down) hardwareButtons.add(button) else hardwareButtons.remove(button)
        if (changed && !(sliderHeld && button == Button.BUTTON_LEFT)) sendButton(button, down)
    }

    fun cancelPointer() {
        endLongPress()
        finishPointerTap()
        setSlider(false)
        hardwareButtons.forEach { sendButton(it, false) }
        hardwareButtons.clear()
    }

    fun releaseAll() {
        setActive(false)
        cancelPointer()
        keyTaps.values.forEach { cancel(it.release) }
        keyTaps.clear()
        physicalKeys.clear()
        keyOwners.keys.toList().asReversed().forEach { sendKey(it, false, 0) }
        keyOwners.clear()
        if (locked.isNotEmpty()) {
            locked.clear()
            onLockedChanged?.invoke(emptySet())
        }
    }
}
