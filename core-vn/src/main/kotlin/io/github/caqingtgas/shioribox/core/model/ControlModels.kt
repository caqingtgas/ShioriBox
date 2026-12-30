package io.github.caqingtgas.shioribox.core.model

import kotlinx.serialization.Serializable

/**
 * Five visual-novel fast-forward modes supported consistently across Windows (X11)
 * and native WebView tracks, persisted per work.
 */
@Serializable
enum class FastForwardMode(
    val id: String,
    val shortLabelZh: String,
    val displayNameZh: String,
) {
    CTRL("ctrl", "Ctrl", "Ctrl 按住"),
    SHIFT("shift", "Shift", "Shift 按住"),
    TAB("tab", "Tab", "Tab 按住"),
    ENTER("enter", "Enter", "Enter 连发"),
    RAPID_TAP("rapid_tap", "连点", "画面连点");

    val isHoldMode: Boolean
        get() = this == CTRL || this == SHIFT || this == TAB

    companion object {
        fun fromRaw(raw: String?): FastForwardMode {
            if (raw.isNullOrBlank()) return CTRL
            val normalized = raw.trim()
            return entries.firstOrNull {
                it.name.equals(normalized, ignoreCase = true) ||
                    it.id.equals(normalized, ignoreCase = true)
            } ?: CTRL
        }
    }
}

/**
 * Complete PC key set exposed by the collapsible virtual function keypad and
 * unified across X11 keycode injection and WebView KeyboardEvent dispatch.
 */
enum class VirtualPcKey(
    val label: String,
    val domKey: String,
    val domCode: String,
    val domKeyCode: Int,
    val isModifier: Boolean = false,
) {
    ESC("Esc", "Escape", "Escape", 27),
    ENTER("Enter", "Enter", "Enter", 13),
    SPACE("Space", " ", "Space", 32),
    TAB("Tab", "Tab", "Tab", 9),
    BACKSPACE("Bksp", "Backspace", "Backspace", 8),
    CTRL("Ctrl", "Control", "ControlLeft", 17, isModifier = true),
    SHIFT("Shift", "Shift", "ShiftLeft", 16, isModifier = true),
    ALT("Alt", "Alt", "AltLeft", 18, isModifier = true),
    UP("↑", "ArrowUp", "ArrowUp", 38),
    DOWN("↓", "ArrowDown", "ArrowDown", 40),
    LEFT("←", "ArrowLeft", "ArrowLeft", 37),
    RIGHT("→", "ArrowRight", "ArrowRight", 39),
    PAGE_UP("PgUp", "PageUp", "PageUp", 33),
    PAGE_DOWN("PgDn", "PageDown", "PageDown", 34),
    F1("F1", "F1", "F1", 112),
    F2("F2", "F2", "F2", 113),
    F3("F3", "F3", "F3", 114),
    F4("F4", "F4", "F4", 115),
    F5("F5", "F5", "F5", 116),
    F6("F6", "F6", "F6", 117),
    F7("F7", "F7", "F7", 118),
    F8("F8", "F8", "F8", 119),
    F9("F9", "F9", "F9", 120),
    F10("F10", "F10", "F10", 121),
    F11("F11", "F11", "F11", 122),
    F12("F12", "F12", "F12", 123);
}

/**
 * Mouse supplement actions exposed in the PC function keypad and shared input bridge.
 */
enum class VirtualMouseAction(val label: String) {
    LEFT_CLICK("左键"),
    MIDDLE_CLICK("中键"),
    RIGHT_CLICK("右键"),
    SCROLL_UP("滚轮↑"),
    SCROLL_DOWN("滚轮↓"),
}

/**
 * Surface-space active game viewport bounds published by the renderer so overlay
 * quick bars can sit cleanly inside left/right letterbox bars without overlapping the game.
 */
data class ViewportBounds(
    val surfaceWidthPx: Int = 0,
    val surfaceHeightPx: Int = 0,
    val viewOffsetXPx: Int = 0,
    val viewOffsetYPx: Int = 0,
    val viewWidthPx: Int = 0,
    val viewHeightPx: Int = 0,
) {
    val isValid: Boolean
        get() = surfaceWidthPx > 0 && surfaceHeightPx > 0 && viewWidthPx > 0 && viewHeightPx > 0

    val leftBarPx: Int
        get() = if (isValid) viewOffsetXPx.coerceAtLeast(0) else 0

    val rightBarPx: Int
        get() = if (isValid) (surfaceWidthPx - viewOffsetXPx - viewWidthPx).coerceAtLeast(0) else 0
}
