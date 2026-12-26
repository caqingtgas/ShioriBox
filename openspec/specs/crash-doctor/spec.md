# crash-doctor Specification

## Purpose
定义 ShioriBox 的低开销启动日志捕获、面向普通玩家的中文闪退病因规则诊断引擎与一键修复重试闭环，以及脱敏/完整诊断 ZIP 导出与活体线程 X-Ray 能力。

## Requirements

### Requirement: 规则驱动的中文闪退病因诊断与一键修复映射
系统 MUST 在匹配诊断规则前剥离 `# ENV` 与自生诊断头部（杜绝将 `BOX64_UNITYPLAYER=1`/`GALLIUM_DRIVER=zink` 等配置日志误判为真实报错，消除“劝开视频安全模式反致崩”循环），覆盖缺运行库、未启外挂 DLL、片头视频异常、编码/路径、图形初始化、ARM64EC 不兼容、注册表工具引导与双轨互切等高频 AVG 故障，输出中文病因与可执行 `RepairAction`（含新增 `DISABLE_VIDEO_SAFE_MODE`/`ENABLE_VIRTUAL_CDROM`/`OPEN_RUNTIME_DX9`/`OPEN_RUNTIME_PREFIX`/`SWITCH_TRACK_WINDOWS`/`SWITCH_TRACK_WEBVIEW`）。

#### Scenario: 剥离 `# ENV` 诊断头后不把环境变量日志误判为显卡/Unity 故障
- **WHEN** 会话日志顶部包含 `# ENV GALLIUM_DRIVER=zink` 与 `# ENV BOX64_UNITYPLAYER=1`，正文无任何真实 Zink 或 Unity 错误
- **THEN** `CrashDoctorEngine.diagnose` 不触发 `zink-device-lost` 或 `unity-dxvk-blackscreen` 误报

#### Scenario: 捕获 `err:module:import_dll Library MSVCP140.dll not found`
- **WHEN** 诊断引擎分析包含缺失 `MSVCP140.dll` 的异常退出日志
- **THEN** 输出高优先级中文诊断“缺少 Visual C++ 2015–2022 运行库”，附带 `INSTALL_VC_REDIST` 一键引导动作

#### Scenario: 捕获 DirectShow / Quartz / `winegstreamer` 崩溃日志
- **WHEN** 诊断引擎在未开启视频安全模式的日志中检测到 `quartz`/`winegstreamer`/`mfplat` 错误，或在已开启视频安全模式时仍异常退出
- **THEN** 前者输出“片头过场视频解码异常”并附带 `ENABLE_VIDEO_SAFE_MODE`；后者不再循环劝开安全模式，而是提供 `DISABLE_VIDEO_SAFE_MODE` 或导出诊断包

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

### Requirement: 活体线程卡死 X-Ray v2 诊断采集（D7 · 手机真机已验真）
开启详细诊断且触发 `stopGracefully` 发送 `SIGTERM` 前，系统 MUST 经 `WineProcessScope.captureLiveThreadSnapshot` 采集最多 `12` 进程 × `64` 线程（优先 `game` 与 `server`，按 CPU 降序），解析 `/proc/<pid>/task/<tid>/syscall` 全部 3 种格式并映射 `/proc/<pid>/maps` 为 `module+0xoffset`，记录上下文切换、100ms `HotDelta` 与 `/proc/<pid>/io`（`HotIo`）、`/proc/<pid>/fd`（`HotFds`）只读探针；遇 SELinux/`EACCES`/`EPERM` 读错 MUST 显式标注受限字段与原因（`mapsErr`/`sys=err`/`cs=err`）并降级输出 `stat`/`wchan`。

#### Scenario: 捕获忙等主线程的 Syscall、PC 模块与 100ms 增量
- **WHEN** 某 64 位进程主线程处于 `state=R` 忙等且触发 `stopGracefully`
- **THEN** 快照按优先级输出 `game` 与 `server` 进程、`tid` 的 `wchan`、`syscall` 号、映射后的 `module+0xoffset`、上下文切换计数与 100ms 增量复采数据

#### Scenario: Android 16 SELinux 拒绝读取 `/proc` 子项时显式标注读错原因
- **WHEN** 采集线程快照时读取 `/proc/<pid>/task/<tid>/syscall` 或 `/proc/<pid>/maps` 遭遇 `AccessDeniedException` / `EACCES`
- **THEN** 快照仍完整输出 `stat` 与 `wchan` 字段，并在对应条目显式记录权限受限标识与可读错误摘要，不中止后续进程采样或停服流程

### Requirement: 着色器编译失败、32 位映射溢出与静默黑屏诊断规则（`v0.2.10`–`v0.2.13`）
系统 MUST 扩展 `CrashDoctorEngine` 精准覆盖 `d3dcompiler-shader-error`（`d3dcompiler:D3DCompile2` 编译失败，含用户黑屏主动退出 `lastCanvasBlackRatio >= 0.90f` 时静默留存单条摘要而不弹窗打断退出）、批处理注册表工具前置免误判 `locale-or-path`，以及独立拆分的 32 位地址空间映射溢出（`vk-32bit-map-overflow`）与纯 OOM 显存映射失败（`dxvk-memory-map-oom`）中文诊断规则。

#### Scenario: 区分 32 位显存地址映射溢出与纯内存不足 OOM
- **WHEN** 32 位 WoW64 进程日志同时出现 `vkMapMemory` 失败与高地址越界特征，对比纯显存/内存耗尽 OOM 日志
- **THEN** 前者命中 `vk-32bit-map-overflow` 并给出 32 位映射修复建议，后者命中 `dxvk-memory-map-oom` 不混淆归因

#### Scenario: 用户黑屏主动退出且命中着色器编译失败时不打断退出
- **WHEN** 用户在黑屏占比 `>= 0.90` 时手动退出，且日志包含 `d3dcompiler:D3DCompile2 ... Failed to compile shader`
- **THEN** 引擎静默记录单条 `d3dcompiler-shader-error` 摘要供详情/诊断包留证，不弹出异常中断提示框

### Requirement: 正式包三零默认与设置页常驻显式配对诊断回传
正式签名包 `io.github.caqingtgas.shioribox` MUST 严格坚持三零默认（默认完全关闭远程回传、包内零私域地址/令牌硬编码、零外部 `BROWSABLE` 调试深链）并完整保留 D7 详细诊断与本地手动导出 ZIP；用户可在设置页「高级/诊断」常驻显式入口粘贴或手填自有 HTTPS 接收端配对串（无需隐藏连点手势），系统 MUST 校验 `https://`、弹窗展示目标域名与脱敏口令并实调 `/v1/healthz` 返回 `200` 后方永久本地保存，且支持一键解绑清空。

> 验真状态：手机真机已验证设置页剪贴板一次配对成功并稳定自动回传完整 5 维诊断包；默认未配对态零外联回归、一键解绑清空、悬浮胶囊手动上报与断网队列自动补传待补验。

#### Scenario: 未配对正式签名包保持三零默认且完整保留本地诊断导出
- **WHEN** 用户安装并运行默认未配对的 `v0.3.0+` 正式签名包
- **THEN** 应用内不含预设私域地址或令牌、清单无外部 `BROWSABLE` 诊断深链、不发起任何诊断网络上传请求，本地 5 维详细诊断采集与手动导出诊断 ZIP 完全可用

#### Scenario: 用户通过设置页显式配对自有 HTTPS 收件端并一键解绑
- **WHEN** 用户在设置页「高级/诊断」粘贴合法 `https://` 配对串、在确认弹窗核对目标域名与脱敏口令并确认，目标端 `/v1/healthz` 返回 `HTTP 200`
- **THEN** 配置永久写入应用私有存储并激活既有单局增量 ZIP 异步回传队列；若传入 `http://` 或 `/v1/healthz` 非 `200` 则拒绝保存并展示中文原因；点击「一键解绑」立即清除凭据并停用回传

### Requirement: 单局增量诊断包、幂等去重与非阻塞异步上报队列
已启用可选 HTTPS 诊断接收端时，系统 MUST 按 `sessionId` 构建单局增量诊断 ZIP（14 MiB 上限，附 SHA-256 与幂等键），经异步队列（20 份/64 MiB FIFO、近 200 条去重、跨源 `holdManualOnly`）投递；`TelemetryCoordinator` 进游时 MUST 冻结本局配对代次与目标来源，暂停恢复同步推进系统退出游标，持久化核验 `AppPreferences.commit()` 并清扫 `.tmp-*.zip`；离线或关服静默降级零阻塞。

#### Scenario: 游玩中途解绑或切源时本局诊断包不误传至新目标
- **WHEN** 某局启动时已冻结配对代次 `gen=1`，中途用户在另一入口切源至 `gen=2` 或解绑
- **THEN** 本局结束时因代次不匹配拒绝自动入队上传至新目标，不发生跨源串包泄露

#### Scenario: 断网或接收端不可达时静默入队且不阻塞退服
- **WHEN** 玩家在离线状态或接收端关闭时结束游戏会话
- **THEN** 退出流程在常规时间内无感返回书架，增量包受队列配额约束等待后续重试或自动过期清理，且用户仍可正常手动导出诊断 ZIP

#### Scenario: 同一会话不因重试或重复触发产生重复入库
- **WHEN** 同一 `sessionId` 增量包已收到服务端成功回执后再次触发队列扫描
- **THEN** 本地去重记录命中并跳过重复上传

### Requirement: Debug 5 维深化诊断抓取与版权资产零打包红线
在详细诊断模式下，系统 MUST 增量采集 5 类现场证据且严禁打包任何受版权保护的游戏资产或玩家存档：1）未捕获异常栈与 Android 11+ `ApplicationExitInfo` 头 44 KiB + 尾 20 KiB UTF-8 安全双保退因堆栈；2）非桌面 Z 序合绘与退前缓存的画布缩略截图、黑屏率及 X11 窗口树；3）只读 `NOFOLLOW_LINKS` 多引擎日志、多缓冲 `logcat` 与 depth-1 目录浅清单；4）`5s`/`15s`/`30s`/`60s` 与 `firstWin+2s` 轻量心跳；5）启动前后 `user.reg`/`system.reg` 节级 Diff 与第三方 `Software\*` 仅节名脱敏摘要。

#### Scenario: 启动后采集分时心跳、目录浅清单与 `.reg` 前后 Diff
- **WHEN** 详细诊断模式启动并结束一款视觉小说会话
- **THEN** 单局增量包包含对应时间点的心跳摘要、不含游戏资源正文的浅层目录清单、X11 窗口树与画布黑屏率指标，以及 `user.reg`/`system.reg` 关键节前后变更对比

#### Scenario: 捕获 Android 11+ 进程异常退因并在旧系统优雅降级
- **WHEN** 应用在 API 30+ 经历原生崩溃或 ANR 后重新打开，或在 API 26–29 设备上运行
- **THEN** API 30+ 自动归档最新 `ApplicationExitInfo` 退因与头尾双保堆栈摘要至诊断元数据；API 26–29 跳过该项且不抛异常
