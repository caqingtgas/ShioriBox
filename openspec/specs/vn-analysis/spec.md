# vn-analysis Specification

## Purpose
定义 ShioriBox 本地视觉小说目录静态体检能力，包括 PE32/PE64 与导入表解析、PE 图标资源提取、外挂代理 DLL 安全白名单自动覆盖、基于文件名的汉化区域识别，以及 24+ 主流 AVG 引擎指纹识别与骁龙 Adreno 分代稳态预设路由。

## Requirements

### Requirement: PE32/PE64 二进制与导入表静态解析
系统 MUST 在纯 JVM 环境下无外部二进制依赖地解析 Windows PE 可执行文件（`.exe`），准确识别架构位宽（32 位 `I386` / 64 位 `AMD64`）、是否含 `.NET CLR` 头、是否经 EVB（Enigma Virtual Box）虚拟化加壳，以及导入目录表（Import Directory Table）中的关键运行时 DLL（如 `msvcp*`、`vcruntime*`、`d3dx9_*`、`ddraw`、`d3d9`、`d3d11`、`UnityPlayer`）；当 COFF 与 OptionalHeader 魔数自洽但导入表受加壳或截断影响时，MUST 保留已验证架构同时严守 `isValidPe = false`。

#### Scenario: 解析 32 位传统视觉小说可执行文件
- **WHEN** 扫描器读取合法的 PE32（`0x014c`）`.exe` 并包含指向 `d3d9.dll` 与 `msvcp140.dll` 的导入表
- **THEN** 返回架构 `X86_32`，导入列表中包含 `d3d9.dll` 与 `msvcp140.dll`，并标记需要 VC++ 14.x 运行库提示

#### Scenario: 面对损坏或非 PE 文件不崩溃
- **WHEN** 扫描器读取截断文件、空文件或非 `MZ`/`PE\0\0` 文件
- **THEN** 返回结构化的未知/无效解析结果且不抛出未捕获异常

### Requirement: 纯 JVM PE 可执行文件图标提取
系统 MUST 提供纯 JVM 无外部依赖的 `PeIconExtractor`，解析 Windows PE32/PE32+ 资源目录中的 `RT_GROUP_ICON` 与 `RT_ICON`，选择最高分辨率与色深的图标并输出可供 Android `BitmapFactory` 直接解码的标准 PNG 字节数组（原始 PNG 图标直通返回，BMP/DIB 图标解码为 32-bit RGBA PNG，并提供失败原因诊断辅助）；面对 EVB 虚拟化加壳、无图标或损坏 PE 文件 MUST 安全返回 `null` 而不抛出异常。

#### Scenario: 提取 32 位透明 DIB 图标为 PNG
- **WHEN** `PeIconExtractor.extractBestIconPng` 解析包含 32×32 32bpp DIB `RT_ICON` 的合法 PE32 文件
- **THEN** 返回以标准 PNG 文件头（`89 50 4E 47 0D 0A 1A 0A`）开头的非空字节数组，宽高与原图标一致

#### Scenario: 处理损坏或无资源目录的 PE
- **WHEN** 输入文件缺少 `.rsrc` 或数据截断
- **THEN** 安全返回 `null` 且不抛出未捕获异常

### Requirement: 外挂补丁 DLL 安全白名单自动识别与 `WINEDLLOVERRIDES` 合成
系统 MUST 扫描主 `.exe` 同目录中的 `.dll` 文件，自动识别命中安全代理白名单的外挂/汉化补丁 DLL（如 `version`、`winmm`、`dinput8`、`d3d9`、`ddraw`、`dsound`、`usp10`、`dbghelp`、`opengl32`、`msimg32`、`winhttp`），默认生成 `<name>=n,b` 覆盖规则；`extraOverrides` 允许使用单个前导 `*`（如 `*dxgi=n`）以强制覆盖全路径加载；并 MUST 拒绝自动将核心系统 DLL（`ntdll`、`kernel32`、`kernelbase`、`user32`、`gdi32`、`advapi32`、`msvcrt`、`ucrtbase`，含带 `*` 前缀形式）设为 native 覆盖。

#### Scenario: 检测到汉化外挂 `version.dll` 与 `winmm.dll`
- **WHEN** 游戏根目录同时存在 `game.exe`、`version.dll`、`winmm.dll` 与危险同名 `kernel32.dll`
- **THEN** 自动覆盖列表包含 `version=n,b` 与 `winmm=n,b`，明确排除 `kernel32` 并将其记录为受拦截风险项

#### Scenario: 用户单游戏关闭某个外挂 DLL 覆盖
- **WHEN** 用户在单游戏设置中取消勾选 `d3d9.dll` 覆盖
- **THEN** 最终生成的 `WINEDLLOVERRIDES` 字符串不包含 `d3d9=n,b`，但保留其余已启用覆盖与基础视频/音频覆写规则

#### Scenario: 合成带通配符前导的 DXVK 强覆盖且仍拦截核心系统库
- **WHEN** `extraOverrides` 传入 `*dxgi=n`、`*d3d11=n` 与 `*kernel32=n`
- **THEN** 结果包含 `*dxgi=n` 与 `*d3d11=n`，同时严格拦截 `*kernel32`

### Requirement: 基于所选启动程序文件名的汉化与区域优先识别
系统 MUST 在 `GameDirectoryScanner.inspectGame` 体检游戏时，优先检查所选 `.exe` 文件名中的边界感知语言与汉化标记（如 `CHS`、`CHN`、`CN`、`SC`、`汉化`、`简中`、`中文` 优先推荐 `ZH_CN`；`CHT`、`TC`、`繁中` 优先推荐 `ZH_TW`；`JP`/`JPN`/`原版` 推荐 `JA_JP`），且 MUST NOT 对 `machine.exe`、`scene.exe`、`RawStory.exe` 等无关英文单词产生误判。

#### Scenario: 日文目录中选中汉化版启动程序
- **WHEN** 日文视觉小说目录中同时存在 `Game.exe` 与 `Game_CHS_release1.1.exe`（或 `SampleChn.exe`）
- **THEN** 体检汉化启动程序推荐区域为 `ZH_CN`，而体检原版 `Game.exe` 仍推荐 `JA_JP`

### Requirement: AVG 引擎指纹识别、目录语义补全与骁龙 Adreno 稳态预设路由
系统 MUST 支持识别不少于 24 种主流 AVG 引擎（含 `AI6WIN / elf` 与 `isChromiumBasedEngine` 覆盖的 Tyrano/Electron/NW.js/RPG Maker MV/MZ），按 Adreno 分代自动匹配默认预设：`unity` 与 `ARM64EC_FEX` 默认启用 `virtualDesktop = true`；Adreno 平台非 Chromium 32/64 位 D3D9/D3D11（含 `d3dx9_*`）与封包 `ai6win` 默认路由至 DXVK（6xx 走 `DXVK_SAREK`、7xx/8xx 走 `DXVK_MODERN`，非 Adreno 保持 `WINED3D`），纯 DirectDraw 保持 `CNC_DDRAW`，注册表辅助工具固定 `WINED3D`；自动补全泛用子目录标题并提供既有书架安全一次性回填。

#### Scenario: 识别 32 位经典 2D 与封包 AI6WIN 并在 Adreno 平台按图形 API 路由
- **WHEN** 目录包含纯 DirectDraw 2D 作品，或包含 32 位 D3D9/封包 `ai6win.exe`/`ai6win_cn.exe` 且设备为 Adreno 7xx/8xx
- **THEN** 纯 DirectDraw 路由至 `CNC_DDRAW`，32 位 D3D9 与封包 `ai6win` 路由至 `DXVK_MODERN`（Adreno 6xx 路由至 `DXVK_SAREK`），注册表辅助工具始终固定 `WINED3D`

#### Scenario: 识别 TyranoScript Electron 目录与泛用子目录标题
- **WHEN** 目录包含 `resources/app/tyrano/tyrano.js` 或 `chrome_elf.dll`，或作品位于 `作品名/本篇` 子目录
- **THEN** `isChromiumBasedEngine` 返回 `true`，泛用子目录标题自动补全为 `作品名 · 本篇`

#### Scenario: 中端骁龙 Adreno 710/720/732 运行 64 位 Unity 视觉小说
- **WHEN** 检测到 64 位 Unity 游戏（含 `UnityPlayer.dll`）且设备 GPU 字符串为 `Adreno (TM) 710` 或 `720` 或 `732`
- **THEN** 默认启用 `virtualDesktop = true`，路由至 `DXVK` 并自动选择设备原生 `System` Vulkan 驱动而非无设备表支持的 Turnip；Adreno 6xx 路由至 `DXVK 1.11.1-sarek` + 稳定 Turnip

### Requirement: 内置只读基线与已验签云端兼容规则双层合并
`:core-vn` 保持纯 JVM 零 Android 依赖；引擎指纹库、骁龙 Adreno 预设路由规则与 `CrashDoctorEngine` 诊断规则 MUST 支持以「内置只读基线 + 已验签纯声明式云端热更补丁」双层合并方式生效：热更条目可增量补充或覆盖同 ID 规则，但 MUST NOT 静默覆写用户已手动设定的单游戏配置；若热更补丁缺失、解析失败、验签未通过或触发熔断，MUST 透明回退至内置只读基线。

> 验真状态：纯 JVM 合并、验签、熔断单测与手机端 `#2026122502` / `#2026122601` 拉取生效均已通过；规则级 `minAppVersionCode`/`maxAppVersionCode` 与配置来源列（`AUTO/MANUAL`）归入 `v0.4.0` 升级。

#### Scenario: 纯声明式热更补丁增量扩展引擎指纹与诊断规则
- **WHEN** 单元测试或客户端注入一份经校验合法的声明式规则补丁（含新增 AVG 引擎指纹与一条诊断规则）
- **THEN** 目录体检与闪退诊断立即命中新增规则，原有内置规则不受破坏，且用户针对单游戏手动保存的渲染或区域覆写保持优先

#### Scenario: 热更补丁损坏或熔断回滚时静默恢复内置基线
- **WHEN** 传入截断 JSON 或处于熔断拉黑状态的规则补丁
- **THEN** 纯 JVM 合并器安全忽略该补丁并输出完整内置基线结果，不抛出未捕获异常
