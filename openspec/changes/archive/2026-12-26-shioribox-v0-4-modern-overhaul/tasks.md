# Tasks: shioribox-v0-4-modern-overhaul (v0.4.0)

## 1. `:core-vn` 契约重构、19 项固定源、三源归属门禁与纯 JVM 单测（Wave B1）
- [x] 1.1 扩展核心模型（`LaunchTrack`、`WebGameKind`、`ConfigValueSource`、`WebGameProbeResult`、`PeInspectionResult.delayImportedDlls`），实现纯 JVM 只读 `AsarArchiveReader`（Electron Chromium Pickle/JSON 索引与零复制切片、`.node` 原生模块及加密/损坏头部拦截）与 `WebGameDetector`，并补齐 `:core-vn` 回归单测
- [x] 1.2 扩展 `PeInspector` 解析 Directory 13 延迟导入表；增强 `HookDllScanner` 位宽一致性校验与受管 `d` 禁用模式、`EngineFingerprinter` 弱信号降权、`GameDirectoryScanner` 二层子目录与纯网页目录虚拟入口合成，以及 `AdrenoPresetRouter` 双轨与全 Adreno 32 位 D3D9 / Turnip 智能路由，并跑通纯 JVM 单测
- [x] 1.3 升级 `CjkProfileGenerator`（6 文件纯 SIL OFL 1.1 多字体族分层映射并绕开 Proton 19 项 `FontLink` 覆写）、`FontConfigGenerator`（按 `sans-serif`/`serif`/`monospace` 及显式 Windows 字体别名分级映射）与 `WineRegistryPatcher`（新增 `RegValueType.BINARY`），补齐单测覆盖
- [x] 1.4 将 `RuntimeCatalog.defaultComponents()` 扩容至 19 项且 100% 锁定固定 Git Commit / Release Tag 与 64 位 SHA-256（0 浮动 `/main/`/`/master/` 链接），同步更新 `THIRD_PARTY_NOTICES.md`、`app/src/main/assets/THIRD_PARTY_NOTICES.txt` 与 `scripts/fetch-runtime-pack.sh`（v3，剔除 `usr/share/fonts/truetype/ms/` 微软字体），并新增纯 JVM `RuntimeNoticesConsistencyTest` 锁死三源一致性与零浮动源门禁
- [x] 1.5 升级 `HotfixRulesConstants.BUILTIN_RULES_VERSION = 2026122602L`、补齐 `HotfixLaunchEnvPolicy` 规则级 `minAppVersionCode`/`maxAppVersionCode` 与 `peArchitectures` 过滤、`HotfixRulesVerifier` 公开受信任主机白名单/同策略冲突校验/D7 诊断键保护、`HotfixRulesStore` 单文件原子持久化、`SaveLocator` 新增 `APPDATA_LOCALLOW`/`WEBVIEW_DATA` 与 `SaveArchiveManager` 禁覆写程序/控制清单，以及 `CrashDoctorEngine` 剥离 `# ENV` 诊断头与 6 项新增修复动作，跑通全量 `:core-vn:test`

## 2. `:core-runtime` 双模板隔离、微软字体净空、零拷贝图形、LAV 激活与防丢档（Wave B2/C）
- [x] 2.1 按 `contract-v4.0` 拆解巨石单文件 `ShioriLaunchOrchestrator`（彻底消除 15 MB ART 编译堆单 lambda）与 `ShioriRuntimeManager` 为高内聚平级类；落地双架构只读基础模板 `prefix/templates/{arm64ec,wow64}/.wine/`（`.shiori_template_meta.json`）+ 按作品轻隔离可变前缀 `prefix/games/<workKey>/<arch>/.wine/`（绝不硬链可写文件）+ 独立 `filesDir/runtimes/` 生命周期与双引擎「主力先行 + 备用按需补装」
- [x] 2.2 落实 P0 供应链清雷双保险：解包 `bionic-imagefs` 时硬性跳过 `usr/share/fonts/truetype/ms/` 全部 18 个微软字体并清理历史残留，部署单一受管开源字体目录 `runtimes/fonts/`；在模板初始化期经 32 位 `regsvr32.exe /s` 真实注册激活 `LAVSplitter`/`LAVVideo`/`LAVAudio` 并写入 WMV9/WMA 软解注册表印戳；重做无毒 `videoSafeMode`（绝不禁用 `mfplat` 保护 22 个 `xaudio2`/`xactengine` 模块，补齐 `winedbg.exe=d`、`conhost.exe` 归 `sessionHelpers` 与 Box64 系统服务识别修复），并将 `prefixPath`/`videoSafeMode`/`lavRevision`/`fontRevision` 纳入 `WarmServerSignature`
- [x] 2.3 升级 16 KiB 修复版 `wrapper-gamenative-20261212.tzst` 与 `adrenotools-turnip26.0.0_R8.tzst`，打通 `ADRENOTOOLS_*` Turnip HAL 智能路由（不兼容自动回退 `SYSTEM`），移除无效 `DXVK_ASYNC`/`DXVK_GPLASYNCCACHE` 并修正 `FEX_SMCCHECKS`；落地 DRI3 `modifier 1255` 整帧 AHB 硬件零拷贝直绑 EGLImage（带 `DoubleBufferedGPUImage` 无感回退、锁外同步、分离 `Complete`/`Idle` 回执、`EGLContext` 代际重建、`Texture` 脏区合并）；修复 `ALSAClient` 短写循环与 `InputDeviceManager` `ButtonRelease` 掩码；`CMakeLists.txt` 增补 `-Wl,-z,common-page-size=16384`
- [x] 2.4 升级 `FastGameStorageManager`：将控制清单迁至独立 `filesDir/fast_game_meta/<dirKey>.json`，落地 SHA-256 + 共同基线三向比对、`FastSaveConflict` 双端冲突保留与 `resolveConflict` / `recoverFastSaves`、以及覆盖运行至回写结束的目录级会话占用锁与 `sessionDirty` 恢复；落地 `runtime/web/` 严格同源流式 `WebVnAssetServer` 与 `WebVnSaveBridge`；升级 `VnDirectTouchView`（`CLICK_HOLD_MS=75`、低帧防连跳、修正双指上滑回看方向、默认关闭长按快进、系统手势排斥、直触滑块拖拽与 `BaseInputConnection` 中文剪贴板软键盘），跑通全量 `:core-runtime:testDebugUnitTest`

## 3. `:app` Room v4、强制验签更新、诊断代次冻结、双轨游玩页与藏书阁双端 UI（Wave D/E）
- [x] 3.1 实施 Room `v3 → v4` 无损迁移（仅 `ALTER TABLE ADD COLUMN` 增补来源列、`launchTrack`/`launchTrackSource`、`customCoverPath`），彻底废除旧版 5 套 `SharedPreferences` 迁移集；按 `contract-v4.0` 拆分 `GameLibraryRepository`、`TelemetryCoordinator`（进游冻结配对代次与目标来源、暂停恢复推进历史崩溃游标、核验 `commit()`、清理 `.tmp-*.zip`）与 `MainViewModel`；将 `AppUpdateChecker` 默认升级为强制 ECDSA P-256 清单验签（`requireSignature = true`）并落实坏缓存清理
- [x] 3.2 落地 `WebVnGameActivity` 与双轨共享贴边「栞」悬浮栏、`BackHandler` 侧滑拦截、退出二次确认、横屏紧凑双栏 `CrashDoctorDialog` 与退游自动首帧清晰封面捕获
- [x] 3.3 全面重构「藏书阁」双端 Compose UI：落地完整 Material 3 Design System（15 档 Typography / 4 档 Shapes / 语义色 / `values-night/themes.xml` 消浅色冷启黑闪）、360dp 双列不坍塌 `16:10` 书架与古纸程序化封面、搜索排序、平板横屏常驻主从分栏（`max 760dp`）与竖屏侧滑抽屉、详情/设置/底座三层渐进披露零黑话前台（含单启动项二次确认、双端存档冲突二选一弹窗、`CORRUPT` 与大档 SAF 校验导出、Turnip 智能开关、下载总进度与取消）
- [x] 3.4 落地 `UiMultiViewportScreenshotTest`（Robolectric `GraphicsMode(NATIVE)` 自动产出 **19/19** 360dp 手机竖/横 + 平板横/竖 × 深/浅双主题真实 PNG 截图），已完成工程主与总主亲眼目视审图签收，并跑通全量 `:app:testDebugUnitTest`

## 4. 离线黄金底座 v3、全栈门禁、文档同步与跨模型复核（Wave E · 离线 / 隔离层）
- [ ] 4.1 [部分完成：`versionName = "0.4.0"` / `versionCode = 25` 与 `scripts/fetch-runtime-pack.sh`（v3，含流式剥离 18 份微软字体与 `CLEAN_TAR_SHA256`/`CLEAN_IMAGEFS_SHA256` 校验）已落地并通过 `RuntimeNoticesConsistencyTest`；本地 `out/shioribox-golden-runtime-v3.shioripack` 离线包待按需执行脚本生成] 升级正式版本至 `0.4.0 / 25` 并按需运行 `scripts/fetch-runtime-pack.sh`（v3）生成净空微软字体的新版离线黄金底座包
- [x] 4.2 补强 `.github/workflows/android-ci.yml`（补齐双变体 `.key`/`signing.properties`/`rules-signing.`/`telemetry.properties` APK 凭据拦截、强化最终签名包 16 KiB `LOAD` + 双侧非空 `GNU_RELRO` 与证书指纹锁核验）；以 `run-heavy-build` 单路限内存跑通三模块全量单测 **514/514 PASS**、`:app:assembleRelease`、`:app:lintVitalRelease`、自有 ARM64 `.so` 16 KiB/RELRO 验真、全 DEX 零 `Path.of`、零 `BROWSABLE` 深链、全公仓脱敏扫描 0 泄露与 0 死链检查
- [x] 4.3 完成跨模型独立只读主审 + 定向复验（`1+1` 止损闭环，全部 P0/P1 清零），同步刷新 `README.md`、`docs/路线图与里程碑.md`、`CONTRIBUTING.md` 及 `THIRD_PARTY_NOTICES` 四源一致性核验，并已于 `main @ 345b0b9` / `tag: v0.4.0` 经 GitHub Releases（`--latest`）正式签名发布（4 件套外网实测 `HTTP 200`）

## 5. 真机实测验收清单（含承接原 `v0.3` 移交待补验边界 · 实体手机与平板分述，均待用户升级 `v0.4.0` 后实机补验）
- [ ] 5.1 [待骁龙手机真机验真] 验证 `v0.3.3 → v0.4.0` 应用内一键更新（强制清单验签 + 原生安装器覆盖升级 + Room `v3 → v4` 既有书架与配对无损保留），验证默认未配对态三零零外联、360dp 窄屏双列零坍塌与深浅双主题冷启无黑闪
- [ ] 5.2 [待骁龙手机真机验真] 验证 `v0.4.0` 核心架构跃升：双架构干净模板 + 按作品轻隔离零串扰、净空微软字体 + 纯开源 6 字体族（对话清晰零裁切/标题栏正常）、`LAVFilters` 真实注册播片与无毒 `videoSafeMode`（音频不崩/不自旋）、DRI3 `modifier 1255` 硬件零拷贝 + Turnip HAL 智能路由帧率与稳定性、原生 WebView 轻运行舱（含 `app.asar` 与手动切回 Windows）及双指回看方向/贴边「栞」栏/侧滑拦截与退出二次确认
- [ ] 5.3 [待骁龙手机真机验真 · 含承接原 `v0.3` 5.2/5.3 未验边界] 验证高速空间 `F:` SHA-256 三向回写与双端冲突二选一弹窗、`CORRUPT` 与大档 SAF 救急导出、热更 `BUILTIN_RULES_VERSION` 自动淘汰旧包/一键恢复内置/模拟坏包 2 次熔断、更新下载取消与校验失败阻断，以及一键解绑清空、悬浮胶囊一键手动上报与断网/关服退服队列自动补传
- [ ] 5.4 [承接原 `v0.3` 5.4 · 待实体安卓平板补验] 在正常日用实体安卓平板实机验证横屏主从分栏（`max 760dp`）、竖屏侧滑抽屉、外接蓝牙键鼠/触控笔透传、原生 WebView 与 Windows 双轨游玩以及手机 ↔ 平板 `.vnsave.zip`（含 `APPDATA_LOCALLOW` 与 `WEBVIEW_DATA`）跨设备存档互通（未获实体平板前持续保留待平板真机验真标记，绝不提前勾选）

## Workflow follow-up
- `2026-12-26`：`v0.4.0`（`versionCode = 25`，`main @ 345b0b9`、`tag: v0.4.0`）已完成全部离线单测（514/514）、19/19 多视口真图目视签收、16 KiB/双侧 RELRO/指纹锁门禁、跨模型 1+1 复核与 GitHub Release 上线；按总主签收指令，携带显式「待物理手机/实体平板真机补验」内联标注同步 8 份能力规格至 `openspec/specs/` 并归档至 `openspec/changes/archive/2026-12-26-shioribox-v0-4-modern-overhaul/`，第 5 节真机验收清单与 4.1 按需离线包留待用户升级 `v0.4.0` 后实机跟进。
