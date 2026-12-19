package io.github.caqingtgas.shioribox.data

import android.content.Context
import io.github.caqingtgas.shioribox.BuildConfig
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
}
