package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.ViewportBounds
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ControlModelsTest {
    @Test fun fastForwardModeAcceptsNamesAndIdsAndDefaultsToCtrl() {
        assertEquals(listOf("ctrl", "shift", "tab", "enter", "rapid_tap"), FastForwardMode.entries.map { it.id })
        for (mode in FastForwardMode.entries) {
            assertEquals(mode, FastForwardMode.fromRaw(mode.name))
            assertEquals(mode, FastForwardMode.fromRaw("  ${mode.id}  "))
            assertEquals(mode.name in setOf("CTRL", "SHIFT", "TAB"), mode.isHoldMode)
        }
        assertEquals(FastForwardMode.RAPID_TAP, FastForwardMode.fromRaw(" RaPiD_tAp "))
        for (invalid in listOf(null, "", " ", "unknown")) {
            assertEquals(FastForwardMode.CTRL, FastForwardMode.fromRaw(invalid))
        }
    }

    @Test fun completeKeypadCarriesPcLabelsDomKeysCodesAndLegacyNumbers() {
        val expected = listOf(
            "Esc|Escape|Escape|27", "Enter|Enter|Enter|13", "Space| |Space|32", "Tab|Tab|Tab|9",
            "Bksp|Backspace|Backspace|8", "Ctrl|Control|ControlLeft|17", "Shift|Shift|ShiftLeft|16",
            "Alt|Alt|AltLeft|18", "↑|ArrowUp|ArrowUp|38", "↓|ArrowDown|ArrowDown|40",
            "←|ArrowLeft|ArrowLeft|37", "→|ArrowRight|ArrowRight|39",
            "PgUp|PageUp|PageUp|33", "PgDn|PageDown|PageDown|34",
        ) + (1..12).map { "F$it|F$it|F$it|${111 + it}" }
        assertEquals(expected, VirtualPcKey.entries.map { "${it.label}|${it.domKey}|${it.domCode}|${it.domKeyCode}" })
        assertEquals(
            setOf(VirtualPcKey.CTRL, VirtualPcKey.SHIFT, VirtualPcKey.ALT),
            VirtualPcKey.entries.filter { it.isModifier }.toSet(),
        )
    }

    @Test fun sideBarsRespectOddWidthsClippingAndMissingSurfaces() {
        val fitted = ViewportBounds(2401, 1080, 480, 0, 1440, 1080)
        assertTrue(fitted.isValid)
        assertEquals(480, fitted.leftBarPx)
        assertEquals(481, fitted.rightBarPx)
        val clipped = fitted.copy(viewOffsetXPx = -2, viewWidthPx = 2405)
        assertEquals(0, clipped.leftBarPx)
        assertEquals(0, clipped.rightBarPx)
        for (empty in listOf(ViewportBounds(), fitted.copy(surfaceHeightPx = 0), fitted.copy(viewWidthPx = 0))) {
            assertFalse(empty.isValid)
            assertEquals(0, empty.leftBarPx)
            assertEquals(0, empty.rightBarPx)
        }
    }
}
