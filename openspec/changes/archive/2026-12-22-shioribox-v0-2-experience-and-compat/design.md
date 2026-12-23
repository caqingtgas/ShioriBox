# Design: ShioriBox v0.2.0 三模块架构与接口契约

## 1. 模块边界与无重叠分工

本变更严格拆分为三个互不重叠的模块切片，契约冻结如下：

### Slice 1 · `:core-vn`（纯 JVM 智能核心，无 Android 依赖）
1. **`PeIconExtractor`（`io.github.caqingtgas.shioribox.core.pe.PeIconExtractor`）**
   - `fun extractBestIconPng(exeFile: File): ByteArray?`
   - `fun extractBestIconPng(bytes: ByteArray): ByteArray?`
   - 纯 JVM 解析 PE32/PE32+ 资源目录（Data Directory #2 `.rsrc`），查找 `RT_GROUP_ICON(14)` 与 `RT_ICON(3)`；按分辨率与色深择优（优先 48–256px、32bpp）；若资源本身为 PNG（`89 50 4E 47 0D 0A 1A 0A`）直接返回原始字节；若为 Windows DIB（`BITMAPINFOHEADER`，支持 32/24/8/4/1bpp + AND mask 透明通道）则解码像素并以纯 JVM `java.util.zip.Deflater` + `CRC32` 编码为标准 32-bit RGBA PNG 返回。
   - 容错约束：仅依赖 COFF 节表查找覆盖 `.rsrc` RVA 的物理节（不因 EVB `.enigma` 虚拟区重叠而误拒），严格校验边界与单图标最大尺寸（≤ 1024×1024、≤ 4 MiB），任何损坏或无图标文件安全返回 `null`。
2. **`CjkLocaleDetector`（`io.github.caqingtgas.shioribox.core.locale.CjkLocaleDetector`）**
   - `fun detectFromExecutableName(executableName: String): GameLocale?`
   - 使用边界感知规则从启动程序文件名识别明确语言/汉化信号：
     - 简中信号：`chs`, `sc`, `cn`, `gbk`, `chinese`, `汉化`, `简中`, `简体`, `中文`, `中文化` -> `GameLocale.ZH_CN`（严格避免 `machine.exe`、`scene.exe`、`desc.exe` 等子串误判）；
     - 繁中信号：`cht`, `tc`, `big5`, `繁中`, `繁体` -> `GameLocale.ZH_TW`;
     - 日文信号：`jp`, `jpn`, `raw`, `原版`, `日文` -> `GameLocale.JA_JP`;
     - 英文信号：`en`, `eng`, `english` -> `GameLocale.EN_US`。
3. **`GameDirectoryScanner` & `EngineFingerprinter` & `AdrenoPresetRouter` & `HookDllScanner`**
   - `GameDirectoryScanner.inspectGame(...)` 将 `CjkLocaleDetector.detectFromExecutableName(exe.name)` 优先传递给 `AdrenoPresetRouter.recommendPreset(engine, pe, gpuRenderer, localeOverride)`（保持原三参重载向后兼容）。
   - `GameDirectoryScanner.classifyExecutableLabel(executableFile: File, gameDir: File): String` 返回简洁中文标签（如 `"汉化版"`、`"繁中版"`、`"日文原版"`、`"主程序"`、`"备用启动"`）。
   - `GameDirectoryScanner.discoverPrimaryExecutables(gameDir: File): List<File>` 过滤掉安装/卸载/配置/崩溃上报等辅助程序（`score >= 0`），供一键收录多启动项使用。
   - 扩展封面自动发现文件名集合（增加 `logo`、`thumbnail`、`thumb`、`poster`、`keyvisual`、`boxart`、`splash`）。
   - `EngineFingerprinter.isChromiumBasedEngine(engineId: String, gameDir: File, pe: PeInspectionResult? = null): Boolean` 识别 `tyrano`、`rpg-maker-mv`、`rpg-maker-mz` 或目录包含 `chrome_elf.dll`、`nw.dll`、`electron.asar`、`resources/app.asar`、`v8_context_snapshot.bin`。
   - `HookDllScanner.buildWineDllOverrides(...)` 放宽 `extraOverrides` 键名允许单个前导 `*`（如 `*dxgi=n`），并对去除前导 `*` 后的基名继续执行 `CORE_SYSTEM_BLACKLIST` 校验。
4. **`CrashDoctorEngine`**
   - 新增规则 `dxgi-dxvk-mismatch`（匹配 `Adapter is not a DXVK adapter` 或 `dxgi_factory_CreateSwapChainForHwnd` + `This is not the device we're looking for` -> `HIGH`，动作 `SWITCH_RENDERER_WINED3D`）；
   - 新增规则 `zink-device-lost`（匹配 `ZINK: vkQueueSubmit failed` / `VK_ERROR_DEVICE_LOST` / `zink_screen_check_last_finished` -> `HIGH`，说明显卡兼容层重置并引导切换模式或导出诊断包）。

### Slice 2 · `:core-runtime`（触控、自动满屏视窗、DXVK/DXGI、Chromium 与 X11）
1. **`GLRenderer` 自动等比满屏视窗（单一真相来源）**
   - 新增不可变快照类 `ActiveViewportSnapshot(surfaceWidth, surfaceHeight, viewOffsetX, viewOffsetY, viewWidth, viewHeight, regionX, regionY, regionWidth, regionHeight, autoFitActive)` 与纯函数 `computeActiveRegion(windows, screenWidth, screenHeight, autoFitEnabled)`（便于 JVM 单测）。
   - 窗口筛选规则：排除尺寸 `< 200×150` 的辅助/探针窗口；若存在非 `explorer.exe`/`Desktop` 的有效游戏窗口，则忽略虚拟桌面外壳窗口；取有效游戏窗口并集并钳位至 `[0..screenWidth, 0..screenHeight]`。若无有效窗口或 `autoFitActiveWindow == false`，回退至全屏 `(0, 0, screenWidth, screenHeight)`。
   - 渲染变换：`glViewport(viewOffsetX, viewOffsetY, viewWidth, viewHeight)` 与 `viewSize = (regionWidth, regionHeight)` 配合 `XForm` 平移 `(-regionX, -regionY)`，严格保持原始宽高比居中渲染，不拉伸变形。
   - 线程安全：`updateScene()` 与 `onSurfaceChanged()` 原子更新 `volatile ActiveViewportSnapshot`，`VnDirectTouchView.mapScreenToX()` 直接读取同一份快照执行逆变换，保证触控坐标零偏差。
2. **`VnDirectTouchView` 真实按压节拍与 dp 自适应防抖**
   - 点击驻留：`CLICK_HOLD_MS = 55L`。左键、右键、触控板点击均通过可取消的单发释放调度器发送 `ButtonPress` 并在 55ms 后发送 `ButtonRelease`；若在下一次点击、手势取消、`onHostPause()` 或 `attachXServer(null)` 前尚未释放，立即冲刷释放防卡键。
   - 密度自适应：`tapSlopPx = 24f * density`，`longPressSlopPx = 20f * density`，`dragSlopPx = 12f * density`，`scrollStepPx = 14f * density`；单指轻点时间窗 `450L` ms，双指轻点 `420L` ms。
   - 落指即悬停：直接触控模式下 `ACTION_DOWN` 落在有效视窗内时立即 `injectPointerMove(x, y)`。
   - 暴露 `setAutoFitActiveWindow(enabled: Boolean)` 实时同步 `GLRenderer` 并重绘。
3. **`ShioriLaunchOrchestrator` & `ShioriRuntimeManager` & `DrawRequests`**
   - **DXVK 全布局部署与严格覆盖**：`tryStageDxvkComponent` 同时支持 `x64`/`system32` -> `system32/` 与 `x32`/`syswow64` -> `syswow64/`，完整覆盖 `d3d8.dll`, `d3d9.dll`, `d3d10.dll`, `d3d10_1.dll`, `d3d10core.dll`, `d3d11.dll`, `dxgi.dll`；同步写入 `user.reg` `[Software\Wine\DllOverrides]` 与 `WINEDLLOVERRIDES`（DXVK 激活时写入 `dxgi=n`, `*dxgi=n`, `d3d11=n`, `*d3d11=n`, `d3d10core=n`, `d3d9=n`, `d3d8=n`；`WINED3D` 激活时恢复内置符号链接并写入 `"builtin"`，同时尊重用户启用的同目录外挂补丁 DLL）。设置 `DXVK_STATE_CACHE_PATH` 至 `<imagefs>/usr/var/cache/dxvk`。
   - **Chromium / Electron 软件合成安全参数**：当 `VnLaunchRequest.chromiumSoftwareMode` 为真（或 `EngineFingerprinter.isChromiumBasedEngine` 命中且未显式禁用）时，自动向启动命令追加 `--no-sandbox`, `--disable-gpu`, `--disable-gpu-compositing`, `--disable-gpu-sandbox`，避免独立 GPU 进程触发 Zink `VK_ERROR_DEVICE_LOST` 黑屏。
   - **X11 `DrawRequests.copyArea`**：放宽 24↔32 位色深互通并判空 `visual`。
   - **诊断增强**：`# Health:` 记录 `system32/{dxgi,d3d11,d3d9}.dll` 实际大小与 `native/builtin` 状态；调试模式将无效的 `warn+loaddll` 替换为 `trace+loaddll`。

### Slice 3 · `:app`（Room v2 迁移、同目录多启动项单卡整合、图标封面、悬浮胶囊满屏切换、存档精修）
1. **Room `version = 2` 无损升级 (`MIGRATION_1_2`)**
   - 在 `games` 表以非破坏性 `ALTER TABLE` 新增 4 列：
     - `autoFitWindow INTEGER NOT NULL DEFAULT 1`
     - `extractedIconPath TEXT`
     - `variantLabel TEXT NOT NULL DEFAULT ''`
     - `isPrimaryLaunch INTEGER NOT NULL DEFAULT 0`
   - 已有 `v0.1.5` 书架零丢失自动升级；同目录多条记录（如原版与汉化版）自动聚合成单张 **`GameWorkGroup`** 卡片！
   - 首次启动升级时在后台静默执行一次元数据补齐：为缺少图标的既有游戏提取 `.exe` PNG 缓存至 `filesDir/icons/`，并对 `selectedLocale == AUTO` 的记录刷新 `recommendedLocale` 与 `variantLabel`（使已导入的 `Game_CHS_release1.1.exe` 类汉化主程序立刻自动获得简中推荐与图标）。
2. **多启动项交互与视觉质感**
   - 导入含多个主程序候选的目录时，提供「一键收录全部启动项（合并为同一卡片，推荐）」以及单独点选入口。
   - 书架卡片按目录聚合，封面优先级：目录封面图（`ContentScale.Crop` 全出血） > 提取的 `.exe` 图标（柔光氛围底板 + 居中 64dp 精致图标徽章，严禁拉伸糊图） > 首字母书签底板；多启动项卡片显示简洁数量标记（如 `2 个启动项`）。
   - 详情页提供「启动版本」`FilterChip` 切换栏（切换即持久化该目录默认启动项并展示该版本独立的编码、补丁、显示与渲染配置）与 `+ 添加同目录启动项` 入口，以及「小窗自动等比满屏」开关。
   - 全屏游玩页悬浮胶囊新增一键 **「满屏 / 原窗」** 切换按钮，即时生效并同步持久化到当前启动项。
   - 跨设备存档弹窗补齐文件总数、总大小、最近修改时间与清晰的导入前自动备份确认提示。
