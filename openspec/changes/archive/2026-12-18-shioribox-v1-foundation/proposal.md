# Proposal

## Why

面向主流骁龙（Snapdragon / Adreno）Android 手机与正常日用安卓平板，当前缺少一款真正开箱即用的本地 PC 视觉小说（Visual Novel / Galgame）万用模拟器：专用引擎解释器（如 Kirikiroid2）覆盖面极窄，而现有通用 Windows 模拟器（原版 Winlator、鲁大师版等）以 3D 跑分为导向，存在 Bionic `setlocale("C.UTF-8")` 吞掉 `LC_ALL`、缺开源 CJK 字体与 Wine 注册表别名映射、硬编码禁用 Proton 视频解码且缺 DirectShow 滤镜、不自动覆盖同目录外挂补丁 DLL、触控体验差且闪退零诊断五大根因性痛点。

本变更构建 **ShioriBox（栞匣）** v1 完整开源基线（`io.github.caqingtgas.shioribox`，GitHub 仓库 `caqingtgas/ShioriBox`），将经过一手源码与二进制验真的根治方案落为可独立构建、服务端全量单测、可输出真机侧载 APK 与离线底座包的现代多模块 Android 工程。

## What Changes

- 建立清晰的三模块 Gradle 工程结构：纯 JVM 智能核心 `:core-vn`、精炼 MIT CMOD Bionic 容器内核与原生 NDK 层 `:core-runtime`、现代 Kotlin + Jetpack Compose 双端自适应应用层 `:app`。
- 在 `:core-vn` 实现静态 PE32/PE64 与导入表扫描、安全白名单外挂 Hook DLL 自动 `WINEDLLOVERRIDES` 拼装、22+ AVG 引擎指纹与骁龙 Adreno 分代稳态路由、CJK 注册表与 `fontconfig` 补丁生成、人话化闪退诊断规则引擎、手机↔平板跨设备 `.vnsave.zip` 存档管家与组件清单校验。
- 在 `:core-runtime` 移植裁剪 MIT 版 `Winlator-CMOD` 运行时（彻底剔除 OpenXR/VR、商城与旧 Fragment UI 冗余），新增自研 NDK 原生拦截库 `libvnlocale.so`（同步拦截 `setlocale` 与 Box64 的 `dlsym("setlocale")`），补齐在线/本地离线 Runtime Pack（SHA-256 校验）安装器、LAV Filters + OP 安全模式与直接触控手势控制器。
- 在 `:app` 构建“典雅暗色藏书阁（支持浅色模式）”双端自适应界面、Room 游戏库持久化、单游戏零术语配置抽屉、底座安装中心、沉浸式全屏游玩页（极简悬浮胶囊 + 外接键鼠/触控笔透传）与闪退诊断弹窗，并配齐 GitHub Actions CI、MIT 协议与 `THIRD_PARTY_NOTICES.md`。
- 严格守住合规与版权底线：仓库与 APK 绝不包含微软专有字体/DLL、游戏资产或 DRM 绕过逻辑。

## Capabilities

### New Capabilities
- `vn-analysis`: 本地游戏目录静态扫描、PE32/PE64 及导入表解析、外挂代理 DLL 安全自动覆盖，以及 22+ AVG 引擎指纹与主流骁龙 Adreno 稳态预设路由。
- `cjk-runtime-env`: 基于 `libvnlocale.so` + 开源 Noto Sans CJK + 动态 `fonts.conf` + 启动前直写 Wine 注册表的四层 CJK 字体与多区域（简中/日区/繁中/西文）毫秒切换能力。
- `container-runtime`: 精炼 MIT CMOD Bionic 容器引擎、双 Wine（x86_64 WoW64+Box64 默认 / ARM64EC+FEX 可选）启动管线、SHA-256 校验的在线/离线底座包安装、LAV Filters 与无损 OP 安全模式。
- `crash-doctor`: 低开销启动日志采集、面向普通玩家的中文病因诊断规则引擎与一键修复重试动作，以及脱敏诊断 ZIP 导出。
- `cross-device-saves`: 自动定位 5 类经典 AVG 存档落点、生成带清单的 `.vnsave.zip` 快照并支持手机与安卓平板间防穿越安全导入与自动前备。
- `dual-device-ui`: 手机与正常日用安卓平板双端自适应藏书阁 Compose 界面、默认 Direct Touch 直接触控、视觉小说多指手势、侧边极简悬浮胶囊与平板键鼠/触控笔兼容。

### Modified Capabilities
<!-- 无既有主规范变更 -->

## Impact

- 新增 Gradle 多模块工程配置（`settings.gradle.kts`、`build.gradle.kts`、`gradle/libs.versions.toml`）、`:core-vn`、`:core-runtime`（含 `CMakeLists.txt` 与 NDK C/C++ 代码）及 `:app` 全套代码、单元测试与 `.github/workflows/android-ci.yml`。
- 新增根目录开源治理文档（`LICENSE`、`THIRD_PARTY_NOTICES.md`、`README.md` 更新）。
- 构建工具链（JDK 17 / Android SDK 35 / NDK 27.2 / CMake 3.22.1）在本地与 GitHub Actions CI 完整可复现，产出经 16 KiB ELF 对齐校验的 APK 并支持 GitHub Release 发布。
