# container-runtime Specification

## Purpose
定义 ShioriBox 精炼 MIT CMOD Bionic 容器运行时、双 Wine 路由、SHA-256 校验的在线/离线组件安装器，以及开源 LAV Filters 视频解码与无损 OP 安全模式。

## Requirements

### Requirement: 精炼 Bionic 运行时内核与原生库编译
系统 MUST 基于 MIT `Winlator-CMOD` 裁剪出独立 `:core-runtime` 模块，彻底移除 OpenXR/VR、旧商城与旧 Fragment UI 代码，通过 NDK CMake 独立编译 `arm64-v8a` 架构的 `libwinlator.so`（含 `adrenotools`）、`libvnlocale.so` 与 `libvnzstd.so`（Meta Zstandard v1.5.7）；全部 `arm64-v8a` 原生共享库 MUST 同时满足 Android 16 16 KiB ELF 页对齐（`LOAD >= 0x4000`）与 `GNU_RELRO` 不与可写段共页（侧载版 `targetSdk = 28` 允许 `filesDir` `execve()`）。

#### Scenario: 在限制内存环境下完成 `:core-runtime` NDK 与 AAR 构建
- **WHEN** 在 Android NDK 27 + CMake 3.22.1 环境下执行 Gradle 汇编并通过 `llvm-readelf -lW` 校验
- **THEN** 成功产出包含全部 9 个 `arm64-v8a` `.so`（含 `libwinlator.so`、`libvnlocale.so`、`libvnzstd.so`）的构建产物，均满足 16 KiB `LOAD` 对齐与 `GNU_RELRO` 隔离，且不包含任何 VR/OpenXR 原生依赖

### Requirement: SHA-256 强校验的在线下载与离线底座包导入
系统 MUST 支持将 AVG 黄金运行时底座（`imagefs`、Proton/Wine `.wcp`/`.tar.zst`、Box64/FEXCore、Noto Sans CJK 开源字体、LAV Filters、Vulkan Wrapper / Mesa Zink、cnc-ddraw/DXVK/Turnip）以**一键在线拉取**或**本地离线包（`.shioripack` / 单组件 `.wcp`/`.tar.zst`/`.ttc`/`.zip`）导入**两种方式安装，所有受管组件 MUST 经过 SHA-256 校验（本地自定义覆盖包须给出明确来源标识），解压与软链校验过程 MUST 防路径穿越与越界符号链接。

#### Scenario: 校验失败拒绝污染容器
- **WHEN** 在线或离线组件文件校验和与清单声明不符
- **THEN** 安装器中止解压、清理临时 `.part` 文件并向 UI 返回可读的校验失败原因，已有可用底座保持不受破坏

### Requirement: 音视频解码恢复与无损 OP 视频安全模式
系统 MUST NOT 硬编码禁用 `PROTON_VIDEO_CONVERT`、`PROTON_AUDIO_CONVERT` 或 `PROTON_DEMUX`；支持自动部署开源 LAV Filters（GPL-2.0 独立组件包）并在单游戏启用“OP 视频安全模式”时通过环境变量与 Wine DLL 覆盖切换至软解/安全跳过模式，且 MUST NOT 修改或删除游戏目录内任何原始视频文件。

#### Scenario: 开启单游戏 OP 视频安全模式
- **WHEN** 用户对某款片头黑屏的游戏开启“视频安全模式”并重新启动
- **THEN** 启动器在环境变量中启用软解/DirectShow 兜底覆盖，游戏目录内原始 `.wmv`/`.mpg`/`.mp4` 文件保持字节级原样不动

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
系统 MUST 在 `Proton Wine 11.0-7 ARM64EC` 与 `FEXCore 2605`（`libarm64ecfex.dll` + `libwow64fex.dll`）双齐备时方激活 ARM64EC 路线，放行包内合法相对符号链接并补全 `+x`；仅在 `virtualDesktop == true` 时注入 `WINE_NO_DUPLICATE_EXPLORER=1`，无虚拟桌面下 MUST 从子进程环境显式清除该键；在 `proton-x86_64`（WoW64）与 `proton-arm64ec` 间切换时，MUST 重链 `drive_c/windows/system32/drivers/*.sys`（`.shiori_dll_links` v2，仅清理旧 Wine 内置软链、保留第三方实体 DLL）并双向还原 `system.reg` `[Software\Microsoft\Wow64\x86]` 与 `[Software\Microsoft\Wow64\amd64]`。

#### Scenario: ARM64EC 与 32 位 WoW64 双向无缝互切
- **WHEN** 用户先以 ARM64EC + FEXCore 启动 64 位作品，随后切回 WoW64 + Box64 启动 32 位经典作品
- **THEN** 两次切换均自动重链 `system32/drivers/*.sys` 并双向恢复 `Wow64` 注册表映射，不发生 `MountMgr`/`SharedGpuResources` `c0000142` 加载失败或无虚拟桌面 `explorer.exe` 秒退

### Requirement: `wineserver` 无损注册表落盘与保守 Box64 守护配置（D4 · 手机真机已验真）
`WarmWineServer.stopAll` MUST 先向健康在跑的 `wineserver` 发送 `-k15`（`SIGTERM -> flush_registry()`）并轮询最多 400ms 确认退服与 `.reg` 写盘，随后再清扫残留客户端；Box64 `wineserver` 单独启用保守 DynaRec（`STRONGMEM=2, BIGBLOCK=0, CALLRET=0, FASTNAN=0`），注册表工具退出强制冷落盘；MUST NOT 退回 `-k9`、裸 `-k` 或先杀客户端再停服。

#### Scenario: 注册表工具退出时安全写盘且不触发 Box64 `wineserver` 崩溃
- **WHEN** 可执行注册表辅助工具写入键值后退出并触发 `WarmWineServer.stopAll`
- **THEN** 停服流程先向 `wineserver` 发送 `-k15` 触发原子 `flush_registry()` 并记录写盘前后 `.reg` 字节数与时间戳，再清扫残留后台服务，注册表写入持久保留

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
