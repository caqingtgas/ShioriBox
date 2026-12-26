# Spec Delta: vn-analysis

## ADDED Requirements

### Requirement: Room v4 显式配置来源追踪防静默覆写
系统 MUST 通过 Room `v3 → v4` 无损迁移（仅 `ALTER TABLE games ADD COLUMN`，保留全部既有记录与游玩统计）新增 `rendererSource`、`wineRuntimeSource`、`virtualDesktopSource`、`launchTrack`、`launchTrackSource` 与 `customCoverPath` 字段，彻底淘汰旧版 5 套脆性 `SharedPreferences` 迁移集：用户显式修改任一配置时 DAO 同步置来源为 `ConfigValueSource.MANUAL`，自动刷新与升级回填在 SQL 层严格限定 `source = 'AUTO'`，永不静默覆写手调参数。

#### Scenario: 版本升级或重新扫描目录不覆盖用户手改参数
- **WHEN** 用户手动将某作品渲染后端切换为 `WINED3D`（`rendererSource = MANUAL`），随后应用升级或用户点击重新扫描目录
- **THEN** 自动刷新跳过该字段并保留用户的 `WINED3D` 选择，同时正常刷新图标、引擎元数据等非手改字段

## MODIFIED Requirements

### Requirement: PE32/PE64 二进制与导入表静态解析
系统 MUST 在纯 JVM 零依赖环境下解析 Windows PE 可执行文件（`.exe`），识别架构位宽（32/64 位）、`.NET CLR`、EVB 加壳、标准导入目录表以及 **PE Data Directory 13 延迟导入表（`delayImportedDlls`，兼容 RVA/VA 属性）** 中的关键运行库与音视频 DLL（如 `msvcp*`/`d3dx9_*`/`d3d9`/`d3d11`/`UnityPlayer`/`mfplat`/`xaudio2*`）；COFF 与 OptionalHeader 自洽但导入表受加壳影响时保留已验证架构与入口点并严守 `isValidPe = false`。

#### Scenario: 解析 32 位传统视觉小说可执行文件
- **WHEN** 扫描器读取合法的 PE32（`0x014c`）`.exe`，包含标准导入 `d3d9.dll`、`msvcp140.dll` 与 Directory 13 延迟导入 `mfplat.dll`
- **THEN** 返回架构 `X86_32`，`importedDlls` 包含 `d3d9.dll` 与 `msvcp140.dll`，`delayImportedDlls` 包含 `mfplat.dll`，并标记需要 VC++ 14.x 运行库提示

#### Scenario: 面对损坏或非 PE 文件不崩溃
- **WHEN** 扫描器读取截断文件、空文件或非 `MZ`/`PE\0\0` 文件
- **THEN** 返回结构化的未知/无效解析结果且不抛出未捕获异常

### Requirement: 外挂补丁 DLL 安全白名单自动识别与 `WINEDLLOVERRIDES` 合成
系统 MUST 扫描主 `.exe` 同目录 `.dll`，对安全代理白名单外挂/汉化 DLL 附带 PE 位数一致性校验标记（防错配位数误启），默认生成 `<name>=n,b`；`extraOverrides` 支持单个前导 `*`（如 `*dxgi=n`）与受管辅助程序单独 `d` 禁用模式（如 `winedbg.exe=d`）；并 MUST 拒绝自动将核心系统 DLL（`ntdll`/`kernel32`/`kernelbase`/`user32`/`gdi32`/`advapi32`/`msvcrt`/`ucrtbase` 及其 `*` 前缀形式）设为 native 覆盖。

#### Scenario: 检测到汉化外挂 `version.dll` 与 `winmm.dll`
- **WHEN** 游戏根目录同时存在 `game.exe`、`version.dll`、`winmm.dll` 与危险同名 `kernel32.dll`
- **THEN** 自动覆盖列表包含位宽匹配的 `version=n,b` 与 `winmm=n,b`，明确排除 `kernel32` 并将其记录为受拦截风险项

#### Scenario: 用户单游戏关闭某个外挂 DLL 覆盖
- **WHEN** 用户在单游戏设置中取消勾选 `d3d9.dll` 覆盖
- **THEN** 最终生成的 `WINEDLLOVERRIDES` 字符串不包含 `d3d9=n,b`，但保留其余已启用覆盖与基础视频/音频覆写规则

#### Scenario: 合成带通配符前导的 DXVK 强覆盖且仍拦截核心系统库
- **WHEN** `extraOverrides` 传入 `*dxgi=n`、`*d3d11=n`、`winedbg.exe=d` 与 `*kernel32=n`
- **THEN** 结果包含 `*dxgi=n`、`*d3d11=n` 与 `winedbg.exe=d`，同时严格拦截 `*kernel32`

### Requirement: AVG 引擎指纹识别、目录语义补全与骁龙 Adreno 稳态预设路由
系统 MUST 识别 30 种内置 AVG 引擎指纹（弱信号 `.int`/`.pack`/`archive.dat` 降权），支持二层常见子目录确定性扫描、泛用子目录标题补全与纯网页目录虚拟入口合成（自动路由 `NATIVE_WEBVIEW`）；Windows 轨下：双独立证据跨进程启动器路由 `ARM64EC_FEX`，非 Chromium 32 位纯 D3D9 与封包 `ai6win` 全 Adreno 默认 `DXVK_SAREK`，64 位 Unity/D3D11 按代次路由 `DXVK_SAREK`/`DXVK_MODERN` 并支持 Adreno 6xx/7xx `TURNIP` 智能加速（不兼容或未装自动回退 `SYSTEM`），纯 DDraw 与 `systemnnn` 走 `CNC_DDRAW`，注册表工具固定 `WINED3D`。

#### Scenario: 识别 32 位经典 2D 与封包 AI6WIN 并在 Adreno 平台按图形 API 路由
- **WHEN** 目录包含纯 DirectDraw / `systemnnn` 2D 作品，或包含 32 位 D3D9/封包 `ai6win.exe`/`ai6win_cn.exe` 且设备为 Adreno 7xx/8xx
- **THEN** 纯 DirectDraw 与 `systemnnn` 路由至 `CNC_DDRAW`，32 位 D3D9 与封包 `ai6win` 路由至 `DXVK_SAREK`，注册表辅助工具始终固定 `WINED3D`

#### Scenario: 识别 TyranoScript Electron 目录与泛用子目录标题
- **WHEN** 目录包含明文 `resources/app/tyrano/tyrano.js`、非加密 `resources/app.asar`，或作品位于 `作品名/本篇` 子目录
- **THEN** 网页内核目录识别为可进入 `LaunchTrack.NATIVE_WEBVIEW`（含 `.node` 原生模块时自动回落 `WINDOWS_WINE`），泛用子目录标题自动补全为 `作品名 · 本篇`

#### Scenario: 中端骁龙 Adreno 710/720/732 运行 64 位 Unity 视觉小说
- **WHEN** 检测到 64 位 Unity 游戏（含 `UnityPlayer.dll`）且设备 GPU 字符串为 `Adreno (TM) 710`、`720` 或 `732`（对比 Adreno 735）
- **THEN** 默认启用 `virtualDesktop = true` 与 `ARM64EC_FEX`；Adreno 710/720/732 自动回退原生 `SYSTEM` Vulkan 驱动，Adreno 735 支持 `TURNIP` 智能路由（未装时安全回退 `SYSTEM`）
