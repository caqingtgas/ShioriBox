# Proposal: ShioriBox v0.2.9-debug 诊断深化抓取与可选自动回传

## Why
在远程无直连物理设备的研发与真机验收闭环中，玩家每次复现问题都需手工在设置页导出整包诊断 ZIP 并反复传输，既增加操作摩擦，又容易因历史日志整包重复打包导致单次故障上下文冗长；同时，面对 64 位现代引擎首帧黑屏、Android 16 `/proc` 权限边界与注册表落盘验证等疑难场景，现有日志仍缺少进程退因（`ApplicationExitInfo`）、画布缩略与黑屏率采样、X11 窗口树、启动阶段分时心跳以及 `.reg` 前后段对比等一手现场证据。本变更通过受控回溯（`intent-v2.9-telemetry`）在 **严格不动 `WarmWineServer` D4 停服序、Box64 保守配置与 Unity 启动主链路** 的前提下，仅向 Debug 构建增量叠加 5 维深化抓取与可选的本地构建期注入 HTTPS 诊断接收端自动回传能力，同时确保 MIT 公开仓库与 Release 构建 100% 零遥测、零内置私域与零凭据。

## What Changes
- **1A · 双模隔离注入与仅 Debug 深链安全确认（`:app`）**：
  - 仅在 `debug` 构建变体中读取可选且已被 `.gitignore` 忽略的本地 `telemetry.properties`，通过 `BuildConfig` 注入可选的 HTTPS 诊断接收端地址与令牌；`release` 构建与未提供该文件的公开 `debug` 构建在编译期硬禁用全部自动上报逻辑，不含任何预设域名或凭据；
  - 仅在 `debug` 变体清单注册受控调试深链（`release` 清单零声明），唤起配置前强制校验 `https://` 协议并弹出显式用户确认框（展示目标主机名与脱敏令牌摘要），经用户点击确认后方写入应用私有存储，支持在设置页一键停用或清除。
- **2A · 单局增量包、幂等去重、异步排队与胶囊一键上报（`:core-vn` + `:app`）**：
  - 按 `sessionId` 打包单局增量诊断 ZIP（仅含本局核心日志、元数据与 5 维证据，避免重复上传全量历史日志），附带内容 SHA-256 与幂等键，本地持久化已入队/已成功状态防止重复提交；
  - 后台异步队列采用有界重试、指数退避、短连接超时与队列配额上限；断网、接收端关闭或请求失败时静默降级，严禁阻塞主线程、游戏启动或退出，且完整保留既有本地手动导出诊断 ZIP 兜底；
  - 在全屏游玩页低干扰悬浮胶囊新增「上报诊断」按钮（仅 `debug` 且已配置接收端时显示），支持卡死/黑屏现场一键快照并异步入队上报而无需强退游戏。
- **3A · 5 维深化诊断抓取（`:core-vn` + `:core-runtime` + `:app`）**：
  1. **崩溃栈与系统退因**：捕获未捕获异常堆栈与 Android 11+ `ApplicationExitInfo` 历史退出原因（API < 30 优雅降级）；
  2. **画布缩略截图、黑屏率与 X11 窗口树**：低开销采样缩小分辨率画布快照、统计非黑像素比例并转储嵌入式 X11 窗口层级与 `ActiveViewportSnapshot`；
  3. **多引擎日志与游戏目录浅清单**：扩展采集常见视觉小说引擎运行日志，并生成游戏根目录只读浅层结构清单（仅文件名、相对路径、字节数与 PE 摘要，严禁打包任何版权游戏资产或存档文件）；
  4. **5s / 15s / 30s 启动心跳**：按固定时间节点记录窗口映射、帧数增长、黑屏态与存活进程摘要；
  5. **SELinux `/proc` 读错显式化与 `.reg` 前后段 Diff**：显式记录 `HangXRay v2` 读取 `/proc` 触发的权限错误码，并在启动前后对 `user.reg` / `system.reg` 关键配置节输出结构化前后差异。
- **硬不变量守卫**：明确禁止触碰或弱化 D4（`WarmWineServer.stopAll` 先 `-k15` 后清客户端及 Box64 `wineserver` 保守 DynaRec）、D5（`WRAPPER_LOG_LEVEL=info,error` 与分号黑名单）、D6（ARM64EC 驱动重链）以及 Unity 启动参数。

## Capabilities

### New Capabilities
- （无新增顶层能力目录，全部增量能力按职责内聚归入既有 `crash-doctor`、`dual-device-ui` 与 `container-runtime` 三项主规格）

### Modified Capabilities
- `crash-doctor`: 新增双模隔离注入与仅 Debug 深链确认、单局增量包/幂等去重/异步排队上报、5 维深化诊断抓取，并显式化 `HangXRay v2` `/proc` SELinux 读错归档。
- `dual-device-ui`: 扩展低干扰悬浮胶囊与设置页（仅 `debug` 且已配置接收端时显露），支持游玩中一键触发诊断上报与查看/清除调试接收端配置，Release 与公开构建完全不可见。
- `container-runtime`: 确立 Debug 诊断探针只读无侵入边界，锁定 D4/D5/D6 与 Unity 启动主链路不变量零改动。

## Impact
- **受影响模块**：`:core-vn`（单局增量打包、目录浅清单、`.reg` 段 Diff、队列状态纯逻辑与单测）、`:core-runtime`（只读画布采样、X11 窗口树转储、5s/15s/30s 心跳、SELinux 读错显式化与单测）、`:app`（`debug` 专属 `BuildConfig`/深链配置、异步上传队列、`ApplicationExitInfo` 捕获、胶囊/设置页 Debug 入口与单测）。
- **版本与兼容**：面向 `0.2.9-debug`（`versionCode` 递增），不改变 Room `v3` 表结构，不破坏既有黄金底座与存档；Release 构建产物与公开 MIT 仓库保持零遥测、零私域、零凭据。
