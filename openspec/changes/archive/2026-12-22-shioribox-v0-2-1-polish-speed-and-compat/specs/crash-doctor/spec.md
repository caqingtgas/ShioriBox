# Spec Delta: crash-doctor

## ADDED Requirements

### Requirement: 全链路诊断增强与日志管理能力
系统 MUST 保留完整 X-Ray 诊断细节不削减，并在诊断日志中补充阶段耗时打点、`Sync`/`Present`/`GPUImage` 遥测、PE 图标提取失败诊断原因，以及针对 Adreno `NULL pNext` 回退与老游戏缺光驱提示的中文诊断规则；同时在设置页提供手动查看日志占用与一键清空历史日志能力。

#### Scenario: 诊断识别 Vulkan `NULL pNext` 回退与缺光驱场景
- **WHEN** 日志包含 `Forcing device creation with a NULL pNext chain` 且未正常出画，或命中已知缺光驱/渲染卡死模式
- **THEN** `CrashDoctorEngine` 输出明确中文病因说明与切换到 `DXVK 1.11.1 Sarek` / `WineD3D` 或开启虚拟光驱的建议
