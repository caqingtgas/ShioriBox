# Tasks: shioribox-v0-2-experience-and-compat (v0.2.0)

## 1. Slice 1 · `:core-vn` 智能核心与 PE 图标提取
- [x] 1.1 实现 `PeIconExtractor`（纯 JVM 解析 PE32/PE32+ `.rsrc` `RT_GROUP_ICON`/`RT_ICON`，输出标准 PNG，全块 CRC32 + zlib 头校验，兼容 EVB 加壳与损坏文件容错）
- [x] 1.2 实现 `CjkLocaleDetector`（边界感知识别 `CHS`/`CN`/`SC`/`汉化`/`繁中`/`日文`/`英文` 启动程序，防 `RawStory` 等弱词误判）并接入 `GameDirectoryScanner` 与 `AdrenoPresetRouter`
- [x] 1.3 扩展 `GameDirectoryScanner`（`classifyExecutableLabel`、`discoverPrimaryExecutables`、扩展封面名列表）与 `EngineFingerprinter.isChromiumBasedEngine`
- [x] 1.4 更新 `HookDllScanner.buildWineDllOverrides` 支持 `extraOverrides` 前导 `*` 键名且严守核心系统黑名单
- [x] 1.5 扩展 `CrashDoctorEngine` 新增 `dxgi-dxvk-mismatch` 与 `zink-device-lost` 中文诊断规则
- [x] 1.6 补齐并跑通 `:core-vn:test` 全部新增与既有 JUnit 5 单元测试（49/49 通过）

## 2. Slice 2 · `:core-runtime` 触控、自动满屏视窗、DXVK/DXGI 与 Chromium 兼容
- [x] 2.1 在 `GLRenderer` 实现活动游戏窗口筛选、自动等比居中满屏视窗与线程安全 `ActiveViewportSnapshot`（先裁可见画布防离屏污染、保留 ≥48×32 可见弹窗防裁切、支持动态开关）
- [x] 2.2 重构 `VnDirectTouchView`：55ms 可取消真实按压驻留、dp 自适应容差、450ms 轻点时间窗、落指即悬停、物理键盘失焦统一抬键、`InputDeviceManager` 空目标防 NPE，以及与 `ActiveViewportSnapshot` 精确联动的坐标逆变换
- [x] 2.3 修复 `ShioriLaunchOrchestrator` 与 `ShioriRuntimeManager`：DXVK 双目录布局（`x64`/`x32` + `system32`/`syswow64`）7 件套部署、`user.reg` `[Software\Wine\DllOverrides]` 与双架构交集严格 `dxgi=n;d3d11=n` / 非对称项 `n,b`、`DXVK_STATE_CACHE_PATH` 无符号链接检查 + DOS 路径映射、完善 `# Health:` 与 `trace+loaddll` 调试可见性
- [x] 2.4 在 `ShioriLaunchOrchestrator` 为 Chromium/Electron/NW.js 引擎按实际工作目录自动注入软件合成安全参数，并放宽 `DrawRequests.copyArea` 24↔32 位色深互通（同时加固 `Drawable.clipCopyArea` 与原生 `drawable.c` `copyArea`/`copyAreaOp` 64 位双侧边界裁剪及 `ReparentWindow` 坐标与环检测）
- [x] 2.5 补齐并跑通 `:core-runtime:testDebugUnitTest`（35/35 通过）

## 3. Slice 3 · `:app` 多启动项单卡整合、图标封面、悬浮胶囊与存档精修
- [x] 3.1 实现 Room `v1 -> v2` 无损迁移（`autoFitWindow`、`extractedIconPath`、`variantLabel`、`isPrimaryLaunch`）及启动后台静默补齐既有游戏图标与汉化区域推荐
- [x] 3.2 在 `GameLibraryRepository` 与 `MainViewModel` 实现按目录聚合的 `GameWorkGroup`、事务化多启动项批量导入（保留已有主启动项）/乐观切换/共享跨变体存档扫描与图标 PNG 缓存
- [x] 3.3 重塑 `LibraryScreen`、`GameDetailPanel` 与 `ShioriAppRoot`：单张作品卡片 + 柔光图标徽章 + 启动版本切换栏 + 小窗满屏开关 + 一键收录多启动项弹窗
- [x] 3.4 在 `VnGameActivity` 悬浮胶囊新增「满屏 / 原窗」实时切换按钮并接入应用级串行持久化，在 `SettingsScreen` / `AppPreferences` 补齐默认自动满屏偏好
- [x] 3.5 精修 `SaveManagerDialog` 汇总信息、最近修改时间、异步令牌防错位与准确覆盖备份文案，升级版本号至 `0.2.0` (`versionCode = 7`)

## 4. 跨模型复核、全量验证与 `v0.2.0` 发布交付
- [x] 4.1 逐行 Diff 核验所有协写改动并跑通 `:core-vn:test`（49）、`:core-runtime:testDebugUnitTest`（35）、`:app:testDebugUnitTest`（2，合计 86/86）与 `:app:assembleDebug`/`:app:assembleRelease`
- [x] 4.2 分派 `Codex · Dotlab`（`mode: "read-only"`, `effort: "max"`）执行跨三模块独立只读源码与回归审计，定位并闭环修复全部 1 项 P0、8 项 P1 与 4 项 P2 发现项
- [x] 4.3 校验全部 9 个 `arm64-v8a` `.so` 16 KiB ELF 页对齐与 `GNU_RELRO` 隔离，交付预览 Debug APK 与校验和并发布 GitHub Release `v0.2.0`
- [x] 4.4 真机覆盖升级实测验真（骁龙 8s Gen 3 / Adreno 735 / Android 16 手机：已验真 `v0.1.5 -> v0.2.0` 无损迁移、触控手感、自动满屏视窗、汉化标题、同目录多启动项单卡聚合、`.exe` 图标提取与 Tyrano/Electron 1,320+ 帧出画；64 位 Unity/DXVK 黑屏问题结转至 `v0.2.1+` 持续攻坚；正常日用安卓平板实机布局待实体平板补验）
