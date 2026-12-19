# Tasks

## 1. 工程骨架、版本目录与合规治理
- [x] 1.1 创建三模块 Gradle 工程（`settings.gradle.kts`、`gradle/libs.versions.toml`、`gradle.properties`、根 `build.gradle.kts`、Gradle Wrapper）并配置限内存参数防低内存构建机 OOM
- [x] 1.2 编写根目录开源协议文件（`LICENSE` MIT、`THIRD_PARTY_NOTICES.md`、`app/src/main/assets/THIRD_PARTY_NOTICES.txt`、`CONTRIBUTING.md`）、GitHub Actions CI 工作流（`.github/workflows/android-ci.yml`）与运行时离线底座打包脚本（`scripts/fetch-runtime-pack.sh`）

## 2. 纯 JVM 智能核心（`:core-vn` · 全量 JUnit 5 单测通过）
- [x] 2.1 实现 `pe.PeInspector`（PE32/PE64 位宽、.NET CLR、Import Directory Table 零依赖解析）与完整单测
- [x] 2.2 实现 `dll.HookDllScanner`（安全白名单代理 DLL 扫描、核心系统黑名单防护与 `WINEDLLOVERRIDES` 合成）与单测
- [x] 2.3 实现 `engine.EngineFingerprinter`（29 项 AVG 引擎特征规则库）与 `engine.AdrenoPresetRouter`（Adreno 6xx/710-732/7xx/8xx 稳态路由）与单测
- [x] 2.4 实现 `locale.CjkProfileGenerator`、`locale.FontConfigGenerator` 与 `locale.WineRegistryPatcher`（48 项字体别名 `Replacements`、`Codepages` 同步锁、`FontLink\SystemLink` 与动态 `fonts.conf`）与单测
- [x] 2.5 实现 `doctor.CrashDoctorEngine`、`doctor.DiagnosticBundleBuilder`（人话诊断规则 + 路径脱敏 + 32 MiB/7天轮转）与单测
- [x] 2.6 实现 `saves.SaveLocator`、`saves.SaveArchiveManager`（5 类落点扫描、`.vnsave.zip` 清单打包、防 Zip Slip 与前备恢复）及 `manifest.RuntimeCatalog` 固定 SHA-256 校验与单测

## 3. 精炼 Bionic 运行时与原生 NDK 层（`:core-runtime`）
- [x] 3.1 移植并裁剪 MIT `Winlator-CMOD`（commit `26f65e9`）核心容器、内置 XServer、引用计数 SysVSHM、线程安全 epoll 通道、ALSA 音频桥接与 `libadrenotools`（commit `228c361`，BSD-2-Clause），彻底剔除 OpenXR/VR、商城与旧 Fragment UI
- [x] 3.2 编写自研 NDK 原生库 `libvnlocale.so`（同步拦截 `setlocale` 与 Box64 动态路径 `dlsym(..., "setlocale")`）与基于 Meta Zstandard v1.5.7（BSD-3-Clause）的 `libvnzstd.so`，通过 NDK 27.2 编译全部 9 份 arm64 `.so` 满足 16 KiB `LOAD` + `GNU_RELRO` 对齐
- [x] 3.3 实现 `ArchiveExtractor`（多跳符号链接边界、硬链接祖先校验、`NOFOLLOW_LINKS` 写入与不跟随链接递归清理）、`ShioriRuntimeManager`（互斥串行、固定 SHA-256 校验、staging 原子切换、离线 `.shioripack` / 单组件导入）与 `ShioriLaunchOrchestrator`（单会话互斥锁、逆序启动回滚、消费者退出确认与嵌套 EXE 工作目录）
- [x] 3.4 实现 `VnDirectTouchView`（默认 Direct Touch、黑边防误触、精准双指右键、双指滚轮、长按 Ctrl 快进及失焦自动释放、精准触控板切换与平板外接键鼠/触控笔原生按键透传）

## 4. 现代双端藏书阁应用层（`:app` · Kotlin + Jetpack Compose + Material 3）
- [x] 4.1 搭建 Room 数据库（游戏库、字段级原子更新 DAO、重扫保护用户配置）与仓库层
- [x] 4.2 实现「典雅暗色藏书阁（支持素笺浅色与跟随系统）」主题与双端自适应 `MainActivity`（手机底栏 / 平板 NavigationRail + 详情抽屉，严格本地卷 SAF 校验，零废话文案）
- [x] 4.3 实现游戏书架导入扫描、单游戏零术语配置抽屉、底座安装中心（支持修复/重装与未安装项显式提示）、存档管家弹窗与设置/内置完整开源许可页
- [x] 4.4 实现全屏横屏游玩页 `VnGameActivity`（后台 IO 启动/关停、防销毁泄漏会话句柄、侧边可停靠极简悬浮胶囊与自动触发 `CrashDoctorDialog` 诊断修复）

## 5. 服务端验真、跨模型只读复核与开源交付
- [x] 5.1 完成全量 `:core-vn:test`（19/19）、`:core-runtime:testDebugUnitTest`（9/9）、`:app:assembleDebug` 与 `:app:assembleRelease` 构建，以及全部 9 份 arm64 `.so` 的 16 KiB `LOAD` + `GNU_RELRO` 校验和内置完整许可校验
- [x] 5.2 完成两轮跨模型只读源码复核（Codex `mode: "read-only"`），逐项关闭全部阻断安全边界、并发/生命周期、16 KiB RELRO、CI 与上游许可缺陷
- [x] 5.3 清整工作区临时文件，推送开源仓库 `https://github.com/caqingtgas/ShioriBox` 并发布 `v0.1.0` GitHub Release（注：`.github/workflows/android-ci.yml` 已配置并经本地 Ubuntu 24.04 等效验真，云端 Actions Runner 因账号计费状态锁定未调度，解除后可直接重跑）

## 6. 真机验收清单（已在骁龙 8s Gen 3 / Adreno 735 / Android 16 真机完成 v0.1.0 → v0.1.5 闭环验真）
- [x] 6.1 从 `/srv/inbox/` 与 GitHub Release 侧载安装 `ShioriBox` APK 至 vivo V2352A（Snapdragon 8s Gen 3 / Adreno 735 / Android 16），完成一键在线拉取与黄金容器底座初始化
- [x] 6.2 实测 5 款本地视觉小说（`wuxianlianjian` 原版 `Mugen.exe` 与 88.7 MB EVB 汉化版 `Mugen_CHS_release1.1.exe`、`jieticharuxinshu` `onsPC.exe`、`AS.exe`、`chugui` Tyrano/Electron、`KituKituHole` Unity x64）：`Mugen.exe`、`Mugen_CHS_release1.1.exe`、`onsPC.exe` 均已真机出画、出声、简中/日区正常显示并持续游玩（`chugui` 已过 `MIT-SHM` 建窗绘帧，`AS.exe` 正常退出码 `0`）
- [x] 6.3 通过 App 内按会话 X-Ray 诊断包回传完成 `v0.1.1 → v0.1.5` 五轮真机迭代修复，并定位下一轮基线后大推进焦点（Direct Touch 点击按压时长/灵敏度、Unity DXVK `dxgi.dll` 回退、Electron 离屏合成、汉化 EXE 文件名自动优先 `ZH_CN` 与窗口画幅自适应）
