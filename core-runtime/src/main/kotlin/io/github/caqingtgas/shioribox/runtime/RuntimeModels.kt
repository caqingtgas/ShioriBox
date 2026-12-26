package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.xserver.XServer
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticFinding
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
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
    val userDirectX9Dlls: List<String> = emptyList(),
    val userDirectX9FileCount: Int = 0,
    val hasArm64EcStack: Boolean = arm64EcInstalled,
    val hasWow64Stack: Boolean = (wineBinaryPath != null && box64BinaryPath != null),
    val turnipInstalled: Boolean = false,
    val turnipLibraryName: String? = null,
    val openSourceFontsReady: Boolean = notoFontInstalled,
    val installedFontIds: Set<String> = emptySet(),
    val lavRegisteredArchs: Set<String> = emptySet(),
    val outdatedIds: Set<String> = emptySet(),
) {
    fun useArm64EcFor(requested: WineRuntimeMode): Boolean =
        if (hasArm64EcStack == hasWow64Stack) requested == WineRuntimeMode.ARM64EC_FEX else hasArm64EcStack
}

data class DirectX9ImportSummary(
    val importedDllNames: List<String>,
    val installedFileCount: Int,
    val skippedCount: Int,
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
    val peArchitecture: PeArchitecture = PeArchitecture.UNKNOWN,
    val workKey: String = "",
    val launchTrack: LaunchTrack = LaunchTrack.WINDOWS_WINE,
    val delayImportedDlls: List<String> = emptyList(),
)

data class PreparedLaunchPlan(
    val command: List<String>,
    val workingDir: File,
    val environment: Map<String, String>,
    val effectiveLocale: GameLocale,
    val wineDllOverrides: String,
    val fontsConfPath: File,
    val warmServerReused: Boolean = false,
    val effectivePrefixDir: File? = null,
    val effectiveWineRuntime: WineRuntimeMode? = null,
    val effectiveVulkanDriver: VulkanDriverMode? = null,
)

data class CanvasFrameSnapshot(
    val jpegBytes: ByteArray?,
    val width: Int,
    val height: Int,
    val source: String, // "gl" | "drawable" | "none"
    val blackRatio: Float, // 0f..1f, -1f if unavailable
    val meanLuma: Float, // 0f..255f, -1f if unavailable
    val captureMs: Long,
    val error: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CanvasFrameSnapshot) return false
        if (jpegBytes != null) {
            if (other.jpegBytes == null || !jpegBytes.contentEquals(other.jpegBytes)) return false
        } else if (other.jpegBytes != null) {
            return false
        }
        return width == other.width &&
            height == other.height &&
            source == other.source &&
            blackRatio == other.blackRatio &&
            meanLuma == other.meanLuma &&
            captureMs == other.captureMs &&
            error == other.error
    }

    override fun hashCode(): Int {
        var result = jpegBytes?.contentHashCode() ?: 0
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + source.hashCode()
        result = 31 * result + blackRatio.hashCode()
        result = 31 * result + meanLuma.hashCode()
        result = 31 * result + captureMs.hashCode()
        result = 31 * result + (error?.hashCode() ?: 0)
        return result
    }
}

data class LiveSessionSnapshot(
    val sessionId: String,
    val capturedAtEpochMs: Long,
    val durationMs: Long,
    val x11WindowTree: String,
    val threadSnapshot: String,
    val canvasSnapshot: CanvasFrameSnapshot?,
)

data class VnSessionOutcome(
    val sessionId: String,
    val exitCode: Int,
    val durationMs: Long,
    val logFile: File?,
    val rawLogSnippet: String,
    val findings: List<DiagnosticFinding>,
    val stopReason: String = "PROCESS_EXITED",
    val lastCanvasSnapshot: CanvasFrameSnapshot? = null,
    val lastX11WindowTree: String? = null,
    val lastThreadSnapshot: String? = null,
    val runtimeStatusAtExit: RuntimeInstallStatus? = null,
    val prefixGenerationAtExit: Long = -1L,
    val launcherExitCode: Int? = null,
    val effectivePrefixDir: File? = null,
    val presentationMetricsSummary: String? = null,
    val audioMetricsSummary: String? = null,
    val userStopped: Boolean = false,
)

data class TouchGestureConfig(
    val directTouchEnabled: Boolean = true,
    val twoFingerTapRightClick: Boolean = true,
    val twoFingerVerticalScroll: Boolean = true,
    val longPressCtrlSkip: Boolean = false,
    val longPressThresholdMs: Long = 600L,
    val precisionTrackpadMode: Boolean = false,
    val autoFitActiveWindow: Boolean = true,
    val tapDebounceMs: Long = 140L,
    val enableSliderDrag: Boolean = true,
)

interface VnDisplaySurfaceHost {
    fun attachXServer(xServer: XServer?)
    fun captureCanvasSnapshot(maxDimension: Int = 640, timeoutMs: Long = 500L): CanvasFrameSnapshot? = null
}

interface ActiveVnSession {
    val sessionId: String
    fun sendMouseClick(x: Int, y: Int, rightButton: Boolean = false)
    fun sendMouseScroll(up: Boolean)
    fun setCtrlHeld(held: Boolean)
    fun sendKeyTap(xKeySym: Int)
    /** True when this entire text was accepted for delivery to the Wine session. */
    fun sendUnicodeText(text: String): Boolean = false
    fun stopGracefully(reason: String = "USER_STOP")
    fun captureLiveSnapshotReadOnly(includeCanvas: Boolean = true): LiveSessionSnapshot? = null
    fun prepareExitCanvasBeforeSurfaceDetach(timeoutMs: Long = 140L) = Unit
}
