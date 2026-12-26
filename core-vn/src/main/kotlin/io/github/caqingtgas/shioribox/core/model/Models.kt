package io.github.caqingtgas.shioribox.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class GameLocale(
    val unixLocale: String,
    val codePage: Int,
    val oemCodePage: Int,
    val lcidHex: String,
    val notoFamily: String,
    val fontconfigLang: String,
    val displayNameZh: String
) {
    AUTO("zh_CN.UTF-8", 936, 936, "0804", "Noto Sans CJK SC", "zh-cn", "自动识别"),
    ZH_CN("zh_CN.UTF-8", 936, 936, "0804", "Noto Sans CJK SC", "zh-cn", "简体中文 (CP936)"),
    JA_JP("ja_JP.UTF-8", 932, 932, "0411", "Noto Sans CJK JP", "ja", "日区 (Shift-JIS / CP932)"),
    ZH_TW("zh_TW.UTF-8", 950, 950, "0404", "Noto Sans CJK TC", "zh-tw", "繁体中文 (Big5 / CP950)"),
    EN_US("en_US.UTF-8", 1252, 437, "0409", "Noto Sans CJK SC", "en", "西文 (CP1252)")
}

@Serializable
enum class PeArchitecture { X86_32, X86_64, ARM64, UNKNOWN }

@Serializable
enum class LaunchTrack(val id: String, val displayNameZh: String) {
    AUTO("auto", "自动选择"),
    WINDOWS_WINE("windows-wine", "Windows 兼容层"),
    NATIVE_WEBVIEW("native-webview", "内置轻运行舱"),
}

@Serializable
enum class WebGameKind { NONE, HTML5, TYRANO, RPG_MAKER_MV, RPG_MAKER_MZ, ELECTRON_ASAR }

@Serializable
enum class ConfigValueSource { AUTO, MANUAL }

/** Entry and web root are relative to the game directory, or to the ASAR root when present. */
@Serializable
data class WebGameProbeResult(
    val kind: WebGameKind = WebGameKind.NONE,
    val entryRelativePath: String? = null,
    val asarRelativePath: String? = null,
    val webRootRelativePath: String? = null,
    val canRunInNativeWebView: Boolean = false,
    val requiresWindowsFallback: Boolean = false,
    val fallbackReasonZh: String? = null,
)

@Serializable
enum class RendererBackend(val id: String, val displayNameZh: String) {
    CNC_DDRAW("cnc-ddraw", "cnc-ddraw（经典 2D 兼容）"),
    WINED3D("wined3d", "WineD3D（稳态默认）"),
    DXVK_SAREK("dxvk-1.11.1-sarek", "DXVK Sarek（Adreno 6xx 优化）"),
    DXVK_MODERN("dxvk-2.4.1", "DXVK 2.4+（现代 DX9–11）")
}

@Serializable
enum class VulkanDriverMode(val id: String, val displayNameZh: String) {
    AUTO("auto", "自动匹配"),
    TURNIP("turnip", "Mesa Turnip（骁龙开源驱动）"),
    SYSTEM("system", "系统原生 Adreno 驱动")
}

@Serializable
enum class WineRuntimeMode(val id: String, val displayNameZh: String) {
    WOW64_BOX64("wow64-box64", "Wine x86_64 WoW64 + Box64（32 位稳态首选）"),
    ARM64EC_FEX("arm64ec-fex", "Proton ARM64EC + FEX/WOWBox64（现代 64 位）")
}

@Serializable
enum class TranslatorPreset(val id: String, val displayNameZh: String) {
    CONSERVATIVE("conservative", "极致稳定（防老引擎闪退）"),
    COMPATIBILITY("compatibility", "平衡兼容（默认推荐）"),
    PERFORMANCE("performance", "性能优先")
}

@Serializable
enum class AdrenoGeneration {
    ADRENO_6XX,
    ADRENO_710_720_732,
    ADRENO_7XX_TURNIP,
    ADRENO_8XX,
    OTHER_GPU
}

@Serializable
data class PeInspectionResult(
    val isValidPe: Boolean,
    val architecture: PeArchitecture = PeArchitecture.UNKNOWN,
    val isDotNet: Boolean = false,
    val importedDlls: List<String> = emptyList(),
    val requiresVcRedist: Boolean = false,
    val requiresD3dx9: Boolean = false,
    val usesDirectDraw: Boolean = false,
    val usesDirect3d9: Boolean = false,
    val usesDirect3d11: Boolean = false,
    val errorMessage: String? = null,
    val isPacked: Boolean = false,
    val entryPointVa: Long? = null,
    val delayImportedDlls: List<String> = emptyList(),
)

@Serializable
data class HookDllCandidate(
    val fileName: String,
    val dllBaseName: String,
    val safeToAutoOverride: Boolean,
    val blockedAsCoreSystem: Boolean = false,
    val reasonZh: String,
    val peArchitecture: PeArchitecture = PeArchitecture.UNKNOWN,
)

@Serializable
data class EngineMatch(
    val engineId: String,
    val displayName: String,
    val confidence: Int,
    val matchedSignals: List<String>,
    val suggestedLocale: GameLocale? = null,
    val preferredRenderer: RendererBackend = RendererBackend.WINED3D
)

@Serializable
data class LaunchPreset(
    val wineRuntime: WineRuntimeMode,
    val renderer: RendererBackend,
    val vulkanDriver: VulkanDriverMode,
    val translatorPreset: TranslatorPreset,
    val recommendedLocale: GameLocale,
    val virtualDesktop: Boolean = false,
    val resolution: String = "1280x720",
    val notesZh: List<String> = emptyList(),
    val launchTrack: LaunchTrack = LaunchTrack.WINDOWS_WINE,
)

@Serializable
data class GameInspectionReport(
    val gameDirPath: String,
    val executableName: String,
    val pe: PeInspectionResult,
    val engine: EngineMatch,
    val hookDlls: List<HookDllCandidate>,
    val recommendedPreset: LaunchPreset,
    val detectedCoverRelativePath: String? = null,
    val detectedSaveSubdirs: List<String> = emptyList(),
    val webProbe: WebGameProbeResult = WebGameProbeResult(),
)
