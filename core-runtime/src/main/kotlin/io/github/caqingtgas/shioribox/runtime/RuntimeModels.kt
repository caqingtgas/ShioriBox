package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.xserver.XServer
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticFinding
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import java.io.File

data class RuntimeInstallStatus(
    val isReadyToLaunch: Boolean,
    val installedIds: Set<String>,
    val missingRequiredIds: List<String>,
    val imageFsVersion: String?,
    val wineBinaryPath: String?,
    val box64BinaryPath: String?,
    val notoFontInstalled: Boolean,
    val lavFiltersInstalled: Boolean,
    val prefixInitialized: Boolean = false,
    val arm64EcInstalled: Boolean = false,
    val cncDdrawInstalled: Boolean = false,
    val dxvkSarekInstalled: Boolean = false,
    val dxvkModernInstalled: Boolean = false,
    val unverifiedCustomIds: Set<String> = emptySet(),
)

data class RuntimeProgress(
    val componentId: String,
    val stageZh: String,
    val percent: Int,
)

data class VnLaunchRequest(
    val gameId: String,
    val gameTitle: String,
    val gameDir: File,
    val executableFile: File,
    val locale: GameLocale,
    val wineRuntime: WineRuntimeMode,
    val renderer: RendererBackend,
    val vulkanDriver: VulkanDriverMode,
    val translatorPreset: TranslatorPreset,
    val hookDllCandidates: List<HookDllCandidate>,
    val disabledHookDlls: Set<String>,
    val videoSafeMode: Boolean,
    val resolution: String = "1280x720",
    val virtualDesktop: Boolean = false,
    val verboseDiagnostics: Boolean = true,
    val engineId: String = "",
    val chromiumSoftwareMode: Boolean = true,
    val mountVirtualCdRom: Boolean = false,
)

data class PreparedLaunchPlan(
    val command: List<String>,
    val workingDir: File,
    val environment: Map<String, String>,
    val effectiveLocale: GameLocale,
    val wineDllOverrides: String,
    val fontsConfPath: File,
    val warmServerReused: Boolean = false,
)

data class VnSessionOutcome(
    val sessionId: String,
    val exitCode: Int,
    val durationMs: Long,
    val logFile: File?,
    val rawLogSnippet: String,
    val findings: List<DiagnosticFinding>,
)

data class TouchGestureConfig(
    val directTouchEnabled: Boolean = true,
    val twoFingerTapRightClick: Boolean = true,
    val twoFingerVerticalScroll: Boolean = true,
    val longPressCtrlSkip: Boolean = true,
    val longPressThresholdMs: Long = 450L,
    val precisionTrackpadMode: Boolean = false,
    val autoFitActiveWindow: Boolean = true,
)

interface VnDisplaySurfaceHost {
    fun attachXServer(xServer: XServer?)
}

interface ActiveVnSession {
    val sessionId: String
    fun sendMouseClick(x: Int, y: Int, rightButton: Boolean = false)
    fun sendMouseScroll(up: Boolean)
    fun setCtrlHeld(held: Boolean)
    fun sendKeyTap(xKeySym: Int)
    fun stopGracefully(reason: String = "USER_STOP")
}
