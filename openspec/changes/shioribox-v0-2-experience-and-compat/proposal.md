# Proposal: ShioriBox v0.2.0 体验跃升与现代引擎兼容大推进

## 背景与问题
在 `v0.1.5` 真机基线（vivo V2352A · Snapdragon 8s Gen 3 · Adreno 735 · Android 16）验真后，经典 2D 引擎（含 EVB 汉化加壳）已稳定可玩，但距离“手指一碰就跟手、画面满屏精致、现代引擎稳出画、书架与存档顺手”仍存在五项明确短板：
1. **直接触控迟钝**：左键/右键按下与抬起在 0ms 内瞬发，导致 30/60Hz 游戏主循环频繁漏检；轻点允许移动阈值写死 36 像素（高分屏仅 ~2mm），自然轻点常被丢弃；手指落屏不提前悬停。
2. **小窗老游戏未自动填满屏幕**：`640×480`、`800×600` 游戏默认按原始尺寸缩在较大画布内，手机与平板观看体验受限，且误点画面外区域不推进剧情。
3. **汉化启动程序标题栏乱码**：同目录中以日文文件为主时，类似 `Mugen_CHS_release1.1.exe` 的汉化启动程序仍被自动推荐 `JA_JP`，导致 Win32 ANSI 窗口标题栏按 Shift-JIS 解析乱码。
4. **现代引擎出画障碍**：
   - Unity 64 位 + DXVK 2.4.1 场景下未写 `user.reg` `[Software\Wine\DllOverrides]` 且仅用 `dxgi=n,b`，同时 `tryStageDxvkComponent` 未兼容 `system32`/`syswow64` 目录布局，引发 `dxgi.dll` 回退 Wine 内置版导致 `CreateSwapChainForHwnd` 报错；
   - Electron / TyranoScript（Chromium）默认启用独立 GPU 进程走 WGL → Mesa Zink 时触发 `GLXPixmap` 离屏绘制并遭遇 `VK_ERROR_DEVICE_LOST` 断言崩溃，同时 X11 `CopyArea` 严格拒绝 24↔32 位色深互通。
5. **藏书阁体验待完善**：同目录多启动项（如原版与汉化版）拆分为多张重复卡片，缺乏自动提取 `.exe` 图标作为视觉标识，跨设备存档弹窗缺少修改时间与总量摘要。

## 目标与范围（v0.2.0 一次性完整交付）
1. **触控与视窗重塑（`:core-runtime` + `:app`）**：真实 55ms 按压驻留点击、dp 自适应容差、落指即悬停；默认开启活动游戏窗口自动等比居中满屏（保留原始宽高比，坐标精确联动），悬浮胶囊支持一键切换“满屏 / 原窗”。
2. **现代引擎与编码补强（`:core-vn` + `:core-runtime`）**：基于启动程序文件名的汉化/繁中/日文/英文区域优先级识别；DXVK 全布局（`x64`/`x32` + `system32`/`syswow64`）7 件套部署 + `user.reg` `[Software\Wine\DllOverrides]` + 严格 `dxgi=n`/`d3d11=n` + `DXVK_STATE_CACHE_PATH`；Chromium/Electron/NW.js 软件合成安全启动参数与 X11 `CopyArea` 24↔32 位色深兼容；新增 DXGI 失配与 Zink 设备丢失中文诊断规则。
3. **藏书阁多启动项与自动图标封面（`:core-vn` + `:app`）**：纯 JVM Windows PE 图标资源提取器（输出标准 PNG，兼容 EVB 加壳）；Room `v1 -> v2` 无损迁移，同一目录多个 `.exe` 合并为单张作品卡片，在详情页自由切换启动版本并各自独立记住区域、外挂补丁、渲染与满屏配置；精修跨设备存档弹窗展示（文件总量、大小与最近修改时间）。

## 非目标
- 不在本轮引入第三方原生解释器（坚持纯 Windows 兼容层主干）；
- 不更改黄金底座 v2 的离线包结构（现有用户已安装底座无需重下）。
