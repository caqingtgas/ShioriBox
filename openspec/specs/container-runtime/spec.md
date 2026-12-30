# container-runtime Specification

## Purpose
定义 ShioriBox 精炼 MIT CMOD Bionic 容器运行时、双 Wine 路由、SHA-256 校验的在线/离线组件安装器，以及开源 LAV Filters 视频解码与无损 OP 安全模式。

## Requirements

### Requirement: 精炼 Bionic 运行时内核与原生库编译
系统 MUST 基于 MIT `Winlator-CMOD` 裁剪独立 `:core-runtime` 模块（将巨石编排/管理类拆分为高内聚平级类，消除 15 MB ART 编译堆单 lambda），经 NDK CMake 编译 `arm64-v8a` `libwinlator.so`（含 `adrenotools`）、`libvnlocale.so` 与 `libvnzstd.so`；`CMakeLists.txt` MUST 增补 `-Wl,-z,common-page-size=16384`，全部自有 `.so` 满足 Android 16 16 KiB `LOAD >= 0x4000` 与非空 `GNU_RELRO` 隔离（`targetSdk = 28`）；外部组件优先切换 16 KiB 上游构建并如实标注真 16 KiB 内核支持态。

#### Scenario: 在限制内存环境下完成 `:core-runtime` NDK 与 AAR 构建
- **WHEN** 在 Android NDK 27 + CMake 3.22.1 环境下执行单路限内存 Gradle 构建并对最终签名 APK 执行 `llvm-readelf -lW` 校验
- **THEN** 全部自有 `arm64-v8a` `.so` 均满足 16 KiB `LOAD` 对齐、`-Wl,-z,common-page-size=16384` 与非空 `GNU_RELRO` 隔离，且不包含任何 VR/OpenXR 原生依赖

### Requirement: SHA-256 强校验的在线下载与离线底座包导入
系统 MUST 在 `RuntimeCatalog` 维护 19 项运行时组件（18 项纯开源 + 1 项可选专有 DirectX 9.0c），全部 URL 100% 锁定固定 Git Commit SHA 或 Release Tag（零 `/main/`/`/master/` 浮动链接）并强校验 64 位 SHA-256；支持一键在线拉取与 `.shioripack v3` 离线导入，解压与软链防穿越；并经纯 JVM `RuntimeNoticesConsistencyTest` 锁死 `RuntimeCatalog`、`THIRD_PARTY_NOTICES.md`、`app/src/main/assets/THIRD_PARTY_NOTICES.txt` 三源一致。

#### Scenario: 校验失败拒绝污染容器
- **WHEN** 在线或离线组件文件校验和与清单声明不符
- **THEN** 安装器中止解压、清理临时 `.part` 文件并向 UI 返回可读的校验失败原因，已有可用底座保持不受破坏

#### Scenario: 三源开源归属与固定源单测门禁拦截漂移
- **WHEN** 运行 `:core-vn:test` 中的 `RuntimeNoticesConsistencyTest`
- **THEN** 验证全部 18 项开源组件 URL 均无浮动 `/main/`/`/master/` 分支，且其 ID、版本、URL、SHA-256 与许可在 `RuntimeCatalog`、`THIRD_PARTY_NOTICES.md` 与 `THIRD_PARTY_NOTICES.txt` 中完全一致

### Requirement: 音视频解码恢复与无损 OP 视频安全模式
系统 MUST NOT 硬编码禁用 `PROTON_VIDEO_CONVERT`/`PROTON_AUDIO_CONVERT`/`PROTON_DEMUX`；模板首次初始化时 MUST 用 32 位 `regsvr32.exe /s` 真实注册激活开源 `LAVFilters`（`LAVSplitter`/`LAVVideo`/`LAVAudio`）并配置 WMV9/WMA 软解与注册印戳；重做无损“OP 视频安全模式”，严禁禁用 `mfplat`（保护 22 个 `xaudio2`/`xactengine` 音频模块）或孤立切断 `winegstreamer` 致崩/自旋，注入 `winedbg.exe=d`，不改删原视频文件，并将媒体/LAV/字体版本纳入 `WarmServerSignature`。

> 验真状态：单测与隔离逻辑已通过；物理手机实机 `LAVFilters` 播片与无毒安全模式待升级 `v0.4.0` 后补验。

#### Scenario: 开启单游戏 OP 视频安全模式
- **WHEN** 用户对某款片头黑屏的游戏开启“视频安全模式”并重新启动
- **THEN** 启动器不禁用 `mfplat`、不诱发 `0x80000100` 延迟加载崩溃或 71.5s 自旋，游戏音频正常且目录内原始 `.wmv`/`.mpg`/`.mp4` 文件保持字节级原样不动

#### Scenario: 模板初始化真实注册 LAV Filters 并生效播片
- **WHEN** 首次初始化 WoW64 或 ARM64EC 模板且已安装 `lavfilters-0.79.2-x86`
- **THEN** 系统执行 32 位 `regsvr32.exe /s` 注册 `LAVSplitter.ax`、`LAVVideo.ax`、`LAVAudio.ax`，写入 WMV9/WMA 软解优先级并记录注册印戳，DirectShow 解码链路真实命中 LAV Filters

### Requirement: DXVK 全布局部署与 `dxgi`/`d3d11` 同源一致性保障
系统 MUST 在部署 DXVK 组件（`dxvk-2.4.1`、`dxvk-1.11.1-sarek` 等）时同时支持 `x64`/`x32` 与 `system32`/`syswow64` 两种目录结构，完整复制存在的 `d3d8`、`d3d9`、`d3d10`、`d3d10_1`、`d3d10core`、`d3d11`、`dxgi` 至对应架构系统目录，同步将 `[Software\Wine\DllOverrides]` 写入 `user.reg` 并在 `WINEDLLOVERRIDES` 中启用严格 `dxgi=n`、`*dxgi=n`、`d3d11=n`、`*d3d11=n`（防止 `d3d11` 走 DXVK 而 `dxgi` 静默回退 Wine 内置版），同时配置可写的 `DXVK_STATE_CACHE_PATH`。切换回 `WINED3D` 时 MUST 恢复内置符号链接并将对应注册表覆写复位为 `builtin`（保留用户启用的同目录外挂补丁）。

#### Scenario: 同时兼容 `x64/x32` 与 `system32/syswow64` DXVK 包结构
- **WHEN** 分别安装 `x64/x32` 布局的 DXVK 2.4.1 与 `system32/syswow64` 布局的 DXVK Sarek 并准备启动环境
- **THEN** 两种布局均将 64 位与 32 位 `d3d11.dll`、`dxgi.dll` 准确写入 `system32/` 与 `syswow64/`，`user.reg` `[Software\Wine\DllOverrides]` 与 `WINEDLLOVERRIDES` 均强制 `dxgi` 与 `d3d11` 为 native

### Requirement: Chromium / Electron 视觉小说软件合成安全启动与 X11 色深兼容
系统 MUST 对命中 `isChromiumBasedEngine` 且开启软件合成兼容模式（默认开启）的视觉小说在启动命令中自动附加 `--no-sandbox --disable-gpu --disable-gpu-compositing --disable-gpu-sandbox`，避开 Wine + Mesa Zink 独立 GPU 进程崩溃与黑屏；同时 X11 `DrawRequests.copyArea` MUST 兼容 24 位与 32 位 `Drawable` 互拷而不抛 `BadMatch`。

#### Scenario: 启动 TyranoScript / Electron 视觉小说
- **WHEN** 启动 `engineId = "tyrano"` 或含 `chrome_elf.dll` 的游戏且处于默认软件合成兼容模式
- **THEN** 生成的 Wine 启动命令包含 `--no-sandbox`、`--disable-gpu`、`--disable-gpu-compositing` 与 `--disable-gpu-sandbox`

#### Scenario: X11 `CopyArea` 在 32 位与 24 位 Drawable 间拷贝
- **WHEN** 客户端请求将 depth=32 的 Drawable 拷贝至 depth=24 的窗口 Drawable
- **THEN** `DrawRequests.copyArea` 正常完成像素拷贝而非抛出 `BadMatch`

### Requirement: X11 `Sync` 栅栏无死锁等待与 `PresentQueryCapabilities` 协议兼容
系统 MUST 保证 `SyncExtension.awaitFence` 不在持有锁时死循环空转，而是通过单客户端异步暂停/恢复与 `eventfd` 唤醒（含超时保护）安全响应 `setTriggered`/`triggerFence`/`destroyFence`；`PresentExtension` MUST 支持 `QUERY_CAPABILITIES`（minor opcode 4）并返回标准 32 字节 X11 回复而非 `BadImplementation`。

#### Scenario: 多线程触发与等待 X11 Sync Fence 不死锁
- **WHEN** 一个客户端线程调用 `awaitFence` 等待尚未触发的 Fence，另一线程随后调用 `setTriggered` 触发该 Fence
- **THEN** 等待线程被及时唤醒并正常完成，不发生持锁死锁

#### Scenario: 客户端查询 Present 能力（opcode 4）
- **WHEN** Vulkan WSI / Mesa 客户端向 `PresentExtension` 发送 minor opcode `4`（`QueryCapabilities`）
- **THEN** 服务端返回标准 32 字节成功回复而非 `BadImplementation`

### Requirement: 嵌入式 X11 标准焦点协议与单调服务器时钟
嵌入式 XServer MUST 完整支持标准焦点协议：`WindowRequests.setInputFocus` 正确解析目标 `windowId`、基于单调时钟 `XServerClock` 发送合规非零时间戳的 `WM_TAKE_FOCUS`、发送标准 32 字节 `FocusIn`/`FocusOut` 与 ICCCM `ClientMessage`、在子窗口销毁或换父后优先向 owner 归还焦点，并向 `user.reg` 写入 `Software\Wine\X11 Driver` `UseTakeFocus=N`。

#### Scenario: 主窗口与所属弹窗间焦点流转
- **WHEN** 用户点击主窗口或其 Vulkan 子表面，随后弹出并关闭带 `window_group` 的对话框
- **THEN** XServer 向上聚焦主应用并发送标准 `FocusIn`/`FocusOut` 事件，弹窗关闭后焦点自动归还 owner 窗口，不产生悬空窗口 ID

### Requirement: 零妥协 Wine 温热复用、无损冷启瘦身与标准虚拟光驱挂载
系统 MUST 在不削减诊断能力与不丢失配置隔离的前提下，支持同配置签名的 `wineserver` 短时温热复用（`--persistent=180`）与冷启动无损瘦身（包括 `winemenubuilder.exe=d`、离线无用服务按需启动 `Start=3`、`fonts.conf` 内容未变保活 `mtime` 与高效稳态 Box64 兼容档）；同时 MUST 支持单游戏标准 Wine 虚拟光驱挂载（`dosdevices/e:` 带 `.shiori_virtual_cdrom_e` 归属保护指向游戏目录，并在 `system.reg` 写入 `[Software\Wine\Drives] "e:"="cdrom"`，关闭时自动清理，零 DRM 绕过逻辑）。

#### Scenario: 同签名连续启动复用温热容器，切换配置自动冷重启
- **WHEN** 两场游戏具有完全一致的容器签名（运行时、区域、渲染器、虚拟桌面、分辨率、虚拟光驱、视频安全模式、FEX 组件态）且温热 `wineserver` 存活
- **THEN** 第二场启动跳过离线注册表重写与后台冷启，并记录 `warmServerHit=true`；一旦任一签名字段变更，则自动执行完整清理并重写注册表

#### Scenario: 开启与关闭单游戏标准 Wine 虚拟光驱
- **WHEN** 某作品开启 `mountVirtualCdRom = true` 启动，随后另一作品以 `mountVirtualCdRom = false` 启动
- **THEN** 前者在容器创建指向游戏目录的 `dosdevices/e:` 符号链接并写入 `"e:"="cdrom"`，后者自动移除 `dosdevices/e:` 与对应注册表键值

### Requirement: Unity 窗口安全参数与 `libvulkan_wrapper.so` 实测约束（D5）
系统 MUST 在启动 `engineId == "unity"` 作品时附带安全非独占窗口参数（含 `-force-gfx-direct -force-d3d11-singlethread` 与 Mono 安全 Box64 档），在 DXVK 环境下启用 `DXVK_ASYNC=1` 与单令牌分号黑名单 `WRAPPER_EXTENSION_BLACKLIST=VK_EXT_swapchain_maintenance1;VK_KHR_present_id`，并在详细诊断模式下设置受 `libvulkan_wrapper.so` 实测识别的 `WRAPPER_LOG_LEVEL=info,error`（仅认 `info,error,shader,validation,bcn`，严禁传 `debug`）与全阶段 `# Timing:` 耗时打点，异步缓冲写盘不阻塞进程输出管道。

#### Scenario: 启动 Unity + DXVK 作品并遵守 Wrapper 日志与黑名单约束
- **WHEN** 以详细诊断模式启动 Unity 视觉小说
- **THEN** 启动命令包含非独占与单线程 D3D11 参数，环境包含 `DXVK_ASYNC=1`、`WRAPPER_EXTENSION_BLACKLIST=VK_EXT_swapchain_maintenance1;VK_KHR_present_id` 与 `WRAPPER_LOG_LEVEL=info,error`，会话日志包含 `# Timing:` 阶段耗时汇总

### Requirement: Proton ARM64EC + FEXCore 2605 双路线协同与驱动重链（D6）
系统 MUST 在 `Proton Wine 11.0-7 ARM64EC` 与 `FEXCore 2605` 双齐备时激活 ARM64EC 路线，放行包内合法相对符号链接并补全 `+x`，注入正确拼写的 `FEX_SMCCHECKS=mtrack`；仅在 `virtualDesktop == true` 时注入 `WINE_NO_DUPLICATE_EXPLORER=1`，无虚拟桌面下 MUST 从子进程环境显式清除该键；ARM64EC 与 WoW64 各自运行于独立模板与按作品隔离前缀中，根除共享前缀跨架构驱动重链与 `Wow64` 注册表来回覆写串扰。

> 验真状态：双模板隔离与独立前缀已通过单元与隔离测试；物理手机实机体验待升级 `v0.4.0` 后补验。

#### Scenario: ARM64EC 与 32 位 WoW64 双向无缝互切
- **WHEN** 用户先以 ARM64EC + FEXCore 启动 64 位或跨进程注入作品，随后切至 WoW64 + Box64 启动 32 位经典作品
- **THEN** 两者分别挂载各自独立模板与作品可变前缀，不改写对方 `system32/drivers/*.sys` 与 `Wow64` 注册表，不发生 `c0000142` 加载失败或无虚拟桌面 `explorer.exe` 秒退

### Requirement: `wineserver` 无损注册表落盘与保守 Box64 守护配置（D4 · 手机真机已验真）
`WarmWineServer.stopAll` MUST 先发 `-k15`（`SIGTERM -> flush_registry()`）并轮询确认退服与 POSIX 锁释放后再清扫残留客户端；兜底路径确认服务端锁释放前不批清客户端，超时强杀显式标非无损；Box64 `wineserver` 启用保守 DynaRec，`sessionHelpers` 包含 `conhost.exe`/`winedbg.exe`/`winemenubuilder.exe`，`headless` 包含 `svchost.exe` 且修复 Box64 系统服务误判；注册表工具退出强制冷落盘，严禁退回 `-k9`/裸 `-k`。

#### Scenario: 注册表工具退出时安全写盘且不触发 Box64 `wineserver` 崩溃
- **WHEN** 可执行注册表辅助工具写入键值后退出并触发 `WarmWineServer.stopAll`
- **THEN** 停服流程先向 `wineserver` 发送 `-k15` 触发原子 `flush_registry()` 并确认锁释放与 `.reg` 写盘，再清扫残留后台服务，注册表写入持久保留

#### Scenario: `conhost.exe` 归类为 `sessionHelpers` 且 `svchost.exe` 不滞留黑屏
- **WHEN** 子游戏退出后仅余 `svchost.exe`、`conhost.exe` 或 `winedbg.exe`
- **THEN** 进程监控正确识别游戏主进程已结束并触发标准退服，不再滞留黑屏等待

### Requirement: Debug 诊断探针只读无侵入与 D4/D5/D6/Unity 不变量隔离
向运行时层新增的 5 维诊断探针（画布缩略与黑屏率采样、X11 窗口树只读转储、分时运行态心跳、SELinux `/proc` 读错显式化、`.reg` 前后段只读比对与现场快照）MUST 严格保持只读无副作用、单次采样有界耗时与异常隔离，且 MUST NOT 修改既有 D4（`WarmWineServer.stopAll` 先 `-k15` 退服再清客户端及 Box64 `wineserver` 保守 DynaRec）、D5（`WRAPPER_LOG_LEVEL=info,error` 与分号黑名单）、D6（ARM64EC/FEXCore 驱动重链与无虚拟桌面约束）以及 Unity 启动参数。

#### Scenario: 诊断采样异常或关闭时零影响容器启停核心行为
- **WHEN** 心跳、画布采样或 `.reg` 对比过程中发生 I/O 或权限异常，或关闭详细诊断
- **THEN** 异常被局部吞并并记入诊断摘要，不中断游戏进程，不改变 `WarmWineServer.stopAll` 先 `-k15` 后清客户端的执行顺序、Box64 参数与 Unity 启动命令行

### Requirement: 异步 X11 输入派发与写超时断连防 ANR（`v0.2.11` · 手机真机已验真）
`XServer` 的 `injectPointer*` 与 `injectKey*` MUST 迁离 Android 主线程，经 256 容量单线程有界异步派发器执行（尾端移动合并、键鼠按键严格 FIFO）；底层 `xconnector_epoll.c` MUST 对已接受客户端配置 `SO_SNDTIMEO = 1000ms` 并使用 `MSG_NOSIGNAL` 发送，写超时或断管时异步断开僵死连接而不阻塞主线程。

#### Scenario: 后端 X11 客户端僵死时前台触控与返回键不发生 ANR
- **WHEN** 某 Wine 客户端停止读取 X11 socket 而用户持续触屏或退出游戏
- **THEN** 输入派发在后台异步处理并在 1000ms 写超时后安全断开僵死客户端，主线程保持响应无 ANR

### Requirement: 合规按需 DirectX 9.0c 统一组件与纯被动双架构提取（D1 · `v0.2.12` 手机真机已验真）
可选组件 `directx9-jun2010` MUST 以 D1 合规方式并入 `RuntimeCatalog` 可选清单（仓库、APK 与 `.shioripack` 均零内置、零再分发）：仅在用户主动触发时直连微软官方 CDN 下载并强校验固定 SHA-256（支持合作式实时取消）或经统一「导入离线包」识别本地文件，由内置 `cabextract` 纯被动非执行提取 31 种 / 62 个双架构原生 `d3dx9_24..43` + `d3dcompiler_33..43` DLL，按 PE 架构分流并自动写入 `=n,b` 覆写，同时 `.shioripack` 原子拒绝打包非开源组件。

#### Scenario: 用户按需拉取 DirectX 9.0c 并保护 `.shioripack` 开源纯净性
- **WHEN** 用户在底座页点击下载 DirectX 9.0c，随后导出 `.shioripack` 离线包
- **THEN** 客户端直连微软官方地址并校验 SHA-256 后被动提取 62 个双架构原生 DLL 启用 `=n,b` 覆写，而 `.shioripack` 拒绝包含该专有组件

### Requirement: 32 位 WoW64 DXVK 显存映射修复、`cnc-ddraw` 托管 GDI 与 Zink/WineD3D 补齐（`v0.2.13` 待手机真机验真）
系统 MUST 解除 32 位 WoW64 环境下 `WRAPPER_DISABLE_PLACED=1` 与 `BOX64_MMAP32=0` 互斥（不影响 64 位 Unity DXVK 与 Zink）；部署 `CNC_DDRAW` 时 MUST 生成/覆写托管 `syswow64/ddraw.ini`（强制 `renderer=gdi` 并保留其余兼容项、设置 `CNC_DDRAW_CONFIG_FILE` 并纳入温热签名与字节一致性校验）；默认补齐 `ZINK_DESCRIPTORS=lazy`、`ZINK_DEBUG=compact`、`MESA_SHADER_CACHE_*` 与仅 `WINED3D` 注入的 `WINE_D3D_CONFIG`。（手机真机图形表现待补验。）

#### Scenario: 32 位 DDraw 与 DXVK 作品分别应用托管 GDI 与 32 位安全显存映射
- **WHEN** 分别启动 `CNC_DDRAW` 路线与 32 位 WoW64 `DXVK` 路线视觉小说
- **THEN** `CNC_DDRAW` 强制生效 `renderer=gdi` 托管 `ddraw.ini`，32 位 `DXVK` 不注入冲突高地址映射标志且 64 位 Unity 路径保持原样

### Requirement: 已验签云端兼容规则热更叠加与开源许可动态合并
`RuntimeCatalog` 与容器运行环境策略（如环境变量覆写、`ddraw.ini` 兼容参数）MUST 支持在内置基线之上叠加经 ECDSA P-256 验签的云端声明式热更层：热更组件指针 MUST 严格校验 `https://`、锁定公开受信任主机白名单与 64 位 SHA-256，严守 D1（专有组件零内置、`.shioripack` 原子拒绝打包非开源组件）与 D4/D5/D6 硬不变量；应用内开源许可展示 MUST 动态合并内置 `THIRD_PARTY_NOTICES.txt` 与当前生效热更组件归属声明。

> 验真状态：热更策略消费与开源许可动态合并已通过单元测试并在 `#2026122502` / `#2026122601` 验证；非 `DIRECTX9` 开源组件公开受信任主机白名单硬校验及 `upstreamUrl` 字段归入 `v0.4.0` 补齐。

#### Scenario: 热更升级开源组件指针并同步展示开源许可归属
- **WHEN** 已验签云端规则包更新某开源运行时组件版本号、公开白名单 HTTPS URL、SHA-256 与许可证元数据
- **THEN** 「底座」页按新指针下载并校验 64 位 SHA-256，应用内「开源许可」页同步展示该热更组件的许可证与上游来源声明

#### Scenario: 热更组件指针命中非白名单域名或试图将专有组件标为可打包时被拦截
- **WHEN** 规则包包含未列入公开主机白名单的 URL 或缺少合法 64 位 SHA-256
- **THEN** 运行时目录拒绝加载该组件条目并安全回退内置目录定义，同时保持 D4/D5/D6 与 `.shioripack` 开源纯净性不受破坏

### Requirement: 双架构干净模板、按作品轻隔离 Prefix 与双引擎按需补装
系统 MUST 淘汰单共享 `prefix/default/.wine`，建立两套隔离只读基础模板 `prefix/templates/{arm64ec,wow64}/.wine/`（自有 `.shiori_template_meta.json` 标记完备）与每作品独立可变前缀 `prefix/games/<workKey>/<arch>/.wine/`（独立持有 `.reg`、`dosdevices`、`users` 与覆写，严禁对可写文件建立硬链接）；Proton/Box64/FEX/Turnip/字体存放在独立 `filesDir/runtimes/` 不受 `imagefs` 重装影响；基础底座齐备且任一完整引擎栈（`ARM64EC + FEXCore` 或 `WoW64 + Box64`）已装即满足 `isReadyToLaunch = true`，备用引擎按需补装。

> 验真状态：已通过 `:core-runtime` 单元测试；物理手机与实体平板实机体验待升级 `v0.4.0` 后补验。

#### Scenario: 双作品分别使用 ARM64EC 与 WoW64 互不串扰
- **WHEN** 作品 A 在 `prefix/games/workA/arm64ec/.wine/` 写入驱动与区域设置，随后作品 B 在 `prefix/games/workB/wow64/.wine/` 修改 DLL 覆写与注册表
- **THEN** 两部作品的可变注册表、外挂覆写与用户存档完全物理隔离，互不覆盖且无需跨架构热重链

#### Scenario: 仅安装主力 ARM64EC + FEXCore 栈即可直接启动对应作品
- **WHEN** 设备已安装基础容器、开源字体、图形栈与 `ARM64EC + FEXCore`（未安装 Box64）
- **THEN** `RuntimeInstallStatus.hasArm64EcStack == true` 且 `isReadyToLaunch == true`，ARM64EC 作品可直接启动；打开需 WoW64 的作品时清晰引导一键补装 WoW64 + Box64 栈

#### Scenario: 重装 `imagefs` 不抹除 `runtimes/` 中已装 Proton 与字体
- **WHEN** 用户重新安装或升级 `bionic-imagefs`
- **THEN** `filesDir/runtimes/` 下的 `proton-arm64ec`、`proton-x86_64`、开源多字体族与 Turnip 完好无损

### Requirement: DRI3 硬件零拷贝直绑 EGLImage 与 Turnip HAL 智能驱动路由
系统 MUST 升级 16 KiB 对齐修复版 `wrapper-gamenative-20261212.tzst` 与 `adrenotools-turnip26.0.0_R8.tzst`：受支持 Adreno 6xx/7xx 且已装 Turnip（`AUTO`/`TURNIP`）注入 `ADRENOTOOLS_*` 激活 HAL，不兼容或未装自动回退 `SYSTEM`；`DRI3Extension` 区分逻辑尺寸与硬件 stride，满足整帧 `modifier == 1255 && xOff == 0 && yOff == 0` 时直绑源 AHB 为 EGLImage（局部更新或异常无感降级 `DoubleBufferedGPUImage`），将栅栏等待与拷贝移出全局管理锁，分离 `PresentCompleteNotify` 与 `PresentIdleNotify` 回执时机，并按 `EGLContext` 代际重建着色器/纹理与合并软件脏区。

> 验真状态：单元测试与跨模型独立复核已通过；物理骁龙手机实机帧率与稳定性待升级 `v0.4.0` 后补验。

#### Scenario: 整帧 DRI3 `modifier 1255` 帧走零拷贝直绑且不阻塞 X11 管理锁
- **WHEN** 客户端提交满足 `modifier == 1255`、偏移 `(0, 0)` 且宽高匹配的 `PresentPixmap` 帧
- **THEN** 呈现管线直接绑定源 AHB 为 `EGLImage` 提交渲染（不执行每帧 CPU 整帧拷贝），并在脱离全局管理锁后等待栅栏，前帧仅在被替换且 GL 采样完成后发送 `PresentIdleNotify`

#### Scenario: 受支持 Adreno 7xx 已装 Turnip 自动启用 HAL，不兼容芯片自动回退 System
- **WHEN** 分别在已装 Turnip 的 Adreno 735 与未支持 Turnip 的 Adreno 710/8xx 设备以 `VulkanDriverMode.AUTO` 启动 DXVK 游戏
- **THEN** Adreno 735 注入完整 `ADRENOTOOLS_*` 变量激活 Turnip，Adreno 710/8xx 自动回退原生系统 Vulkan 驱动且不触发闪退

### Requirement: 音频短写补交、X11 按键释放掩码与无效图形参数清理
系统 MUST 修复 `ALSAClient` 音频短写补交循环与 `drain=flush` 语义；修复 `InputDeviceManager` X11 `ButtonRelease` 选择掩码（`Event.BUTTON_RELEASE`）与事件前 `KeyButMask` 状态；清除无效环境变量 `DXVK_ASYNC=1`、`DXVK_GPLASYNCCACHE=1`，修正 `FEX_SMCCHECKS` 拼写与 32 位 D3D9 DXVK 完整性校验。

> 验真状态：单元测试已通过；物理手机实机音画与按键手感待升级 `v0.4.0` 后补验。

#### Scenario: 鼠标抬起事件以正确掩码投递且音频短写完整补交
- **WHEN** 用户在游戏画布释放鼠标按键或 `ALSAClient` 遭遇底层写入短写
- **THEN** `InputDeviceManager` 按 `Event.BUTTON_RELEASE` 与事件前掩码投递抬起事件，`ALSAClient` 循环补交剩余采样避免断音爆音

### Requirement: 单游戏目录级内部高速存储、独立控制清单与目录级会话占用锁
系统 MUST 提供单游戏目录级内部高速存储（`FastGameStorageManager`），将高频随机 I/O 作品原子、可取消复制至 `filesDir/fast_games/<dirKey>/` 并映射 `dosdevices/f:` 绕开 Android 16 FUSE 延迟：控制清单独立存放于 `filesDir/fast_game_meta/<dirKey>.json`（与游戏目录物理分离），提供覆盖从会话启动至退游回写结束的目录级会话占用锁与 `sessionDirty` 崩溃恢复保护，严禁在运行或回写期并发释放副本。

> 验真状态：`F:` 盘消除 FUSE 已于 `v0.3.2` 手机验真；`v0.4.0` 独立控制清单、占用锁与退游回写/释放待物理手机升级补验。

#### Scenario: 高速副本运行期间拒绝并发释放并在中断后恢复脏标记
- **WHEN** 某作品正在 `FAST_INTERNAL(F:)` 运行或执行退游回写，此时触发释放内部高速空间；或进程在运行期异常被杀后重启
- **THEN** 运行/回写期内释放请求被安全拒绝不删文件；异常重启后依据独立控制清单的 `sessionDirty` 自动进入安全恢复与增量回写流程，绝不静默丢档

### Requirement: X11 键盘位图查询、标准 Alt 键符、活动窗口边缘钳制与虚拟输入防卡键
嵌入式 XServer 与 `:core-runtime` 输入层 MUST 完整支撑视觉小说按住快进、组合快捷键与四边悬停呼出菜单：
1. `XClientRequestHandler` 处理 `QUERY_KEYMAP` 时 MUST 持有 `INPUT_DEVICE` 锁并返回真实 32 字节按键状态位图（禁止返回全零），`Keyboard.java` MUST 映射标准左/右 `Alt` 键符（`65513` / `65514`）；
2. `XServer` MUST 将指针精准钳制在活动游戏窗口四边范围以内，`VnDirectTouchView` 触控板模式 MUST 采用 `4dp` 轻点阈值并在 `down()` 时清零位移余量，确保悬停划动零误触且可抵达画布四边；
3. `GLRenderer` MUST 实时发布 surface 空间 `ViewportBounds`；`VnVirtualInputState` MUST 驱动 5 模式快进（`CTRL`/`SHIFT`/`TAB` 按住、`ENTER` 连发、`RAPID_TAP` 画面连点）、26 枚 `VirtualPcKey`（含可锁修饰键）与 5 项 `VirtualMouseAction`，并在失焦、暂停、弹出对话框或退游时 100% 自动释放全部按住态。

> 验真状态：X11 线上字节回归（`X11QueryKeymapTest`）、边界钳制（`PointerBoundsTest`）、视窗发布（`ViewportBoundsTest`）与虚拟输入防卡键单测（`VnVirtualInputStateTest` / `VnDirectTouchViewTest`）已全部通过；手机与实体平板实机操控体验待用户升级 `v0.4.4` 实机补证。

#### Scenario: 轮询 `QUERY_KEYMAP` 识别按住快进与左右 Alt 标准键符
- **WHEN** 玩家通过悬浮栏或 PC 小键盘按住 `Ctrl`/`Shift`/`Tab`/`Alt` 时，Wine 客户端向 XServer 发送 `QUERY_KEYMAP` 请求
- **THEN** XServer 在持有 `INPUT_DEVICE` 锁下返回包含对应 keycode 置位的真实 32 字节位图，左右 `Alt` 准确对应 `65513`/`65514`，释放或失焦后对应位立即清零

#### Scenario: 触控板悬停精准抵达活动窗口四边且 4dp 轻点稳定发左键
- **WHEN** 玩家在触控板模式下单指划向 4:3 活动窗口顶部或底部边缘，或在 4dp 容差内短促轻点
- **THEN** 光标严格钳制于活动窗口四边边界内而不丢失在黑边外、划动悬停不误发左键点击，`down()` 清零历史残余位移后短促轻点稳定触发左键点击
