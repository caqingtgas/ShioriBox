# Proposal: ShioriBox v0.2.1 — 启动提速、Unity/DXVK 黑屏根治、虚拟光驱与全量前端精修

## Why
`v0.2.0` 真机实测（骁龙 8s Gen 3 · Adreno 735 · Android 16 手机）已验证 Tyrano/Electron 样本 1,320+ 帧出画、多启动项单卡聚合、`.exe` 图标提取与触控手感大幅改善，同时也通过一手诊断包和实机体感暴露出四个必须立刻收口的真实问题：
1. **Unity + DXVK 2.4.1（64 位 Unity 2021 样本）仍黑屏**：`SyncExtension.awaitFence` 存在持锁忙等死锁、`PresentExtension` 缺失 minor opcode 4（`PresentQueryCapabilities`），且高通 Adreno 735 系统驱动拒绝 DXVK 2.4.1 的 Vulkan 1.3 `pNext` 链触发 `NULL pNext` 回退导致渲染卡死；
2. **老光盘视觉小说验证样本弹窗提示“没有光驱请退出”**：Wine 容器仅挂载 `C:`/`D:`/`Z:`，未提供标准 Wine `cdrom` 虚拟光驱盘符；
3. **每次进游戏冷启动 Wine 等待约 8～10 秒**：退出时无条件击杀 `wineserver`、`fonts.conf` 每次重写导致 `fontconfig` 缓存失效、Box64 默认档位偏保守；同时用户明确要求**不牺牲任何运行能力、不削减诊断日志并进一步完善诊断**；
4. **前端界面存在明确瑕疵**：暗色模式下「底座」与「设置」左上角标题几乎看不见（透明 `Scaffold` 缺少 `contentColor = onBackground` 落成暗底黑字）、多处并排按钮在手机窄屏难看换行、高级选项文案挤压 `Switch`、系统状态栏图标未随浅/深色主题联动。

## What Changes
- **X11 / DXVK / Unity 稳态出画（`:core-runtime` + `:core-vn`）**：
  - 修复 `SyncExtension.awaitFence` 持锁死锁（改为 `wait`/`notifyAll` + 有界超时）并补齐 `PresentExtension` `QueryCapabilities`（opcode 4）；
  - 优化 DXVK 与 Unity 启动管线（为 Unity 注入安全非独占窗口参数避免 `Exclusive FS` 握手挂死、补充 `DXVK_ASYNC=1` 与 `WRAPPER_LOG_LEVEL=info,error` 及扩展黑名单〔注：`v0.2.1` 初版曾误设 `debug`，已于 `v0.2.2` 反汇编 `libvulkan_wrapper.so` 后依 D5 纠偏为 `info,error`〕、引导并支持 Adreno 系统驱动优先稳态 `DXVK 1.11.1 Sarek`）。
- **零妥协 Wine 启动提速（`:core-runtime` + `:core-vn`）**：
  - 智能温热 `wineserver` 常驻池：正常退出仅清理游戏与 X11 客户进程，保留同签名 `wineserver` 短时温热复用（签名变更或异常崩溃立即干净重启并重刷注册表，保证零脏状态）；
  - 冷启动无损瘦身：`winemenubuilder.exe=d`、禁用离线无关打印/时钟服务、`fonts.conf` 内容未变不覆写保留 `fontconfig` 缓存、`TranslatorPreset.COMPATIBILITY` 启用 `BIGBLOCK=1`/`CALLRET=1`/`FASTNAN=1` 同时保留 `STRONGMEM=1`/`SAFEFLAGS=2`/`BOX64_UNITYPLAYER=1` 稳定兜底、异步大缓冲日志写入绝不阻塞 Wine 管道。
- **诊断体系强化（`:core-runtime` + `:core-vn` + `:app`）**：
  - 全量保留既有 X-Ray 诊断，并新增 `# Timing:` 阶段耗时打点、`Sync/Present/DRI3/GPUImage` 细粒度遥测、`PeIconExtractor` 失败原因日志，以及设置页「诊断日志统计与手动一键清空」。
- **合规标准 Wine 虚拟光驱（`:core-runtime` + `:app`）**：
  - Room `v2 → v3` 无损迁移新增 `mountVirtualCdRom`，单游戏详情页提供「映射为虚拟光驱（E:）」开关，按标准 Wine `dosdevices/e:` + `Software\Wine\Drives "e:"="cdrom"` 挂载游戏目录（关闭即清理，绝不含 DRM 绕过逻辑）。
- **全量前端 UI/UX 核查与精修（`:app`）**：
  - 修复透明 `Scaffold` `contentColor` 缺失、统一三页顶栏层级、联动 `MainActivity` 状态栏深浅图标；
  - 彻底消除全 App 按钮难看折行与挤压（底座页、设置页、详情页、删除弹窗、存档管家、书架卡片徽章、游戏内悬浮胶囊）。

## Impact
- 升级 `versionCode = 8`, `versionName = "0.2.1"`，从 `v0.1.5` 或 `v0.2.0` 原位覆盖安装均可无损迁移 Room 数据库并保留黄金底座。
