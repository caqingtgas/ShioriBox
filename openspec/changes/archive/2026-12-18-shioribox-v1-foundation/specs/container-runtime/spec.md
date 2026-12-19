# Spec Delta: container-runtime

## Purpose
定义 ShioriBox 精炼 MIT CMOD Bionic 容器运行时、双 Wine 路由、SHA-256 校验的在线/离线组件安装器，以及开源 LAV Filters 视频解码与无损 OP 安全模式。

## ADDED Requirements

### Requirement: 精炼 Bionic 运行时内核与原生库编译
系统 MUST 基于 MIT `Winlator-CMOD` 裁剪出独立 `:core-runtime` 模块，彻底移除 OpenXR/VR、旧商城与旧 Fragment UI 代码，通过 NDK CMake 独立编译 `arm64-v8a` 架构的 `libwinlator.so`（含 `adrenotools`）与 `libvnlocale.so`。

#### Scenario: 在限制内存环境下完成 `:core-runtime` NDK 与 AAR 构建
- **WHEN** 在 Android NDK 27 + CMake 3.22.1 环境下执行 Gradle 汇编
- **THEN** 成功产出包含 `lib/arm64-v8a/libwinlator.so` 与 `lib/arm64-v8a/libvnlocale.so` 的构建产物，且不包含任何 VR/OpenXR 原生依赖

### Requirement: SHA-256 强校验的在线下载与离线底座包导入
系统 MUST 支持将 AVG 黄金运行时底座（`imagefs`、Proton/Wine `.wcp`、Box64/FEX `.wcp`、Noto Sans CJK 开源字体、LAV Filters、cnc-ddraw/DXVK/Turnip）以**一键在线拉取**或**本地离线包（`.shioripack` / 单组件 `.wcp`/`.tar.zst`/`.ttc`/`.zip`）导入**两种方式安装，所有受管组件 MUST 经过 SHA-256 校验（本地自定义覆盖包须给出明确来源标识），解压过程 MUST 防路径穿越。

#### Scenario: 校验失败拒绝污染容器
- **WHEN** 在线或离线组件文件校验和与清单声明不符
- **THEN** 安装器中止解压、清理临时 `.part` 文件并向 UI 返回可读的校验失败原因，已有可用底座保持不受破坏

### Requirement: 音视频解码恢复与无损 OP 视频安全模式
系统 MUST NOT 硬编码禁用 `PROTON_VIDEO_CONVERT`、`PROTON_AUDIO_CONVERT` 或 `PROTON_DEMUX`；支持自动部署开源 LAV Filters（GPL-2.0 独立组件包）并在单游戏启用“OP 视频安全模式”时通过环境变量与 Wine DLL 覆盖切换至软解/安全跳过模式，且 MUST NOT 修改或删除游戏目录内任何原始视频文件。

#### Scenario: 开启单游戏 OP 视频安全模式
- **WHEN** 用户对某款片头黑屏的游戏开启“视频安全模式”并重新启动
- **THEN** 启动器在环境变量中启用软解/DirectShow 兜底覆盖，游戏目录内原始 `.wmv`/`.mpg`/`.mp4` 文件保持字节级原样不动
