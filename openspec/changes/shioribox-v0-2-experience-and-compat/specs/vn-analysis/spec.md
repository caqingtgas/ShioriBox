# Spec Delta: vn-analysis

## ADDED Requirements

### Requirement: 纯 JVM PE 可执行文件图标提取
系统 MUST 提供纯 JVM 无外部依赖的 `PeIconExtractor`，解析 Windows PE32/PE32+ 资源目录中的 `RT_GROUP_ICON` 与 `RT_ICON`，选择最高分辨率与色深的图标并输出可供 Android `BitmapFactory` 直接解码的标准 PNG 字节数组（原始 PNG 图标直通返回，BMP/DIB 图标解码为 32-bit RGBA PNG）；面对 EVB 虚拟化加壳、无图标或损坏 PE 文件 MUST 安全返回 `null` 而不抛出异常。

#### Scenario: 提取 32 位透明 DIB 图标为 PNG
- **WHEN** `PeIconExtractor.extractBestIconPng` 解析包含 32×32 32bpp DIB `RT_ICON` 的合法 PE32 文件
- **THEN** 返回以标准 PNG 文件头（`89 50 4E 47 0D 0A 1A 0A`）开头的非空字节数组，宽高与原图标一致

#### Scenario: 处理损坏或无资源目录的 PE
- **WHEN** 输入文件缺少 `.rsrc` 或数据截断
- **THEN** 安全返回 `null` 且不抛出未捕获异常

### Requirement: 基于所选启动程序文件名的汉化与区域优先识别
系统 MUST 在 `GameDirectoryScanner.inspectGame` 体检游戏时，优先检查所选 `.exe` 文件名中的边界感知语言与汉化标记（如 `CHS`、`CN`、`SC`、`汉化`、`简中`、`中文` 优先推荐 `ZH_CN`；`CHT`、`TC`、`繁中` 优先推荐 `ZH_TW`；`JP`/`JPN`/`原版` 推荐 `JA_JP`），且 MUST NOT 对 `machine.exe`、`scene.exe` 等无关英文单词产生误判。

#### Scenario: 日文目录中选中汉化版启动程序
- **WHEN** 日文视觉小说目录中同时存在 `Mugen.exe` 与 `Mugen_CHS_release1.1.exe`
- **THEN** 体检 `Mugen_CHS_release1.1.exe` 推荐区域为 `ZH_CN`，而体检 `Mugen.exe` 仍推荐 `JA_JP`

### Requirement: Chromium / Electron / NW.js 视觉小说引擎识别
系统 MUST 提供 `EngineFingerprinter.isChromiumBasedEngine` 静态检测接口，准确识别 `tyrano`、`rpg-maker-mv`、`rpg-maker-mz` 以及目录内含 `chrome_elf.dll`、`nw.dll`、`electron.asar`、`resources/app.asar` 或 `v8_context_snapshot.bin` 的 Chromium 壳视觉小说。

#### Scenario: 识别 TyranoScript Electron 目录
- **WHEN** 目录包含 `resources/app/tyrano/tyrano.js` 或 `chrome_elf.dll`
- **THEN** `isChromiumBasedEngine` 返回 `true`

## MODIFIED Requirements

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
