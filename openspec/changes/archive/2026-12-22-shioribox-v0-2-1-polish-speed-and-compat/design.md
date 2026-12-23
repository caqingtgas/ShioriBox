# Design: ShioriBox v0.2.1 Architecture & Safety Invariants

## 1. 智能温热 `wineserver` 常驻池与零脏状态不变量
- **温热签名（`WarmServerSignature`）**：完整覆盖所有会影响离线注册表/驱动器/容器态的字段：
  `useArm64Ec`, `effectiveLocale`, `effectiveRenderer`, `virtualDesktop`, `safeResolution`, `mountVirtualCdRom`, `cdRomTargetDir (if mounted)`, `videoSafeMode`。
- **退出策略**：
  - 若游戏正常退出或用户点击「安全退出」（且无 X11/SHM 清理超时），仅终止游戏进程树与 X11 客户端进程（如 `explorer.exe`、`tabtip.exe`），向温热 `wineserver` 发送轻量存活保活（首次由 `wineserver -p=180` 启动，超时 180 秒自动退出不占常驻内存），并记录 `warmServerSignature`；
  - 若游戏异常退出（非用户停止且 `exitCode != 0`）或启动前发现签名变化 / `wineserver` 已不存在 / 显式调用 `shutdownWarmWineServer()`，立即走完整 `cleanupStaleWineProcesses()` + `clearStaleWineTmpSockets()`，确保 `user.reg`/`system.reg` 离线补丁 100% 生效且永不残留脏进程。
- **`fonts.conf` 缓存保活**：`writeTextIfChangedNoFollow` 仅在文件内容真正变化时原子写入，保持 `mtime` 稳定使 `fontconfig` 复用磁盘缓存。

## 2. X11 `Sync` / `Present` / Unity DXVK 出画加固
- **`SyncExtension.awaitFence`**：以 `synchronized (fences)` 配合 `fences.wait(remainingMs)` 替代死循环忙等；`setTriggered`、`triggerFence`、`destroyFence` 均调用 `fences.notifyAll()`；单次等待设安全上限（如 2,000ms）防单个异常客户端拖死整条 X11 线程，并将超时写入 `XServerTelemetry`。
- **`PresentExtension`**：新增 `QUERY_CAPABILITIES = 4`（跳过 4 字节 windowId 后返回标准 32 字节回复，`capabilities = 0`）。
- **Unity & DXVK**：
  - 对 `engineId == "unity"` 在安全窗口模式下自动附带 `-popupwindow -screen-fullscreen 0`（除非用户已在虚拟桌面或明确关闭），避免 Unity 抢占 `Exclusive FS: 1` 导致交换链挂死；
  - 启用 `DXVK_ASYNC=1` 与 `DXVK_GPLASYNCCACHE=1` 缓解首帧着色器卡顿；在 `verboseDiagnostics` 模式下将 `WRAPPER_LOG_LEVEL` 设为真实受支持的 `info,error`（注：`v0.2.2` 反汇编 `libvulkan_wrapper.so` 证实其仅识别 `info,error,shader,validation,bcn`、不识别 `debug`，故按决策锁 D5 纠偏，并配合 `WRAPPER_EXTENSION_BLACKLIST=VK_EXT_swapchain_maintenance1;VK_KHR_present_id`），完整记录 Adreno 系统驱动扩展协商详情；
  - 为 `CrashDoctorEngine` 新增 `vulkan-null-pnext` / `unity-dxvk-blackscreen` 与 `cdrom-missing` 规则（指引玩家开启 Sarek 或虚拟光驱）。

## 3. 合规标准 Wine 虚拟光驱（`E:`）
- 仅使用 Wine 标准盘符语义：`dosdevices/e:` 符号链接指向经过 canonical 校验的游戏根目录 + `system.reg` `[Software\Wine\Drives]` `"e:"="cdrom"`。
- 当 `mountVirtualCdRom == false` 时，删除 `dosdevices/e:` 符号链接并从 `system.reg` 删除 `"e:"` 值。

## 4. 全量前端排版与对比度契约
- `ShioriAppRoot`：`Scaffold(containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground)`；
- `MainActivity`：用 `SideEffect` / `DisposableEffect(useDark)` 同步 `enableEdgeToEdge(statusBarStyle = ..., navigationBarStyle = ...)`，确保深浅主题下状态栏文字图标均清晰可见；
- 所有操作按钮采用单行紧凑内边距（`contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)`、`maxLines = 1`、`softWrap = false`、`overflow = TextOverflow.Ellipsis`），360dp 窄屏下按钮文字零难看换行。
