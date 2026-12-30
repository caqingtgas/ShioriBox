# native-webview-runtime Specification

## Purpose
定义 ShioriBox 统一书架双轨运行架构中的内置原生 Android WebView 轻运行舱能力，涵盖纯 JVM 只读 Electron `app.asar` 解析与零复制切片、网页内核作品自动分流与原生插件回落、严格同源本地资产服务，以及与书架、悬浮控条、首帧封面和 `.vnsave.zip` 跨设备存档的无缝融合。

## Requirements

### Requirement: 纯 JVM 只读 Electron `app.asar` 索引与网页内核作品探测
`:core-vn` MUST 在纯 JVM 零 Android 依赖环境下提供 `AsarArchiveReader` 与 `WebGameDetector`：对明文 HTML5、TyranoScript、RPG Maker MV/MZ（`www/index.html`）以及标准非加密 Electron（`resources/app.asar`）作品进行只读探测并识别入口 HTML，解析 Chromium Pickle 头与 UTF-8 JSON 目录表时 MUST 实施有界内存防护且绝不整包解压到磁盘；当检测到原生 `.node` 扩展、加密或损坏头部、缺失有效入口 HTML 时，MUST 标记 `requiresWindowsFallback = true` 并给出中文回落原因。

> 验真状态：已通过 `:core-vn:test`（`WebGameTest`）纯 JVM 单元回归验证；物理骁龙手机与实体安卓平板实机运行待用户升级 `v0.4.0` 后补验。

#### Scenario: 探测标准非加密 Electron `app.asar` 作品可进入轻运行舱
- **WHEN** `WebGameDetector.probe` 扫描包含合法非加密 `resources/app.asar`、有效入口 `index.html` 且不含 `.node` 原生模块的目录
- **THEN** 返回 `WebGameKind.ELECTRON_ASAR`、`canRunInNativeWebView = true`、`requiresWindowsFallback = false`，且磁盘不产生任何 `app.asar` 解包残留

#### Scenario: 命中 `.node` 原生扩展或加密封包时自动回落 Windows 兼容层
- **WHEN** `AsarArchiveReader.inspectIndex` 在 `app.asar` 目录树中检测到 `.node` 二进制模块或加密/损坏 Pickle 头
- **THEN** 返回 `canRunInNativeWebView = false` 与 `requiresWindowsFallback = true`，默认运行轨道自动回落至 `LaunchTrack.WINDOWS_WINE`

### Requirement: 严格同源本地资产服务与内置 WebView 轻运行舱
`:core-runtime` 与 `:app` MUST 提供 `WebVnAssetServer` 与 `WebVnGameActivity`：将本地游戏目录或 `AsarArchiveReader.openEntrySlice` 切片以零全量解包流式方式映射至固定严格同源虚拟域 `https://appassets.shioribox.local/`（校验路径规范化防止目录穿越，支持视频/音频 `Range` 请求），并由 Android 原生 WebView 承载全屏游玩；双轨共享统一书架条目、贴边「栞」悬浮栏、返回手势拦截与退出二次确认、以及退游自动首帧封面捕获；详情页排障抽屉 MUST 支持单作品在 `NATIVE_WEBVIEW` 与 `WINDOWS_WINE` 间手动互切。

> 验真状态：已通过 `:core-runtime` 与 `:app` 单元及隔离测试；物理骁龙手机与实体安卓平板实机游玩体验待升级 `v0.4.0` 后补验。

#### Scenario: 原生 WebView 轻运行舱流式加载并拒绝路径穿越
- **WHEN** `WebVnAssetServer` 分别处理合法资源请求 `https://appassets.shioribox.local/www/index.html` 与恶意穿越请求 `https://appassets.shioribox.local/../../etc/hosts`
- **THEN** 前者返回 200 及正确 MIME 类型与流式内容，后者被拦截返回 403/404 且不读取游戏根目录以外任何文件

#### Scenario: 玩家在详情页排障抽屉手动切换网页作品轨道
- **WHEN** 某网页内核作品在轻运行舱出现兼容性异常，玩家在详情页「遇到运行问题？」抽屉将运行方式切为「Windows 兼容层」
- **THEN** 作品配置以 `launchTrackSource = MANUAL` 持久化，下次启动走 Windows 兼容层且不被自动扫描覆盖

### Requirement: 原生 WebView 轻运行舱存档持久化与 `.vnsave.zip` 跨设备互通
系统 MUST 通过 `WebVnSaveBridge` 将轻运行舱内游戏的 `localStorage` 与本地存档数据持久化镜像至 `filesDir/web_saves/<workKey>/`，并作为 `SaveRootType.WEBVIEW_DATA` 纳入统一存档管家，支持一键导出与跨设备安全导入恢复。

> 验真状态：服务端与运行时单元回归已通过；物理手机与实体安卓平板跨端互通待真机补验。

#### Scenario: 导出并恢复轻运行舱作品的 `.vnsave.zip` 存档
- **WHEN** 玩家在轻运行舱保存进度后触发「导出存档」，随后在另一设备导入该 `.vnsave.zip`
- **THEN** 存档包包含 `WEBVIEW_DATA` 根类型条目与 SHA-256 清单，导入后自动先备份旧进度并完整恢复至目标设备的 `web_saves/<workKey>/` 与 WebView 存储

### Requirement: 原生 WebView 轻运行舱双轨一致键盘、鼠标与 5 模式快进派发
`WebVnGameActivity` 与 `WebVnInputDispatcher` MUST 与 Windows 兼容层保持一致的视觉小说操控体验：统一支持全部 5 种 `FastForwardMode`（`CTRL`/`SHIFT`/`TAB` 按住、`ENTER` 连发、`RAPID_TAP` 画面连点，并按单作品持久化至 Room `v5`）、26 枚 `VirtualPcKey`（含可锁 `Ctrl`/`Shift`/`Alt` 修饰键与 `F1–F12`）及 5 项 `VirtualMouseAction` 鼠标补充动作；在失焦、切后台、弹窗或退出时 MUST 100% 自动释放按住态与连发任务防止卡键；轻运行舱共享升级版贴边「栞」悬浮条、可选左右黑边拇指快捷栏（自动隐去仅限桌面指针的「悬停」按钮）与底置折叠 PC 功能小键盘。

> 验真状态：已通过 `WebVnInputDispatcherTest` 单元回归、Chromium 106 段 JS 隔离实调与 `V044ControlsScreenshotTest` 视口检验；物理手机与实体平板实机操控体验待用户升级 `v0.4.4` 实机补证。

#### Scenario: 轻运行舱按作品偏好执行 5 模式快进并在失焦时自动释放防卡键
- **WHEN** 玩家在原生 WebView 轻运行舱中开启 `Ctrl 按住` 或 `Enter 连发` 快进，随后切出应用或打开系统对话框
- **THEN** `WebVnInputDispatcher` 按所选模式向页面派发对应 `KeyboardEvent` 或点击事件，失焦/暂停时立即派发释放事件并停止连发计时器，不遗留卡键

#### Scenario: 轻运行舱界面自动隐藏「悬停」键并完整提供黑边快捷栏与 PC 功能小键盘
- **WHEN** 玩家在原生 WebView 轻运行舱展开「栞」悬浮条、开启左右黑边快捷栏或展开 PC 功能小键盘
- **THEN** 悬浮条与黑边快捷栏自动隐去 Windows 专属「悬停」键，其余 `Esc`/`右键`/`功能键`/`快进`/`回看` 及 26 PC 键与 5 鼠标动作均正常派发至网页视觉小说引擎
