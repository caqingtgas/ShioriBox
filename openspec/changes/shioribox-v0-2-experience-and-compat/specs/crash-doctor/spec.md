# Spec Delta: crash-doctor

## ADDED Requirements

### Requirement: 现代图形栈失配与 Zink 设备丢失中文诊断
系统 MUST 扩展 `CrashDoctorEngine`，准确识别 DXVK 与 Wine 内置 `dxgi` 混用报错（`Adapter is not a DXVK adapter` / `dxgi_factory_CreateSwapChainForHwnd`）及 Mesa Zink Vulkan 设备丢失崩溃（`ZINK: vkQueueSubmit failed` / `VK_ERROR_DEVICE_LOST` / `zink_screen_check_last_finished`），分别生成清晰中文说明与一键恢复动作。

#### Scenario: 捕获 DXVK 与 Wine `dxgi` 失配报错
- **WHEN** 日志包含 `Adapter is not a DXVK adapter` 或 `dxgi_factory_CreateSwapChainForHwnd This is not the device we're looking for`
- **THEN** 诊断引擎输出 `dxgi-dxvk-mismatch` 高优先级发现并提供切换至 `WineD3D` 重试动作

#### Scenario: 捕获 Mesa Zink `VK_ERROR_DEVICE_LOST` 崩溃
- **WHEN** 日志包含 `ZINK: vkQueueSubmit failed (VK_ERROR_DEVICE_LOST)` 或 `zink_screen_check_last_finished`
- **THEN** 诊断引擎输出 `zink-device-lost` 高优先级中文发现并建议导出诊断包或启用软件兼容模式
