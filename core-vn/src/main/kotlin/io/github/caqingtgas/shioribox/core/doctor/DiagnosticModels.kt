package io.github.caqingtgas.shioribox.core.doctor

import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import kotlinx.serialization.Serializable

@Serializable
enum class RepairActionType { SWITCH_LOCALE_JP, SWITCH_LOCALE_ZH_CN, ENABLE_HOOK_DLLS, ENABLE_VIDEO_SAFE_MODE, SWITCH_RENDERER_WINED3D, SWITCH_DRIVER_SYSTEM, SWITCH_WINE_WOW64_BOX64, INSTALL_VC_REDIST, EXPORT_DIAGNOSTIC_BUNDLE }

@Serializable
enum class DiagnosisSeverity { CRITICAL, HIGH, MEDIUM, INFO }

@Serializable
data class DiagnosticFinding(val ruleId: String, val severity: DiagnosisSeverity, val titleZh: String, val explanationZh: String, val actionLabelZh: String, val actionType: RepairActionType, val matchedEvidence: String)

@Serializable
data class CrashContext(
    val exitCode: Int,
    val runDurationMs: Long,
    val activeLocale: GameLocale,
    val wineRuntime: WineRuntimeMode,
    val renderer: RendererBackend,
    val videoSafeMode: Boolean,
    val detectedDisabledHookDlls: List<String> = emptyList(),
    val terminatedByUser: Boolean = false,
    val detectedRegistryTool: String? = null,
    val isRegistryHelper: Boolean = false,
    val lastCanvasBlackRatio: Float? = null,
)
