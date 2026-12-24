# 栞匣 · ShioriBox

<p align="center">
  <strong>面向主流骁龙 Android 手机与日用安卓平板的视觉小说 / Galgame 专用 Windows 兼容运行器</strong><br/>
  A dedicated, zero-hassle Android Windows compatibility runner built specifically for Visual Novels &amp; Galgames on Snapdragon phones and tablets.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-E5A96D.svg?style=flat-square" alt="License: MIT" /></a>
  <a href="https://github.com/caqingtgas/ShioriBox/releases/tag/v0.2.11"><img src="https://img.shields.io/badge/Release-v0.2.11-5B8DEF.svg?style=flat-square" alt="Release: v0.2.11" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(arm64--v8a)-3DDC84.svg?style=flat-square" alt="Android 8.0+ arm64-v8a" />
  <img src="https://img.shields.io/badge/Kotlin-2.1%20%2B%20Jetpack%20Compose-7F52FF.svg?style=flat-square" alt="Kotlin + Jetpack Compose" />
</p>

> **当前版本：`v0.2.11`（Unity/ARM64EC 默认虚拟桌面、异步 X11 输入防 ANR 与合规本地 DirectX 9.0c 导入版 · 待真机覆写验真）**  
> 本版基于 `v0.2.10` 手机真机实测成果（已验证 64 位 Unity 2021 + ARM64EC + FEXCore + DXVK 在虚拟桌面下正常出画游玩，以及退前截帧、多缓冲 `logcat`、`HotIo`、`ApplicationExitInfo` ANR 捕获与第三方 `Software\*` 节名探针全通）落地三项关键演进：1）**Unity / ARM64EC 默认开启虚拟桌面**：`AdrenoPresetRouter` 与旧库一次性无损迁移自动为 Unity 与 ARM64EC 作品默认开启虚拟桌面（尊重后续手动关闭，32 位 WoW64 保持默认关闭）；2）**全链路异步输入根治 ANR 与头尾双保堆栈**：`XServer` 全部键鼠输入离主线程经 256 容量有界单线程队列异步派发，原生 `xconnector_epoll.c` 启用 `SO_SNDTIMEO = 1000ms` + `MSG_NOSIGNAL` 写保护并异步断开僵死客户端；`AppCrashTracker` 升级头 44 KiB + 尾 20 KiB 双保 ANR 堆栈采集，同时在黑屏主动退出时静默留存 `d3dcompiler-shader-error` 诊断摘要；3）**D1 合规用户自备 DirectX 9.0c 本地导入与自动 `=n,b` 覆写**：代码仓与 APK 零内置微软专有二进制，支持「底座」页本地导入用户自备 `.dll`/`.zip`/`.cab`/官方 `directx_Jun2010_redist.exe`（`cabextract` 纯被动非执行解包 + 白名单与 PE32/PE64 校验分流至 `syswow64`/`system32`），启动自动追加原生 `=n,b` 覆写并支持一键无损清理还原。服务端全量单元测试 **224/224 通过**（`:core-vn` 70 + `:core-runtime` 110 + `:app` 44）、NDK 重编 `libwinlator.so` 后双包 9/9 ARM64 `.so` 满足 16 KiB 页对齐与 `GNU_RELRO` 隔离、DEX 零 API 34 `Path.of`；Release 运行入口硬关闭、无调试深链、无私域地址与令牌、原生 `.so` 路径脱敏（Release APK 571 条目核验通过）。详见 [路线图与里程碑](docs/路线图与里程碑.md)。

---

## 为什么做「栞匣 ShioriBox」？

现有 Android 端运行 PC 视觉小说的方案存在明显断层：
- **专用原生解释器**（如 Kirikiroid2）只覆盖少数特定老引擎，面对带外挂补丁 DLL、加密封包或数十种私有 PC AVG 引擎无能为力；
- **通用 PC 模拟器**（原版 Winlator 及各类 3D 魔改分支）围绕 3D 大作跑分设计，在视觉小说场景下普遍存在五大硬伤：**Android Bionic `setlocale("C.UTF-8")` 吞掉 `LC_ALL` 导致乱码**、**缺开源中日文字体与 Wine 注册表别名映射**、**硬编码禁用 Proton 视频解复用导致片头 OP 黑屏**、**不自动识别同目录外挂补丁 DLL**、以及**触控板操作反人类且闪退零诊断**。

**ShioriBox（栞匣）** 沿着成熟的 Android Bionic + Wine/Proton + Box64/FEX 通用兼容层主干，围绕视觉小说场景从底层到界面彻底重塑：

1. **四层根治 CJK 字体与多区域编码**
   - 自研原生 `LD_PRELOAD` 桥接库 **`libvnlocale.so`**，同步拦截直接调用的 `setlocale` 与 Box64 动态路径 `dlsym(..., "setlocale")`，修复 Android Bionic `"C.UTF-8"` 导致 Wine 静默退回西文 `CP1252` 的顽疾；
   - 内置/托管 SIL OFL 1.1 开源全字形 **`NotoSansCJK-Regular.ttc`**；
   - 启动前动态生成绑定当前应用真实目录的 `fonts.conf`（消除社区 `imagefs` 硬编码旧包名失效问题）；
   - 启动前毫秒级直写 `user.reg` / `system.reg`：自动注入 38+ 日/简/繁 Windows 字体别名（`HKCU\Software\Wine\Fonts\Replacements`）、同步 `Codepages` 锁防 Wine 覆写、登记 `FontLink\SystemLink` 与 `Fonts`，实现**单游戏简中（CP936）/ 日区（CP932）/ 繁中（CP950）零重建瞬间切换**。
2. **启动前智能目录体检与骁龙稳态路由**
   - 纯 Kotlin 零依赖二进制解析 PE32/PE64 位宽、`.NET CLR` 与 Import Directory Table，提前感知运行库与 DirectX 依赖；
   - 自动扫描同目录外挂补丁 DLL（如 `version.dll`、`winmm.dll`、`dinput8.dll`、`d3d9.dll` 等安全白名单），自动合成 `WINEDLLOVERRIDES`，同时严防误覆盖 `ntdll`/`kernel32` 等核心系统库；
   - 内置 **24+ 主流 AVG 引擎指纹**与**骁龙 Adreno 分代稳态路由**：32 位经典 2D 作品默认走稳态 `Wine/Proton x86_64 WoW64 + Box64` 与 `cnc-ddraw` / `WineD3D`；对 Adreno 710/720/732 等中端芯片自动选用原生系统 Vulkan 驱动，避免无设备表 Turnip 闪退。
3. **OP 片头视频解码与无损安全模式**
   - 恢复 Proton 原生音视频管线并支持一键部署开源 **LAV Filters**（独立运行时组件），提供不修改、不删除游戏原文件的单游戏“**片头视频安全模式**”。
4. **人话化闪退诊断器 & 手机 ↔ 平板跨设备存档管家**
   - 自动解析 Wine / DirectShow / Box64 日志，闪退后用非专业玩家也能看懂的中文指出病因并附带**一键修复重试**按钮，支持导出路径脱敏的诊断 ZIP；
   - 自动扫描游戏目录与 Windows 标准用户目录 5 类存档落点，一键打包标准 `.vnsave.zip`（含 SHA-256 清单、防 Zip Slip 路径穿越与导入前自动回滚备份），手机与安卓平板间无缝同步进度。
5. **典雅藏书阁双端界面与视觉小说原生触控**
   - 基于 Kotlin + Jetpack Compose + Material 3 `WindowSizeClass`，手机端流畅书架 + 底部抽屉，正常日用安卓平板自动切换 `NavigationRail` + 多列藏书网格 + 右侧常驻详情配置面板；
   - 默认 **Direct Touch（指哪点哪）**、双指轻点右键菜单、双指上下滑动滚轮翻回想、空白区长按 `Ctrl` 快进、边缘可折叠低干扰悬浮胶囊，并原生透传平板外接蓝牙键盘、鼠标与触控笔。

---

## 系统架构

```mermaid
flowchart TB
    subgraph App[":app · Kotlin + Jetpack Compose + Material 3 + Room"]
        Bookshelf["双端藏书阁书架（手机 / 安卓平板自适应）"]
        Detail["零术语单游戏配置 & 跨设备存档管家"]
        GameUI["全屏沉浸游玩页 · 低干扰悬浮胶囊 · 闪退诊断卡"]
    end

    subgraph CoreVN[":core-vn · 纯 JVM 智能核心（100% 服务端 JUnit 单测）"]
        PE["PE32/PE64 与导入表静态解析"]
        DLL["外挂 Hook DLL 安全白名单覆盖"]
        Engine["24+ AVG 引擎指纹 & 骁龙 Adreno 稳态路由"]
        CJK["CJK 注册表直写 & 动态 fonts.conf 生成"]
        Doctor["闪退日志规则诊断器 & 脱敏打包"]
        Save["5 落点存档定位 & .vnsave.zip 安全迁移"]
    end

    subgraph Runtime[":core-runtime · 精炼 MIT CMOD Bionic 内核 + NDK"]
        LocaleSo["libvnlocale.so（Bionic setlocale + Box64 dlsym 拦截）"]
        WinlatorSo["libwinlator.so + libadrenotools（X11/GPU/ALSA/SysVSHM）"]
        Launcher["ShioriLaunchOrchestrator & SHA-256 组件安装器"]
        Touch["VnDirectTouchView（直接触控 / 多指手势 / 键鼠触控笔）"]
    end

    App --> CoreVN
    App --> Runtime
    Runtime --> CoreVN
```

---

## 快速使用（玩家指南）

1. **安装本体 APK**：从 GitHub Releases 下载并安装精简本体 `ShioriBox` APK（`arm64-v8a`，约 15–30 MB）。
2. **安装一次「AVG 黄金底座」**：首次打开进入「底座」页，选择：
   - **一键在线拉取**公开开源底座组件（自动执行 SHA-256 完整性校验），或
   - **导入离线包**（`.shioripack` 或单个 `.wcp`/`.tar.zst`/`.ttc`/`.zip`）。
   - 后续升级本体 APK 无需重复下载大底座，游戏书架与存档完整保留。
3. **添加本地视觉小说目录**：将电脑上已解压的 PC 视觉小说文件夹放到手机或平板存储中，在「书架」点击「添加游戏目录」，自动识别引擎、区域与外挂补丁后即可一键开推。

> 侧载提示：为兼容 Android 10+ 的容器二进制执行权限，侧载版采用与主流 Winlator 一致的 `targetSdk = 28`；部分系统首次安装若提示“旧版应用”，点击继续安装即可。

---

## 开发者构建指南

### 环境依赖
- JDK 17
- Android SDK `platforms;android-35`、`build-tools;35.0.0`、`cmake;3.22.1`、`ndk;27.2.12479018`

### 常用命令
```bash
# 运行纯 JVM 核心全量单元测试
./gradlew :core-vn:test --no-daemon --max-workers=2

# 运行运行时层单元测试
./gradlew :core-runtime:testDebugUnitTest --no-daemon --max-workers=2

# 构建 Debug 与 Release APK（含 arm64-v8a libwinlator.so & libvnlocale.so）
./gradlew :app:assembleDebug :app:assembleRelease --no-daemon --max-workers=2

# （可选）一键拉取并生成 SHA-256 校验的离线黄金底座包（.shioripack）
./scripts/fetch-runtime-pack.sh
```

---

## 文档导航

- [意图与产品蓝图](docs/意图与产品蓝图.md)
- [路线图与里程碑](docs/路线图与里程碑.md)
- [ADR-001 架构决策记录](docs/ADR-001-架构决策记录.md)
- [模块接口契约](docs/MODULE-CONTRACTS.md)
- [生态源码深研与架构选型报告](docs/生态源码深研与架构选型报告.md)
- [第三方开源归属与许可声明](THIRD_PARTY_NOTICES.md)
- [贡献指南](CONTRIBUTING.md)

---

## 合规与开源协议

- 本项目定位为**纯粹、通用、离线的本地 Windows 兼容运行器**（同 Wine / Proton / Winlator / ScummVM），**不包含也不提供任何受版权保护的游戏资源、下载源、DRM 绕过逻辑或微软专有二进制文件**。
- 自有代码与精炼内核遵循 [MIT License](LICENSE)；运行时涉及的第三方开源组件详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
