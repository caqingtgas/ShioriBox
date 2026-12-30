package io.github.caqingtgas.shioribox.data

import android.content.Context
import android.content.SharedPreferences
import io.github.caqingtgas.shioribox.diag.AppCrashTracker
import io.github.caqingtgas.shioribox.diag.TelemetryConfig
import io.github.caqingtgas.shioribox.diag.isValidBearerToken
import io.github.caqingtgas.shioribox.diag.isValidHttpsEndpointUrl
import io.github.caqingtgas.shioribox.diag.normalizeHttpsEndpointUrl
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UserSettings(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val gestureConfig: TouchGestureConfig = TouchGestureConfig(),
    val showCapsuleOnLaunch: Boolean = true,
    val showSideQuickBars: Boolean = true,
    val verboseDiagnostics: Boolean = false,
    val autoCheckUpdates: Boolean = true,
)

class AppPreferences internal constructor(
    private val prefs: SharedPreferences,
    private val telemetryPrefs: SharedPreferences,
    private val advanceExitCursor: (Long) -> Unit,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_MAIN, Context.MODE_PRIVATE),
        context.applicationContext.getSharedPreferences(PREFS_TELEMETRY_PAIRING, Context.MODE_PRIVATE),
        { timestamp -> AppCrashTracker.advanceExitCursor(context.applicationContext, timestamp) },
    )

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private val _telemetryConfig = MutableStateFlow(readTelemetryConfig())
    val telemetryConfig: StateFlow<TelemetryConfig> = _telemetryConfig.asStateFlow()

    private fun readSettings(): UserSettings {
        val theme = runCatching {
            ThemeMode.valueOf(prefs.getString("theme_mode", ThemeMode.DARK.name) ?: ThemeMode.DARK.name)
        }.getOrDefault(ThemeMode.DARK)

        val gesture = TouchGestureConfig(
            directTouchEnabled = prefs.getBoolean("direct_touch", true),
            twoFingerTapRightClick = prefs.getBoolean("two_finger_right_click", true),
            twoFingerVerticalScroll = prefs.getBoolean("two_finger_scroll", true),
            longPressCtrlSkip = prefs.getBoolean("long_press_ctrl", false),
            longPressThresholdMs = prefs.getLong("long_press_ms", 600L),
            tapDebounceMs = prefs.getLong("tap_debounce_ms", 140L),
            enableSliderDrag = prefs.getBoolean("enable_slider_drag", true),
            precisionTrackpadMode = prefs.getBoolean("precision_trackpad", false),
            autoFitActiveWindow = prefs.getBoolean("auto_fit_window", true),
        )
        return UserSettings(
            themeMode = theme,
            gestureConfig = gesture,
            showCapsuleOnLaunch = prefs.getBoolean("show_capsule", true),
            showSideQuickBars = prefs.getBoolean("show_side_quick_bars", true),
            verboseDiagnostics = prefs.getBoolean("verbose_diagnostics", false),
            autoCheckUpdates = prefs.getBoolean("auto_check_updates", true),
        )
    }

    fun updateThemeMode(mode: ThemeMode) {
        prefs.edit().putString("theme_mode", mode.name).apply()
        _settings.value = readSettings()
    }

    fun updateGestureConfig(config: TouchGestureConfig) {
        prefs.edit()
            .putBoolean("direct_touch", config.directTouchEnabled)
            .putBoolean("two_finger_right_click", config.twoFingerTapRightClick)
            .putBoolean("two_finger_scroll", config.twoFingerVerticalScroll)
            .putBoolean("long_press_ctrl", config.longPressCtrlSkip)
            .putLong("long_press_ms", config.longPressThresholdMs)
            .putLong("tap_debounce_ms", config.tapDebounceMs)
            .putBoolean("enable_slider_drag", config.enableSliderDrag)
            .putBoolean("precision_trackpad", config.precisionTrackpadMode)
            .putBoolean("auto_fit_window", config.autoFitActiveWindow)
            .apply()
        _settings.value = readSettings()
    }

    fun updateShowCapsuleOnLaunch(show: Boolean) {
        prefs.edit().putBoolean("show_capsule", show).apply()
        _settings.value = readSettings()
    }

    fun updateShowSideQuickBars(show: Boolean) {
        prefs.edit().putBoolean("show_side_quick_bars", show).apply()
        _settings.value = readSettings()
    }

    fun updateVerboseDiagnostics(enabled: Boolean) {
        prefs.edit().putBoolean("verbose_diagnostics", enabled).apply()
        _settings.value = readSettings()
    }

    fun updateAutoCheckUpdates(enabled: Boolean) {
        prefs.edit().putBoolean("auto_check_updates", enabled).apply()
        _settings.value = readSettings()
    }

    /**
     * Persists user-verified pairing credentials in app-private storage (allowBackup=false).
     * Automatically activates verboseDiagnostics when enabled so D7 diagnostics stay complete in Release builds.
     */
    @Synchronized
    fun pairTelemetry(
        endpointUrl: String,
        bearerToken: String,
        enabled: Boolean = true,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): TelemetryConfig {
        val next = resolveTelemetryConfig(
            storedEnabled = enabled,
            storedUrl = endpointUrl,
            storedToken = bearerToken,
            pairingGeneration = _telemetryConfig.value.pairingGeneration + 1L,
            pairedAtEpochMs = nowEpochMs,
        )
        require(next.isConfigured) { "远程诊断配对信息无效" }
        advanceExitCursor(nowEpochMs)
        commitTelemetry(next)
        return next
    }

    @Synchronized
    fun setTelemetryEnabled(enabled: Boolean) {
        val current = _telemetryConfig.value
        val next = current.copy(enabled = enabled && current.isConfigured)
        if (next.isActive && !current.isActive) {
            // Establish the lower bound before making the restored authorization visible.
            advanceExitCursor(System.currentTimeMillis())
        }
        commitTelemetry(next)
    }

    @Synchronized
    fun unpairTelemetry(): Long {
        val next = TelemetryConfig(pairingGeneration = _telemetryConfig.value.pairingGeneration + 1L)
        commitTelemetry(next)
        return next.pairingGeneration
    }

    private fun commitTelemetry(next: TelemetryConfig) {
        // SharedPreferences can change its in-memory map even when the disk write fails.
        // Always commit a complete snapshot. Never publish credentials from a failed edit.
        val editor = telemetryPrefs.edit()
            .putLong(KEY_TELEMETRY_PAIRING_GENERATION, next.pairingGeneration)
        if (next.isConfigured) {
            editor.putBoolean(KEY_TELEMETRY_ENABLED, next.enabled)
                .putString(KEY_TELEMETRY_URL, next.endpointUrl)
                .putString(KEY_TELEMETRY_TOKEN, next.bearerToken)
                .putLong(KEY_TELEMETRY_PAIRED_AT_MS, next.pairedAtEpochMs)
        } else {
            editor.remove(KEY_TELEMETRY_ENABLED)
                .remove(KEY_TELEMETRY_URL)
                .remove(KEY_TELEMETRY_TOKEN)
                .remove(KEY_TELEMETRY_PAIRED_AT_MS)
        }
        if (!editor.commit()) {
            _telemetryConfig.value = _telemetryConfig.value.copy(enabled = false)
            error("无法保存诊断配对设置，本次运行已暂停回传，请检查可用空间后重试")
        }
        _telemetryConfig.value = next
        if (next.isActive && !_settings.value.verboseDiagnostics) updateVerboseDiagnostics(true)
    }

    private fun readTelemetryConfig(): TelemetryConfig = resolveTelemetryConfig(
        storedEnabled = telemetryPrefs.getBoolean(KEY_TELEMETRY_ENABLED, false),
        storedUrl = telemetryPrefs.getString(KEY_TELEMETRY_URL, "") ?: "",
        storedToken = telemetryPrefs.getString(KEY_TELEMETRY_TOKEN, "") ?: "",
        pairingGeneration = telemetryPrefs.getLong(KEY_TELEMETRY_PAIRING_GENERATION, 0L),
        pairedAtEpochMs = telemetryPrefs.getLong(KEY_TELEMETRY_PAIRED_AT_MS, 0L),
    )

    companion object {
        private const val PREFS_MAIN = "shioribox_prefs"
        private const val PREFS_TELEMETRY_PAIRING = "shioribox_telemetry_pairing"
        private const val KEY_TELEMETRY_ENABLED = "telemetry_enabled"
        private const val KEY_TELEMETRY_URL = "telemetry_url"
        private const val KEY_TELEMETRY_TOKEN = "telemetry_token"
        private const val KEY_TELEMETRY_PAIRING_GENERATION = "telemetry_pairing_generation"
        private const val KEY_TELEMETRY_PAIRED_AT_MS = "telemetry_paired_at_ms"

        /** Fast lock-free check for crash handlers before full preference state is available. */
        fun isTelemetryPairedAndEnabled(context: Context): Boolean {
            val sp = context.applicationContext.getSharedPreferences(PREFS_TELEMETRY_PAIRING, Context.MODE_PRIVATE)
            return resolveTelemetryConfig(
                storedEnabled = sp.getBoolean(KEY_TELEMETRY_ENABLED, false),
                storedUrl = sp.getString(KEY_TELEMETRY_URL, "") ?: "",
                storedToken = sp.getString(KEY_TELEMETRY_TOKEN, "") ?: "",
                pairingGeneration = sp.getLong(KEY_TELEMETRY_PAIRING_GENERATION, 0L),
                pairedAtEpochMs = sp.getLong(KEY_TELEMETRY_PAIRED_AT_MS, 0L),
            ).isActive
        }
    }
}

internal fun resolveTelemetryConfig(
    storedEnabled: Boolean,
    storedUrl: String,
    storedToken: String,
    pairingGeneration: Long = 0L,
    pairedAtEpochMs: Long = 0L,
): TelemetryConfig {
    val cleanUrl = normalizeHttpsEndpointUrl(storedUrl)
    val cleanToken = storedToken.trim()
    val valid = isValidHttpsEndpointUrl(cleanUrl) && isValidBearerToken(cleanToken)
    if (!valid) {
        return TelemetryConfig(
            enabled = false,
            endpointUrl = "",
            bearerToken = "",
            pairingGeneration = pairingGeneration,
            pairedAtEpochMs = 0L,
        )
    }
    return TelemetryConfig(
        enabled = storedEnabled,
        endpointUrl = cleanUrl,
        bearerToken = cleanToken,
        pairingGeneration = pairingGeneration,
        pairedAtEpochMs = pairedAtEpochMs,
    )
}
