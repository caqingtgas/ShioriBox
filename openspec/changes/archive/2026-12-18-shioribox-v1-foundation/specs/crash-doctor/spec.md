# Spec Delta: crash-doctor

## Purpose
定义 ShioriBox 的低开销启动日志捕获、面向普通玩家的中文闪退病因规则诊断引擎与一键修复重试闭环，以及隐私脱敏诊断 ZIP 导出能力。

## ADDED Requirements

### Requirement: 规则驱动的中文闪退病因诊断与一键修复映射
系统 MUST 解析 Wine（`err+module`、`err+dshow`、`err+seh`）、Box64/FEX 与进程退出摘要，至少覆盖以下高频 AVG 故障并生成面向非专业玩家的中文结论与可执行 `RepairAction`：
1. 缺失 VC++ / DX9 运行库或导入 DLL（`import_dll`）；
2. 目录内存在未启用的外挂代理 DLL；
3. DirectShow / Media Foundation / GStreamer 片头视频解码失败；
4. 疑似区域编码不匹配或非本区路径乱码；
5. Vulkan / DXVK / 显卡驱动初始化崩溃；
6. 32 位老旧游戏在 ARM64EC/FEX 下不兼容（建议回退 WoW64 + Box64）。

#### Scenario: 捕获 `err:module:import_dll Library MSVCP140.dll not found`
- **WHEN** 诊断引擎分析包含缺失 `MSVCP140.dll` 的异常退出日志
- **THEN** 输出高优先级中文诊断“缺少 Visual C++ 2015–2022 运行库”，附带 `INSTALL_VC_REDIST` 一键引导动作

#### Scenario: 捕获 DirectShow / Quartz / `winegstreamer` 崩溃日志
- **WHEN** 诊断引擎在启动后 15 秒内崩溃的日志中检测到 `quartz` / `winegstreamer` / `mfplat` 错误
- **THEN** 输出中文诊断“片头过场视频解码异常”，附带 `ENABLE_VIDEO_SAFE_MODE` 一键修复并重试动作

### Requirement: 日志滚动配额与脱敏诊断包导出
系统 MUST 按启动会话 ID 存储诊断日志，自动维护 ≤ 32 MiB 总配额与 7 天保留上限；导出诊断 ZIP 时 MUST 仅包含脱敏日志、设备 GPU/Android 摘要、引擎指纹与非敏感容器配置，自动遮蔽真实外部存储用户名/私人路径段，且绝不包含游戏资源或存档文件。

#### Scenario: 导出含私有路径的日志包
- **WHEN** 用户点击“导出脱敏诊断包”且日志中包含 `/storage/emulated/0/MyPrivateFolder/SecretGame/game.exe`
- **THEN** 导出的 ZIP 内日志将用户私人目录路径替换为 `<GAME_DIR>/game.exe` 或 `<USER_STORAGE>/...`，且压缩包大小可控、结构完整可读
