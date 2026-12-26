# Spec Delta: container-runtime

## ADDED Requirements

### Requirement: 双架构干净模板、按作品轻隔离 Prefix 与双引擎按需补装
系统 MUST 淘汰单共享 `prefix/default/.wine`，建立两套隔离只读基础模板 `prefix/templates/{arm64ec,wow64}/.wine/`（自有 `.shiori_template_meta.json` 标记完备）与每作品独立可变前缀 `prefix/games/<workKey>/<arch>/.wine/`（独立持有 `.reg`、`dosdevices`、`users` 与覆写，严禁对可写文件建立硬链接）；Proton/Box64/FEX/Turnip/字体存放在独立 `filesDir/runtimes/` 不受 `imagefs` 重装影响；基础底座齐备且任一完整引擎栈（`ARM64EC + FEXCore` 或 `WoW64 + Box64`）已装即满足 `isReadyToLaunch = true`，备用引擎按需补装。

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

#### Scenario: 整帧 DRI3 `modifier 1255` 帧走零拷贝直绑且不阻塞 X11 管理锁
- **WHEN** 客户端提交满足 `modifier == 1255`、偏移 `(0, 0)` 且宽高匹配的 `PresentPixmap` 帧
- **THEN** 呈现管线直接绑定源 AHB 为 `EGLImage` 提交渲染（不执行每帧 CPU 整帧拷贝），并在脱离全局管理锁后等待栅栏，前帧仅在被替换且 GL 采样完成后发送 `PresentIdleNotify`

#### Scenario: 受支持 Adreno 7xx 已装 Turnip 自动启用 HAL，不兼容芯片自动回退 System
- **WHEN** 分别在已装 Turnip 的 Adreno 735 与未支持 Turnip 的 Adreno 710/8xx 设备以 `VulkanDriverMode.AUTO` 启动 DXVK 游戏
- **THEN** Adreno 735 注入完整 `ADRENOTOOLS_*` 变量激活 Turnip，Adreno 710/8xx 自动回退原生系统 Vulkan 驱动且不触发闪退

### Requirement: 音频短写补交、X11 按键释放掩码与无效图形参数清理
系统 MUST 修复 `ALSAClient` 音频短写补交循环与 `drain=flush` 语义；修复 `InputDeviceManager` X11 `ButtonRelease` 选择掩码（`Event.BUTTON_RELEASE`）与事件前 `KeyButMask` 状态；清除无效环境变量 `DXVK_ASYNC=1`、`DXVK_GPLASYNCCACHE=1`，修正 `FEX_SMCCHECKS` 拼写与 32 位 D3D9 DXVK 完整性校验。

#### Scenario: 鼠标抬起事件以正确掩码投递且音频短写完整补交
- **WHEN** 用户在游戏画布释放鼠标按键或 `ALSAClient` 遭遇底层写入短写
- **THEN** `InputDeviceManager` 按 `Event.BUTTON_RELEASE` 与事件前掩码投递抬起事件，`ALSAClient` 循环补交剩余采样避免断音爆音

### Requirement: 单游戏目录级内部高速存储、独立控制清单与目录级会话占用锁
系统 MUST 提供单游戏目录级内部高速存储（`FastGameStorageManager`），将高频随机 I/O 作品原子、可取消复制至 `filesDir/fast_games/<dirKey>/` 并映射 `dosdevices/f:` 绕开 Android 16 FUSE 延迟：控制清单独立存放于 `filesDir/fast_game_meta/<dirKey>.json`（与游戏目录物理分离），提供覆盖从会话启动至退游回写结束的目录级会话占用锁与 `sessionDirty` 崩溃恢复保护，严禁在运行或回写期并发释放副本。

#### Scenario: 高速副本运行期间拒绝并发释放并在中断后恢复脏标记
- **WHEN** 某作品正在 `FAST_INTERNAL(F:)` 运行或执行退游回写，此时触发释放内部高速空间；或进程在运行期异常被杀后重启
- **THEN** 运行/回写期内释放请求被安全拒绝不删文件；异常重启后依据独立控制清单的 `sessionDirty` 自动进入安全恢复与增量回写流程，绝不静默丢档

## MODIFIED Requirements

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

#### Scenario: 开启单游戏 OP 视频安全模式
- **WHEN** 用户对某款片头黑屏的游戏开启“视频安全模式”并重新启动
- **THEN** 启动器不禁用 `mfplat`、不诱发 `0x80000100` 延迟加载崩溃或 71.5s 自旋，游戏音频正常且目录内原始 `.wmv`/`.mpg`/`.mp4` 文件保持字节级原样不动

#### Scenario: 模板初始化真实注册 LAV Filters 并生效播片
- **WHEN** 首次初始化 WoW64 或 ARM64EC 模板且已安装 `lavfilters-0.79.2-x86`
- **THEN** 系统执行 32 位 `regsvr32.exe /s` 注册 `LAVSplitter.ax`、`LAVVideo.ax`、`LAVAudio.ax`，写入 WMV9/WMA 软解优先级并记录注册印戳，DirectShow 解码链路真实命中 LAV Filters

### Requirement: Proton ARM64EC + FEXCore 2605 双路线协同与驱动重链（D6）
系统 MUST 在 `Proton Wine 11.0-7 ARM64EC` 与 `FEXCore 2605` 双齐备时激活 ARM64EC 路线，放行包内合法相对符号链接并补全 `+x`，注入正确拼写的 `FEX_SMCCHECKS=mtrack`；仅在 `virtualDesktop == true` 时注入 `WINE_NO_DUPLICATE_EXPLORER=1`，无虚拟桌面下 MUST 从子进程环境显式清除该键；ARM64EC 与 WoW64 各自运行于独立模板与按作品隔离前缀中，根除共享前缀跨架构驱动重链与 `Wow64` 注册表来回覆写串扰。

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
