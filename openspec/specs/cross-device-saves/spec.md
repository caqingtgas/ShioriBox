# cross-device-saves Specification

## Purpose
定义 ShioriBox 面向手机与正常日用安卓平板双端场景的视觉小说存档自动定位、标准化 `.vnsave.zip` 导出与安全导入备份机制。

## Requirements

### Requirement: 5 类经典视觉小说存档落点自动发现
系统 MUST 支持按游戏配置与双轨运行形态扫描 **7 类**存档落点并汇总文件数量、总大小与最近修改时间：游戏目录存档子目录（`save`/`savedata`/`userdata` 等）、作品独立前缀 `%APPDATA%`（Roaming）、`%LOCALAPPDATA%`（Local）、`AppData/LocalLow`（`APPDATA_LOCALLOW`，Unity 落点）、`%USERPROFILE%\Documents`、`%USERPROFILE%\Saved Games`，以及内置原生 WebView 轻运行舱持久化区（`WEBVIEW_DATA`，`filesDir/web_saves/<workKey>/`）。

#### Scenario: 发现游戏目录与 AppData 混合存档
- **WHEN** 某游戏在游戏目录 `savedata/` 下存有 3 个 `.sav` 文件，并在作品独立前缀 `AppData/Roaming/VendorGame/` 或 `AppData/LocalLow/VendorGame/` 下存有 `global.dat`
- **THEN** 存档扫描器列出全部命中来源、准确统计文件数并计算字节总量与最新修改时间戳

#### Scenario: 发现原生 WebView 轻运行舱存档落点
- **WHEN** 玩家扫描运行于 `NATIVE_WEBVIEW` 轨道的作品存档
- **THEN** 存档扫描器识别 `SaveRootType.WEBVIEW_DATA` 下的持久化存档文件并纳入统一汇总

### Requirement: 标准化 `.vnsave.zip` 跨设备打包与防穿越安全导入
系统 MUST 将选定存档打包为包含 `manifest.json`（`schemaVersion = 1`、游戏标识、逻辑根类型、文件 SHA-256 清单与导出时间）的标准 `.vnsave.zip`；在另一台设备恢复时 MUST 校验归档路径防 Zip Slip、**严禁覆写 `.exe`/`.dll`/`.sys`/`.ocx`/`.ax` 等可执行程序与高速空间控制清单**，并在覆盖前自动生成带时间戳的本地回滚备份。

> 验真状态：服务端 `.vnsave.zip` 导出、Zip Slip 与程序文件拦截、前备恢复均经 JUnit 单测验证；手机 ↔ 实体安卓平板真机跨端互通待实机平板载体补验。

#### Scenario: 跨设备安全导入并自动备份现有进度
- **WHEN** 目标设备已有旧存档文件，用户导入合法的 `.vnsave.zip`
- **THEN** 系统先将目标目录旧存档备份至应用私有回滚区，再按逻辑根映射无损解压新存档，校验全部文件哈希通过后汇报成功

#### Scenario: 拦截恶意路径穿越存档包
- **WHEN** 待导入的 ZIP 包含 `../../evil.sh` 条目，或试图覆盖游戏目录内 `game.exe` / `version.dll`
- **THEN** 导入器在写入任何目标文件前立即拒绝并抛出安全错误，目标设备文件零改动

### Requirement: 跨设备存档汇总信息与导入确认展示
系统 MUST 在存档管家界面直观展示跨 5 类落点扫描到的存档文件总计数量、总占用大小以及每处落点的最近修改时间，并在导入 `.vnsave.zip` 覆盖前明示“将自动备份当前设备进度至回滚区”，支持同目录多启动项共享该作品的统一存档视图。

#### Scenario: 打开多启动项作品的存档管家
- **WHEN** 玩家在包含原版与汉化版启动项的作品详情页点击「存档」
- **THEN** 存档管家聚合展示该作品目录与容器用户目录的全部存档落点、总文件数、总字节数与最近修改时间，并支持一键导出或安全导入

### Requirement: 内部高速空间 SHA-256 三向比对防丢档与双端冲突二选一
单游戏高速空间退游回写与释放前同步 MUST 基于独立控制清单 `filesDir/fast_game_meta/<dirKey>.json` 中的 **SHA-256 共同基线** 执行三向比对（基线 vs 内部副本 vs 外部原目录），消除同大小同时间戳静默漏写：仅内部变动则原子回写并刷新基线；双端同时变动 MUST 保留双份并返回 `CONFLICTS_PENDING`，由玩家经 `resolveConflict` 明确二选一；清单异常（`CORRUPT`）MUST 提供 `recoverFastSaves` 独立导出救急。

> 验真状态：已通过 `:core-runtime` 与 `:app` 单元回归验证；物理手机真机三向回写、双端冲突弹窗与 SAF 救急导出待升级 `v0.4.0` 后补验。

#### Scenario: 内部副本与外部目录同文件大小同时间戳但内容已变更
- **WHEN** 游戏修改了一枚定长存档文件（字节数与 mtime 精度内不变但 SHA-256 改变）后退出
- **THEN** 三向比对通过 SHA-256 检出内部变更并原子回写至外部目录，不发生静默漏回写

#### Scenario: 手机内部副本与外部目录同时被修改触发双端冲突保护
- **WHEN** 同一存档文件在高速副本与外部源目录的 SHA-256 均不同于共同基线且彼此不等
- **THEN** 回写器返回 `FastSyncOutcome.CONFLICTS_PENDING`，双端文件均完整保留不覆盖，等待玩家在弹窗中选择保留内部版或外部版
