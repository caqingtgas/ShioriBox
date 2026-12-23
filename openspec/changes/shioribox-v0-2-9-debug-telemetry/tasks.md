# Tasks: shioribox-v0-2-9-debug-telemetry (v0.2.9-debug)

## 1. Slice 1 · 增量打包、目录浅清单、`.reg` Diff 与幂等队列逻辑（已内聚落地于 `:app` `diag/` 并配套单测）
- [x] 1.1 实现游戏目录只读浅清单与多引擎日志采集器 `MultiEngineLogCollector`（仅 depth-1 相对文件名、大小、mtime 与只读日志，严格 `NOFOLLOW_LINKS`、严禁打包版权游戏资产与存档）及单测通过
- [x] 1.2 实现 `RegistrySectionDiff`（`user.reg`/`system.reg` 启动前后关键节结构化基线与退出增量对比，准确检出字节数、mtime 与增删改键）及单测通过
- [x] 1.3 实现 `IncrementalTelemetryPacker`（14 MiB 硬上限单局增量 ZIP + `canvas_snapshot.jpg`）与 `TelemetryQueueStore`（20 份 / 64 MiB FIFO、近 200 条去重与跨源 `holdManualOnly` 隔离）及单测通过（`:core-vn` 保持 61/61 零侵入）

## 2. Slice 2 · `:core-runtime` 只读 5 维探针与 `HangXRay v2` 读错显式化（严守 D4/D5/D6/Unity 不动）
- [x] 2.1 在 `GLRenderer` 与嵌入式 `XServer` 实现 ≤ 500ms 总预算只读画布缩略采样（`captureFrameThumbnail` + `computePixelLumaStats`）与限时非阻塞 X11 窗口树/焦点转储（`tryLock` / `dumpWindowTreeAndFocusBounded`），并补齐 JVM 单测
- [x] 2.2 在 `ShioriLaunchOrchestrator` 实现 `5s` / `15s` / `30s` 轻量只读状态心跳与 `ActiveVnSession.captureLiveSnapshotReadOnly`，采用硬截止包装 `runBoundedCanvasCapture` 与生命周期自动取消，补充单测验证提前退出无残留任务
- [x] 2.3 在 `WineProcessScope.captureLiveThreadSnapshot` 显式标注 `/proc/<pid>/task/<tid>/syscall`、`/proc/<pid>/maps`、`status` 的 SELinux/`EACCES` 读错（`mapsErr`/`sys=err`/`cs=err`，降级输出 `stat`/`wchan` 不吞错），复核 `WarmWineServer.stopAll`、Box64 `wineserver` 与 Unity 启动参数零改动，`:core-runtime:testDebugUnitTest` **88/88 通过**

## 3. Slice 3 · `:app` 双模隔离注入、仅 Debug 深链确认、异步上报与 UI 集成
- [x] 3.1 配置 `app/build.gradle.kts` 与 `app/src/debug` / `app/src/release` 双 SourceSet 隔离（仅 `debug` 可选读取本地 `telemetry.properties` 与注册调试深链，`release` 硬编码 `TELEMETRY_CAPABLE = false` 且 `CMakeLists.txt` 启用 `-ffile-prefix-map` 与 `--strip-debug`），实测 Release APK 全部 571 条目运行入口硬关闭、无调试深链、无私域地址与令牌且原生 `.so` 路径脱敏
- [x] 3.2 实现 `AppCrashTracker`（链式 `UncaughtExceptionHandler` + API 30+ `ApplicationExitInfo` 两阶段防丢交接）、仅 Debug 深链 `https://` 校验与显式确认弹窗、`TelemetryUploader`（`/v1/healthz` 与 `/v1/upload` 五字段 JSON 回执强校验）及 `TelemetryCoordinator`（非阻塞队列、断网静默降级、胶囊独立单包上报与本地手动导出兜底），`:app:testDebugUnitTest` **32/32 通过**
- [x] 3.3 在 `VnGameActivity` 低干扰悬浮胶囊新增「上报诊断」按钮与 `SettingsScreen` 新增 Debug 回传控制区（仅 `BuildConfig.TELEMETRY_CAPABLE` 态渲染，Release 与未配置公开构建完全隐藏，360dp 窄屏单行无折行），同步递增版本至 `0.2.9`（`versionCode = 16`）并冻结 `docs/MODULE-CONTRACTS.md` `v2.1`

## 4. 服务端集成验收、跨模型只读复核与 `v0.2.9-debug` 交付（离线 / 隔离层）
- [x] 4.1 单路限内存（`./gradlew ... --no-daemon --max-workers=2`）跑通三模块全量单测 **181/181**（`:core-vn` 61 + `:core-runtime` 88 + `:app` 32）、`:app:assembleDebug`、`:app:assembleRelease` 与 `:app:lintVitalRelease`，用 `llvm-readelf -lW` 校验双包全部 9/9 `arm64-v8a` `.so` 满足 16 KiB 页对齐与 `GNU_RELRO` 隔离
- [x] 4.2 完成跨模型独立只读复核与问题闭环，验证公仓/Release 571 条目运行入口硬关闭且零私域/零令牌/零深链/零宿主路径、D4/D5/D6/Unity 零改动、非阻塞队列与版权资产零打包红线，并完成可选自建 HTTPS 诊断接收端外网 **9/9** 实调验证

## 5. 真机实测验收清单（主干已于 2026-12-23 实测通过，余项待补验 · 暂不归档）
- [x] 5.1 [2026-12-23 手机真机 5 局实测通过] 在骁龙 8s Gen 3 / Android 16 实测手机覆盖安装 `v0.2.9-debug`，验证游玩结束单局增量包自动回传 5/5 成功送达接收端、5 维深化证据正常出数与同局去重生效，同时实证 `v0.2.8` 先 `-k15` 退服零崩落盘与 Android 16 SELinux 对 `/proc/<pid>/task/<tid>/syscall` 及 `/proc/<pid>/maps` 放行
- [ ] 5.2 待真机补验：卡死现场悬浮胶囊一键手动上报、断网/关服场景零卡顿退服与恢复联网自动补传（含既有本地手动导出 ZIP 兜底），以及 `v0.2.10` 非桌面 Z 序退前截帧与 `.reg` 前后段 Diff 增强复验
- [ ] 5.3 待实体平板补验：确认正常日用安卓平板实机验收状态（若仍缺实体平板，归档时如实保留平板待真机补证标记）

## Workflow follow-up
- 真机实测闭环并与总主确认后，同步增量规格至 `openspec/specs/` 并归档本变更，同时更新 `README.md` 与 `docs/路线图与里程碑.md`。
