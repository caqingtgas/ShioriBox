# Spec Delta: vn-analysis

## Purpose
定义 ShioriBox 本地视觉小说目录静态体检能力，包括 PE32/PE64 与导入表解析、外挂代理 DLL 安全白名单自动覆盖，以及 22+ 主流 AVG 引擎指纹识别与骁龙 Adreno 分代稳态预设路由。

## ADDED Requirements

### Requirement: PE32/PE64 二进制与导入表静态解析
系统 MUST 在纯 JVM 环境下无外部二进制依赖地解析 Windows PE 可执行文件（`.exe`），准确识别架构位宽（32 位 `I386` / 64 位 `AMD64`）、是否含 `.NET CLR` 头以及导入目录表（Import Directory Table）中的关键运行时 DLL（如 `msvcp*`、`vcruntime*`、`d3dx9_*`、`ddraw`、`d3d9`、`d3d11`、`UnityPlayer`）。

#### Scenario: 解析 32 位传统视觉小说可执行文件
- **WHEN** 扫描器读取合法的 PE32（`0x014c`）`.exe` 并包含指向 `d3d9.dll` 与 `msvcp140.dll` 的导入表
- **THEN** 返回架构 `X86_32`，导入列表中包含 `d3d9.dll` 与 `msvcp140.dll`，并标记需要 VC++ 14.x 运行库提示

#### Scenario: 面对损坏或非 PE 文件不崩溃
- **WHEN** 扫描器读取截断文件、空文件或非 `MZ`/`PE\0\0` 文件
- **THEN** 返回结构化的未知/无效解析结果且不抛出未捕获异常

### Requirement: 外挂补丁 DLL 安全白名单自动识别与 `WINEDLLOVERRIDES` 合成
系统 MUST 扫描主 `.exe` 同目录中的 `.dll` 文件，自动识别命中安全代理白名单的外挂/汉化补丁 DLL（如 `version`、`winmm`、`dinput8`、`d3d9`、`ddraw`、`dsound`、`usp10`、`dbghelp`、`opengl32`、`msimg32`、`winhttp`），默认生成 `<name>=n,b` 覆盖规则；并 MUST 拒绝自动将核心系统 DLL（`ntdll`、`kernel32`、`kernelbase`、`user32`、`gdi32`、`advapi32`、`msvcrt`、`ucrtbase`）设为自动 native 覆盖。

#### Scenario: 检测到汉化外挂 `version.dll` 与 `winmm.dll`
- **WHEN** 游戏根目录同时存在 `game.exe`、`version.dll`、`winmm.dll` 与危险同名 `kernel32.dll`
- **THEN** 自动覆盖列表包含 `version=n,b` 与 `winmm=n,b`，明确排除 `kernel32` 并将其记录为受拦截风险项

#### Scenario: 用户单游戏关闭某个外挂 DLL 覆盖
- **WHEN** 用户在单游戏设置中取消勾选 `d3d9.dll` 覆盖
- **THEN** 最终生成的 `WINEDLLOVERRIDES` 字符串不包含 `d3d9=n,b`，但保留其余已启用覆盖与基础视频/音频覆写规则

### Requirement: AVG 引擎指纹识别与骁龙 Adreno 稳态预设路由
系统 MUST 支持通过目录文件后缀、特征文件名与 PE 导入特征识别不少于 22 种主流视觉小说引擎，并结合设备 Adreno GPU 型号自动给出稳态优先的默认运行预设（渲染后端、驱动策略、转译器及预设档位）。

#### Scenario: 识别 KiriKiri2 / Artemis / BGI / SiglusEngine 等 32 位 2D 引擎
- **WHEN** 游戏目录包含 `.xp3`（KiriKiri）或 `.pfs`（Artemis）或 `Scene.pck`（SiglusEngine）且主程序为 32 位
- **THEN** 引擎指纹准确命中对应引擎，默认路由至 `Proton/Wine x86_64 WoW64 + Box64(COMPATIBILITY)` 与稳态 `WineD3D`（老旧 DirectDraw 引擎路由至 `cnc-ddraw`）

#### Scenario: 中端骁龙 Adreno 710/720/732 运行 64 位 Unity 视觉小说
- **WHEN** 检测到 64 位 Unity 游戏（含 `UnityPlayer.dll`）且设备 GPU 字符串为 `Adreno (TM) 710` 或 `720` 或 `732`
- **THEN** 路由至 `DXVK` 并自动选择设备原生 `System` Vulkan 驱动而非无设备表支持的 Turnip；Adreno 6xx 路由至 `DXVK 1.11.1-sarek` + 稳定 Turnip
