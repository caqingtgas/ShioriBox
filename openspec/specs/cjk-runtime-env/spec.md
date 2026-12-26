# cjk-runtime-env Specification

## Purpose
定义 ShioriBox 四层 CJK 字体与多区域编码根治机制，确保在 Android Bionic 容器下无需重建容器即可单游戏准确生效简中（CP936）、日区（CP932）、繁中（CP950）与西文（CP1252）编码，且常见中日繁硬编码字体均无方块乱码。

## Requirements

### Requirement: Android Bionic `libvnlocale.so` 双通道 `setlocale` 拦截
系统 MUST 编译并预载原生 ARM64 共享库 `libvnlocale.so`，同时拦截直接调用的 `setlocale()` 与 Box64 动态加载路径使用的 `dlsym(..., "setlocale")`：当存在有效环境变量 `VN_WINE_LOCALE`（或非 `C`/`POSIX` 的 `LC_ALL`）时，底层仍向真实 Bionic 传入 `"C.UTF-8"` 以维持 UTF-8 正确性，但向调用方查询 `LC_CTYPE` / `LC_MESSAGES` 时返回目标区域字符串（如 `ja_JP.UTF-8`、`zh_CN.UTF-8`、`zh_TW.UTF-8`），同时对 `LC_NUMERIC` 的 `"C"` 请求原样透传以防破坏数值解析。

#### Scenario: 日区游戏启动触发 `setlocale(LC_CTYPE, NULL)`
- **WHEN** 启动环境变量设定 `VN_WINE_LOCALE=ja_JP.UTF-8` 且 `LC_ALL=ja_JP.UTF-8`
- **THEN** `libvnlocale.so` 在 `setlocale(LC_ALL, "")` 后对 `setlocale(LC_CTYPE, NULL)` 返回 `"ja_JP.UTF-8"`，使 Wine `ntdll` 将 `system_lcid` 解析为 `0x0411`（CP932）而非回退 `en-US`（CP1252）

#### Scenario: `oleaut32` 设定 `LC_NUMERIC` 为 `"C"`
- **WHEN** Wine 调用 `setlocale(LC_NUMERIC, "C")`
- **THEN** `libvnlocale.so` 直接透传至真实 Bionic `setlocale(LC_NUMERIC, "C")` 而不覆盖小数点区域规则

### Requirement: 受控动态 `fonts.conf` 生成
系统 MUST 在容器初始化及每次启动前基于当前应用真实的 `filesDir` 路径生成 `usr/etc/fonts/fonts.conf` 与分层字族优先配置：默认仅索引单一受管开源字体目录与当前前缀字体目录（默认排除 Android `/system/fonts` 避免 OEM 字体干扰），按 `sans-serif`、`serif`、`monospace` 及显式 Windows 字体别名结合目标区域精确分级映射，并设定可写 `<cachedir>`，消除硬编码旧包名与单比例字体覆盖等宽字体的度量畸变。

> 验真状态：纯 JVM 单元测试已通过；物理手机实机视觉字体度量待升级 `v0.4.0` 后补验。

#### Scenario: 为日区视觉小说生成 `fonts.conf`
- **WHEN** 目标游戏区域为 `JA_JP` 且应用数据根目录为 `/data/user/0/io.github.caqingtgas.shioribox/files`
- **THEN** 生成的 `fonts.conf` 不包含任何 `com.winlator.cmod` 硬编码路径，仅索引受管开源字体目录与前缀目录，默认语言优先匹配 `ja`，且 `MS Gothic`（等宽）、`MS PGothic`（比例）与 `MS Mincho`（明朝）分别映射至对应的开源 BIZ UD / Noto CJK 字面

### Requirement: 启动前毫秒级 Wine 注册表 CJK 字体与代码页直写
系统 MUST 通过纯 JVM `WineRegistryPatcher`（支持 `SZ`/`DWORD`/`MULTI_SZ`/`BINARY`/`DELETE`）在启动前修补作品独立前缀内的 `user.reg` 与 `system.reg`：按「地区 × 衬线/无衬线 × 等宽/比例」精准写入 `Fonts`、`Replacements`、`FontSubstitutes` 与 `SystemLink` 映射（登记 Noto Sans/Mono/Serif CJK 及 BIZ UD 四族），同步 `Codepages` 锁并通过受控家族映射绕开 Proton 启动对 19 项默认 `FontLink` 的覆写。

> 验真状态：纯 JVM 单元测试已通过；物理手机实机对话显示与标题栏清晰度待升级 `v0.4.0` 后补验。

#### Scenario: 同前缀连续切换日区与简中游戏
- **WHEN** 先以 `JA_JP` 补丁注册表，再以 `ZH_CN` 补丁同一份独立前缀的 `user.reg`/`system.reg`
- **THEN** 两次补丁后 `Codepages` 分别更新为 `932,932` 与 `936,936`，等宽与明朝字族精确映射至开源对应字面而非粗暴映射到单一比例黑体，原有无关注册表键保持完好无语法损坏

#### Scenario: `WineRegistryPatcher` 原子写入 `BINARY` 注册表值
- **WHEN** 补丁包含 `RegValueType.BINARY`（`hex:`）注册表项并修补 `user.reg`
- **THEN** 补丁器以线性时间正确输出合规 `hex:` 语法并通过同目录临时文件原子替换，多行续行原有键值不受破坏

### Requirement: 上游底座镜像微软字体双保险净空与纯开源多字体族受管目录（P0 合规）
系统 MUST 实施双保险清除上游 `bionic-imagefs` 中暗藏的不可再分发微软商业字体（`usr/share/fonts/truetype/ms/` 全部 18 份）：1）解包 `bionic-imagefs` 时硬性跳过该目录及已知微软专有字体并在初始化时清理历史残留；2）`scripts/fetch-runtime-pack.sh`（v3）构建离线包时剥离重封洁净镜像。所有托管字体 MUST 100% 选用 SIL OFL 1.1 纯开源多字体族（`NotoSansCJK-Regular.ttc` 含 Sans/Mono、`NotoSerifCJK-Regular.ttc` 与 BIZ UD 四族），统一存于单一受管目录 `filesDir/runtimes/fonts/`。

> 验真状态：解包过滤、`RuntimeNoticesConsistencyTest` 与上游 `imagefs` 流式全扫均已离线实证通过；物理手机升级 `v0.4.0` 实机验证待补验。

#### Scenario: 解包上游 `imagefs` 时自动剔除微软字体目录
- **WHEN** 安装器解压包含 `usr/share/fonts/truetype/ms/simsun.ttc` 与常规 Linux 库文件的 `bionic-imagefs` 归档
- **THEN** 目标 `imagefs/` 内不存在 `usr/share/fonts/truetype/ms/` 目录及任何微软专有字体文件，常规运行时文件保持完好

#### Scenario: 单一受管目录完整托管 6 文件纯开源多字体族
- **WHEN** 容器底座完成纯开源多字体族安装与前缀初始化
- **THEN** 6 个 SIL OFL 1.1 字体实体仅存于单一受管目录 `runtimes/fonts/` 并以只读链接暴露至前缀字体目录，不产生重复拷贝或微软版权字体
