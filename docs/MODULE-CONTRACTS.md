# ShioriBox（栞匣）模块接口契约（v1 冻结基线）

本文件冻结 `:core-vn`、`:core-runtime` 与 `:app` 三个 Gradle 模块之间的公开包名、数据模型与函数签名，确保多执行者并行实施时零接口漂移、零合并冲突。

---

## 一、`:core-vn` 公开契约（纯 JVM Kotlin，零 Android 依赖）

基础包名：`io.github.caqingtgas.shioribox.core`

### 1.1 `model` — 核心共享枚举与值对象 (`io.github.caqingtgas.shioribox.core.model`)

```kotlin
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
    val errorMessage: String? = null
)

@Serializable
data class HookDllCandidate(
    val fileName: String,
    val dllBaseName: String,
    val safeToAutoOverride: Boolean,
    val blockedAsCoreSystem: Boolean = false,
    val reasonZh: String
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
    val notesZh: List<String> = emptyList()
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
    val detectedSaveSubdirs: List<String> = emptyList()
)
```

### 1.2 `pe` — PE32/PE64 解析器 (`io.github.caqingtgas.shioribox.core.pe`)
- `object PeInspector`:
  - `fun inspect(file: File): PeInspectionResult`
  - `fun inspect(bytes: ByteArray): PeInspectionResult`

### 1.3 `dll` — 外挂代理 DLL 扫描与覆写合成 (`io.github.caqingtgas.shioribox.core.dll`)
- `object HookDllScanner`:
  - `val SAFE_PROXY_WHITELIST: Set<String>`
  - `val CORE_SYSTEM_BLACKLIST: Set<String>`
  - `fun scanDirectory(gameDir: File): List<HookDllCandidate>`
  - `fun buildWineDllOverrides(candidates: List<HookDllCandidate>, disabledBaseNames: Set<String> = emptySet(), extraOverrides: Map<String, String> = emptyMap()): String`

### 1.4 `engine` — 引擎指纹、目录体检与骁龙路由 (`io.github.caqingtgas.shioribox.core.engine`)
- `object EngineFingerprinter`:
  - `fun identify(gameDir: File, pe: PeInspectionResult): EngineMatch`
  - `fun listSupportedEngineIds(): List<String>` (不少于 22 种)
- `object AdrenoPresetRouter`:
  - `fun detectAdrenoGeneration(gpuRenderer: String?): AdrenoGeneration`
  - `fun recommendPreset(engine: EngineMatch, pe: PeInspectionResult, gpuRenderer: String?): LaunchPreset`
- `object GameDirectoryScanner`:
  - `fun discoverExecutables(gameDir: File): List<File>`
  - `fun inspectGame(gameDir: File, executableFile: File, gpuRenderer: String? = null): GameInspectionReport`

### 1.5 `locale` — CJK 字体映射、`fonts.conf` 与 Wine 注册表直写 (`io.github.caqingtgas.shioribox.core.locale`)
- `data class WineRegistryEntry(val section: String, val name: String, val value: String, val type: RegValueType = RegValueType.SZ)`
- `enum class RegValueType { SZ, DWORD, MULTI_SZ }`
- `object CjkProfileGenerator`:
  - `const val NOTO_CJK_FILENAME: String = "NotoSansCJK-Regular.ttc"`
  - `fun resolveEffectiveLocale(requested: GameLocale, engineSuggested: GameLocale? = null): GameLocale`
  - `fun buildFontReplacements(locale: GameLocale): Map<String, String>` (不少于 35 条)
  - `fun buildSystemLinkEntries(locale: GameLocale): Map<String, List<String>>`
  - `fun buildUserRegPatches(locale: GameLocale): List<WineRegistryEntry>`
  - `fun buildSystemRegPatches(locale: GameLocale): List<WineRegistryEntry>`
  - `fun buildLocaleEnvVars(locale: GameLocale): Map<String, String>` (包含 `VN_WINE_LOCALE`, `LC_ALL`, `LANG`)
- `object FontConfigGenerator`:
  - `fun generateFontsConf(wineFontsDir: String, extraFontDirs: List<String>, cacheDir: String, locale: GameLocale): String`
- `object WineRegistryPatcher`:
  - `fun patchContent(existingContent: String, patches: List<WineRegistryEntry>): String`
  - `fun patchFile(regFile: File, patches: List<WineRegistryEntry>)`

### 1.6 `doctor` — 人话化闪退诊断与脱敏打包 (`io.github.caqingtgas.shioribox.core.doctor`)
- `@Serializable enum class RepairActionType { SWITCH_LOCALE_JP, SWITCH_LOCALE_ZH_CN, ENABLE_HOOK_DLLS, ENABLE_VIDEO_SAFE_MODE, SWITCH_RENDERER_WINED3D, SWITCH_DRIVER_SYSTEM, SWITCH_WINE_WOW64_BOX64, INSTALL_VC_REDIST, EXPORT_DIAGNOSTIC_BUNDLE }`
- `@Serializable enum class DiagnosisSeverity { CRITICAL, HIGH, MEDIUM, INFO }`
- `@Serializable data class DiagnosticFinding(val ruleId: String, val severity: DiagnosisSeverity, val titleZh: String, val explanationZh: String, val actionLabelZh: String, val actionType: RepairActionType, val matchedEvidence: String)`
- `@Serializable data class CrashContext(val exitCode: Int, val runDurationMs: Long, val activeLocale: GameLocale, val wineRuntime: WineRuntimeMode, val renderer: RendererBackend, val videoSafeMode: Boolean, val detectedDisabledHookDlls: List<String> = emptyList())`
- `object CrashDoctorEngine`:
  - `fun diagnose(logText: String, context: CrashContext): List<DiagnosticFinding>`
  - `fun scrubSensitivePaths(logText: String, gameDirPath: String? = null): String`
- `object DiagnosticBundleBuilder`:
  - `const val MAX_TOTAL_LOG_BYTES: Long = 32L * 1024L * 1024L`
  - `const val MAX_RETENTION_DAYS: Int = 7`
  - `fun enforceLogQuota(logsDir: File, nowEpochMs: Long = System.currentTimeMillis())`
  - `fun createSanitizedZip(outputZip: File, sessionId: String, metadataJson: String, rawLogs: Map<String, String>, gameDirPath: String? = null)`

### 1.7 `saves` — 跨设备存档定位与 `.vnsave.zip` (`io.github.caqingtgas.shioribox.core.saves`)
- `@Serializable enum class SaveRootType { GAME_DIR, APPDATA_ROAMING, APPDATA_LOCAL, DOCUMENTS, SAVED_GAMES }`
- `@Serializable data class SaveLocationSummary(val rootType: SaveRootType, val relativePath: String, val absolutePath: String, val fileCount: Int, val totalBytes: Long, val lastModifiedMs: Long)`
- `@Serializable data class SaveArchiveManifest(val schemaVersion: Int = 1, val gameId: String, val gameTitle: String, val exportedAtEpochMs: Long, val sourceDevice: String, val entries: List<SaveArchiveEntry>)`
- `@Serializable data class SaveArchiveEntry(val rootType: SaveRootType, val relativePath: String, val sizeBytes: Long, val sha256: String)`
- `object SaveLocator`:
  - `fun locateSaves(gameDir: File, winePrefixDriveC: File, wineUser: String = "xuser", extraHints: List<String> = emptyList()): List<SaveLocationSummary>`
- `object SaveArchiveManager`:
  - `fun exportZip(outputZip: File, gameId: String, gameTitle: String, sourceDevice: String, locations: List<SaveLocationSummary>, rootDirs: Map<SaveRootType, File>): SaveArchiveManifest`
  - `fun importZip(inputZip: File, targetRootDirs: Map<SaveRootType, File>, backupDir: File): SaveArchiveManifest` (防 Zip Slip 路径穿越 + 写前自动备份)

### 1.8 `manifest` — 运行时底座包清单与强校验 (`io.github.caqingtgas.shioribox.core.manifest`)
- `@Serializable enum class RuntimeComponentType { IMAGEFS, WINE_PROTON, BOX64, WOWBOX64, FEXCORE, FONT_CJK, LAV_FILTERS, DXVK, CNC_DDRAW, TURNIP }`
- `@Serializable data class RuntimeComponentSpec(val id: String, val type: RuntimeComponentType, val displayNameZh: String, val version: String, val requiredForMvp: Boolean, val urls: List<String>, val expectedSha256: String?, val approxSizeBytes: Long, val licenseSpdx: String, val archiveFormat: String)`
- `object RuntimeCatalog`:
  - `fun defaultComponents(): List<RuntimeComponentSpec>`
- `object Sha256Verifier`:
  - `fun sha256Hex(file: File): String`
  - `fun sha256Hex(bytes: ByteArray): String`
  - `fun verify(file: File, expectedSha256: String): Boolean`

---

## 二、`:core-runtime` 公开契约（Android Library + NDK）

基础包名：`io.github.caqingtgas.shioribox.runtime`

- `data class RuntimeInstallStatus(val isReadyToLaunch: Boolean, val installedIds: Set<String>, val missingRequiredIds: List<String>, val imageFsVersion: String?, val wineBinaryPath: String?, val box64BinaryPath: String?, val notoFontInstalled: Boolean, val lavFiltersInstalled: Boolean)`
- `data class RuntimeProgress(val componentId: String, val stageZh: String, val percent: Int)`
- `data class VnLaunchRequest(val gameId: String, val gameTitle: String, val gameDir: File, val executableFile: File, val locale: GameLocale, val wineRuntime: WineRuntimeMode, val renderer: RendererBackend, val vulkanDriver: VulkanDriverMode, val translatorPreset: TranslatorPreset, val hookDllCandidates: List<HookDllCandidate>, val disabledHookDlls: Set<String>, val videoSafeMode: Boolean, val resolution: String = "1280x720", val virtualDesktop: Boolean = false)`
- `data class VnSessionOutcome(val sessionId: String, val exitCode: Int, val durationMs: Long, val logFile: File?, val rawLogSnippet: String, val findings: List<DiagnosticFinding>)`
- `data class TouchGestureConfig(val directTouchEnabled: Boolean = true, val twoFingerTapRightClick: Boolean = true, val twoFingerVerticalScroll: Boolean = true, val longPressCtrlSkip: Boolean = true, val longPressThresholdMs: Long = 450L, val precisionTrackpadMode: Boolean = false)`
- `class ShioriRuntimeManager(context: Context)`:
  - `fun getStatus(): RuntimeInstallStatus`
  - `fun getImageFsRoot(): File`
  - `fun getPrefixDir(): File`
  - `fun getLogsDir(): File`
  - `fun getBackupsDir(): File`
  - `fun getGpuRendererString(): String`
  - `suspend fun installComponentOnline(spec: RuntimeComponentSpec, onProgress: (RuntimeProgress) -> Unit): Result<Unit>`
  - `suspend fun importLocalPackage(uri: Uri, onProgress: (RuntimeProgress) -> Unit): Result<String>` (支持 `.shioripack` / `.wcp` / `.tar.zst` / `.txz` / `.tzst` / `.ttc` / `.zip`，带 Zip Slip 防护)
  - `suspend fun initializePrefixIfNeeded(onProgress: (RuntimeProgress) -> Unit): Result<Unit>`
- `class ShioriLaunchOrchestrator(context: Context, runtimeManager: ShioriRuntimeManager)`:
  - `fun prepareEnvironment(request: VnLaunchRequest): PreparedLaunchPlan` (生成 `fonts.conf`、直写 `user.reg`/`system.reg`、组装含 `libvnlocale.so` 的 `LD_PRELOAD` 与 `WINEDLLOVERRIDES`、绝不禁用 `PROTON_VIDEO_CONVERT`/`PROTON_DEMUX`)
  - `fun startSession(request: VnLaunchRequest, surfaceHost: VnDisplaySurfaceHost, onLogLine: (String) -> Unit, onFinished: (VnSessionOutcome) -> Unit): ActiveVnSession`
- `interface ActiveVnSession`:
  - `val sessionId: String`
  - `fun sendMouseClick(x: Int, y: Int, rightButton: Boolean = false)`
  - `fun sendMouseScroll(up: Boolean)`
  - `fun setCtrlHeld(held: Boolean)`
  - `fun sendKeyTap(xKeySym: Int)`
  - `fun stopGracefully()`
- `class VnDirectTouchView(context: Context)`:
  - 继承 Android `View` / `FrameLayout`，内嵌 X11 显示 Surface 与 `DirectTouch` / 多指手势 / 硬件键鼠与触控笔透传，并实现 `VnDisplaySurfaceHost`。
  - `fun updateGestureConfig(config: TouchGestureConfig)`
  - `fun attachSession(session: ActiveVnSession?)`
  - `fun setCtrlSkipLocked(locked: Boolean)`
  - `fun triggerRightClickCenter()`
  - `fun triggerKeyPress(keyCode: Int)`
