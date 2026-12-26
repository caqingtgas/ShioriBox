# Design: ShioriBox v0.4.0 现代隔离架构、双轨运行与硬件零拷贝重构

## Context
详见 [proposal.md](proposal.md)、[意图与产品蓝图.md](../../../../docs/意图与产品蓝图.md)（`intent-v0.4-overhaul`）、[ADR-003](../../../../docs/ADR-003-现代隔离架构与双轨运行重构.md) 与 [MODULE-CONTRACTS.md](../../../../docs/MODULE-CONTRACTS.md)（`contract-v4.0`）。

项目保持 `:core-vn`（纯 JVM 零 Android 依赖）+ `:core-runtime`（Android Library + NDK）+ `:app`（Compose + Room v4，`minSdk = 26`，`targetSdk = 28`，`arm64-v8a`）三模块分层，不引入新 Gradle 模块或重型 DI 框架。本设计面向 `v0.4.0`（`versionCode = 25`）一次性合龙重构，不背 `v0.3.3` 单共享容器历史迁移包袱，保留 Room `v3 → v4` 既有书架与游玩统计无损升级。

## Goals / Non-Goals

**Goals:**
- 以「双架构干净只读模板 + 每作品独立可变档案 + 独立 `runtimes/`」彻底终结单共享 Prefix 跨架构串扰与 `imagefs` 重装抹除问题；
- 落地内置原生 Android WebView 轻运行舱，让明文 HTML5 / Tyrano / RPG Maker MV·MZ / 标准非加密 Electron 作品满帧低发热运行并共享统一书架与存档；
- 彻底清零上游 `imagefs` 暗藏的 18 个微软版权字体（49.59 MiB），建立 6 文件纯 SIL OFL 1.1 多字体族与 19 项 100% 固定 Commit/Tag 上游目录 + 三源归属自动化单测门禁；
- 升级 16 KiB 修复版 Vulkan Wrapper 与 Turnip 驱动，落地 DRI3 `modifier 1255` 整帧硬件零拷贝直绑 EGLImage、锁外同步与 `Turnip` HAL 智能路由；
- 真实 `regsvr32` 激活 `LAVFilters`、重做无毒 `videoSafeMode`、修复 `ALSAClient`/`InputDeviceManager`/Box64 `sessionHelpers` 与 `CrashDoctorEngine` 误判；
- 落地高速空间独立控制清单 + SHA-256 三向比对防丢档、Room v4 配置来源列、热更公开主机白名单与自动退场、更新强制验签；
- 拆解巨石单文件（消灭 15 MB ART 编译堆 lambda），交付「藏书阁」双端一等美学与多视口深浅双色真实渲染截图门禁。

**Non-Goals:**
- 不背 `v0.3.3` `prefix/default/.wine` 单共享容器向新双模板体系的复杂在线迁移代码（新版本直接初始化干净隔离模板）；
- 不新增自建公网更新中转、不做 Shizuku/Root 静默装包、不内置任何受版权保护游戏资产、商业字体或 DRM 绕过逻辑；
- 不在本机（7.8 GiB RAM）盲编全套上游 Wine/Mesa/Box64 工具链（外部组件暂缺 16 KiB 构建的条目在云端 CI 独立追踪并在文档如实标注）。

## Decisions

### 1. 双架构干净模板 + 按作品轻隔离 Prefix 目录结构
- **选择**：
  - `filesDir/imagefs/` 仅存 Bionic 共享系统层（解包硬剔 `usr/share/fonts/truetype/ms/`）；
  - `filesDir/runtimes/` 独立存放 `proton-arm64ec/`、`proton-x86_64/`、`fonts/`（单一开源 6 字体实体）、`lavfilters-x86/`、`turnip/`，与 `imagefs` 重装完全解耦；
  - `filesDir/prefix/templates/{arm64ec,wow64}/.wine/` 各自独立初始化并记录 `.shiori_template_meta.json`（含已注册 LAV 印戳）；
  - `filesDir/prefix/games/<workKey>/<arch>/.wine/` 仅持有每作品可变注册表、用户目录、`dosdevices` 与覆写层（约 3.8 MB/作），只读系统 DLL 采用符号链接共享，严禁对可写文件建立硬链接。
- **替代否决**：否决在单一 `default/.wine` 上继续叠补丁热切驱动与注册表（脆性极高且已被 `locale.nls` 混用与 `c0000142` 反复证伪）。

### 2. 统一书架双轨运行：纯 JVM `AsarArchiveReader` + 零解包流式 `WebVnAssetServer`
- **选择**：在 `:core-vn` 实现纯 JVM Chromium Pickle + JSON 目录只读解析器 `AsarArchiveReader`，结合 `WebGameDetector` 探测入口 HTML 与 `.node` 原生插件；运行期由 `WebVnAssetServer` 基于文件偏移切片流式响应 `https://appassets.shioribox.local/`，并由 `WebVnSaveBridge` 将 `localStorage`/文件存档桥接至 `filesDir/web_saves/<workKey>/` 纳入 `.vnsave.zip`。
- **理由**：免去将数百 MB Electron 封包整包解压至磁盘的存储翻倍与耗时；遇 `.node` 或加密封包无缝回落 Windows 兼容层，实现统一书架零割裂体验。

### 3. DRI3 `modifier 1255` 整帧零拷贝直绑 EGLImage + 锁外等待 + Turnip HAL 智能路由
- **选择**：升级锁定 16 KiB 对齐的 `wrapper-gamenative-20261212.tzst` 与 `adrenotools-turnip26.0.0_R8.tzst`；满足 `modifier == 1255 && xOff == 0 && yOff == 0` 且逻辑宽高匹配时直绑源 AHB 至 EGLImage 供 `GLRenderer` 绘制，否则无感回退 `DoubleBufferedGPUImage`；将 `eglClientWaitSyncKHR` 与缓冲复制移出 `WindowManager`/`PixmapManager` 全局管理锁，分离 `PresentCompleteNotify` 与 `PresentIdleNotify` 归还时机；对受支持 Adreno 6xx/7xx 且已装 Turnip 注入 `ADRENOTOOLS_*` 激活 HAL，不兼容芯片自动回退 `SYSTEM`。
- **理由**：实测旧版卡顿瓶颈在于全局锁争用、每帧 CPU `memmove` 与旧 Wrapper 4 处显存缺陷；零拷贝直绑 + 锁外同步可释放大量主线程与 XServer 吞吐，同时保留安全降级保底零黑屏。

### 4. P0 供应链清雷 + 纯开源多字体族 + 四源归属自动化门禁
- **选择**：解包层与 `fetch-runtime-pack.sh`（v3）双保险净空 `usr/share/fonts/truetype/ms/`；全部 19 项组件（含 6 份 SIL OFL 1.1 开源字体）100% 锁定固定 Git Commit / Release Tag 与 64 位 SHA-256；在 `:core-vn` 落地 `RuntimeNoticesConsistencyTest` 自动校验 `RuntimeCatalog.kt`、`THIRD_PARTY_NOTICES.md`、`app/src/main/assets/THIRD_PARTY_NOTICES.txt` 一致且零浮动分支 URL；`HotfixRulesVerifier` 正式落地公开受信任主机白名单并递增 `BUILTIN_RULES_VERSION = 2026122602L`。

### 5. 高速空间独立控制清单 + SHA-256 三向比对 + Room v4 配置来源列
- **选择**：将高速空间控制清单从游戏目录移至独立 `filesDir/fast_game_meta/<dirKey>.json`，引入覆盖运行至回写结束的目录级会话占用锁与 `sessionDirty` 标记；存档同步改为 SHA-256 共同基线三向比对，双端同时改动保留双份并弹窗二选一；Room `v3 → v4` 仅以 `ALTER TABLE ADD COLUMN` 增补配置来源列与 `launchTrack`/`customCoverPath`，废除 5 套脆性 `SharedPreferences` 迁移集。

### 6. 巨石类拆分与多视口真实渲染截图硬门禁
- **选择**：按 `contract-v4.0` §2.2/§3.2 将 `ShioriLaunchOrchestrator`、`ShioriRuntimeManager`、`GameLibraryRepository`、`TelemetryCoordinator`、`MainViewModel` 拆分为职责单一的高内聚平级类（彻底消除 15 MB ART 编译堆 `startSession$lambda$117`）；UI 侧落地完整 Material 3 Design System 与 `UiMultiViewportScreenshotTest`（Robolectric `GraphicsMode(NATIVE)` 生成 360dp 手机竖/横 + 平板横/竖 × 深/浅双主题 PNG），由工程主与总主目视审图签收。

### 7. 构建、16 KiB 门禁与 CI 分层
- 宿主机单路限内存构建统一走 `run-heavy-build -- ./gradlew ... --no-daemon --max-workers=2 --console=plain < /dev/null`；
- `CMakeLists.txt` 增补 `-Wl,-z,common-page-size=16384`，CI 强化对最终签名 APK 的 16 KiB `LOAD` + 非空 `GNU_RELRO` + 证书指纹锁 + 全凭据后缀扫描（补齐 `.key`/`signing.properties`/`rules-signing.`/`telemetry.properties`）+ 规则包版本窗语义校验。

## Risks / Trade-offs
- **[双模板存储占用增长]** ARM64EC 与 WoW64 双模板合计约 380 MB（每游戏增量 ~3.8 MB）→ 通过「主力引擎先行 + 备用按需补装」避免首次强拉双栈，且清除 52 MB 隐藏微软字体对冲了开源多字体族增量（净省 ~4 MB）。
- **[零拷贝直绑在特定驱动/局部刷新下异常]** 少数旧游戏发局部区域 `Present` 或 AHB 绑定失败 → 条件严格限定整帧 `modifier == 1255 && offset == (0,0)` 且任一绑定异常自动无感回退 `DoubleBufferedGPUImage`。
- **[外部组件 16 KiB 支持滞后]** 部分上游组件（`box64`、`proton-arm64ec`）暂缺原生 16 KiB ELF 构建 → APK 自有 `.so` 100% 锁死 16 KiB，外置优先切 16 KiB 版（Wrapper/Turnip/Zink），云端 CI 持续攻关并在文档与诊断中如实标注。
- **[实体安卓平板缺失]** 宿主机与现役测试环境暂缺实体安卓平板 → 通过多视口真实 Compose 截图门禁先守住平板横/竖屏深浅双色视觉布局，并在所有规格与里程碑中诚实保留「待平板真机验真」标记。

## Migration Plan
1. **波次 0（已完成）**：发布热更 `#2026122601`（`8aad716`）撤除旧版 32 位 DXVK 副作用覆写，归档 `v0.3` OpenSpec 并冻结 `intent-v0.4-overhaul`（`683c411`）、`ADR-003` 与 `contract-v4.0`（`39d193f`）。
2. **波次 B（底层契约与隔离地基）**：并行落地 `:core-vn` 契约与 19 项固定源/三源门禁/防反噬热更/Asar 解析，及 `:core-runtime` 双模板隔离、微软字体净空、LAV 注册、无毒安全模式、零拷贝图形与 Turnip HAL、高速空间三向防丢档与巨石拆解。
3. **波次 C（数据层、WebView 运行舱与藏书阁双端重构）**：落地 Room v4、更新强制验签、诊断代次冻结、`WebVnGameActivity`、藏书阁双端 Compose UI 与多视口真图目视验收。
4. **波次 D（离线底座 v3、全栈验真与 `v0.4.0` 合龙发版）**：生成净空微软字体的 `.shioripack v3`，跑通全量单测、16 KiB/指纹/脱敏/三源门禁与跨模型 1+1 独立复核，发布 `v0.4.0`（`versionCode = 25`）并组织手机真机全链路验真（平板实机项持续标注待验）。
