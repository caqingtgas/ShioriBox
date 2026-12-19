# Spec Delta: container-runtime

## ADDED Requirements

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
