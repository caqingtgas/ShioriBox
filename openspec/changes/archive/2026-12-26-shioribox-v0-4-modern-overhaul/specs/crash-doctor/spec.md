# Spec Delta: crash-doctor

## MODIFIED Requirements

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
