# Design

## Context

ShioriBox（栞匣）面向一般主流骁龙（Adreno 6xx/7xx/8xx）Android 手机与正常日用安卓平板，通过 Android 原生 Bionic + Wine/Proton + Box64/FEX 兼容层通用运行任意本地 PC `.exe` 视觉小说。构建环境面向轻量 Linux 主机与 GitHub Actions CI（无直连物理骁龙设备），因此采用“纯 JVM 核心 `:core-vn` 自动化测试 + 轻量 NDK 原生库与精炼 `:core-runtime` 本地/CI 编译 + 复用公开 SHA-256 校验预编译上游组件包 + GitHub Release 侧载真机闭环”的分层设计。

## Goals / Non-Goals

**Goals:**
- 以清晰的三模块（`:core-vn`、`:core-runtime`、`:app`）解耦视觉小说智能引擎、Bionic Wine 容器运行时与双端 Compose 界面。
- 源码与发行包零版权风险、零微软专有文件、零游戏资产或 DRM 绕过逻辑。
- 从底层根治 Bionic `setlocale("C.UTF-8")`、无 CJK 字体、隔离 `fonts.conf`、Wine 覆写 `SystemLink`、Proton 视频解复用被禁用、外挂 DLL 未覆盖六大顽疾。
- 在手机与正常日用安卓平板上交付默认零术语、直接触控、藏书阁美学的完整可用 APK 及可验证 CI。

**Non-Goals:**
- 不内置 Kirikiroid2/ONScripter 等独立原生脚本解释器（仅在扫描与启动接口预留扩展点）。
- 不追逐 3A 3D 大作帧生成（LSFG/WFG）、不接入 Steam/Epic/GOG 商店账号、不支持 VR/OpenXR。
- 不在应用 CI 或轻量构建主机中重复编译 Wine/Proton/Box64/FEX/Mesa Turnip 大型上游工具链。

## Decisions

### 1. 模块边界与包结构
- **`:core-vn`**（`io.github.caqingtgas.shioribox.core.*`，纯 Kotlin JVM）：
  - `pe`: `PeInspector` — 零依赖二进制解析 PE32/PE64 头、架构位宽、.NET 标记与 Import Directory Table。
  - `dll`: `HookDllScanner` — 扫描主 `.exe` 同目录代理 DLL，基于安全白名单与核心系统黑名单自动生成与合并 `WINEDLLOVERRIDES`。
  - `engine`: `EngineFingerprinter` & `AdrenoPresetRouter` — 22+ 主流 AVG 引擎指纹规则（支持 JSON 加载与扩展），结合 PE 位宽与设备 Adreno 代次路由渲染后端（`cnc-ddraw` / `WineD3D` / `DXVK`）、驱动策略（`Turnip` / `System`）与转译器档位（`Box64 COMPATIBILITY` / `FEXCore`）。
  - `locale`: `CjkProfileGenerator`、`FontConfigGenerator`、`WineRegistryPatcher` — 启动前生成受控 `fonts.conf` 并直接读写 Wine `user.reg` / `system.reg` 写入 `Replacements`（38+ 字体别名）、`Codepages` 同步锁、`FontLink\SystemLink` 与 `Fonts` 注册表项。
  - `doctor`: `CrashDoctorEngine` & `DiagnosticBundleBuilder` — 规则匹配 Wine/Box64/DirectShow 错误模式并输出中文诊断与一键修复动作，支持路径与用户名脱敏打包 ZIP（限额 32 MiB / 7 天）。
  - `saves`: `SaveLocator` & `SaveArchiveManager` — 扫描 5 类标准落点，读写含 `shioribox-save-v1` 清单的 `.vnsave.zip`，导入时防 Zip Slip 路径穿越并自动备份旧存档。
  - `manifest`: `RuntimeManifest` & `Sha256Verifier` — 定义在线下载与本地离线导入底座包的统一清单和强校验契约。
- **`:core-runtime`**（`io.github.caqingtgas.shioribox.runtime.*` + 保留精炼 MIT `com.winlator.cmod` 核心包，Android Library + NDK）：
  - NDK CMake 编译 `libvnlocale.so`（同时拦截 `setlocale` 与 Box64 动态解析使用的 `dlsym(..., "setlocale")`）与精炼 `libwinlator.so`（仅保留 X11/GPU/SysVSHM/ALSA/Vulkan 6 个核心 C 文件 + `adrenotools` + `patchelf`，彻底移除 `OpenXR-SDK` 与 `xr/`）。
  - `ShioriRuntimeManager` 管理 `files/imagefs`、共享基础前缀与单游戏轻隔离配置，支持在线下载与 SAF/本地离线包导入。
  - `ShioriLaunchOrchestrator` 串联 `:core-vn` 体检 → 生成 `fonts.conf` 与注册表补丁 → 组装 `LD_PRELOAD`（含 `libvnlocale.so`、`libandroid-sysvshm.so`）与 `WINEDLLOVERRIDES` → 拉起内置 XServer、音频桥与 Wine 进程 → 捕获诊断日志流并在异常退出时回报诊断结果。
  - `VnDirectTouchView` 封装 XServer 画面渲染与默认 Direct Touch、双指右键、双指滑动滚轮、空白区长按快进、精准指针切换与平板外接键鼠/触控笔原生事件透传。
- **`:app`**（`io.github.caqingtgas.shioribox.*`，Kotlin + Jetpack Compose + Material 3 + Room）：
  - 单 Activity 导航（`MainActivity` 承载书架 / 底座 / 设置，按 `WindowSizeClass` 自适应手机底部导航与平板 NavigationRail + 双栏详情抽屉）+ 独立全屏横屏游玩页 `VnGameActivity`（承载 `VnDirectTouchView`、半透明可停靠悬浮胶囊与 `CrashDoctorDialog`）。
  - Room 数据库持久化游戏条目、单游戏覆盖偏好（区域、DLL 开关、OP 安全模式、高级渲染配置）、游玩时长与近期启动记录。

### 2. 文件目录与轻隔离策略
- 共享底座：`files/imagefs/`（Bionic 用户态、字体、LAV Filters、Wine/Proton `.wcp`、Box64/FEX、Turnip/DXVK/cnc-ddraw）。
- 共享基础 Wine 前缀：`files/prefix/default/.wine/`，并在每次启动前由 `ShioriLaunchOrchestrator` 毫秒级注入当前游戏对应的 `fonts.conf`、注册表语言/字体映射与 `WINEDLLOVERRIDES`，同时按游戏 ID 映射独立配置与存档索引，既省手机存储又避免不同游戏间编码/补丁串味。

### 3. 构建防 OOM 与开源交付
- 本机与 CI 均限制 `--no-daemon --max-workers=2 -Dorg.gradle.jvmargs="-Xmx2048m -XX:MaxMetaspaceSize=768m"`；`minSdk = 26`、`compileSdk = 35`、`targetSdk = 28`、`abiFilters = ["arm64-v8a"]`。
- 仓库不提交巨型二进制包，提供 `scripts/fetch-runtime-pack.sh` 用于一键拉取校验上游公开组件生成离线底座包；CI 自动运行 `:core-vn:test`、`:core-runtime:testDebugUnitTest`、`:app:assembleDebug` / `assembleRelease`（含签名与包体合规检查）。

## Risks / Trade-offs

- **无物理骁龙机直连验真**：服务端可 100% 实测编译、NDK 链接、JVM/Robolectric 逻辑单测与 APK 包体校验，但真实图形输出、音频同步与 `libvnlocale.so` 在真机 Bionic 下的 `GetACP()` 行为仍需真机实装闭环验真；因此在 App 中内置自检探针入口与脱敏诊断包导出降低排障成本。
- **上游社区链接漂移风险**：社区 `.wcp` / `imagefs` 链接未来可能迁移；因此清单支持多镜像回退及本地离线包导入（`.shioripack` / SAF），不把用户锁死在单一在线源。
- **`targetSdk = 28` 侧载提示**：为绕过 Android 10+ `W^X` 执行限制采用 `targetSdk = 28`，部分国产 ROM 首次安装会出现“旧版应用”提示属正常预期；后续迭代可追加 `targetSdk 35+` + W^X 重定向变体。
