# Spec Delta: cjk-runtime-env

## Purpose
定义 ShioriBox 四层 CJK 字体与多区域编码根治机制，确保在 Android Bionic 容器下无需重建容器即可单游戏准确生效简中（CP936）、日区（CP932）、繁中（CP950）与西文（CP1252）编码，且常见中日繁硬编码字体均无方块乱码。

## ADDED Requirements

### Requirement: Android Bionic `libvnlocale.so` 双通道 `setlocale` 拦截
系统 MUST 编译并预载原生 ARM64 共享库 `libvnlocale.so`，同时拦截直接调用的 `setlocale()` 与 Box64 动态加载路径使用的 `dlsym(..., "setlocale")`：当存在有效环境变量 `VN_WINE_LOCALE`（或非 `C`/`POSIX` 的 `LC_ALL`）时，底层仍向真实 Bionic 传入 `"C.UTF-8"` 以维持 UTF-8 正确性，但向调用方查询 `LC_CTYPE` / `LC_MESSAGES` 时返回目标区域字符串（如 `ja_JP.UTF-8`、`zh_CN.UTF-8`、`zh_TW.UTF-8`），同时对 `LC_NUMERIC` 的 `"C"` 请求原样透传以防破坏数值解析。

#### Scenario: 日区游戏启动触发 `setlocale(LC_CTYPE, NULL)`
- **WHEN** 启动环境变量设定 `VN_WINE_LOCALE=ja_JP.UTF-8` 且 `LC_ALL=ja_JP.UTF-8`
- **THEN** `libvnlocale.so` 在 `setlocale(LC_ALL, "")` 后对 `setlocale(LC_CTYPE, NULL)` 返回 `"ja_JP.UTF-8"`，使 Wine `ntdll` 将 `system_lcid` 解析为 `0x0411`（CP932）而非回退 `en-US`（CP1252）

#### Scenario: `oleaut32` 设定 `LC_NUMERIC` 为 `"C"`
- **WHEN** Wine 调用 `setlocale(LC_NUMERIC, "C")`
- **THEN** `libvnlocale.so` 直接透传至真实 Bionic `setlocale(LC_NUMERIC, "C")` 而不覆盖小数点区域规则

### Requirement: 受控动态 `fonts.conf` 生成
系统 MUST 在容器初始化及每次启动前基于当前应用真实的 `filesDir` 路径生成 `usr/etc/fonts/fonts.conf` 与语言优先配置，默认仅索引容器内 `drive_c/windows/Fonts` 与应用托管字体目录（默认排除 Android `/system/fonts` 以避免 OEM 系统字体干扰，允许显式按需启用），设定可写的 `<cachedir>`，彻底消除上游 `imagefs` 硬编码 `/data/data/com.winlator.cmod` 失效路径的问题。

#### Scenario: 为日区视觉小说生成 `fonts.conf`
- **WHEN** 目标游戏区域为 `JA_JP` 且应用数据根目录为 `/data/user/0/io.github.caqingtgas.shioribox/files`
- **THEN** 生成的 `fonts.conf` 不包含任何 `com.winlator.cmod` 硬编码路径，首条 `<dir>` 指向当前应用前缀 `drive_c/windows/Fonts`，且默认语言优先匹配 `ja`

### Requirement: 启动前毫秒级 Wine 注册表 CJK 字体与代码页直写
系统 MUST 通过纯 JVM `WineRegistryPatcher` 在每次启动前直接修补 `user.reg` 与 `system.reg`，写入不少于 35 项日/简/繁常见 Windows 字体名到开源 `Noto Sans CJK` 家族的 `Replacements` 映射，同步 `Codepages` 锁防 Wine 覆盖，并登记 `FontLink\SystemLink` 与 `Fonts` 表项。

#### Scenario: 同前缀连续切换日区与简中游戏
- **WHEN** 先以 `JA_JP` 补丁注册表，再以 `ZH_CN` 补丁同一份 `user.reg`/`system.reg`
- **THEN** 两次补丁后 `Codepages` 分别更新为 `932,932` 与 `936,936`，`Replacements` 完整存在且指向 `Noto Sans CJK JP` / `Noto Sans CJK SC`，原有无关注册表键保持完好无语法损坏
