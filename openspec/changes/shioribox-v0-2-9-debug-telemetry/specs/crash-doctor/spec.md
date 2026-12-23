# Spec Delta: crash-doctor

## ADDED Requirements

### Requirement: Debug 双模隔离注入、仅 Debug 深链确认与 Release 零遥测硬隔离
系统 MUST 仅在 `debug` 构建变体中支持可选的本地构建期注入 HTTPS 诊断接收端（读取已被 `.gitignore` 忽略的 `telemetry.properties` 写入 `BuildConfig`；未提供该文件时默认空值禁用）；`release` 构建变体 MUST 在编译期硬禁用全部远程诊断上报逻辑且不注册调试深链。`debug` 变体若通过受控调试深链更新接收端，MUST 校验 `https://` 协议并弹出显式用户确认框（展示主机名与脱敏令牌摘要）后方可写入应用私有存储。

#### Scenario: Release 与未注入配置的公开 Debug 构建保持零遥测
- **WHEN** 在无 `telemetry.properties` 环境下构建 `release` 或公开 `debug` APK 并启动/退出游戏
- **THEN** 应用内不含任何预设接收端 URL 或令牌，不发起任何诊断网络上传请求，本地手动导出诊断 ZIP 保持完全可用

#### Scenario: Debug 深链配置必须经显式确认且拒绝非 HTTPS 地址
- **WHEN** 在 `debug` 构建中分别传入 `http://` 非加密深链与合法 `https://` 调试深链
- **THEN** 非加密链接被直接拒绝且不改写配置；合法 `https://` 链接弹出确认框展示目标主机名与脱敏令牌，仅在用户确认后保存至私有偏好并支持一键清除

### Requirement: 单局增量诊断包、幂等去重与非阻塞异步上报队列
当 `debug` 构建已启用并配置可选 HTTPS 诊断接收端时，系统 MUST 按 `sessionId` 构建单局增量诊断 ZIP（仅打包当前会话日志、元数据与 5 维抓取产物，附带内容 SHA-256 与幂等键），经后台异步队列以有界重试、指数退避、短超时与配额上限投递；已成功上传的 `sessionId`/摘要 MUST 去重不重复提交。任何离线、超时、拒连或接收端未开启场景 MUST 静默降级，严禁阻塞 UI、游戏启动或退出流程。

#### Scenario: 断网或接收端不可达时静默入队且不阻塞退服
- **WHEN** 玩家在离线状态或接收端关闭时结束游戏会话
- **THEN** 退出流程在常规时间内无感返回书架，增量包受队列配额约束等待后续重试或自动过期清理，且用户仍可正常手动导出诊断 ZIP

#### Scenario: 同一会话不因重试或重复触发产生重复入库
- **WHEN** 同一 `sessionId` 增量包已收到服务端成功回执后再次触发队列扫描
- **THEN** 本地去重记录命中并跳过重复上传

### Requirement: Debug 5 维深化诊断抓取与版权资产零打包红线
在 Debug 详细诊断模式下，系统 MUST 增量采集 5 类高价值现场证据，且严禁打包任何受版权保护的游戏资产或玩家存档文件：
1. JVM 未捕获异常栈与 Android 11+ `ApplicationExitInfo` 历史退因（API < 30 优雅降级）；
2. 画布低分辨率缩略截图、非黑像素占比与嵌入式 X11 窗口树（含 `ActiveViewportSnapshot`）；
3. 常见视觉小说多引擎运行日志与游戏根目录只读浅层结构清单（仅文件名、相对路径、字节数与 PE 摘要）；
4. 启动后 `5s`、`15s`、`30s` 轻量状态心跳快照；
5. 启动前与退服后 `user.reg`/`system.reg` 关键节结构化前后 Diff。

#### Scenario: 启动后采集 5s/15s/30s 心跳、目录浅清单与 `.reg` 前后 Diff
- **WHEN** Debug 详细诊断模式启动并结束一款视觉小说会话
- **THEN** 单局增量包包含对应时间点的心跳摘要、不含游戏资源正文的浅层目录清单、X11 窗口树与画布黑屏率指标，以及 `user.reg`/`system.reg` 关键节前后变更对比

#### Scenario: 捕获 Android 11+ 进程异常退因并在旧系统优雅降级
- **WHEN** 应用在 API 30+ 经历原生崩溃或 ANR 后重新打开，或在 API 26–29 设备上运行
- **THEN** API 30+ 自动归档最新 `ApplicationExitInfo` 退因与堆栈摘要至诊断元数据；API 26–29 跳过该项且不抛异常

## MODIFIED Requirements

### Requirement: 活体线程卡死 X-Ray v2 诊断采集（D7 · `v0.2.8` 待真机验真）
开启详细诊断且触发 `stopGracefully` 发送 `SIGTERM` 前，系统 MUST 经 `WineProcessScope.captureLiveThreadSnapshot` 采集最多 `12` 进程 × `64` 线程（优先 `game` 与 `server`，按 CPU 降序），解析 `/proc/<pid>/task/<tid>/syscall` 全部 3 种格式并映射 `/proc/<pid>/maps` 为 `module+0xoffset`，记录上下文切换与 100ms `HotDelta`；遇 SELinux/`EACCES`/`EPERM` 读错 MUST 显式记录受限字段与原因（不静默吞错）并降级输出 `stat`/`wchan`。（Android 16 `/proc` 实际权限与 `v0.2.9` 回传闭环待真机补证。）

#### Scenario: 捕获忙等主线程的 Syscall、PC 模块与 100ms 增量
- **WHEN** 某 64 位进程主线程处于 `state=R` 忙等且触发 `stopGracefully`
- **THEN** 快照按优先级输出 `game` 与 `server` 进程、`tid` 的 `wchan`、`syscall` 号、映射后的 `module+0xoffset`、上下文切换计数与 100ms 增量复采数据

#### Scenario: Android 16 SELinux 拒绝读取 `/proc` 子项时显式标注读错原因
- **WHEN** 采集线程快照时读取 `/proc/<pid>/task/<tid>/syscall` 或 `/proc/<pid>/maps` 遭遇 `AccessDeniedException` / `EACCES`
- **THEN** 快照仍完整输出 `stat` 与 `wchan` 字段，并在对应条目显式记录权限受限标识与可读错误摘要，不中止后续进程采样或停服流程
