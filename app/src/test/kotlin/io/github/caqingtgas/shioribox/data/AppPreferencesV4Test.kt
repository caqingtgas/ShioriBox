package io.github.caqingtgas.shioribox.data

import android.content.SharedPreferences
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPreferencesV4Test {
    private val settings = Preferences()
    private val pairing = Preferences()
    private val cursors = mutableListOf<Long>()

    private fun preferences() = AppPreferences(settings.store, pairing.store) { cursors += it }

    @Test
    fun sideQuickBarsDefaultToVisibleAndPersistBothChoicesIndependentlyOfTheCapsule() {
        val first = preferences()
        assertTrue(UserSettings().showSideQuickBars)
        assertTrue(first.settings.value.showSideQuickBars)
        first.updateShowSideQuickBars(false)
        assertFalse(first.settings.value.showSideQuickBars)
        val reopened = preferences()
        assertFalse(reopened.settings.value.showSideQuickBars)
        assertTrue(reopened.settings.value.showCapsuleOnLaunch)
        reopened.updateShowCapsuleOnLaunch(false)
        reopened.updateShowSideQuickBars(true)
        assertTrue(preferences().settings.value.showSideQuickBars)
        assertFalse(preferences().settings.value.showCapsuleOnLaunch)
    }

    @Test
    fun gesturesMatchRuntimeDefaultsAndPersistExplicitOverrides() {
        val first = preferences()
        val defaults = first.settings.value.gestureConfig
        assertEquals(TouchGestureConfig(), defaults)
        assertFalse(defaults.longPressCtrlSkip)
        assertEquals(600L, defaults.longPressThresholdMs)
        assertEquals(140L, defaults.tapDebounceMs)
        assertTrue(defaults.enableSliderDrag)
        val custom = defaults.copy(
            longPressCtrlSkip = true, longPressThresholdMs = 450L, tapDebounceMs = 200L, enableSliderDrag = false,
        )
        first.updateGestureConfig(custom)
        assertEquals(custom, preferences().settings.value.gestureConfig)
    }

    @Test
    fun resumeAdvancesExitCursorWithoutChangingPairingGeneration() {
        val prefs = preferences()
        assertFalse(prefs.telemetryConfig.value.isConfigured)
        prefs.setTelemetryEnabled(true)
        assertTrue(cursors.isEmpty())
        val paired = prefs.pairTelemetry("https://example.test", "test-value", nowEpochMs = 1000L)
        assertEquals(listOf(1000L), cursors)
        prefs.setTelemetryEnabled(false)
        val beforeResume = System.currentTimeMillis()
        prefs.setTelemetryEnabled(true)
        assertEquals(2, cursors.size)
        assertTrue(cursors.last() >= beforeResume)
        assertEquals(paired, prefs.telemetryConfig.value)
        prefs.setTelemetryEnabled(true)
        assertEquals(2, cursors.size)
        assertEquals(paired.pairingGeneration + 1, prefs.unpairTelemetry())
        assertFalse(preferences().telemetryConfig.value.isConfigured)
    }

    @Test
    fun failedCommitsNeverPublishNewCredentialsOrResumeTraffic() {
        val prefs = preferences()
        val paired = prefs.pairTelemetry("https://example.test", "first-value", enabled = false)
        pairing.success = false
        assertTrue(runCatching { prefs.pairTelemetry("https://other.example.test", "next-value") }.isFailure)
        assertEquals(paired, prefs.telemetryConfig.value)
        assertTrue(runCatching { prefs.setTelemetryEnabled(true) }.isFailure)
        assertFalse(prefs.telemetryConfig.value.isActive)
        assertTrue(runCatching { prefs.unpairTelemetry() }.isFailure)
        assertEquals(paired.pairingGeneration, prefs.telemetryConfig.value.pairingGeneration)
        pairing.success = true
        prefs.setTelemetryEnabled(true)
        assertEquals(paired.copy(enabled = true), preferences().telemetryConfig.value)
    }

    /** A failed commit may still have mutated SharedPreferences' in-process map. */
    internal class Preferences {
        val values = mutableMapOf<String, Any?>()
        var success = true
        private val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putBoolean", "putLong", "putString" -> proxy.also { values[args[0] as String] = args[1] }
                "remove" -> proxy.also { values.remove(args[0]) }
                "commit" -> success
                "apply" -> null
                else -> error(method.name)
            }
        } as SharedPreferences.Editor

        val store = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "edit" -> editor
                "getBoolean", "getLong", "getString" -> values[args[0]] ?: args[1]
                else -> error(method.name)
            }
        } as SharedPreferences
    }
}
