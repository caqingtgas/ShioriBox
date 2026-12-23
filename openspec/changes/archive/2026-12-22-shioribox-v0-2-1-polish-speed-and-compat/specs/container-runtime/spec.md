# Spec Delta: container-runtime

## ADDED Requirements

### Requirement: X11 `Sync` 栅栏无死锁等待与 `PresentQueryCapabilities` 协议兼容
系统 MUST 保证 `SyncExtension.awaitFence` 不在持有锁时死循环空转，而是通过条件等待与唤醒机制（含超时保护）安全响应 `setTriggered`/`triggerFence`/`destroyFence`；`PresentExtension` MUST 支持 `QUERY_CAPABILITIES`（minor opcode 4）并返回标准 32 字节 X11 回复而非 `BadImplementation`。

#### Scenario: 多线程触发与等待 X11 Sync Fence 不死锁
- **WHEN** 一个客户端线程调用 `awaitFence` 等待尚未触发的 Fence，另一线程随后调用 `setTriggered` 触发该 Fence
- **THEN** 等待线程被及时唤醒并正常完成，不发生持锁死锁

#### Scenario: 客户端查询 Present 能力（opcode 4）
- **WHEN** Vulkan WSI / Mesa 客户端向 `PresentExtension` 发送 minor opcode `4`（`QueryCapabilities`）
- **THEN** 服务端返回标准 32 字节成功回复而非 `BadImplementation`

### Requirement: 零妥协 Wine 温热复用、无损冷启瘦身与标准虚拟光驱挂载
系统 MUST 在不削减诊断能力与不丢失配置隔离的前提下，支持同配置签名的 `wineserver` 短时温热复用与冷启动无损瘦身（包括 `winemenubuilder.exe=d`、离线无用服务禁启、`fonts.conf` 内容未变保活 `mtime` 与高效稳态 Box64 兼容档）；同时 MUST 支持单游戏标准 Wine 虚拟光驱挂载（`dosdevices/e:` 指向游戏目录并在 `system.reg` 写入 `[Software\Wine\Drives] "e:"="cdrom"`，关闭时自动清理）。

#### Scenario: 同签名连续启动复用温热容器，切换配置自动冷重启
- **WHEN** 两场游戏具有完全一致的容器签名（运行时、区域、渲染器、虚拟桌面、分辨率、虚拟光驱、视频安全模式）且温热 `wineserver` 存活
- **THEN** 第二场启动跳过离线注册表重写与后台冷启，并记录 `warmServerHit=true`；一旦任一签名字段变更，则自动执行完整清理并重写注册表

#### Scenario: 开启与关闭单游戏标准 Wine 虚拟光驱
- **WHEN** 某作品开启 `mountVirtualCdRom = true` 启动，随后另一作品以 `mountVirtualCdRom = false` 启动
- **THEN** 前者在容器创建指向游戏目录的 `dosdevices/e:` 符号链接并写入 `"e:"="cdrom"`，后者自动移除 `dosdevices/e:` 与对应注册表键值

### Requirement: Unity 窗口安全参数与 DXVK/Vulkan 调试增强
系统 MUST 在启动 `engineId == "unity"` 作品时附带安全非独占窗口参数（避免独占全屏交换链挂死），在 DXVK 环境下启用 `DXVK_ASYNC=1` 与单令牌分号黑名单 `WRAPPER_EXTENSION_BLACKLIST=VK_EXT_swapchain_maintenance1;VK_KHR_present_id`，并在详细诊断模式下开启受 `libvulkan_wrapper.so` 实测识别的 `WRAPPER_LOG_LEVEL=info,error`（严禁传无效值 `debug`）与全阶段 `# Timing:` 耗时打点，且异步缓冲写盘不阻塞进程输出管道。

#### Scenario: 启动 Unity + DXVK 作品并生成完整耗时与图形诊断
- **WHEN** 以详细诊断模式启动 Unity 视觉小说
- **THEN** 启动命令包含非独占窗口参数，环境包含 `DXVK_ASYNC=1`、`WRAPPER_EXTENSION_BLACKLIST=VK_EXT_swapchain_maintenance1;VK_KHR_present_id` 与 `WRAPPER_LOG_LEVEL=info,error`，会话日志包含 `# Timing:` 阶段耗时汇总
