package io.github.caqingtgas.shioribox.data

import android.content.Context
import io.github.caqingtgas.shioribox.BuildConfig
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
    val verboseDiagnostics: Boolean = BuildConfig.DEBUG,
)

class AppPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("shioribox_prefs", Context.MODE_PRIVATE)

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
            longPressCtrlSkip = prefs.getBoolean("long_press_ctrl", true),
            longPressThresholdMs = prefs.getLong("long_press_ms", 450L),
            precisionTrackpadMode = prefs.getBoolean("precision_trackpad", false),
            autoFitActiveWindow = prefs.getBoolean("auto_fit_window", true),
        )
        return UserSettings(
            themeMode = theme,
            gestureConfig = gesture,
            showCapsuleOnLaunch = prefs.getBoolean("show_capsule", true),
            verboseDiagnostics = prefs.getBoolean("verbose_diagnostics", BuildConfig.DEBUG),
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
            .putBoolean("precision_trackpad", config.precisionTrackpadMode)
            .putBoolean("auto_fit_window", config.autoFitActiveWindow)
            .apply()
        _settings.value = readSettings()
    }

    fun updateShowCapsuleOnLaunch(show: Boolean) {
        prefs.edit().putBoolean("show_capsule", show).apply()
        _settings.value = readSettings()
    }

    fun updateVerboseDiagnostics(enabled: Boolean) {
        prefs.edit().putBoolean("verbose_diagnostics", enabled).apply()
        _settings.value = readSettings()
    }

    fun hasBuildDefaultTelemetry(): Boolean {
        if (!BuildConfig.TELEMETRY_CAPABLE) return false
        val defaultUrl = normalizeHttpsEndpointUrl(BuildConfig.DEFAULT_TELEMETRY_URL)
        val defaultToken = BuildConfig.DEFAULT_TELEMETRY_TOKEN.trim()
        return isValidHttpsEndpointUrl(defaultUrl) && isValidBearerToken(defaultToken)
    }

    fun updateTelemetryConfig(enabled: Boolean, endpointUrl: String, bearerToken: String) {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        val cleanUrl = normalizeHttpsEndpointUrl(endpointUrl)
        val cleanToken = bearerToken.trim()
        prefs.edit()
            .putBoolean(KEY_TELEMETRY_USER_OVERRIDDEN, true)
            .putBoolean(KEY_TELEMETRY_ENABLED, enabled)
            .putString(KEY_TELEMETRY_URL, cleanUrl)
            .putString(KEY_TELEMETRY_TOKEN, cleanToken)
            .apply()
        _telemetryConfig.value = readTelemetryConfig()
    }

    fun setTelemetryEnabled(enabled: Boolean) {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        val current = _telemetryConfig.value
        prefs.edit()
            .putBoolean(KEY_TELEMETRY_USER_OVERRIDDEN, true)
            .putBoolean(KEY_TELEMETRY_ENABLED, enabled)
            .putString(KEY_TELEMETRY_URL, current.endpointUrl)
            .putString(KEY_TELEMETRY_TOKEN, current.bearerToken)
            .apply()
        _telemetryConfig.value = readTelemetryConfig()
    }

    fun resetTelemetryToBuildDefault() {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        prefs.edit()
            .remove(KEY_TELEMETRY_USER_OVERRIDDEN)
            .remove(KEY_TELEMETRY_ENABLED)
            .remove(KEY_TELEMETRY_URL)
            .remove(KEY_TELEMETRY_TOKEN)
            .apply()
        _telemetryConfig.value = readTelemetryConfig()
    }

    private fun readTelemetryConfig(): TelemetryConfig = resolveTelemetryConfig(
        telemetryCapable = BuildConfig.TELEMETRY_CAPABLE,
        defaultUrl = BuildConfig.DEFAULT_TELEMETRY_URL,
        defaultToken = BuildConfig.DEFAULT_TELEMETRY_TOKEN,
        userOverridden = prefs.getBoolean(KEY_TELEMETRY_USER_OVERRIDDEN, false),
        storedEnabled = prefs.getBoolean(KEY_TELEMETRY_ENABLED, false),
        storedUrl = prefs.getString(KEY_TELEMETRY_URL, "") ?: "",
        storedToken = prefs.getString(KEY_TELEMETRY_TOKEN, "") ?: "",
    )

    companion object {
        private const val KEY_TELEMETRY_USER_OVERRIDDEN = "telemetry_user_overridden"
        private const val KEY_TELEMETRY_ENABLED = "telemetry_enabled"
        private const val KEY_TELEMETRY_URL = "telemetry_url"
        private const val KEY_TELEMETRY_TOKEN = "telemetry_token"
    }
}

internal fun resolveTelemetryConfig(
    telemetryCapable: Boolean,
    defaultUrl: String,
    defaultToken: String,
    userOverridden: Boolean,
    storedEnabled: Boolean,
    storedUrl: String,
    storedToken: String,
): TelemetryConfig {
    if (!telemetryCapable) return TelemetryConfig()
    val normDefaultUrl = normalizeHttpsEndpointUrl(defaultUrl)
    val normDefaultToken = defaultToken.trim()
    val hasValidDefault = isValidHttpsEndpointUrl(normDefaultUrl) && isValidBearerToken(normDefaultToken)
    if (!userOverridden) {
        return if (hasValidDefault) {
            TelemetryConfig(
                enabled = true,
                endpointUrl = normDefaultUrl,
                bearerToken = normDefaultToken,
                isUsingBuildDefault = true,
            )
        } else {
            TelemetryConfig()
        }
    }
    return TelemetryConfig(
        enabled = storedEnabled,
        endpointUrl = normalizeHttpsEndpointUrl(storedUrl),
        bearerToken = storedToken.trim(),
        isUsingBuildDefault = false,
    )
}
