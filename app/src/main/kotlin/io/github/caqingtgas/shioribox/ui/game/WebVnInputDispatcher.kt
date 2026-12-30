package io.github.caqingtgas.shioribox.ui.game

import android.os.Handler
import android.os.Looper
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey

/** Main-thread WebView input. Call releaseAll before pausing, navigating or destroying the WebView. */
internal class WebVnInputDispatcher(private val evaluateJavascript: (String) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val locked = mutableSetOf<VirtualPcKey>()
    private var heldKey: VirtualPcKey? = null
    private var mode = FastForwardMode.CTRL
    private var pulse: Runnable? = null
    private var onFastForwardChanged: ((Boolean) -> Unit)? = null
    private var onLockedChanged: ((Set<VirtualPcKey>) -> Unit)? = null
    var isFastForwardActive = false
        private set

    private val effectiveKeys get() = heldKey?.let { locked + it } ?: locked

    fun setOnFastForwardStateChangedListener(listener: ((Boolean) -> Unit)?) {
        onFastForwardChanged = listener
        listener?.invoke(isFastForwardActive)
    }

    fun setOnLockedModifiersChangedListener(listener: ((Set<VirtualPcKey>) -> Unit)?) {
        onLockedChanged = listener
        listener?.invoke(getLockedVirtualModifiers())
    }

    fun getLockedVirtualModifiers(): Set<VirtualPcKey> = locked.toSet()

    fun setVirtualModifierLocked(key: VirtualPcKey, locked: Boolean) {
        if (!key.isModifier || locked == (key in this.locked)) return
        if (locked) this.locked.add(key) else this.locked.remove(key)
        if (heldKey != key) sendEdge(key, down = locked)
        onLockedChanged?.invoke(getLockedVirtualModifiers())
    }

    fun toggleVirtualModifier(key: VirtualPcKey) = setVirtualModifierLocked(key, key !in locked)

    fun sendVirtualKeyTap(key: VirtualPcKey) {
        if (key.isModifier) toggleVirtualModifier(key)
        else if (heldKey != key) evaluateJavascript(WebVnInputJs.keyTap(key, effectiveKeys))
    }

    fun sendVirtualMouseAction(action: VirtualMouseAction) {
        evaluateJavascript(WebVnInputJs.mouse(action, effectiveKeys))
    }

    fun setFastForwardMode(mode: FastForwardMode) {
        if (this.mode == mode) return
        if (isFastForwardActive) stopMode()
        this.mode = mode
        if (isFastForwardActive) startMode()
    }

    fun setFastForwardActive(active: Boolean) {
        if (isFastForwardActive == active) return
        isFastForwardActive = active
        if (active) startMode() else stopMode()
        onFastForwardChanged?.invoke(isFastForwardActive)
    }

    private fun sendEdge(key: VirtualPcKey, down: Boolean, repeat: Boolean = false) {
        evaluateJavascript(WebVnInputJs.keyEvent(key, down, effectiveKeys, repeat))
    }

    private fun startMode() {
        heldKey = when (mode) {
            FastForwardMode.CTRL -> VirtualPcKey.CTRL
            FastForwardMode.SHIFT -> VirtualPcKey.SHIFT
            FastForwardMode.TAB -> VirtualPcKey.TAB
            FastForwardMode.ENTER, FastForwardMode.RAPID_TAP -> null
        }
        val interval = if (mode == FastForwardMode.ENTER) 120L else 140L
        val task = object : Runnable {
            private var first = true
            override fun run() {
                if (pulse !== this) return
                val key = heldKey
                when {
                    key != null -> if (!first || key !in locked) sendEdge(key, down = true, repeat = !first)
                    mode == FastForwardMode.ENTER -> sendVirtualKeyTap(VirtualPcKey.ENTER)
                    else -> sendVirtualMouseAction(VirtualMouseAction.LEFT_CLICK)
                }
                first = false
                if (pulse === this && !handler.postDelayed(this, interval)) setFastForwardActive(false)
            }
        }
        pulse = task
        task.run()
    }

    private fun stopMode() {
        pulse?.let(handler::removeCallbacks)
        pulse = null
        val key = heldKey
        heldKey = null
        if (key != null && key !in locked) sendEdge(key, down = false)
    }

    fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) releaseAll()
    }

    fun releaseAll() {
        setFastForwardActive(false)
        if (locked.isEmpty()) return
        for (key in locked.toList().asReversed()) {
            locked.remove(key)
            sendEdge(key, down = false)
        }
        onLockedChanged?.invoke(emptySet())
    }
}

/** Script inputs are limited to fixed control enums and flags. The page supplies CSS-pixel coordinates. */
internal object WebVnInputJs {
    // Dispatch once. Bubbling reaches listeners on document and window without double-advancing text.
    private const val KEY_TARGET = """
        var focus = document.activeElement;
        var target = (focus && focus !== document.body && focus !== document.documentElement && focus)
            || document.querySelector('canvas') || document.body || window;
    """
    private const val MOUSE_TARGET = """
        var x = Math.floor(window.innerWidth / 2), y = Math.floor(window.innerHeight / 2);
        var target = document.elementFromPoint(x, y) || document.querySelector('canvas') || document.body || window;
    """

    private fun flags(keys: Set<VirtualPcKey>) =
        "ctrlKey: ${VirtualPcKey.CTRL in keys}, shiftKey: ${VirtualPcKey.SHIFT in keys}, altKey: ${VirtualPcKey.ALT in keys}"

    private fun keyboardOptions(key: VirtualPcKey, keys: Set<VirtualPcKey>, repeat: Boolean) = """
        { key: '${key.domKey}', code: '${key.domCode}', keyCode: ${key.domKeyCode}, which: ${key.domKeyCode},
          location: ${if (key.isModifier) 1 else 0}, repeat: $repeat, ${flags(keys)},
          bubbles: true, cancelable: true, composed: true, view: window }
    """.trim()

    fun keyEvent(key: VirtualPcKey, down: Boolean, keys: Set<VirtualPcKey>, repeat: Boolean = false): String {
        val type = if (down) "keydown" else "keyup"
        return """
            (function() {
                $KEY_TARGET
                target.dispatchEvent(new KeyboardEvent('$type', ${keyboardOptions(key, keys, down && repeat)}));
            })();
        """.trimIndent()
    }

    fun keyTap(key: VirtualPcKey, keys: Set<VirtualPcKey>) = """
        (function() {
            $KEY_TARGET
            var options = ${keyboardOptions(key, keys, false)};
            target.dispatchEvent(new KeyboardEvent('keydown', options));
            target.dispatchEvent(new KeyboardEvent('keyup', options));
        })();
    """.trimIndent()

    fun mouse(action: VirtualMouseAction, keys: Set<VirtualPcKey>): String {
        val options = "clientX: x, clientY: y, view: window, bubbles: true, cancelable: true, composed: true, ${flags(keys)}"
        val events = when (action) {
            VirtualMouseAction.SCROLL_UP, VirtualMouseAction.SCROLL_DOWN -> {
                val delta = if (action == VirtualMouseAction.SCROLL_UP) -120 else 120
                "target.dispatchEvent(new WheelEvent('wheel', { $options, deltaY: $delta, deltaMode: 0 }));"
            }
            VirtualMouseAction.LEFT_CLICK -> click(options, button = 0, buttons = 1)
            VirtualMouseAction.MIDDLE_CLICK -> click(options, button = 1, buttons = 4)
            VirtualMouseAction.RIGHT_CLICK -> click(options, button = 2, buttons = 2)
        }
        return "(function() { $MOUSE_TARGET $events })();"
    }

    private fun click(options: String, button: Int, buttons: Int) = """
        var options = { $options, button: $button, buttons: $buttons, detail: 1,
                        pointerType: 'mouse', pointerId: 1, isPrimary: true };
        if (typeof PointerEvent === 'function') target.dispatchEvent(new PointerEvent('pointerdown', options));
        target.dispatchEvent(new MouseEvent('mousedown', options));
        ${if (button == 2) "target.dispatchEvent(new MouseEvent('contextmenu', options));" else ""}
        options.buttons = 0;
        if (typeof PointerEvent === 'function') target.dispatchEvent(new PointerEvent('pointerup', options));
        target.dispatchEvent(new MouseEvent('mouseup', options));
        target.dispatchEvent(new MouseEvent('${if (button == 0) "click" else "auxclick"}', options));
    """.trimIndent()
}
