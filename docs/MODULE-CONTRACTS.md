# ShioriBox（栞匣）模块接口契约（`contract-v4.0` 冻结基线）

- **状态**：`contract-v4.0` 已冻结生效（对应 `intent-v0.4-overhaul` 与 [ADR-003](ADR-003-现代隔离架构与双轨运行重构.md) · 面向 `v0.4.0 / versionCode = 25` 现代架构重磅大重构）
- **基线锚点**：基于 `main @ 683c411`（含波次 0 止血热更 `#2026122601` `8aad716`）
- **覆盖范围**：`:core-vn`（纯 JVM Kotlin，零 Android 依赖）、`:core-runtime`（Android Library + NDK + X11/零拷贝渲染 + WebView 运行舱）、`:app`（Compose 藏书阁双端 UI + Room v4 + 正式包显式配对诊断与双轨更新）之间的公开包名、数据模型、关键函数签名与不可破坏的运行时不变量。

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
    ZH_CN("zh_CN.UTF-8", 936, 936, "0804", "Noto Sans CJK SC", "zh-cn", "简体中文"),
    JA_JP("ja_JP.UTF-8", 932, 932, "0411", "Noto Sans CJK JP", "ja", "日文区域"),
    ZH_TW("zh_TW.UTF-8", 950, 950, "0404", "Noto Sans CJK TC", "zh-tw", "繁体中文"),
    EN_US("en_US.UTF-8", 1252, 437, "0409", "Noto Sans CJK SC", "en", "英文区域")
}

@Serializable enum class PeArchitecture { X86_32, X86_64, ARM64, UNKNOWN }
@Serializable enum class RendererBackend(val id: String, val displayNameZh: String) { CNC_DDRAW, WINED3D, DXVK_SAREK, DXVK_MODERN }
@Serializable enum class VulkanDriverMode(val id: String, val displayNameZh: String) { AUTO, TURNIP, SYSTEM }
@Serializable enum class WineRuntimeMode(val id: String, val displayNameZh: String) { WOW64_BOX64, ARM64EC_FEX }
@Serializable enum class TranslatorPreset(val id: String, val displayNameZh: String) { CONSERVATIVE, COMPATIBILITY, PERFORMANCE }
@Serializable enum class AdrenoGeneration { ADRENO_6XX, ADRENO_710_720_732, ADRENO_7XX_TURNIP, ADRENO_8XX, OTHER_GPU }

/** v0.4.0 新增：统一书架双轨运行模式 */
@Serializable enum class LaunchTrack(val id: String, val displayNameZh: String) {
    AUTO("auto", "自动选择"),
    WINDOWS_WINE("windows-wine", "Windows 兼容层"),
    NATIVE_WEBVIEW("native-webview", "内置轻运行舱"),
}

/** v0.4.0 新增：原生 WebView 可直接承载的网页内核形态 */
@Serializable enum class WebGameKind {
    NONE, HTML5, TYRANO, RPG_MAKER_MV, RPG_MAKER_MZ, ELECTRON_ASAR
}

/** v0.4.0 新增：Room v4 参数来源标记（防止升级或规则覆盖用户手调） */
@Serializable enum class ConfigValueSource { AUTO, MANUAL }

@Serializable
data class WebGameProbeResult(
    val kind: WebGameKind = WebGameKind.NONE,
    val entryRelativePath: String? = null, // 如 "index.html" 或 "www/index.html"
    val asarRelativePath: String? = null,  // 如 "resources/app.asar"
    val webRootRelativePath: String? = null,
    val canRunInNativeWebView: Boolean = false,
    val requiresWindowsFallback: Boolean = false,
    val fallbackReasonZh: String? = null,
)

@Serializable
data class PeInspectionResult(
    val isValidPe: Boolean,
    val architecture: PeArchitecture = PeArchitecture.UNKNOWN,
    val isDotNet: Boolean = false,
    val importedDlls: List<String> = emptyList(),
    val delayImportedDlls: List<String> = emptyList(), // v0.4.0 新增：PE Directory 13 延迟导入表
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
data class LaunchPreset(
    val launchTrack: LaunchTrack = LaunchTrack.WINDOWS_WINE,
    val wineRuntime: WineRuntimeMode,
    val renderer: RendererBackend,
    val vulkanDriver: VulkanDriverMode,
    val translatorPreset: TranslatorPreset,
    val recommendedLocale: GameLocale,
    val virtualDesktop: Boolean = false,
    val resolution: String = "1280x720",
    val notesZh: List<String> = emptyList(),
)

@Serializable
data class GameInspectionReport(
    val gameDirPath: String,
    val executableName: String,
    val pe: PeInspectionResult,
    val engine: EngineMatch,
    val hookDlls: List<HookDllCandidate>,
    val recommendedPreset: LaunchPreset,
    val webProbe: WebGameProbeResult = WebGameProbeResult(),
    val detectedCoverRelativePath: String? = null,
    val detectedSaveSubdirs: List<String> = emptyList(),
)
```

### 1.2 `web` — 纯 JVM Electron `app.asar` 只读解析与网页作品探测 (`io.github.caqingtgas.shioribox.core.web`)
- `data class AsarFileEntry(val path: String, val size: Long, val offset: Long, val unpacked: Boolean = false)`
- `data class AsarIndex(val dataOffset: Long, val files: Map<String, AsarFileEntry>, val hasNativeNodeAddon: Boolean, val hasEncryptedOrInvalidHeader: Boolean)`
- `object AsarArchiveReader`:
  - `fun inspectIndex(asarFile: File): AsarIndex`（纯 JVM 解析标准 Electron Chromium Pickle Header 与 UTF-8 JSON 目录树，有界防 OOM/恶意大头，检测 `.node` 原生插件与损坏/加密头部，绝不整包解压到磁盘）
  - `fun readEntryBytes(asarFile: File, index: AsarIndex, normalizedPath: String, maxBytes: Long = 32L * 1024 * 1024): ByteArray?`
  - `fun openEntrySlice(asarFile: File, index: AsarIndex, normalizedPath: String): Pair<Long, Long>?`（返回绝对文件偏移与字节数，供 Android WebView 零复制流式 `Range` 响应）
- `object WebGameDetector`:
  - `fun probe(gameDir: File, engine: EngineMatch? = null): WebGameProbeResult`（识别明文 HTML5、TyranoScript、RPG Maker MV/MZ `www/index.html` 与非加密 `resources/app.asar`；命中 `.node` 原生扩展、加密封包、无有效入口 HTML 时标记 `requiresWindowsFallback = true` 自动回落 Windows 兼容层）

### 1.3 `pe` & `dll` — PE32/PE64（含延迟导入）与安全白名单
- `PeInspector` 扩展解析 PE Data Directory `13`（Delay Import Descriptor，正确兼容 RVA/VA 属性），输出 `delayImportedDlls`，并保留架构与入口点不变量；
- `HookDllScanner`：`buildWineDllOverrides` 兼容受管辅助程序的单独 `d` 禁用模式；候选项附 PE 位数校验标记，避免错误位数代理 DLL 误启。
- `DirectX9DllValidator` 保持 D1 零内置与原生 PE 强校验契约不变。

### 1.4 `engine` — 引擎指纹、目录扫描与双轨路由
- `EngineFingerprinter`：将 `.int`/`.pack`/`archive.dat` 降权为辅助证据避免单弱信号误判，记录候选依据；
- `GameDirectoryScanner`：支持二层常见子目录（`chs`/`patch`/`jp`/`原版`/`汉化版`/`Disc1` 等有限深度扫描），目录枚举排序保确定性；无 `.exe` 但命中纯网页目录（如明文 HTML5 / Tyrano / RPG Maker）时亦允许通过 `index.html` 合成虚拟入口并路由至 `LaunchTrack.NATIVE_WEBVIEW`；跨进程启动器识别要求双独立证据并校验兄弟 PE 有效性；
- `AdrenoPresetRouter`：`recommendPreset` 整合 `WebGameProbeResult`（可直跑 WebView 时默认 `LaunchTrack.NATIVE_WEBVIEW`），Windows 轨维持 32 位纯 D3D9 → `DXVK_SAREK`、Adreno 6xx/7xx → `VulkanDriverMode.TURNIP`（运行时按实际安装与芯片能力自动落位或回退 `SYSTEM`）。

### 1.5 `locale` — 纯开源多字体族策略与注册表直写
- `object CjkProfileGenerator`:
  - 管理 6 个 SIL OFL 1.1 开源字体文件（`NotoSansCJK-Regular.ttc` 含 Sans+Mono 10 字面、`NotoSerifCJK-Regular.ttc`、`BIZUDGothic-Regular.ttf`、`BIZUDPGothic-Regular.ttf`、`BIZUDMincho-Regular.ttf`、`BIZUDPMincho-Regular.ttf`）；
  - 按「地区 × 衬线/无衬线 × 等宽/比例」生成 `Fonts`、`Replacements`、`FontSubstitutes` 与 `SystemLink`，显式避开并协同处理 Proton 启动对 19 项默认 `FontLink` 的回写；
  - `WineRegistryPatcher` 新增 `RegValueType.BINARY`（`hex:`）支持，维持单文件原子替换与线性 $O(N)$ 解析；
- `FontConfigGenerator`：按 `sans-serif`/`serif`/`monospace` 及显式 Windows 字体别名分层映射，默认排除 `/system/fonts`。

### 1.6 `manifest` — 100% 固定 Commit/Tag 上游目录 (`RuntimeCatalog`)
- `RuntimeCatalog.defaultComponents()` 共 **19 项**（全部 URL 锁定固定 Git Commit / Release Tag 与 64 位 SHA-256，0 个 `/main/` 或 `/master/` 浮动链接）：
  - **基础容器与图形（必装）**：`bionic-imagefs`（commit `6a08be6e`，解包强制过滤微软字体）、`vulkan-wrapper`（`wrapper-gamenative-20261212.tzst`，16 KiB 对齐 + 修复 4 处显存 Bug）、`mesa-zink-gl`（commit `26f65e9`）、`lavfilters-0.79.2-x86`（tag `0.79.2`）；
  - **纯开源多字体族（必装基础 + 可选完整排版，全部 SIL OFL 1.1）**：`noto-sans-cjk`（commit `165c01b4`，必装）、`biz-ud-gothic` / `biz-udp-gothic`（commit `965d8bbf`，必装）、`biz-ud-mincho` / `biz-udp-mincho`（commit `6d243f7e`，必装）、`noto-serif-cjk`（commit `9b0f1436`，必装完整宋体/明朝回退）；
  - **双引擎栈（任一栈完整即就绪，另一栈按需一键补装）**：
    - ARM64EC 原生栈：`proton-wine-11.0-7-arm64ec` + `fexcore-2605`；
    - WoW64 兼容栈：`proton-10.0-4-x86_64` + `box64-0.4.4`；
  - **可选渲染与驱动扩展**：`cnc-ddraw`（`v7.1.0.0`）、`dxvk-1.11.1-sarek`（锁定 commit `387824d3`）、`dxvk-2.4.1`（`v2.4.1`）、`turnip`（`adrenotools-turnip26.0.0_R8.tzst`，16 KiB 对齐 + `meta.json` + `vulkan.ad07xx.so`）；
  - **可选专有组件（D1 零打包）**：`directx9-jun2010`（微软官方 CDN 固定 SHA-256）。
- **三源自动门禁**：`RuntimeNoticesConsistencyTest` 强制校验 `RuntimeCatalog.defaultComponents()`、`THIRD_PARTY_NOTICES.md`、`app/src/main/assets/THIRD_PARTY_NOTICES.txt` ID/版本/URL/SHA-256/许可 100% 一致。

### 1.7 `rules`、`saves`、`doctor` — 防反噬热更、防覆写存档与零误判诊断
- `HotfixRulesConstants.BUILTIN_RULES_VERSION = 2026122602L`（`v0.4.0` 自动淘汰旧 `<= 2026122601` 规则）；
- `HotfixLaunchEnvPolicy` 新增 `peArchitectures: List<PeArchitecture>`、`minAppVersionCode: Int?`、`maxAppVersionCode: Int?`；
- `HotfixRulesVerifier`：拒绝同策略 `setEnv`/`unsetEnv` 重叠、强制公开受信任组件下载主机白名单（`raw.githubusercontent.com`、`github.com`、`objects.githubusercontent.com`、`downloads.gamenative.app`，专有 `DIRECTX9` 仅限 `download.microsoft.com`）、保护 D7 诊断键（`WRAPPER_LOG_LEVEL`/`WRAPPER_LOG_FILE`）不被规则清空；
- `HotfixRulesStore`：单文件封装原子写入、持久化 `retiredThrough` / `disabledThroughVersion` / `activeDigest`、本体版本升级自动退场；
- `SaveModels.SaveRootType` 新增 `APPDATA_LOCALLOW`（Unity）与 `WEBVIEW_DATA`（内置网页运行舱存档）；`SaveArchiveManager` 严禁覆写可执行程序/DLL/控制清单；
- `CrashDoctorEngine`：匹配前剥离 `# ENV` 与自生诊断头（杜绝 `BOX64_UNITYPLAYER=1` / `GALLIUM_DRIVER=zink` 误判）；`RepairActionType` 新增 `DISABLE_VIDEO_SAFE_MODE`、`ENABLE_VIRTUAL_CDROM`、`OPEN_RUNTIME_DX9`、`OPEN_RUNTIME_PREFIX`、`SWITCH_TRACK_WINDOWS`、`SWITCH_TRACK_WEBVIEW`。

---

## 二、`:core-runtime` 公开契约与现代重构架构

### 2.1 双架构模板 + 按作品轻隔离目录布局
```text
filesDir/
  imagefs/                         # 共享 Bionic 底座（解包强制排除 usr/share/fonts/truetype/ms/）
  runtimes/                        # 独立于 imagefs 替换生命周期的 Proton/Box64/FEX/Turnip/字体受管目录
    proton-arm64ec/
    proton-x86_64/
    fonts/                         # 单一受管纯开源多字体族实体
    lavfilters-x86/
    turnip/
  prefix/
    templates/
      arm64ec/.wine/               # Proton 11 ARM64EC 干净模板 + .shiori_template_meta.json + 已注册 LAV
      wow64/.wine/                 # Proton 10 x86_64 干净模板 + .shiori_template_meta.json + 已注册 LAV
    games/<workKey>/<arch>/.wine/  # 每作品独立可变注册表、dosdevices、users 与覆盖层
  fast_games/<dirKey>/             # 内部高速游戏副本（纯游戏文件）
  fast_game_meta/<dirKey>.json     # 独立控制清单（含 SHA-256 共同基线与 sessionDirty，移出游戏目录）
  web_saves/<workKey>/             # 内置 WebView 运行舱持久化存档与 localStorage 镜像
```

### 2.2 巨石拆解后的高内聚类边界（保持 `ShioriRuntimeManager` & `ShioriLaunchOrchestrator` 对外主入口稳定）
- `ShioriLaunchOrchestrator` 拆分为：`ShioriLaunchOrchestrator` + `LaunchEnvironmentBuilder` + `RendererDeployment` + `WineSessionResources` + `SessionMonitor`（彻底替代 `startSession$lambda$117`）+ `RunningVnSession`；
- `ShioriRuntimeManager` 拆分为：`ShioriRuntimeManager` + `RuntimeComponentInstaller` + `WinePrefixManager` + `DirectX9Installer` + `RuntimeInstallState`；
- `RuntimeInstallStatus` 新增 `hasArm64EcStack`、`hasWow64Stack`、`turnipInstalled`、`turnipLibraryName`、`openSourceFontsReady`、`lavRegisteredArchs`；`isReadyToLaunch` 在基础核心齐备且 `(hasArm64EcStack || hasWow64Stack)` 时即为 `true`；
- `VnLaunchRequest` 新增 `peArchitecture: PeArchitecture`、`workKey: String`；
- `FastGameStorageManager` 新增 `FastSaveConflict`、`FastSyncOutcome`（`ALL_SYNCED` / `CONFLICTS_PENDING` / `PARTIAL_LARGE_FILES` / `FAILED`）、`resolveConflict(externalDirPath, relPath, keepInternal: Boolean)`、`recoverFastSaves(externalDirPath, exportZip: File)` 与目录级会话占用接口 `acquireSessionOccupancy` / `releaseSessionOccupancy`；
- `WarmWineServer`：`sessionHelpers` 补齐 `conhost.exe`、`winedbg.exe`、`winemenubuilder.exe`；`WarmServerSignature` 纳入 `prefixPath`、`videoSafeMode`、`lavRevision`、`fontRevision`；修复 Box64 系统服务识别与 D4 兜底锁校验；
- `VnDirectTouchView`：默认 `longPressCtrlSkip = false`、`CLICK_HOLD_MS = 75L`、可配置低帧防连跳（`tapDebounceMs = 140L`）、修正双指上滑 `scrollUp = twoFingerScrollAccum < 0f`（`scrollStepPx = 28dp`）、支持 `ViewCompat.setSystemGestureExclusionRects`、直触滑块拖拽与 `BaseInputConnection` 软键盘桥接；
- `runtime/web/`：`WebVnAssetServer`（基于本地目录或 `AsarArchiveReader` 零解包流式响应 `https://appassets.shioribox.local/`，严格同源与路径安全）+ `WebVnSaveBridge`（桥接 `localStorage`/存档目录至 `.vnsave.zip`）。

### 2.3 X11、图形零拷贝与音频原生契约（`com.winlator.cmod.*` & `cpp/`）
- `CMakeLists.txt` 增补 `-Wl,-z,common-page-size=16384`，保持 100% 16 KiB `LOAD` + `GNU_RELRO` 隔离；
- **DRI3 `modifier 1255` 整帧 AHB 直绑 EGLImage**：`DRI3Extension` 区分逻辑尺寸与硬件 stride；`PresentExtension`/`Drawable`/`GPUImage`/`GLRenderer` 支持整帧直绑（移出全局管理锁、分离 `Complete` 与 `Idle` 回执时机、保留安全降级至 `DoubleBufferedGPUImage`），补齐 `EGLContext` 代际重建、`Texture` 脏区合并与轻量聚合呈现计时；
- `InputDeviceManager` 修复 `ButtonRelease` 掩码为 `Event.BUTTON_RELEASE` 与事件前按键状态；
- `ALSAClient` 修复短写补交循环与 `drain` 语义，采集会话聚合音频统计。

---

## 三、`:app` 数据层（Room v4）、更新/诊断与「藏书阁」双端 UI 契约

### 3.1 Room v4 无损迁移 (`ShioriDatabase` `version = 4`)
- `MIGRATION_3_4` 仅执行 `ALTER TABLE games ADD COLUMN`（不重建表，保留全部历史记录）：
  - `rendererSource TEXT`（`AUTO` / `MANUAL` / `NULL`）
  - `wineRuntimeSource TEXT`（`AUTO` / `MANUAL` / `NULL`）
  - `virtualDesktopSource TEXT`（`AUTO` / `MANUAL` / `NULL`）
  - `launchTrack TEXT NOT NULL DEFAULT 'AUTO'`
  - `launchTrackSource TEXT NOT NULL DEFAULT 'AUTO'`
  - `customCoverPath TEXT`
- `GameEntryDao` 单字段更新同步置 `source = 'MANUAL'`，自动策略刷新在 SQL 层限定 `source = 'AUTO'`，扫描刷新改增量更新不覆写手调配置与游玩统计。

### 3.2 仓储、更新与 D7 诊断闭环
- `GameLibraryRepository` 拆分为 `GameLibraryRepository` + `GameInspector` + `GameSaveRepository` + `DiagnosticExporter`；
- `TelemetryCoordinator` 拆分为 `TelemetryCoordinator` + `TelemetryPairing` + `TelemetryCollector` + `TelemetryDrain`；进游冻结本局配对代次与目标来源、暂停恢复推进系统崩溃游标、核验 `AppPreferences.commit()` 并清理 `.tmp-*.zip`；
- `AppUpdateChecker` 默认 `requireSignature = true`、缓存原始清单字节+签名+ETag、安装预检失败清理坏缓存与独立下载代次。

### 3.3 「藏书阁」双端 Compose UI 与多视口真图硬门禁
- `Theme.kt` 完整 15 档 `Typography` + 4 档 `ShioriShapes` + `ShioriSemanticColors`，配 `values-night/themes.xml` 消浅色冷启黑闪；
- 书架：360dp 双列不坍塌（`minSize = 148.dp`）、`16:10` 画框 + 程序化古纸封面 + 退游首帧封面 + 搜索/排序 + 高速导入进度条；
- 平板：横屏（`Expanded`）常驻主从分栏与底座/设置区 `widthIn(max = 760.dp)`，竖屏（`Medium`）侧滑抽屉；
- 详情/设置/底座：渐进披露（首屏人话 → 排障一层 → 专业二层）、移除单启动项零确认误删与 `CORRUPT` 死胡同、补双端存档冲突弹窗、开放可用 Turnip 智能路由、下载总进度与取消、清零全站底层黑话与防御废话；
- 游戏内双轨游玩页（`VnGameActivity` + `WebVnGameActivity`）：共享贴边半透明「栞」悬浮栏、`BackHandler` 返回拦截、退出二次确认、横屏紧凑双栏 `CrashDoctorDialog`；
- **多视口真图截图门禁**：`UiMultiViewportScreenshotTest` 在 JVM Robolectric `GraphicsMode(NATIVE)` 下产出 **360dp 手机竖屏、手机横屏、平板横屏、平板竖屏 × 深/浅双主题**核心页面真实 PNG 截图，经工程主与总主亲眼目视审图签收后方允许发布 `v0.4.0`。
