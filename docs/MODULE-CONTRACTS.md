# ShioriBox（栞匣）模块接口契约（v3.3 冻结基线）

- **状态**：`v3.3` 已冻结生效（承接 `v3.2`，新增窗口级双缓冲 `GPUImage` 乒乓交换 + 跨线程原生 `EGLSyncKHR` 栅栏 + 逐帧 `AHardwareBuffer_lock(READ/WRITE)/unlock` DMA-BUF 缓存同步根治 3D 移动撕裂、`WarmWineServer` `headless` 补齐 `svchost.exe` 消除子进程退出黑屏滞留、`:core-vn` 通用 32 位跨进程启动器识别自动推荐 `ARM64EC_FEX` 及旧库一次性受控迁移、下线无效自动 `BOX64_NODYNAREC` 注入，以及 `HangXRay v2` `HotIo` `syscw/wchar` 与退出态 `10×2ms` `/proc/<pid>/syscall` 短窗微采样；严格保持零 Room v4 迁移与 D4/D7 零回归）
- **基线锚点**：`v0.3.3` 候选（`versionCode = 24`，基于 `main/8641e99`，2026-12-26）
- **覆盖范围**：`:core-vn`（纯 JVM Kotlin）、`:core-runtime`（Android Library + NDK）、`:app`（Compose + Room v3 + Debug 诊断）之间的公开包名、数据模型、关键函数签名与不可破坏的运行时契约。

---

## 一、`:core-vn` 公开契约（纯 JVM Kotlin，零 Android 依赖）

基础包名：`io.github.caqingtgas.shioribox.core`

### 1.1 `model` — 核心共享枚举与值对象 (`io.github.caqingtgas.shioribox.core.model`)

```kotlin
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

@Serializable enum class PeArchitecture { X86_32, X86_64, ARM64, UNKNOWN }
@Serializable enum class RendererBackend(val id: String, val displayNameZh: String) { CNC_DDRAW, WINED3D, DXVK_SAREK, DXVK_MODERN }
@Serializable enum class VulkanDriverMode(val id: String, val displayNameZh: String) { AUTO, TURNIP, SYSTEM }
@Serializable enum class WineRuntimeMode(val id: String, val displayNameZh: String) { WOW64_BOX64, ARM64EC_FEX }
@Serializable enum class TranslatorPreset(val id: String, val displayNameZh: String) { CONSERVATIVE, COMPATIBILITY, PERFORMANCE }
@Serializable enum class AdrenoGeneration { ADRENO_6XX, ADRENO_710_720_732, ADRENO_7XX_TURNIP, ADRENO_8XX, OTHER_GPU }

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

### 1.2 `pe` — PE32/PE64 解析与图标提取 (`io.github.caqingtgas.shioribox.core.pe`)
- `object PeInspector`:
  - `fun inspect(file: File): PeInspectionResult`
  - `fun inspect(bytes: ByteArray): PeInspectionResult`
  - `fun isEnigmaVirtualBox(file: File): Boolean`（轻量 COFF 节名检测 `.enigma*`/`enigma1`/`enigma2`，容忍 EVB 虚拟 RVA 重叠）
  - **架构与入口点保留不变量**：当 COFF Machine 与 OptionalHeader 魔数（`0x010b` / `0x020b`）互相校验通过后，读取标准 `ImageBase + AddressOfEntryPoint` 为 `entryPointVa: Long?`；若后续节区或导入表校验拒绝封包/补丁二进制，仍保留已验证 `architecture` 与 `entryPointVa`，同时严格维持 `isValidPe = false`。
- `data class IconExtractionDiagnostic(val pngBytes: ByteArray?, val reason: String)`
- `object PeIconExtractor`:
  - `fun extractBestIconPng(exeFile: File): ByteArray?`
  - `fun extractBestIconPng(bytes: ByteArray): ByteArray?`
  - `fun extractBestIconWithDiagnostic(file: File): IconExtractionDiagnostic`（纯 JVM 解析 `.rsrc` `RT_GROUP_ICON`/`RT_ICON`；对内嵌 PNG 校验全部块 CRC32 与首个 IDAT zlib 头，对 1/4/8/24/32bpp DIB 含 `BI_BITFIELDS` 转码 RGBA PNG，兼容 EVB 重叠虚拟段）

### 1.3 `dll` — 外挂代理 DLL 与用户自备 DirectX 9.0c 校验 (`io.github.caqingtgas.shioribox.core.dll`)
- `object HookDllScanner`:
  - `val SAFE_PROXY_WHITELIST: Set<String>`（32 项常见代理库白名单）
  - `val CORE_SYSTEM_BLACKLIST: Set<String>`（12 项核心系统库 + `api-ms-win-*` / `ext-ms-win-*` 前缀拦截）
  - `fun scanDirectory(gameDir: File): List<HookDllCandidate>`
  - `fun buildWineDllOverrides(candidates: List<HookDllCandidate>, disabledBaseNames: Set<String> = emptySet(), extraOverrides: Map<String, String> = emptyMap()): String`（支持单个前导 `*` 全路径覆写键，同时严格拦截核心系统库与用户禁用项）
- `enum class DirectX9TargetArch { X86_32, X86_64 }`
- `data class ValidatedDirectX9Dll(val normalizedFileName: String, val dllBaseName: String, val targetArch: DirectX9TargetArch)`
- `object DirectX9DllValidator`（纯 JVM，D1 合规白名单与原生 PE 校验）:
  - `const val MAX_SINGLE_DLL_BYTES: Long = 32L * 1024 * 1024`
  - `fun isWhitelistedDllName(fileName: String): Boolean`（仅允许平级 `d3dx9_\d{2}.dll` 与 `d3dcompiler_\d{2}.dll`，拦截路径分隔符、核心系统 DLL 与 DXVK/WineD3D 库）
  - `fun normalizedBaseName(fileName: String): String?`
  - `fun isWineBuiltinPe(file: File): Boolean`（`NOFOLLOW_LINKS` 读取前 1024 字节识别 `"Wine builtin DLL"` / `"Wine placeholder DLL"` 存根）
  - `fun validateNativeDll(file: File, expectedFileName: String = file.name): ValidatedDirectX9Dll?`（联合白名单、普通文件/大小上限、非 Wine 内置存根、COFF `IMAGE_FILE_DLL` 标记与 `PeInspector` PE32/PE64 校验）

### 1.4 `engine` — 引擎指纹、目录体检与骁龙路由 (`io.github.caqingtgas.shioribox.core.engine`)
- `object EngineFingerprinter`:
  - `fun identify(gameDir: File, pe: PeInspectionResult): EngineMatch`
  - `fun listSupportedEngineIds(): List<String>`（30 种内置指纹，含 `ai6win`、`kirikiri`、`kirikiri-z`、`artemis`、`bgi`、`siglus`、`catsystem2`、`qlie`、`yu-ris`、`systemnnn`（内置 `preferredRenderer = CNC_DDRAW`）、`unity`、`tyrano`、`rpg-maker-*` 等）
  - `fun isChromiumBasedEngine(engineId: String, gameDir: File, pe: PeInspectionResult? = null): Boolean`（覆盖 `tyrano`/`rpg-maker-mv`/`rpg-maker-mz` 及 7 项 Chromium/NW.js/Electron 文件标记，不穿越符号链接）
- `object AdrenoPresetRouter`:
  - `fun detectAdrenoGeneration(gpuRenderer: String?): AdrenoGeneration`
  - `@JvmOverloads fun recommendPreset(engine: EngineMatch, pe: PeInspectionResult, gpuRenderer: String?, localeOverride: GameLocale? = null): LaunchPreset`（`unity` 引擎或 `ARM64EC_FEX` 路线默认 `virtualDesktop = true`，其余 32 位 WoW64 保持 `false`；非 Chromium/NW.js 引擎的 32 位纯 D3D9（`X86_32 && !usesDirect3d11`，含 `d3dx9_*` 与封包 `ai6win`）在所有 Adreno 型号默认路由至 `DXVK_SAREK`；64 位 Unity/Unreal 与 D3D11 在 Adreno 6xx 路由至 `DXVK_SAREK`、Adreno 7xx/8xx 路由至 `DXVK_MODERN`；非 Adreno 保持 `WINED3D`；纯 DirectDraw 与 `systemnnn` 保持 `CNC_DDRAW`；注册表辅助工具在 `GameDirectoryScanner.inspectGame` 中始终固定 `WINED3D`）
- `object GameDirectoryScanner`:
  - `fun discoverExecutables(gameDir: File): List<File>`
  - `fun discoverPrimaryExecutables(gameDir: File): List<File>`（过滤卸载/配置/乱码配置工具；全为辅助程序时回退完整列表）
  - `fun deriveDisplayTitle(gameDir: File, fallbackExe: File? = null): String`（对「本篇」「本体」「Disc1」等泛用子目录在非泛用父目录下合成「父目录 · 子目录」）
  - `fun isRegistryHelper(file: File): Boolean`
  - `fun findRegistryHelperName(vararg dirs: File): String?`
  - `fun isCrossProcessLauncher(executableFile: File, gameDir: File, pe: PeInspectionResult? = null): Boolean`（纯通用 PE32 判定：有效 32 位 PE、无 D3D9/D3D11/DDraw/D3DX9/OpenGL32 导入、导入 `psapi.dll` 或体积 `< 512 KiB`、自身与兄弟均排除注册表/配置/卸载/启动菜单等已知辅助程序、同目录存在 32 位兄弟 `.exe` 与伴随 `.dll`；在 `inspectGame()` 中命中时仅覆写 `wineRuntime = WineRuntimeMode.ARM64EC_FEX`，不联动强开 `virtualDesktop`，未装 ARM64EC 时由 `:core-runtime` 无损回退 `WOW64_BOX64`）
  - `fun classifyExecutableLabel(executableFile: File, gameDir: File): String`（返回「注册表工具 / 配置工具 / 启动菜单 / 汉化版 / 繁中版 / 日文版 / 英文版 / 封包版 / 原版 / 主程序 / 备用启动」）
  - `fun inspectGame(gameDir: File, executableFile: File, gpuRenderer: String? = null): GameInspectionReport`

### 1.5 `locale` — 区域识别、CJK 字体映射、`fonts.conf` 与 Wine 注册表直写 (`io.github.caqingtgas.shioribox.core.locale`)
- `object CjkLocaleDetector`:
  - `fun detectFromExecutableName(executableName: String): GameLocale?`（基于分隔符与驼峰边界识别显式简/繁/日/英词元与中文短语，含 `chs`/`chn`/`cn`/`cht`/`jp`/`raw` 等，不从父路径或普通英文词误判）
- `data class WineRegistryEntry(val section: String, val name: String, val value: String, val type: RegValueType = RegValueType.SZ)`
- `enum class RegValueType { SZ, DWORD, MULTI_SZ, DELETE }`
- `object CjkProfileGenerator`:
  - `const val NOTO_CJK_FILENAME: String = "NotoSansCJK-Regular.ttc"`
  - `fun resolveEffectiveLocale(requested: GameLocale, engineSuggested: GameLocale? = null): GameLocale`
  - `fun buildFontReplacements(locale: GameLocale): Map<String, String>`（48 条中日繁常见字体别名）
  - `fun buildSystemLinkEntries(locale: GameLocale): Map<String, List<String>>`
  - `fun buildUserRegPatches(locale: GameLocale): List<WineRegistryEntry>`
  - `fun buildSystemRegPatches(locale: GameLocale): List<WineRegistryEntry>`
  - `fun buildArm64EcFexPatches(): List<WineRegistryEntry>`（写入 `Software\Microsoft\Wow64\amd64` → `libarm64ecfex.dll` 与 `x86` → `libwow64fex.dll`）
  - `fun buildWow64DefaultPatches(): List<WineRegistryEntry>`（删除 `amd64` FEX 默认项并恢复 `x86` → `wow64cpu.dll`）
  - `fun buildVirtualCdRomPatches(mountCdRom: Boolean): List<WineRegistryEntry>`（写/删 `Software\Wine\Drives` `"e:"="cdrom"`）
  - `fun buildOfflineServiceTrimPatches(): List<WineRegistryEntry>`（6 项离线非必需服务设 `Start=dword:00000003`）
  - `fun buildLocaleEnvVars(locale: GameLocale): Map<String, String>`（`VN_WINE_LOCALE`、`LC_ALL`、`LANG`）
- `object FontConfigGenerator`:
  - `@JvmOverloads fun generateFontsConf(wineFontsDir: String, extraFontDirs: List<String>, cacheDir: String, locale: GameLocale, includeSystemFonts: Boolean = false): String`（默认排除 `/system/fonts`）
- `object WineRegistryPatcher`:
  - `fun patchContent(existingContent: String, patches: List<WineRegistryEntry>): String`（线性 $O(N)$ 分行、保留 `#time`/`#class` 与原行尾符、支持 `DELETE` 与多行 `hex(...)` 续行）
  - `fun patchFile(regFile: File, patches: List<WineRegistryEntry>)`（拒绝符号链接、内容无变化不落盘、同目录临时文件原子替换）

### 1.6 `doctor` — 人话化闪退诊断与诊断包构建 (`io.github.caqingtgas.shioribox.core.doctor`)
- `@Serializable enum class RepairActionType { SWITCH_LOCALE_JP, SWITCH_LOCALE_ZH_CN, ENABLE_HOOK_DLLS, ENABLE_VIDEO_SAFE_MODE, SWITCH_RENDERER_WINED3D, SWITCH_DRIVER_SYSTEM, SWITCH_WINE_WOW64_BOX64, INSTALL_VC_REDIST, EXPORT_DIAGNOSTIC_BUNDLE }`
- `@Serializable enum class DiagnosisSeverity { CRITICAL, HIGH, MEDIUM, INFO }`
- `@Serializable data class DiagnosticFinding(val ruleId: String, val severity: DiagnosisSeverity, val titleZh: String, val explanationZh: String, val actionLabelZh: String, val actionType: RepairActionType, val matchedEvidence: String)`
- `@Serializable data class CrashContext`:
  ```kotlin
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
  ```
- `object CrashDoctorEngine`:
  - `fun diagnose(logText: String, context: CrashContext): List<DiagnosticFinding>`（`terminatedByUser == true` 默认返回空；当同时满足 `lastCanvasBlackRatio >= 0.90f` 且日志命中 `d3dcompiler:D3DCompile2 ... Failed to compile shader` 时保留单条 `d3dcompiler-shader-error` 写入摘要/详情而不打断退出；覆盖 `wine-prefix-incomplete`、`enigma-virtual-box`、`missing-vc-redist`、`missing-d3dx9`、`disabled-hook-dlls`、`op-video-decode`、`locale-or-path`、`dxgi-dxvk-mismatch`、`zink-device-lost`、`d3dcompiler-shader-error`、`vk-32bit-map-overflow`、`dxvk-memory-map-oom`、`vulkan-null-pnext`、`unity-dxvk-blackscreen`、`cdrom-missing`、`graphics-init`、`x86-translation`、`missing-import-dll`、`registry-recovery-tool`、`early-exit`；`isRegistryHelper` 已正常执行 `regedit.exe`/`reg.exe` 时前置优先于 `locale-or-path` 免误报；`zink-device-lost` 与视频/`GLXPixmap` 特征突破 15s 早期退出窗口并抑制重复 `graphics-init`；`vk-32bit-map-overflow` 严格限定命中 `wine_vkMapMemory2KHR ... does not fit 32-bit pointer`，仅有 `DxvkMemoryAllocator: Mapping memory failed with VK_ERROR_OUT_OF_HOST_MEMORY` 时归入不强行改写后端的 `dxvk-memory-map-oom`，两者均抑制重复 `graphics-init`）
  - `fun scrubSensitivePaths(logText: String, gameDirPath: String? = null): String`
- `object DiagnosticBundleBuilder`:
  - `const val MAX_TOTAL_LOG_BYTES: Long = 32L * 1024L * 1024L`
  - `const val MAX_RETENTION_DAYS: Int = 7`
  - 内部保序上限：`MAX_EXPORTED_LOGS = 64`、单日志尾部截断 `4 MiB`、元数据上限 `128 KiB`
  - `fun enforceLogQuota(logsDir: File, nowEpochMs: Long = System.currentTimeMillis())`
  - `fun createSanitizedZip(outputZip: File, sessionId: String, metadataJson: String, rawLogs: Map<String, String>, gameDirPath: String? = null, sanitizePaths: Boolean = true)`（`sanitizePaths = false` 供完整调试模式保留原始文件名与路径）

### 1.7 `saves` — 跨设备存档定位与 `.vnsave.zip` (`io.github.caqingtgas.shioribox.core.saves`)
- `@Serializable enum class SaveRootType { GAME_DIR, APPDATA_ROAMING, APPDATA_LOCAL, DOCUMENTS, SAVED_GAMES }`
- `@Serializable data class SaveLocationSummary(val rootType: SaveRootType, val relativePath: String, val absolutePath: String, val fileCount: Int, val totalBytes: Long, val lastModifiedMs: Long)`
- `@Serializable data class SaveArchiveManifest(val schemaVersion: Int = 1, val gameId: String, val gameTitle: String, val exportedAtEpochMs: Long, val sourceDevice: String, val entries: List<SaveArchiveEntry>)`
- `@Serializable data class SaveArchiveEntry(val rootType: SaveRootType, val relativePath: String, val sizeBytes: Long, val sha256: String)`
- `object SaveLocator`:
  - `fun locateSaves(gameDir: File, winePrefixDriveC: File, wineUser: String = "xuser", extraHints: List<String> = emptyList()): List<SaveLocationSummary>`
- `object SaveArchiveManager`（格式 `shioribox-save-v1`）:
  - `fun exportZip(outputZip: File, gameId: String, gameTitle: String, sourceDevice: String, locations: List<SaveLocationSummary>, rootDirs: Map<SaveRootType, File>): SaveArchiveManifest`
  - `fun importZip(inputZip: File, targetRootDirs: Map<SaveRootType, File>, backupDir: File): SaveArchiveManifest`（防 Zip Slip、防符号链接、SHA-256 强校验、写前带时间戳备份与失败回滚）

### 1.8 `manifest` — 运行时底座包清单与强校验 (`io.github.caqingtgas.shioribox.core.manifest`)
- `@Serializable enum class RuntimeComponentType { IMAGEFS, WINE_PROTON, BOX64, WOWBOX64, FEXCORE, FONT_CJK, LAV_FILTERS, GRAPHICS_WRAPPER, DXVK, CNC_DDRAW, TURNIP, DIRECTX9 }`
- `@Serializable data class RuntimeComponentSpec(val id: String, val type: RuntimeComponentType, val displayNameZh: String, val version: String, val requiredForMvp: Boolean, val urls: List<String>, val expectedSha256: String?, val approxSizeBytes: Long, val licenseSpdx: String, val archiveFormat: String)`
- `object RuntimeCatalog`:
  - `fun defaultComponents(): List<RuntimeComponentSpec>`（14 项内置固定 SHA-256 组件：7 项开源必装 + 6 项开源可选 + 1 项专有可选 `directx9-jun2010`）
  - `fun effectiveComponents(hotfixRules: HotfixRulesBundle? = HotfixRulesHolder.current()): List<RuntimeComponentSpec>`（合并当前已验签生效的云端 `runtimeCatalogOverrides`，严守 `DIRECTX9` 仅允许微软官方 CDN 且 `requiredForMvp = false`）
  - `fun buildHotfixNoticesAppendix(hotfixRules: HotfixRulesBundle? = HotfixRulesHolder.current()): String`（为「开源声明」动态拼接生效中的热更开源组件许可与校验信息）
- `object Sha256Verifier`:
  - `fun sha256Hex(file: File): String`
  - `fun sha256Hex(bytes: ByteArray): String`
  - `fun verify(file: File, expectedSha256: String): Boolean`

### 1.9 `rules` — 云端兼容规则热更 Schema、ECDSA P-256 验签与熔断存储 (`io.github.caqingtgas.shioribox.core.rules`)
- `object HotfixRulesConstants`：`SUPPORTED_SCHEMA_VERSION = 1`、`BUILTIN_RULES_VERSION = 2026122501L`、`MAX_BUNDLE_BYTES = 512 KiB`、内置公钥常量 `PINNED_P256_PUBLIC_KEY_SPKI_B64`、环境变量白名单前缀/精确键（含 `BOX64_NODYNAREC`，强校验安全十六进制区间 `0x...-0x...` 且跨度 ≤ 16 MiB）与 D4–D6 禁用黑名单 `FORBIDDEN_ENV_KEYS`（显式拦截 `BOX64_NODYNAREC_DELAY`）。
- `@Serializable data class HotfixRulesBundle`：承载 `schemaVersion`、`rulesVersion`、`minAppVersionCode`、`maxAppVersionCode`、`runtimeCatalogOverrides`、`engineFingerprints`、`chromiumEngineIds`、`packerSectionNames`、`presetRules`、`launchEnvPolicies`、`cncDdrawDefaults`、`cncDdrawSectionOverrides`、`crashDoctorRules`（全纯声明式字面匹配，严禁热更任意正则）。
- `object HotfixRulesVerifier`：纯标准 JCA `EC` + `SHA256withECDSA`（兼容 Android API 26+ 与 JVM 17，零第三方加密依赖、零 `.so`）验签与全语义门控（版本兼容、防降级、`blockedVersions`、HTTPS + 64 位 SHA-256、D4–D6 环境变量硬拦截、`WRAPPER_LOG_LEVEL` 禁 `debug`、`savesettings=0` 与防路径穿越）。
- `class HotfixRulesStore` & `object HotfixRulesHolder`：原子 `.tmp` 落盘与读取复验签、连续 2 次启动/准备异常自动隔离至 `quarantined_<ver>.json` 并拉黑 `blockedVersions` 回滚内置基线、健康启动复位计数、`resetToBuiltin` 一键恢复内置；`HotfixRulesHolder` 以线程安全 `AtomicReference` 为 `:core-vn` 与 `:core-runtime` 提供 1 秒热生效视图。

---

## 二、`:core-runtime` 公开契约与核心运行不变量（Android Library + NDK）

基础包名：`io.github.caqingtgas.shioribox.runtime`（嵌入式 X11/渲染内核位于 `com.winlator.cmod.*`）

### 2.1 `RuntimeModels` — 运行时共享模型与接口

```kotlin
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
)

data class DirectX9ImportSummary(
    val importedDllNames: List<String>,
    val installedFileCount: Int,
    val skippedCount: Int,
)

data class RuntimeProgress(val componentId: String, val stageZh: String, val percent: Int)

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

data class CanvasFrameSnapshot(
    val jpegBytes: ByteArray?,
    val width: Int,
    val height: Int,
    val source: String, // "gl" | "drawable" | "timeout" | "none"
    val blackRatio: Float, // 0f..1f, -1f if unavailable
    val meanLuma: Float, // 0f..255f, -1f if unavailable
    val captureMs: Long,
    val error: String? = null,
)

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
    fun captureCanvasSnapshot(maxDimension: Int = 640, timeoutMs: Long = 500L): CanvasFrameSnapshot? = null
}

interface ActiveVnSession {
    val sessionId: String
    fun sendMouseClick(x: Int, y: Int, rightButton: Boolean = false)
    fun sendMouseScroll(up: Boolean)
    fun setCtrlHeld(held: Boolean)
    fun sendKeyTap(xKeySym: Int)
    fun stopGracefully(reason: String = "USER_STOP")
    fun prepareExitCanvasBeforeSurfaceDetach(timeoutMs: Long = 140L) = Unit
    fun captureLiveSnapshotReadOnly(includeCanvas: Boolean = true): LiveSessionSnapshot? = null
}
```

### 2.2 `ShioriRuntimeManager` — 底座、前缀与跨架构链接管理
- 目录与状态查询：
  - `fun getImageFsRoot(): File` / `fun getPrefixDir(): File` / `fun getLogsDir(): File` / `fun getBackupsDir(): File` / `fun getComponentsDir(): File`
  - `fun getWineRoot(isArm64Ec: Boolean): File`（`opt/proton-arm64ec` / `opt/proton-x86_64`）
  - `fun findFexCoreDlls(): Pair<File, File>?`（校验并定位 `libarm64ecfex.dll` + `libwow64fex.dll`）
  - `fun getGpuRendererString(): String`
  - `fun getStatus(): RuntimeInstallStatus`
- 安装、导入与前缀自举：
  - `suspend fun installComponentOnline(spec: RuntimeComponentSpec, onProgress: (RuntimeProgress) -> Unit): Result<Unit>`（支持协作式协程取消与 `OkHttp Call.cancel()` 及 `.part` 临时文件清理；针对 `RuntimeComponentType.DIRECTX9` 下载前先校验 `bionic-imagefs` `cabextract` 与已初始化前缀，下载后强制校验固定 SHA-256 并走被动 `cabextract` 解包，绝不滞留安装包）
  - `suspend fun importLocalPackage(uri: Uri, onProgress: (RuntimeProgress) -> Unit): Result<String>`（支持 `.shioripack`（显式拒绝内含专有 `DIRECTX9`）、`.wcp`、`.tar.zst`/`.tzst`/`.txz`/`.tar.gz`、`.ttc`/`.ttf`/`.otf`、`.zip`，并统一识别 DirectX 9.0c `.exe`/`.cab`/`d3dx9_*.dll`/`d3dcompiler_*.dll`/含白名单 DLL 的 `.zip` 路由至被动提取链路，全链路安全校验与原子切换）
  - `suspend fun initializePrefixIfNeeded(onProgress: (RuntimeProgress) -> Unit): Result<Unit>`
  - `fun ensurePrefixBootstrappedBlocking(preferArm64Ec: Boolean = false, patchDefaultLocale: Boolean = true, onProgress: (RuntimeProgress) -> Unit = {})`
  - `fun restoreWineBuiltinDlls(useArm64Ec: Boolean, dllNames: List<String>)`
  - `fun writeDynamicVulkanWrapperIcd(imageFs: File): File`
- DirectX 9.0c 可选兼容扩展（D1 零内置，跟踪标记 `.wine/.shiori_user_dx9_dlls.json`）：
  - `suspend fun importUserDirectX9LocalFile(uri: Uri, onProgress: (RuntimeProgress) -> Unit): Result<DirectX9ImportSummary>`（支持 `.dll` / `.zip`（`ZipFile` 中央目录过滤不解压无关条目）/ `.cab` / 官方 `directx_Jun2010_redist.exe` 经内置 `cabextract -l` 预检预算（总上限 `384 MiB`）后纯被动非执行解包（覆盖 `d3dx9_24..43` 与 `d3dcompiler_33..43`，对 `d3dx10` 内层 CAB 仅过滤 `*d3dcompiler*.dll`），绝不在容器内执行未验证 `.exe`；按 `DirectX9DllValidator` PE32/PE64+`IMAGE_FILE_DLL` 自动分流并同目录临时文件原子替换至 `syswow64`/`system32`，防 Zip Slip 与核心 DLL 覆盖；存在原生文件即计入 `installedIds` 中的 `"directx9-jun2010"`）
  - `suspend fun clearUserDirectX9Dlls(onProgress: (RuntimeProgress) -> Unit = {}): Result<Int>`（与展示列表共用同一校验发现集合，仅删除确认的原生白名单 DLL，按前缀实际活动架构逐架构槽恢复 Wine 内置软链——不覆盖未清理普通文件或另一架构槽，架构不明或冲突时失效 `.shiori_dll_links` 重链戳，并仅清理 `.wine/.shiori_managed_dx9_overrides` 记录的应用托管 `user.reg` 覆写键，同步移出 `installedIds` 与 `unverifiedCustomIds`）
  - `fun listUserDirectX9InstalledFiles(): List<String>`
- **链接与校验不变量**：
  - `validateWineBinaryInRoot` 放行指向包内普通文件的相对符号链接（如 ARM64EC `bin/wine -> ../lib/wine/aarch64-unix/wine`），拒绝越界/悬空软链；
  - 切换 `proton-x86_64` ↔ `proton-arm64ec` 时仅清理指向 `imagefs/opt/` 的旧 Wine 内置软链（保留 DXVK / `cnc-ddraw` / FEXCore 等第三方实体文件），并经 `.shiori_dll_links` v2 同步重链 `system32/`、`syswow64/` 与 `system32/drivers/*.sys`（重解 `prefixPack` 时自动失效印戳）。

### 2.3 `ShioriLaunchOrchestrator`、温热容器与核心运行契约
- 公开入口与维护并发控制：
  - `sealed class WarmServerResetResult { data object ResetOk; data object DeferredSessionActive; data class CleanupFailed(val detail: String) }`
  - `fun prepareEnvironment(request: VnLaunchRequest, onStage: (String) -> Unit = {}, sessionId: String = UUID.randomUUID().toString()): PreparedLaunchPlan`
  - `fun startSession(request: VnLaunchRequest, surfaceHost: VnDisplaySurfaceHost, onLogLine: (String) -> Unit, onFinished: (VnSessionOutcome) -> Unit, onStage: (String) -> Unit = {}): ActiveVnSession`
  - `fun shutdownWarmWineServer(reason: String = "MANUAL_RESET"): WarmServerResetResult`
  - `suspend fun <T> withMaintenanceLock(reason: String, block: suspend () -> T): T`（独占会话与维护互斥锁，防止维护期与运行期并发改写前缀）
  - `companion object { fun toWindowsDosPath(file: File, externalStorageRoot: File?): String }`
- **硬不变量 D4（`WarmWineServer` & `WineProcessScope` 无损停机）**：
  - 同配置签名（`WarmServerSignature`）支持温热 `wineserver --persistent=180` 复用（预启等待上限 `WARM_READY_TIMEOUT_MS = 1200L`）；可执行注册表工具（`GameDirectoryScanner.isRegistryHelper`）退出时强制冷落盘，不滞留温热内存；
  - `WineProcessScope.stopAll` **必须先向在跑 `wineserver` 发送 `wineserver -k15`（`SIGTERM -> flush_registry(); exit(1)`）并轮询确认退服及 POSIX `lock` 锁释放，之后再扫尾非服务端客户端**（兜底循环同样严格先 server 后 clients）；严禁退回 `-k9`、裸 `-k`（`SIGINT`）或先批量强杀后台服务；
  - Box64 `wineserver` 预启与 `-k15` 独立启用保守 DynaRec（`SAFEFLAGS=2, STRONGMEM=2, BIGBLOCK=0, CALLRET=0, FASTNAN=0, FASTROUND=0, WAIT=0`），不影响游戏本体帧率预设。
- **硬不变量 D5（图形后端与 `libvulkan_wrapper.so`）**：
  - `WRAPPER_LOG_LEVEL` 仅使用已反汇编证实有效的 `info,error`（绝不传 `debug`）；
  - `WRAPPER_DISABLE_PLACED` 与 `BOX64_MMAP32` 严格互斥（仅在 `!useArm64Ec && BOX64_MMAP32 == "1"` 时置 `1`，默认 `BOX64_MMAP32=0` 下置 `0` 启用 `VK_EXT_map_memory_placed` 保障 32 位 WoW64 DXVK 显存落入 32 位地址空间；反汇编已证实不影响 64 位 Unity DXVK 与 Zink 路径，待真机验真）；
  - Mesa Zink 默认注入 `ZINK_DESCRIPTORS=lazy`、`ZINK_DEBUG=compact`、`MESA_SHADER_CACHE_DISABLE=false`、`MESA_SHADER_CACHE_MAX_SIZE=512MB` 与无软链越界保护的 `MESA_SHADER_CACHE_DIR`；仅在 `WINED3D` 下注入 `WINE_D3D_CONFIG="csmt=0x3,strict_shader_math=0x1,VideoMemorySize=2048,VideoPciVendorID=0x10de,VideoPciDeviceID=0x06c0,renderer=gl"`；
  - `CNC_DDRAW` 部署 `syswow64/ddraw.dll` 时强制生成/覆写托管 `syswow64/ddraw.ini`（组件缺省模板时优先读取首次覆写前留存的原始基线 `.shiori_ddraw_ini.base`，保证“热更→恢复内置”后彻底清除热更新增键/分节并保全原有非托管用户项；全局与所有游戏分节均强制锁定 `savesettings=0`，默认强制 `renderer=gdi`、`devmode=true`、`fullscreen=false`、`windowed=true`、`border=false`、`width=0`、`height=0`、`maintas=true`、`adjmouse=true`、`center_window=1`、`noactivateapp=true`，并合并经校验的云端 `cncDdrawDefaults`/`cncDdrawSectionOverrides`），恒定设置 `CNC_DDRAW_CONFIG_FILE=C:\windows\syswow64\ddraw.ini`、将托管 INI 内容 SHA-256 与云端规则版本号 `hotfix-rules:<ver>` 纳入 `WarmServerSignature.runtimeRevision` 并在热命中时核验目标文件字节一致性；
  - 启动前通过 `applyHotfixLaunchEnvPolicies` 合并经 `HotfixRulesVerifier.isAllowedHotfixEnvMutation` 二次校验的云端白名单环境变量策略（严守 D4/D5/D6 与 `LD_PRELOAD`/`PATH`/`WINESERVER`/`WINEPREFIX`/`WRAPPER_DISABLE_PLACED`/`WRAPPER_LOG_LEVEL=debug`/`BOX64_NODYNAREC_DELAY` 不可直接覆写，全部策略合并结束后统一按 `resolveWrapperDisablePlaced` 强制派生 `WRAPPER_DISABLE_PLACED`，`wineServerPrestartEnvironment` 显式剔除 `BOX64_NODYNAREC`/`BOX64_NODYNAREC_DELAY` 并强覆写 `BOX64_WINESERVER_SAFE_ENV`）；
  - Box64 通用跨进程启动器自动路由收口：下线经真机证实对 WoW64 跨进程注入无效的自动 `BOX64_NODYNAREC` 注入，改由 `GameDirectoryScanner.isCrossProcessLauncher` + `GameLibraryRepository` 优先路由至 `ARM64EC_FEX`；继续保留 `HotfixRulesSchema.ALLOWED_ENV_EXACT` 中的 `BOX64_NODYNAREC` 与 `FORBIDDEN_ENV_KEYS` 中的 `BOX64_NODYNAREC_DELAY` 以保持云端热更前向兼容，且 `wineServerPrestartEnvironment` 仍显式剔除 `BOX64_NODYNAREC`/`BOX64_NODYNAREC_DELAY` 并维持 `session.log` 热更打点；
  - DXVK 路由注入单令牌分号黑名单 `WRAPPER_EXTENSION_BLACKLIST=VK_EXT_swapchain_maintenance1;VK_KHR_present_id`，仅在双架构均具备完整 `d3d11.dll` + `dxgi.dll` 时启用，并以双架构交集同时同步 `WINEDLLOVERRIDES` 与 `user.reg` `[Software\Wine\DllOverrides]`；
  - 启动前自动扫描容器 `syswow64`/`system32` 与游戏目录内经 `DirectX9DllValidator` 验真的非软链原生 `d3dx9_*.dll`/`d3dcompiler_*.dll`，命中时自动追加 `=n,b` 至 `WINEDLLOVERRIDES` 与 `user.reg` `[Software\Wine\DllOverrides]` 并纳入 `WarmServerSignature.runtimeRevision`；通过 `.wine/.shiori_managed_dx9_overrides` 记录应用写入键，切换游戏、撤除或禁用库时仅撤销应用曾写入的旧键而保留用户自设值（未导入则保持 Wine 内置不变）；
  - 始终保持 `PROTON_AUDIO_CONVERT=0`、`PROTON_VIDEO_CONVERT=0`、`PROTON_DEMUX=0` 与 `winemenubuilder.exe=d`；Unity 注入 `-force-gfx-direct -force-d3d11-singlethread` 与 Mono 安全 Box64 参数；Chromium/Electron 注入软件合成参数。
- **硬不变量 D6（ARM64EC / FEXCore 与虚拟光驱 `E:`）**：
  - 仅在 `virtualDesktop == true` 时设置 `WINE_NO_DUPLICATE_EXPLORER=1`，无虚拟桌面下从子进程环境显式删除；
  - 仅在 `hasArm64EcWine()` 与 `findFexCoreDlls()` 同时满足时激活 ARM64EC 路线，部署 `libarm64ecfex.dll`/`libwow64fex.dll`、写入 `Wow64` 注册表并注入 `HODLL=libwow64fex.dll`、`FEX_MONOHACKS=1`、`FEX_SMC_CHECKS=mtrack` 及预设 TSO 参数；回切 `WOW64_BOX64` 时双向还原 `Wow64` 注册表；
  - 虚拟光驱 `E:` 通过 `.shiori_virtual_cdrom_e` 记录归属目标，遇到外部已有 `dosdevices/e:` 映射时完整保留不覆写；内部高速盘 `F:` 通过 `.shiori_fast_games_f` 托管映射至 `filesDir/fast_games`（遇到外部已有非托管 `dosdevices/f:` 时保留不覆写并回退 `Z:\...`），`toWindowsDosPath(file, externalStorageRoot, fastGamesRoot)` 优先将高速副本映射为短 ASCII `F:\<dirKey>\...`，`session.log` 头部输出 `# StorageMode=FAST_INTERNAL(F:)|EXTERNAL_FUSE(D:)|OTHER(Z:)`；
  - `ShioriLaunchOrchestrator.isSessionActive()` 暴露只读运行态供高速存储导入/释放安全互斥。
- **单游戏目录级内部高速存储契约（`FastGameStorageManager`）**：
  - 布局：`filesDir/fast_games/<dirKey>/`（`<dirKey>` 为规范化外部 `gameDirPath` 的 16 位 SHA-256 十六进制前缀），同工作组多 `.exe` 变体共享同一副本，原外部目录只读保留作底本；
  - 单一真相源：`.shiori_fast_meta.json`（含 `sourceDirPath`、`totalBytes`、`fileCount`、`copiedAtEpochMs`、`lastSyncedAtEpochMs`、`lastSyncErrorZh` 与复制后目标文件基线 `relPath -> {size, mtimeMs}`），零 Room Schema 变更，经 `states: StateFlow<Map<String, FastGameStorageState>>` 暴露实时状态；
  - 空间预检与原子提交：`StatFs(filesDir)` 要求 `availableBytes >= sourceBytes + max(512 MiB, sourceBytes / 10)`；目录级互斥 + 枚举前即占位 `COPYING` + 活跃会话拒绝；流式写入 `.staging`（跳过符号链接防路径逃逸、支持协程取消、每 ~1 MiB 回报字节/文件进度）后校验清单可读性再原子切换；冷启动优先按 `dirKey` 恢复中断遗留的 `.bak` 防止丢档，并清扫孤立 `.staging`；
  - 增量存档回写闭环：`syncModifiedFilesBackToExternal(externalDirPath)` 校验清单版本、`dirKey` 与请求外部目录一致后，仅将新增/修改且 `<= 32 MiB` 的非临时日志、非二进制程序文件（永不回写 `.exe/.dll/.sys/.ocx/.ax` 保护外部原件）经 `.shiori_tmp_*` 原子写回请求外部目录并刷新基线；任何 I/O 异常统一回退可重试状态并持久化 `lastSyncErrorZh`，存在超 32 MiB 未回写变动文件时重试亦保持告警不清零；`releaseFastCopy(...)` 在维护锁保护下删除内部目录，凡清单缺失/损坏/错配（跨重启经 `refreshKnownExternalDirs` 显式标 `CORRUPT` 告警不覆写）、回写失败或存在超过 32 MiB 未回写变动文件均中止删除并保留副本防丢档。
- **诊断采集契约（Hang X-Ray v2 + 只读观测增强）**：
  - `WineProcessScope` 进程分类白名单 `headless` 包含 `svchost.exe`（与 `services.exe`/`winedevice.exe`/`rpcss.exe`/`plugplay.exe`/`mountmgr.exe`/`nsi.exe` 并列为系统后台服务，杜绝跨进程子游戏退出后因 `svchost.exe` 误判 `role=game` 滞留黑屏，严格保持 D4 `stopAll`/`runKill`/`stopClients`/`BOX64_WINESERVER_SAFE_ENV` 零改动）；
  - `WineProcessScope.captureLiveThreadSnapshot(maxProcesses = 12, maxThreadsPerProcess = 64, sampleDeltaMs = 100L)` 在 `stopGracefully` 终止进程前优先执行，优先排 `game` 与 `server`，线程按 CPU 降序，解析 `/proc/<pid>/task/<tid>/syscall` 全部 3 种格式并对照 `/proc/<pid>/maps` 输出 `module+0xoffset`、上下文切换，并在同一次 `100ms` 采样窗口内同时对「最热游戏线程」与「活跃 `wineserver`」采集 `HotDelta` 及只读 `HotIo`（`/proc/<pid>/io`，覆盖 `rchar/syscr` 与 `wchar/syscw`）、`HotFds`（`/proc/<pid>/fd`，含文件与目录句柄，上下文切换触发阈值 `HOT_CS_DELTA_THRESHOLD = 150L`，活跃非 epoll 阻塞 `wineserver` 同步采证）以及退出态有界 `10×2ms` `/proc/<pid>/task/<tid>/syscall` + `wchan` 聚合短窗采样 `HotSyscalls`（游玩期零开销）；对 `/proc/<pid>/maps`、`syscall`、`status` 读错（如 SELinux `EACCES`）显式记录 `mapsErr=...`、`sys=err(...)`、`cs=err(...)` 而非静默吞错；
  - `ShioriLaunchOrchestrator` 在 `verboseDiagnostics == true` 下以可见游戏窗口过滤口径记录 `firstWindowMapMs`，于 `5s / 15s / 30s / 60s` 及 `firstWin+2s` 写入轻量只读心跳（限时 `tryLock` 不阻塞退游检测）并按需刷新缓存快照；退出前于会话锁释放之前同步采集 `VnSessionOutcome.runtimeStatusAtExit`；`ActiveVnSession.prepareExitCanvasBeforeSurfaceDetach(timeoutMs)` 支持在 `GLSurfaceView` 卸载前有界缓存退出帧，`ActiveVnSession.captureLiveSnapshotReadOnly` 提供非侵入实时现场抓取；所有退出/心跳抓图均经调用方硬截止包装 `runBoundedCanvasCapture` 与限时 X11 锁保护，自然退出与手工退出均按总预算回填 `lastX11WindowTree`、`lastCanvasSnapshot` 与 `lastThreadSnapshot`（绝不因渲染卡顿阻塞原有 HangXRay 或退服流程）。

### 2.4 触控视图与底层基础设施
- `class VnDirectTouchView(context: Context) : FrameLayout(context), VnDisplaySurfaceHost`:
  - `fun setOnCtrlStateChangedListener(listener: ((Boolean) -> Unit)?)`
  - `fun setOnFirstWindowMappedListener(listener: (() -> Unit)?)`
  - `fun onHostResume()` / `fun onHostPause()`
  - `fun updateGestureConfig(config: TouchGestureConfig)` / `fun setAutoFitActiveWindow(enabled: Boolean)`
  - `fun attachSession(session: ActiveVnSession?)` / `fun setCtrlSkipLocked(locked: Boolean)`
  - `fun triggerRightClickCenter()` / `fun triggerKeyPress(keyCode: Int)`
  - **交互契约**：点击与按键采用 `55ms` 可取消驻留、按 dp 缩放触控容差、450ms 轻点时间窗、视窗坐标与 `GLRenderer.ActiveViewportSnapshot` 严格同源、失焦/切后台统一释放按住的软硬键鼠状态。
- `object LauncherLogger`：滚动持久化 `files/logs/launcher.log`（256 KiB 上限，裁剪保留尾 128 KiB）。
- `object ArchiveExtractor`：提供 `sanitizeDisplayName`、`validateFlatFileName`、`deleteRecursivelyNoFollow`、`copyTreeSafelyNoFollow`、`assertNoSymlinkAncestors`、`safeWriteTextNoFollow`、`writeTextIfChangedNoFollow`（保留未变文件 `mtime`）、`safeWriteBytesNoFollow`、`safeCopyFileNoFollow`、`validateSymlinkTarget`、`verifyAllSymlinksStayInsideRoot`（最大 16 跳多跳软链越界拦截）、`extractTarSafely`（自动识别 Zstd/XZ/Gzip/raw）、`extractZipSafely`。
- `class NativeZstdInputStream(source: InputStream)`：JNI 桥接自编译 Meta Zstandard v1.5.7 `libvnzstd.so`。
- **原生共享库与 16 KiB ELF 红线（D3）**：全部 9 个 `arm64-v8a` `.so`（含 `libvnlocale.so`、`libvnzstd.so`、`libwinlator.so`、4 个 `adrenotools` hook 库、`libc++_shared.so`、`libandroidx.graphics.path.so`）必须同时通过 NDK `llvm-readelf -lW` 校验 `LOAD >= 0x4000` 与 `GNU_RELRO` 不与可写数据共页；`CMakeLists.txt` 统一映射编译源码路径（`-ffile-prefix-map`），并在非 Debug 构建中剥离 DWARF 调试节（`-Wl,--strip-debug`），确保 Release APK 零构建机绝对路径残留。

### 2.5 嵌入式 X11 协议与渲染契约（`com.winlator.cmod.*`）
- **X11 焦点协议**：
  - `XServerClock`：单调非零 32 位毫秒时钟（防墙钟回拨与 `CurrentTime=0` 误判）；
  - `WindowRequests.setInputFocus` / `getInputFocus` 与 `WindowManager`：标准 32 字节 `FocusIn`/`FocusOut` 线格式、支持窗口/`None`/`PointerRoot`、换父失可见与销毁前置焦点回退；
  - `DesktopHelper`：点击子表面向上聚焦应用窗、向支持 `WM_TAKE_FOCUS` 窗口发送带非零单调时间戳的 32 字节 `ClientMessage`、弹窗关闭按 `WM_TRANSIENT_FOR` → `WM_HINTS.window_group` → 顶层窗口顺序归还焦点；同步向 `user.reg` 写入 `Software\Wine\X11 Driver` `UseTakeFocus=N`。
- **同步、呈现、像素与遥测**：
  - `SyncExtension`：`AWAIT_FENCE` 在单线程 epoll 下通过 `XConnectorEpoll` `eventfd` 异步暂停/恢复单客户端（2,000ms 有界超时断开），不阻塞整台 X11 服务器；
  - `PresentExtension` / `GPUImage` / `DoubleBufferedGPUImage` / `Texture` / `GLRenderer`：支持 opcode 0/1/3 及 opcode 4 `QUERY_CAPABILITIES`（标准 32 字节回复）；`GPUImage` 取消永久 `CPU_WRITE_OFTEN` 持锁，改在构造时仅 `AHardwareBuffer_describe` 校验 4bpp 单层几何与 stride（要求同时具备 CPU 读写能力，绝不以 `CPU_WRITE_OFTEN` 代读）并提供配对的 `lockForRead(CPU_READ_OFTEN/RARELY)` / `lockForWrite(CPU_WRITE_OFTEN)` / `unlock()`（触发 ARM64 DMA-BUF 缓存失效与刷回，按每实例互斥锁与延迟释放杜绝并发访问或销毁后悬空）；`PresentSelectInput` 升级为 Front/Back 双缓冲 `DoubleBufferedGPUImage` 前先将窗口既有像素按 stride 迁移至新 Front 并标记已发布（防首帧局部 Present 黑底，局部补底读锁失败则中止翻转）；`GLRenderer` 在 GL 线程以有效 `EGLImageKHR` 为成功条件（失败立即删除归零 GL 纹理名；双槽单侧失败时标记故障槽、回退 `frontIndex` 至健康槽，并通过 `GPUImage.runWithCpuAccessLock` 使降级单槽的 GL 提交与 CPU 写入互斥，兼顾零撕裂与零交替黑屏），绘制后绑定创建 `EGLDisplay` 生成原生 `(display, EGLSyncKHR)` 栅栏并 `glFlush()`；`PresentPixmap` 在 XServer 线程对目标槽执行跨线程 50ms `eglClientWaitSyncKHR(flags=0)`——仅 signaled 时覆写并发布该槽，timeout 保留原 fence 并跳过本帧（走 `SKIP + PresentIdleNotify`），error 隔离该槽并在首次隔离时发出合并的 `requestRender()` 唤醒，由 GL 线程执行 `glFinish()` 恢复（无用户输入亦可自动恢复）；`Texture` 按 `EGLContext` 代际登记非 GL 线程暂停销毁的纹理名，在同代恢复时排空删除并在新代创建时丢弃旧名，彻底消除切后台纹理泄漏与跨代误删；
  - `DrawRequests` / `Drawable`：允许 24↔32 位色深 `CopyArea` 并执行 64 位边界裁剪（`clipCopyArea`）；
  - `GLRenderer`：发布 `ActiveViewportSnapshot`（自动等比居中满屏裁除不可见探针与离屏污染，保留 ≥48×32 可见弹窗）；提供统一总截止时间（≤ 500ms）的 `captureFrameThumbnail(maxDimension, timeoutMs)`（外层 `onDrawFrame` 后 `glReadPixels` 主路径 + `XServer.tryLock` 非阻塞按 Z-order 合成并排除桌面壳窗口的 `Drawable` 软件兜底）及纯静态算法 `computeScaledSize` / `computePixelLumaStats`；
  - `XServer`：全部 `injectPointer*` / `injectKey*` 输入注入走单线程有界异步派发器（`shiori-x11-input`，容量 256，合并尾端 `MOVE`/`MOVE_DELTA`、键鼠按键严格 FIFO 保序、满队优先淘汰旧移动事件、调用方永不阻塞或触碰 `XServer.lock`），会话收尾调用 `shutdownInputDispatcher()`；提供限时非阻塞 `tryLock(timeoutMs, Lockable...)` 与只读窗口树/焦点序列化 `dumpWindowTreeAndFocus()` / `dumpWindowTreeAndFocusBounded(timeoutMs)`；
  - `xconnector_epoll.c` / `ClientSocket` / `XOutputStream` / `XClient`：接受的客户端 socket 配置 `SO_SNDTIMEO = 1000ms`（异常时告警记录），写路径改为 `send`/`sendmsg(..., MSG_NOSIGNAL)` 完整写循环并校验直接缓冲容量；写超时或断管时标记 `writeFailed` 零毫秒快速失败、在 `finally` 复位 `XOutputStream` 缓冲与 `ancillaryFd`，并由 `XClient.sendEvent` 通过 `XConnectorEpoll.killConnectionAsync` 异步断开僵死客户端，杜绝主线程 `MotionEvent` ANR 与 `WINDOW_MANAGER` 死锁；
  - `XServerTelemetry`：按会话写入 `xserver_<shortId>.log`（512 KiB 上限）。

---

## 三、`:app` 数据持久化与交互层契约（Kotlin + Compose + Material 3 + Room v3）

基础包名：`io.github.caqingtgas.shioribox`

### 3.1 Room v3 数据库与聚合模型 (`io.github.caqingtgas.shioribox.data`)
- `ShioriDatabase`（`version = 3`，库名 `shioribox.db`，无损迁移）：
  - `MIGRATION_1_2`：`games` 表新增 `autoFitWindow`（DEFAULT 1）、`extractedIconPath`、`variantLabel`（DEFAULT `''`）、`isPrimaryLaunch`（DEFAULT 0）；
  - `MIGRATION_2_3`：`games` 表新增 `mountVirtualCdRom`（DEFAULT 0）。
- `GameEntryEntity`（`@Entity(tableName = "games")`）：承载单启动项完整配置、体检元数据、游玩统计与 `parsed*()` / `effectiveLocale()` / `displayVariantTitle()` 解析方法。
- `GameWorkGroup`：`groupEntries(entries)` 将同一 `gameDirPath` 下的多启动项（如原版 / 汉化版）聚合为单张藏书卡片，按 `isPrimaryLaunch` → `lastPlayedEpochMs` → `executableName` 决定默认主启动项，汇总总时长并独立保留各变体配置。

### 3.2 `GameEntryDao` 与 `GameLibraryRepository`
- `GameEntryDao`：提供 `observeAll()`、`listAll()`、`getById()`、`findByDirPath()`、`findByPath()`、单字段更新方法、事务操作（`setPrimaryVariant`、`upsertBatch`、`deleteAndPromotePrimary`）、不覆盖用户手改标题的条件刷新（`updateEnrichedMetadata`）及按时间保序的 `recordSessionResult`。
- `GameLibraryRepository`：
  - 目录导入与体检：`importGame`、`importAllExecutables`、`rescanGame`、`refreshLegacyEntriesOnStartup`（启动无损补齐图标/引擎/PE 架构/标签/泛用子目录标题，对既有未迁移 `engineId == "unity"` 且 `virtualDesktop == false` 条目执行一次性 `virtualDesktop = true` 补齐，对 Adreno 设备上既有未迁移 `WINED3D` 的 D3D9/D3D11/封包 `ai6win`（排除 64 位 Unity/Unreal、注册表工具与 Chromium）执行一次性 `DXVK_SAREK`/`DXVK_MODERN` 回填、对既有未迁移 `systemnnn` `WINED3D` 非 D3D 条目执行一次性 `CNC_DDRAW` 回填、对既有未迁移 32 位纯 D3D9 `DXVK_MODERN` 条目执行一次性 `DXVK_SAREK` 回填，并在已安装 `ARM64EC + FEXCore` 时对既有未迁移 `WOW64_BOX64` 的 32 位非图形跨进程启动器条目执行一次性 `ARM64EC_FEX` 回填，全部经 `SharedPreferences` 迁移集与独立互斥锁尊重用户升级前后手动切回与一键修复）；
  - 跨 Activity 生命周期保序写盘：`persistAutoFitWindowAsync`（按 `gameId` 互斥串行）与 `recordSessionAsync`（应用级 `persistScope`，避免退出 `VnGameActivity` 取消数据库写盘）；
  - 启动与一键修复：`buildLaunchRequest(entity, verboseDiagnostics)`（经 `resolveReadyExecutable` 校验内部副本清单与目标 `.exe` 非空及基线字节一致后透明重定向启动，忙碌中拒绝启动，缺失或截断时安全回退外部目录）、`resolveEffectiveGameDir(entity)`、`applyRepairAction(gameId, action)`；
  - 存档与诊断导出：`locateSaves`、`exportSaves`、`importSaves`（均基于 `resolveEffectiveGameDir` 操作；高速副本下 `importSaves` 在同目录互斥锁内完成 ZIP 解包与即时增量回写外部目录并刷新基线）、`getDiagnosticLogStats`、`clearDiagnosticLogs`、`exportDiagnosticBundle`（Debug 调试模式下自动前置置顶 `env_snapshot.txt`、`logcat.log`、Unity `Player.log` 及近期会话/`xserver`/`vulkan_wrapper`/`wineserver` 日志）；`buildEnvironmentSnapshot(statusOverride)` 支持复用退出态 `RuntimeInstallStatus`、输出当前生效 `hotfixRulesVersion` / `builtinBaseline` / `quarantinedVersion`、各作品 `storage=FAST_INTERNAL|EXTERNAL` 物理位置标记与内部高速目录占用摘要、展示容器已导入原生 DirectX 9.0c DLL 清单并追加 `user.reg`/`system.reg` 第三方 `Software\*` 脱敏节名（仅节名、零键值，`extractThirdPartySoftwareSections`）；`captureProcessLogcat()` 采用 `main,system,crash` 多缓冲区流式有界尾读（`readBoundedTail`，默认 1500 行 / 256 KiB，空白时回退 `crash` 缓冲区尾 80 行）。

### 3.3 `AppPreferences`、统一正式包按需配对与双轨应用内更新 (`diag` / `update` / `rules`)
- `data class UserSettings(val themeMode: ThemeMode = ThemeMode.DARK, val gestureConfig: TouchGestureConfig = TouchGestureConfig(), val showCapsuleOnLaunch: Boolean = true, val verboseDiagnostics: Boolean = false, val autoCheckUpdates: Boolean = true)`
- **统一正式包按需配对与默认三零隔离（废除 `src/debug` `BROWSABLE` 深链与编译期私域注入）**：
  - `app/build.gradle.kts` 彻底移除 `telemetry.properties` 与 `DEFAULT_TELEMETRY_*`，统一正式签名包物理零私域域名、零令牌、零 `BROWSABLE` 深链；
  - `AppPreferences` 将配对状态持久化在独立私有 `SharedPreferences`（`shioribox_telemetry_pairing`，`MODE_PRIVATE` + `allowBackup="false"`，附单调递增 `pairingGeneration` 与授权时间戳 `pairedAtEpochMs`），同签名正式包覆盖更新永不丢失；未配对或暂停状态下 `TelemetryConfig.isActive == false`，严格维持「三零」（主动注销网络监听回调至 0、零游戏胶囊上报入口、零崩溃队列落盘）；
  - 设置页「高级/诊断」常驻显式「远程诊断回传」入口：支持剪贴板粘贴 `shioribox-pair://v1?url=...&token=...`（经纯文本解析器 `TelemetryPairingParser` 校验）或手动输入 → 弹窗展示目标地址与脱敏令牌并实调直达 `/v1/healthz` 返回同源 `HTTP 200`（拒绝跨源或 3xx 重定向）后方可落盘 → 自动推进系统退出游标屏蔽配对前历史异常、隔离在途采集/排队/发送代次（切源时在途旧任务拒入队、旧队列转手传、发送前复核归属，解除配对立即取消在途请求并清空队列及临时文件且防重启复活）并联动开启 `verboseDiagnostics = true`（`rawDebugMode` 解绑 `BuildConfig.DEBUG` 改为由 `verboseDiagnostics` 驱动，守住 D7 详尽诊断 100% 等价）；
- **本体轨一键更新（`io.github.caqingtgas.shioribox.update`）**：
  - `ReleaseManifest` / `ReleaseManifestValidator` / `AppUpdateChecker`：纯直连 `https://github.com/caqingtgas/ShioriBox/releases/latest/download/release-manifest.json`（零 `api.github.com` 限流），支持 `ETag / 304`、6 小时启动冷却、严格本仓 `apkUrl` 前缀与可选 P-256 `.sig` 验签；
  - `AppUpdateDownloader`：流式 OkHttp 下载至 `cacheDir/updates/*.part`（`awaitCancellation` 即时中止阻塞读 + 精确字节数与 `apkSha256` 强校验 + 完整包秒复用 + 启动自动清理旧包与 24h 残留）；
  - `AppUpdateInstaller`：`PackageManager.getPackageArchiveInfo` 预检包名、严格匹配选定清单 `versionCode` / `apkSha256` 且高于当前版本、同签名证书 SHA-256 指纹一致 → 无 `FLAG_ACTIVITY_NEW_TASK` 的 `canRequestPackageInstalls()` 授权引导（待装状态存于 `MainViewModel` 耐受旋转/重建且单次消费）→ `FileProvider`（`updates/`）+ `Intent.ACTION_VIEW` 拉起 Android 系统标准更新弹窗。
- **热更同步轨（`io.github.caqingtgas.shioribox.rules.HotfixRulesSyncer`）**：
  - 纯直连 `https://raw.githubusercontent.com/caqingtgas/ShioriBox/main/rules/v1/rules-bundle.json` + `.sig`（`ETag / 304` + 6h 冷却 + 512 KiB 硬上限），验签校验通过即更新 `HotfixRulesHolder` 1 秒热生效；应用启动（`APP_BOOT`）与游戏准备（`GAME_PREPARE`）分阶段独立熔断计数，仅由同阶段同版本成功清零且同版本 HTTP 200 重取不重置计数，支持设置页一键恢复内置规则。
- **诊断采集与队列管线**（在 `telemetryConfig.isActive == true` 时激活，完整保留 D7）：
  - `AppCrashTracker`（未捕获异常回调同时服务本地热更规则熔断守卫；仅已配对启用时落盘崩溃与读取 API 30+ `ApplicationExitInfo` 头 44 KiB + 尾 20 KiB）、`MultiEngineLogCollector`、`RegistrySectionDiff`、`IncrementalTelemetryPacker`、`TelemetryQueueStore`、`TelemetryUploader`、`TelemetryCoordinator`、`VnGameActivity`（退前有界 GL 截帧、胶囊「上报」仅已配对启用可见、主动退出不弹诊断框但留存摘要）。

---

## 四、跨模块变更与冻结纪律

1. **严格分层**：`:core-vn` 保持零 Android 依赖；`:core-runtime` 仅依赖 `:core-vn`；`:app` 组合前两者并作为唯一 Room/Compose 宿主。
2. **Android 兼容与合规红线**：侧载基线保持 `compileSdk = 35`、`minSdk = 26`、`targetSdk = 28`、`abiFilters = arm64-v8a`；严禁引入破坏 16 KiB 页对齐的第三方预编译 AAR；公开仓、APK 与测试夹具严禁包含受版权保护游戏资产、私有作品名、个人设备标识或密钥凭据。
3. **受控回溯**：改动本契约中的公开签名、Room Schema 版本或 D4/D5/D6 运行不变量前，须先递增契约版本号并同步回归三模块全量单测与 16 KiB ELF 校验。
