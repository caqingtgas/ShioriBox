# Tasks: shioribox-v0-2-1-polish-speed-and-compat (v0.2.1)

## 1. Slice 1 · `:core-vn` + `:core-runtime` 底层提速、X11/DXVK 攻克、虚拟光驱与强化诊断
- [x] 1.1 修复 `SyncExtension.awaitFence` 持锁死锁（改为单客户端异步 `pauseClient`/`resumeClient` + `eventfd` 唤醒 + 有界超时 + `XServerTelemetry` 遥测），在 `PresentExtension` 补齐 `QUERY_CAPABILITIES`（minor opcode 4）与更细粒度日志
- [x] 1.2 在 `CjkProfileGenerator` 增加标准 Wine 虚拟光驱注册表补丁（`Software\Wine\Drives` `"e:"="cdrom"` / `DELETE`）及离线无用服务冷启瘦身补丁（`Start=3` 按需启动）；在 `CrashDoctorEngine` 补充 `vulkan-null-pnext` 诊断规则；在 `PeIconExtractor` 提供失败原因诊断辅助
- [x] 1.3 在 `ShioriLaunchOrchestrator` & `RuntimeModels` & `WarmWineServer` 落地：智能温热 `wineserver`（`--persistent=180`）签名复用与跨运行态 POSIX 锁/进程停机验证 + `shutdownWarmWineServer` / `withMaintenanceLock`、`fonts.conf` 内容未变保活 `mtime`、`winemenubuilder.exe=d`、高效稳态 Box64 兼容档、Unity 非独占窗口参数、DXVK `DXVK_ASYNC=1` + `WRAPPER_LOG_LEVEL=info,error`（`v0.2.2` 按 D5 纠偏原 `debug`）、标准 `dosdevices/e:` 归属保护虚拟光驱挂载清理、异步大缓冲日志与 `# Timing:` 阶段耗时打点
- [x] 1.4 补齐 `:core-vn:test` 与 `:core-runtime:testDebugUnitTest` 针对 `SyncExtension`、`PresentExtension`、`WineProcessScope`、温热签名、虚拟光驱、Unity 参数与新诊断规则的回归单测

## 2. Slice 2 · `:app` 全量前端 UI 精修、Room v3 虚拟光驱与日志管理
- [x] 2.1 修复 `ShioriAppRoot` 透明 `Scaffold` `contentColor = onBackground`、统一书架/底座/设置顶栏清晰对比度、在 `MainActivity` 同步系统状态栏深浅图标
- [x] 2.2 全量核查并修复按钮换行与窄屏挤压：`RuntimeScreen`、`SettingsScreen`、`GameDetailPanel`（含虚拟光驱开关、高级区 Switch 挤压与删除弹窗排版）、`SaveManagerDialog`、`LibraryScreen`（卡片双徽章防挤压与封面底衬对比度）、`VnGameActivity`（展开态悬浮胶囊防挤压横滑与单行锁）
- [x] 2.3 实现 Room `v2 -> v3` 无损迁移（`mountVirtualCdRom`），打通 `GameEntryEntity` / `GameEntryDao` / `GameLibraryRepository` / `MainViewModel` 虚拟光驱持久化、PE 图标失败原因日志与设置页「诊断日志统计 + 手动清空 + 释放温热容器」
- [x] 2.4 升级版本至 `0.2.1`（`versionCode = 8`）

## 3. 逐行审查、独立复核、全量验证与 `v0.2.1` 发布
- [x] 3.1 逐行 Diff 审查协写改动并跑通三模块全量单测（109/109）与 Debug/Release APK 构建
- [x] 3.2 分派 `Codex · Dotlab`（`mode: "read-only"`, `effort: "max"`）执行跨三模块独立只读复核并闭环修复全部 6 项 P1 与 4 项 P2 发现项
- [x] 3.3 验证全部 `arm64-v8a` `.so` 16 KiB ELF 页对齐与 `GNU_RELRO` 隔离，交付预览 Debug APK 并发布 GitHub Release `v0.2.1`
- [x] 3.4 真机覆盖升级实测验真（骁龙 8s Gen 3 / Adreno 735 / Android 16 手机：已结合 `v0.2.1`–`v0.2.3` 真机闭环验真 Room `v2 -> v3` 迁移、标准虚拟光驱 `E:` 跨过无光驱检查、温热 `wineserver` 加速与跨游戏零报错切换、`Present QueryCapabilities` 消除 `BadImplementation`、D5 `WRAPPER_LOG_LEVEL=info,error` 与分号黑名单消除 Adreno 735 `NULL pNext`，以及全量暗浅主题与窄屏单行排版；64 位 Unity 2021 主线程忙等黑屏续转 `v0.2.4`–`v0.2.8` 持续攻坚；正常日用安卓平板实机布局待实体平板补验）
