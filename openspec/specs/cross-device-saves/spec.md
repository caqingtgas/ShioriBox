# cross-device-saves Specification

## Purpose
定义 ShioriBox 面向手机与正常日用安卓平板双端场景的视觉小说存档自动定位、标准化 `.vnsave.zip` 导出与安全导入备份机制。

## Requirements

### Requirement: 5 类经典视觉小说存档落点自动发现
系统 MUST 支持按游戏配置与常见 AVG 引擎习惯，扫描以下 5 类存档落点并汇总文件数量、总大小与最近修改时间：
1. 游戏目录内存档子目录（`save`、`savedata`、`SaveData`、`userdata`、`data/save` 等，忽略大小写）；
2. Wine 前缀 `%APPDATA%`（`drive_c/users/xuser/AppData/Roaming`）；
3. Wine 前缀 `%LOCALAPPDATA%`（`drive_c/users/xuser/AppData/Local`）；
4. Wine 前缀 `%USERPROFILE%\Documents`；
5. Wine 前缀 `%USERPROFILE%\Saved Games`。

#### Scenario: 发现游戏目录与 AppData 混合存档
- **WHEN** 某游戏在游戏目录 `savedata/` 下存有 3 个 `.sav` 文件，并在配置关联的 `AppData/Roaming/VendorGame/` 下存有 `global.dat`
- **THEN** 存档扫描器列出两处来源、准确统计 4 个文件并计算字节总量与最新修改时间戳

### Requirement: 标准化 `.vnsave.zip` 跨设备打包与防穿越安全导入
系统 MUST 将选定存档打包为包含 `manifest.json`（`schemaVersion = 1`、游戏标识、相对逻辑根类型、文件 SHA-256 清单与导出时间）的标准 `.vnsave.zip`；在另一台设备（如从手机导入到安卓平板）恢复时，MUST 严格校验归档内路径防止 `..` 路径穿越（Zip Slip），并在覆盖已有存档前自动生成带时间戳的本地回滚备份。

> 验真状态：服务端 `.vnsave.zip` 导出、Zip Slip 拦截与前备恢复均已通过 JUnit 单测；手机 ↔ 实体安卓平板真机跨端互通待实机平板载体补验。

#### Scenario: 跨设备安全导入并自动备份现有进度
- **WHEN** 目标设备已有旧存档文件，用户导入合法的 `.vnsave.zip`
- **THEN** 系统先将目标目录旧存档备份至应用私有回滚区，再按逻辑根映射无损解压新存档，校验全部文件哈希通过后汇报成功

#### Scenario: 拦截恶意路径穿越存档包
- **WHEN** 待导入的 ZIP 包含 `../../evil.sh` 条目
- **THEN** 导入器在写入任何目标文件前立即拒绝并抛出安全错误，目标设备文件零改动

### Requirement: 跨设备存档汇总信息与导入确认展示
系统 MUST 在存档管家界面直观展示跨 5 类落点扫描到的存档文件总计数量、总占用大小以及每处落点的最近修改时间，并在导入 `.vnsave.zip` 覆盖前明示“将自动备份当前设备进度至回滚区”，支持同目录多启动项共享该作品的统一存档视图。

#### Scenario: 打开多启动项作品的存档管家
- **WHEN** 玩家在包含原版与汉化版启动项的作品详情页点击「存档」
- **THEN** 存档管家聚合展示该作品目录与容器用户目录的全部存档落点、总文件数、总字节数与最近修改时间，并支持一键导出或安全导入
