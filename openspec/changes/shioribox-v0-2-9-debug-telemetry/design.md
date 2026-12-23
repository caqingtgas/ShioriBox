# Design: ShioriBox v0.2.9-debug 诊断深化抓取与可选自动回传

## 1. 架构目标与隔离红线
本设计围绕 **“公仓与 Release 零遥测零私域、Debug 诊断深化零侵入核心运行链路”** 两条底线展开：
1. **编译期硬隔离**：
   - `app/build.gradle.kts` 仅在 `debug` 构建类型中检测根目录可选本地文件 `telemetry.properties`（已被公仓 `.gitignore` 与本地 `.git/info/exclude` 双重隔离）；若存在则读取 `endpointUrl` 与 `bearerToken` 注入 `debug` 变体 `BuildConfig`，缺失时均注入空字符串 `""`；
   - `release` 变体始终固定生成空字符串常量与 `TELEMETRY_ENABLED = false`，且仅在 `src/debug/AndroidManifest.xml` 声明调试深链 `intent-filter`（`release` APK 清单中完全不存在该入口）。
2. **核心运行链路零改动红线**：
   - 严禁触碰 `WarmWineServer.stopAll`（D4 先 `-k15` 退服解锁再扫尾客户端）、Box64 `wineserver` 保守 DynaRec、D5 `libvulkan_wrapper.so` 日志与黑名单、D6 ARM64EC 驱动重链及 Unity 启动命令行参数；
   - 全部 5 维新增采集均以只读观察者/旁路快照形态挂载，所有采集动作均包裹 `runCatching` 并在独立后台协程/线程运行，确保不延长启动或退服路径。

## 2. 三模块切片与职责边界

### Slice 1 · `:core-vn`（纯 JVM 逻辑与增量打包，100% 服务端可测）
- **单局增量诊断包构建**：扩展 `DiagnosticBundleBuilder`（或新增专用构建入口），基于单次 `sessionId` 仅聚合本局日志、5 维深化证据与元数据清单（含 `sessionId`、内容 SHA-256、触发来源 `auto_exit` / `capsule_manual` / `crash_dialog`），单包受控体积上限与尾部截断保护。
- **游戏目录浅清单生成器**：只读遍历游戏根目录（受深度与条目上限约束，不跟随符号链接），仅输出相对文件名、目录结构、字节数、mtime 与主 `.exe` PE 摘要，**严禁读取或打包任何游戏正文资源或存档内容**。
- **`.reg` 关键节前后 Diff 工具**：纯 JVM 解析启动前与退服落盘后 `user.reg` / `system.reg` 关键节（如字体映射、代码页、DLL 覆盖、虚拟光驱、WoW64、X11 Driver 及单游戏注册表变化摘要），输出字节数、mtime 与增删改键清单，直接验证 `wineserver -k15` 落盘实效。
- **上报队列状态与幂等去重模型**：纯 JVM 维护待传队列条目、重试退避计算、队列总字节/条数上限淘汰与已成功 `sessionId`/SHA-256 去重索引。

### Slice 2 · `:core-runtime`（只读现场探针与 `HangXRay v2` 增强）
- **画布缩略采样与黑屏率统计**：在 `GLRenderer` / Surface 显示链提供按需低开销快照接口，降采样输出小尺寸缩略图并统计非黑像素比例（`nonBlackRatio` / 采样网格），供心跳与手动上报复用；未渲染或销毁态安全返回空状态。
- **X11 窗口树只读转储**：在持有极短只读快照或安全锁边界内转储 `WindowManager` 窗口层级（windowId、parent、几何坐标、mapped/visible、title/class、当前焦点 ID 与 `ActiveViewportSnapshot`）。
- **5s / 15s / 30s 运行态心跳**：在会话生命周期内挂载轻量协程/定时器，于启动后 `5s`、`15s`、`30s` 记录窗口映射态、累计帧数、非黑屏采样与存活 Wine/游戏进程计数并写入单局诊断记录；会话提前结束时立即取消，零泄漏。
- **`HangXRay v2` SELinux `/proc` 读错显式化**：在 `WineProcessScope.captureLiveThreadSnapshot` 读取 `/proc/<pid>/task/<tid>/syscall`、`/proc/<pid>/maps`、`status` 时，将权限拒绝（`AccessDeniedException` / `SecurityException` / `EACCES`）记录为显式可读字段（如 `syscall=DENIED(EACCES)`），同时保持 `stat`/`wchan` 正常输出。

### Slice 3 · `:app`（Debug 注入、深链确认、异步上报与 UI 集成）
- **`ApplicationExitInfo` 捕获与未捕获崩溃记录**：应用启动时在 API 30+ 通过 `ActivityManager.getHistoricalProcessExitReasons` 提取近期异常退出记录写入本地诊断缓冲（API 26–29 跳过）；全局安装轻量 `UncaughtExceptionHandler` 落盘崩溃栈并委派原处理器。
- **Debug 深链安全确认与配置管理**：仅在 `debug` 变体解析受控调试深链，强制校验 `https://` 协议与合法 URL，弹出 Compose 确认对话框清晰展示接收端主机名与掩码令牌；用户确认后存至 `MODE_PRIVATE` 私有偏好，支持在设置页一键关闭或清空。
- **非阻塞后台上传器（复用既有 `OkHttp 4.12.0`）**：通过 `HTTPS POST` 携带 `Authorization: Bearer <token>` 与幂等请求头发送单局增量 ZIP（不引入新三方网络库），设定短连接/读写超时（如 10s/20s）与有界指数退避重试；无网或接收端不可达时静默排队并按上限滚动淘汰，绝不阻塞主线程或退游流程。
- **UI 入口（严格仅 `debug && telemetryConfigured` 可见）**：
  - `VnGameActivity` 低干扰悬浮胶囊新增「上报诊断」按钮，触发当前会话实时 5 维快照并异步入队上报，提供轻量非遮挡提示；
  - `SettingsScreen` 诊断卡片在 `debug` 注入态下展示自动回传开关、脱敏接收端主机名、待传/最近上报状态与一键清除配置按钮；在 `release` 或未配置公开构建中彻底隐藏，360dp 手机窄屏维持单行按钮排版。

## 3. 安全、隐私与构建约束
- **公仓零泄露守卫**：公开仓库仅包含客户端通用机制与 `.gitignore` 对 `telemetry.properties` / `*.telemetry.properties` 的忽略规则；任何具体自建接收端域名、令牌、宿主机反代配置与服务端部署脚本均独立留在公仓之外。
- **构建资源与 16 KiB 门禁**：本地 Gradle 构建保持单路限内存执行（`./gradlew ... --no-daemon --max-workers=2`）；产物须同时验证 `:app:assembleDebug`、`:app:assembleRelease`（确保 Release 无调试深链与零遥测）及全部 9 个 `arm64-v8a` `.so` 的 16 KiB 页对齐与 `GNU_RELRO`。
