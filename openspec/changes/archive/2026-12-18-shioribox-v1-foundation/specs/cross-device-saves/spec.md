# Spec Delta: cross-device-saves

## Purpose
定义 ShioriBox 面向手机与正常日用安卓平板双端场景的视觉小说存档自动定位、标准化 `.vnsave.zip` 导出与安全导入备份机制。

## ADDED Requirements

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

#### Scenario: 跨设备安全导入并自动备份现有进度
- **WHEN** 目标设备已有旧存档文件，用户导入合法的 `.vnsave.zip`
- **THEN** 系统先将目标目录旧存档备份至应用私有回滚区，再按逻辑根映射无损解压新存档，校验全部文件哈希通过后汇报成功

#### Scenario: 拦截恶意路径穿越存档包
- **WHEN** 待导入的 ZIP 包含 `../../evil.sh` 条目
- **THEN** 导入器在写入任何目标文件前立即拒绝并抛出安全错误，目标设备文件零改动
