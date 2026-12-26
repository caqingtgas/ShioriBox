# Proposal: ShioriBox v0.4.0 现代隔离架构、双轨运行、硬件零拷贝与藏书阁美学大重构

## Why
经过全栈只读大审查（反汇编、53 份实机诊断包与正式 APK 字节码体检），`v0.3.3` 在单共享容器地基上连续叠补丁已暴露出五类无法靠小修补根治的结构性病灶：1）Proton 10 x86_64 与 Proton 11 ARM64EC 混用单一 `default/.wine` 导致注册表、驱动与 `locale.nls` 跨架构串扰；2）上游 `bionic-imagefs` 暗藏 18 个不可再分发微软版权字体（49.59 MiB，OS/2 `fsType=8`），且单一比例 `Noto Sans CJK` 垂直度量与 Windows 经典等宽/明朝字族失配诱发对话截断与标题栏空白；3）旧版 Vulkan Wrapper 存在 4 处显存映射缺陷、Turnip HAL 驱动未接通、XServer 全局锁内逐帧 CPU 拷贝 AHB 阻塞事件循环，致使复杂场景掉帧卡顿；4）10.9 MB `LAVFilters` 未注册生效、`videoSafeMode` 误禁 `mfplat` 引发崩溃/自旋，双指回看反向、高速空间同大小同时间戳漏回写、热更 `#2026122502` 跨版反噬；5）网页内核作品错走重型 Windows 转译、核心编排文件膨胀至近 3,000 行（ART 编译期吃 15 MB 堆）、手机 360dp 书架坍塌为单列且缺乏双端深浅双色真图验收门禁。

本变更依据用户通过 `/grill-me` 拍板冻结的 **`intent-v0.4-overhaul`**、[ADR-003](../../../../docs/ADR-003-现代隔离架构与双轨运行重构.md) 与 `contract-v4.0`（[MODULE-CONTRACTS.md](../../../../docs/MODULE-CONTRACTS.md)），面向 **`v0.4.0`（`versionCode = 25`）** 一次性合龙完成现代架构大重构，不背 `v0.3.3` 单共享容器历史迁移包袱，实现“高上限性能 + 100% 开源合规 + 零黑话双端极致易用”。

## What Changes
- **双架构干净模板 + 按作品轻隔离 Prefix + 双引擎按需补装（`:core-runtime`）**：
  - **BREAKING（不背 `v0.3.3` 单共享容器历史包袱）**：淘汰单一共享 `prefix/default/.wine`，改为 `prefix/templates/arm64ec/` 与 `prefix/templates/wow64/` 两套隔离只读基础模板（以自有 `.shiori_template_meta.json` 标记完备）+ `prefix/games/<workKey>/<arch>/.wine/` 每作品独立可变轻量档案（绝不硬链可写文件）；独立 `runtimes/` 隔离 `imagefs` 重装生命周期；解除 ARM64EC 启动对 Box64 的强依赖，实现「主力引擎先行 + 备用按需补装」并修正 `FEX_SMCCHECKS`。
- **统一书架双轨运行：内置原生 Android WebView 轻运行舱（`:core-vn` + `:core-runtime` + `:app`）**：
  - 引入 `LaunchTrack`（`AUTO` / `WINDOWS_WINE` / `NATIVE_WEBVIEW`）、纯 JVM 只读 `AsarArchiveReader`（零解包解析 Electron `app.asar`）与 `WebGameDetector`；
  - 对明文 HTML5、TyranoScript、RPG Maker MV/MZ 及标准非加密 Electron 作品自动分流至 `WebVnGameActivity` + `WebVnAssetServer` + `WebVnSaveBridge` 满帧运行，共享书架、贴边「栞」悬浮栏、首帧封面与 `.vnsave.zip` 跨设备存档；遇 `.node` 原生插件或加密封包自动无缝回落 Windows 兼容层，支持单作品手动互切。
- **P0 供应链清雷 + 100% 纯开源多字体族 + 19 项全固定源目录（`:core-vn` + `:core-runtime` + `scripts/`）**：
  - 解包 `bionic-imagefs` 时硬性剔除 `usr/share/fonts/truetype/ms/` 全部 18 个微软版权字体并清理历史残留；重构 `scripts/fetch-runtime-pack.sh`（v3）生成净空微软字体的新版离线黄金底座包；
  - 换装 6 文件纯 SIL OFL 1.1 多字体族（`NotoSansCJK-Regular.ttc` 含 Sans/Mono、`NotoSerifCJK-Regular.ttc`、`BIZUDGothic`/`BIZUDPGothic`/`BIZUDMincho`/`BIZUDPMincho`），单一受管字体目录按「地区 × 衬线/无衬线 × 等宽/比例」生成映射并绕开 Proton 启动对 19 项默认 `FontLink` 覆写；
  - `RuntimeCatalog` 扩容至 19 项且 **100% 锁定固定 Git Commit / Release Tag 与 64 位 SHA-256（0 浮动 `/main/`/`/master/` 链接）**，并落地 `RuntimeNoticesConsistencyTest` 锁死三源归属一致。
- **现代图形管线：16 KiB Wrapper 升级 + DRI3 硬件零拷贝直显 + Turnip HAL 智能路由（`:core-runtime`）**：
  - 升级 16 KiB 对齐且修复 4 处显存 Bug 的 `wrapper-gamenative-20261212.tzst` 与 `adrenotools-turnip26.0.0_R8.tzst`，正式打通 `ADRENOTOOLS_*` Turnip HAL 智能路由（不兼容自动回退 `SYSTEM`）；
  - 落地 DRI3 `modifier 1255` 整帧 AHB 直绑 EGLImage 零拷贝呈现（等待与拷贝移出 X11 全局管理锁、分离 `Complete`/`Idle` 回执、局部更新或异常无感降级 `DoubleBufferedGPUImage`），补齐 `EGLContext` 代际重建与 `Texture` 软件脏区合并；移除无效 `DXVK_ASYNC`/`DXVK_GPLASYNCCACHE`；APK 自有 `.so` 增补 `-Wl,-z,common-page-size=16384`。
- **真实激活 LAVFilters、无毒安全模式、音频/输入协议修复与零丢档体系（`:core-vn` + `:core-runtime` + `:app`）**：
  - 模板初始化经 32 位 `regsvr32.exe /s` 真实注册激活 `LAVSplitter`/`LAVVideo`/`LAVAudio`；重做无毒 `videoSafeMode`（绝不禁用 `mfplat` 保护 22 个 `xaudio2`/`xactengine` 模块，补齐 `PeInspector` Directory 13 延迟导入、`winedbg.exe=d` 与 `conhost.exe` 归入 `sessionHelpers`）；修复 `ALSAClient` 短写循环与 `InputDeviceManager` `ButtonRelease` 掩码；
  - 高速空间控制清单迁至 `filesDir/fast_game_meta/<dirKey>.json`，改用 **SHA-256 + 共同基线三向比对**（双端冲突保留双份弹窗二选一）与目录级会话占用锁；`SaveLocator` 增补 `APPDATA_LOCALLOW` 与 `WEBVIEW_DATA`；Room `v3 → v4` 新增配置来源列（`AUTO`/`MANUAL`）与 `launchTrack`/`customCoverPath`，彻底废除 5 套脆性 `SharedPreferences` 迁移集。
- **防反噬云端热更、强制验签本体更新与零误判诊断（`:core-vn` + `:app`）**：
  - 升级 `BUILTIN_RULES_VERSION = 2026122602L`、增补规则级版本区间与 `peArchitectures` 过滤、**正式落地非 `DIRECTX9` 开源组件公开受信任主机白名单**、拒绝同策略 `setEnv`/`unsetEnv` 重叠并保护 D7 诊断键；`AppUpdateChecker` 默认强制验证清单 ECDSA P-256 签名；`CrashDoctorEngine` 剥离 `# ENV` 诊断头消除误判并新增 6 项一键修复；`TelemetryCoordinator` 启动冻结授权代次。
- **代码巨石拆解与「藏书阁」双端一等美学 + 多视口真图硬门禁（`:core-runtime` + `:app`）**：
  - 将 `ShioriLaunchOrchestrator`（消灭 15 MB ART 编译堆单 lambda）、`ShioriRuntimeManager`、`GameLibraryRepository`、`TelemetryCoordinator`、`MainViewModel` 按职责拆分为高内聚平级类；
  - 全面落地 Design System、360dp 双列不坍塌 `16:10` 书架与古纸/首帧封面、搜索排序、平板横屏常驻主从分栏（`max 760dp`）与竖屏侧滑抽屉、三层渐进披露零黑话前台、贴边「栞」悬浮栏、`BackHandler` 返回拦截与退出二次确认、双指回看修向、默认关闭屏幕长按快进、直触滑块拖拽与中文软键盘，并引入 `UiMultiViewportScreenshotTest` 多视口深浅双色真图目视验收门禁。

## Capabilities

### New Capabilities
- `native-webview-runtime`: 统一书架双轨运行中的内置原生 Android WebView 轻运行舱，涵盖纯 JVM 只读 Electron `app.asar` 索引与零复制切片、`WebGameDetector` 自动分流与原生插件/加密封包回落、严格同源 `WebVnAssetServer`、`WebVnGameActivity` 共享沉浸控条与首帧封面，以及 `WebVnSaveBridge` 与 `.vnsave.zip` 跨设备存档互通。

### Modified Capabilities
- `cjk-runtime-env`: 净空 `imagefs` 18 个隐藏微软字体（P0 供应链清雷）、由单支比例字体升级为 6 文件纯 SIL OFL 1.1 多字体族单一受管目录、按「地区 × 衬线/无衬线 × 等宽/比例」分层生成字体映射与 `fonts.conf` 并绕开 Proton 19 项默认 `FontLink` 覆写，以及 `WineRegistryPatcher` 支持 `BINARY` 注册表值。
- `container-runtime`: 淘汰单共享 Prefix 改为双架构干净模板 + 每作品轻隔离档案 + 独立 `runtimes/` 生命周期与双引擎按需补装；扩容 19 项 100% 固定源 `RuntimeCatalog` 与三源归属自动门禁；升级 16 KiB `wrapper-gamenative-20261212` 与 `adrenotools-turnip26.0.0_R8` 打通 Turnip HAL 智能路由；落地 DRI3 `modifier 1255` 整帧 AHB 硬件零拷贝直绑 EGLImage 与锁外同步；模板初始化真实 `regsvr32` 激活 `LAVFilters` 并重做无毒 `videoSafeMode`；修复 `ALSAClient`、`InputDeviceManager` `ButtonRelease` 与 Box64 `sessionHelpers`；纳入内部高速空间 `F:` 独立控制清单与目录级会话占用锁，及 16 KiB `common-page-size` 门禁。
- `vn-analysis`: 扩展 `PeInspector` 解析 Directory 13 延迟导入表；增强 `HookDllScanner` 位宽校验、`EngineFingerprinter` 弱信号降权、`GameDirectoryScanner` 二层子目录与纯网页入口合成；`AdrenoPresetRouter` 整合双轨 `LaunchTrack` 与全 Adreno 32 位 D3D9 默认 `DXVK_SAREK` / Turnip 智能路由；Room `v4` 显式配置来源列防静默覆写。
- `cross-device-saves`: 扩展 `SaveRootType` 支持 Unity `APPDATA_LOCALLOW` 与原生 WebView `WEBVIEW_DATA`；`SaveArchiveManager` 禁覆写程序/清单文件；单游戏高速空间升级为 SHA-256 + 共同基线三向比对、双端冲突保留双份弹窗二选一与受损副本独立导出恢复。
- `crash-doctor`: `CrashDoctorEngine` 剥离 `# ENV` 诊断头根治误判与循环推荐并新增 6 项修复动作；`TelemetryCoordinator` 会话启动冻结配对代次与目标来源、暂停恢复推进历史崩溃游标并核验存储提交与临时包清理。
- `app-distribution-and-updates`: 应用更新默认强制 ECDSA P-256 清单验签与坏缓存清理；云端热更递增 `BUILTIN_RULES_VERSION = 2026122602L` 自动淘汰旧包、补齐规则级版本上限与 `peArchitectures` 过滤、同策略冲突校验、正式落地非 `DIRECTX9` 开源组件公开受信任主机白名单、保护 D7 诊断键与单文件原子存储。
- `dual-device-ui`: 藏书阁双端全面重构（Design System、360dp 双列 `16:10` 书架与首帧/古纸封面、搜索排序、平板 `max 760dp` 主从分栏与侧滑抽屉、三层渐进披露零黑话前台、双端存档冲突弹窗）；贴边「栞」悬浮栏、`BackHandler` 拦截与退出二次确认、双指回看修向、默认关闭长按静默快进、直触滑块拖拽与中文软键盘；多视口深浅双色真实渲染截图目视验收硬门禁。

## Impact
- **受影响模块与文件**：`:core-vn`（`model`/`web`/`pe`/`dll`/`engine`/`locale`/`manifest`/`rules`/`saves`/`doctor` 及 `RuntimeNoticesConsistencyTest`）、`:core-runtime`（拆解巨石类为高内聚平级类、`prefix/templates` + `games` 隔离架构、DRI3 零拷贝 + EGL 代际重建 + `ALSAClient`/`InputDeviceManager`、`runtime/web/`、`CMakeLists.txt`）、`:app`（Room `v3 → v4`、`WebVnGameActivity`、拆分 `GameLibraryRepository`/`TelemetryCoordinator`/`MainViewModel`、`AppUpdateChecker` 强制验签、藏书阁双端 Compose UI 与 `UiMultiViewportScreenshotTest`）、`scripts/fetch-runtime-pack.sh`（v3）、`THIRD_PARTY_NOTICES.md`、`app/src/main/assets/THIRD_PARTY_NOTICES.txt` 与 `.github/workflows/android-ci.yml`。
- **兼容与合规**：Room `v3 → v4` 严格采用 `ALTER TABLE ADD COLUMN` 无损迁移保留既有书架与游玩统计；公开仓库、APK 与 `.shioripack v3` 保持 100% 零微软版权字体、零专有二进制、零浮动分支 URL 与零隐私泄露；遵循 D1–D9 硬决策锁与四层验真（承接原 `v0.3` 归档移交的 `5.1`–`5.4` 全部真机待补验项）。
