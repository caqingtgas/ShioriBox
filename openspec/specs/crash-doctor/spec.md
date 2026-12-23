# crash-doctor Specification

## Purpose
定义 ShioriBox 的低开销启动日志捕获、面向普通玩家的中文闪退病因规则诊断引擎与一键修复重试闭环，以及脱敏/完整诊断 ZIP 导出与活体线程 X-Ray 能力。

## Requirements

### Requirement: 规则驱动的中文闪退病因诊断与一键修复映射
系统 MUST 解析 Wine（`err+module`、`err+dshow`、`err+seh`）、Box64/FEX 与进程退出摘要，至少覆盖以下高频 AVG 故障并生成面向非专业玩家的中文结论与可执行 `RepairAction`：
1. 缺失 VC++ / DX9 运行库或导入 DLL（`import_dll`）；
2. 目录内存在未启用的外挂代理 DLL；
3. DirectShow / Media Foundation / GStreamer 片头视频解码失败；
4. 疑似区域编码不匹配或非本区路径乱码；
5. Vulkan / DXVK / 显卡驱动初始化崩溃；
6. 32 位老旧游戏在 ARM64EC/FEX 下不兼容（建议回退 WoW64 + Box64）；
7. 无更强证据早退且同目录含可执行注册表修复工具时的引导提示（对已成功执行 `regedit.exe`/`reg.exe` 仅因 `ping` 返回码非零退出的批处理注册表工具 MUST 免报误判弹窗）。

#### Scenario: 捕获 `err:module:import_dll Library MSVCP140.dll not found`
- **WHEN** 诊断引擎分析包含缺失 `MSVCP140.dll` 的异常退出日志
- **THEN** 输出高优先级中文诊断“缺少 Visual C++ 2015–2022 运行库”，附带 `INSTALL_VC_REDIST` 一键引导动作

#### Scenario: 捕获 DirectShow / Quartz / `winegstreamer` 崩溃日志
- **WHEN** 诊断引擎在启动后 15 秒内崩溃的日志中检测到 `quartz` / `winegstreamer` / `mfplat` 错误
- **THEN** 输出中文诊断“片头过场视频解码异常”，附带 `ENABLE_VIDEO_SAFE_MODE` 一键修复并重试动作

#### Scenario: 批处理注册表工具执行成功免误报与缺注册表引导
- **WHEN** 批处理注册表工具执行 `regedit.exe` 后因无 ICMP 权限导致 `ping` 返回退出码 `1`，或普通作品无明确报错早退且目录存在可执行注册表工具
- **THEN** 前者不弹出异常闪退框，后者给出先运行目录内注册表辅助工具的中文提示

### Requirement: 现代图形栈失配与 Zink 设备丢失中文诊断
系统 MUST 扩展 `CrashDoctorEngine`，准确识别 DXVK 与 Wine 内置 `dxgi` 混用报错（`Adapter is not a DXVK adapter` / `dxgi_factory_CreateSwapChainForHwnd`）及 Mesa Zink Vulkan 设备丢失崩溃（`ZINK: vkQueueSubmit failed` / `VK_ERROR_DEVICE_LOST` / `zink_screen_check_last_finished`），分别生成清晰中文说明与一键恢复动作。

#### Scenario: 捕获 DXVK 与 Wine `dxgi` 失配报错
- **WHEN** 日志包含 `Adapter is not a DXVK adapter` 或 `dxgi_factory_CreateSwapChainForHwnd This is not the device we're looking for`
- **THEN** 诊断引擎输出 `dxgi-dxvk-mismatch` 高优先级发现并提供切换至 `WineD3D` 重试动作

#### Scenario: 捕获 Mesa Zink `VK_ERROR_DEVICE_LOST` 崩溃
- **WHEN** 日志包含 `ZINK: vkQueueSubmit failed (VK_ERROR_DEVICE_LOST)` 或 `zink_screen_check_last_finished`
- **THEN** 诊断引擎输出 `zink-device-lost` 高优先级中文发现并建议导出诊断包或启用软件兼容模式

### Requirement: 日志滚动配额、全链路诊断增强与导出能力（D7）
系统 MUST 按启动会话 ID 存储诊断日志，自动维护 ≤ 32 MiB 总配额、7 天保留上限与最多 64 份保序导出，并在设置页提供手动查看日志占用与一键清空能力；在保留脱敏导出模式（遮蔽私人路径段、绝不含游戏资源或存档）的同时，Debug 诊断模式 MUST 保留完整原始日志、阶段 `# Timing:` 耗时打点、`Sync`/`Present`/`GPUImage` 遥测、Unity `Player.log`、`.reg` 快照与 `PeIconExtractor` 失败原因，不削减任何诊断采集。

#### Scenario: 导出含私有路径的脱敏日志包
- **WHEN** 调用 `createSanitizedZip(..., sanitizePaths = true)` 且日志中包含 `/storage/emulated/0/MyPrivateFolder/SecretGame/game.exe`
- **THEN** 导出的 ZIP 内日志将用户私人目录路径替换为 `<GAME_DIR>/game.exe` 或 `<USER_STORAGE>/...`，且压缩包大小可控、结构完整可读

#### Scenario: 诊断识别 Vulkan `NULL pNext` 回退与缺光驱场景
- **WHEN** 日志包含 `Forcing device creation with a NULL pNext chain` 且未正常出画，或命中已知缺光驱/渲染卡死模式
- **THEN** `CrashDoctorEngine` 输出明确中文病因说明与切换到 `DXVK 1.11.1 Sarek` / `WineD3D` 或开启虚拟光驱的建议

### Requirement: 活体线程卡死 X-Ray v2 诊断采集（D7 · `v0.2.8` 待真机验真）
开启详细诊断且触发 `stopGracefully` 发送 `SIGTERM` 前，系统 MUST 经 `WineProcessScope.captureLiveThreadSnapshot` 采集最多 `12` 进程 × `64` 线程（优先 `game` 与 `server`，按 CPU 降序），解析 `/proc/<pid>/task/<tid>/syscall` 全部 3 种格式并映射 `/proc/<pid>/maps` 为 `module+0xoffset`，记录上下文切换与 100ms `HotDelta`；遇 SELinux 受限 MUST 降级输出 `stat`/`wchan`。（`v0.2.8` 已过 JVM 隔离实调，Android 16 `/proc` 权限待真机补证。）

#### Scenario: 捕获忙等主线程的 Syscall、PC 模块与 100ms 增量
- **WHEN** 某 64 位进程主线程处于 `state=R` 忙等且触发 `stopGracefully`
- **THEN** 快照按优先级输出 `game` 与 `server` 进程、`tid` 的 `wchan`、`syscall` 号、映射后的 `module+0xoffset`、上下文切换计数与 100ms 增量复采数据
