# app-distribution-and-updates Specification

## Purpose
定义 ShioriBox 统一正式签名发布（`io.github.caqingtgas.shioribox`）、绕开 GitHub API 限流的双静态资产静默检查与系统原生安装器更新，以及经 ECDSA P-256 验签且带 2 次异常熔断回滚的纯声明式云端兼容规则热更能力。

## Requirements

### Requirement: 统一正式包名持久化签名发布与 16 KiB 指纹门禁
正式交付产物 MUST 统一使用包名 `io.github.caqingtgas.shioribox` 与持久化 PKCS12 签名证书发布；签名流水线 MUST 先执行 `zipalign -f -P 16 4` 再执行 `apksigner sign`，发版前 MUST 校验签名证书 SHA-256 公钥指纹与公开声明指纹一致、全部 9 个 `arm64-v8a` `.so` 满足 16 KiB `LOAD` 对齐与 `GNU_RELRO` 隔离，且 APK 内零私钥、零凭据文件。

> 验真状态：已通过 `v0.3.0`–`v0.3.3` 离线构建、16 KiB ELF 校验、指纹锁核验与手机真机正式安装验收。

#### Scenario: 正式签名包通过 16 KiB 页对齐与官方证书指纹核验
- **WHEN** 构建流水线产出 `v0.3.0+` 正式签名 APK 并执行发版门禁校验
- **THEN** `apksigner verify --print-certs` 输出的 SHA-256 指纹与官方登记指纹完全一致，全部 9 个 ARM64 `.so` 通过 16 KiB 与 `GNU_RELRO` 校验，且包内不含 `.jks`/`.keystore`/`.pem`/`.key`/`keystore.properties`/`telemetry.properties`

#### Scenario: 签名证书指纹不匹配时阻断发布
- **WHEN** 构建产物意外使用非官方或临时密钥签名
- **THEN** 发版指纹门禁直接失败并中止发布，避免破坏既有正式用户的原地覆盖升级链

### Requirement: 绕开 GitHub API 限流的双静态资产静默检查
应用内更新检查 MUST 绕开未认证 `api.github.com` 限流，直接通过只读 `GET` 访问公开双静态元数据资产 URL（发布清单与兼容规则清单），并持久化 `ETag` / `If-None-Match`（命中 `304 Not Modified` 零正文开销）与 `6h` 启动静默检查冷却；静默检查 MUST 零设备指纹与使用数据上报，支持设置页开关与手动立即检查，断网或超时静默失败不打断游玩。

> 验真状态：单元测试与外网静态资产通道已验；`ETag 304` 静默命中与 `6h` 冷却真机边界待补验。

#### Scenario: 启动静默检查命中 6 小时冷却或 304 缓存
- **WHEN** 应用在距上次检查不足 6 小时内再次启动，或远端静态清单返回 `HTTP 304 Not Modified`
- **THEN** 冷却期内跳过网络请求；返回 `304` 时不重复解析或下载正文，启动与书架加载零阻塞

#### Scenario: 用户关闭启动自动检查后保持纯离线零外联
- **WHEN** 用户在设置页关闭「启动时自动检查更新」并冷启动应用
- **THEN** 应用不发起任何更新或规则清单网络请求，仅在用户主动点击「立即检查」时按需请求

### Requirement: 应用内 APK 全链校验与系统原生安装器更新
用户确认下载新版 APK 后，系统 MUST 提供实时进度与合作式取消能力；下载完成后 MUST 依次校验清单声明的 64 位 SHA-256，并通过 `PackageManager.getPackageArchiveInfo` 预检包名为 `io.github.caqingtgas.shioribox`、`versionCode` 严格递增且签名证书 SHA-256 指纹与当前已安装应用一致；校验通过后经 `FileProvider` 与 `ACTION_VIEW`（声明 `REQUEST_INSTALL_PACKAGES`）唤起系统原生安装器，MUST NOT 引入 Shizuku、Root 或静默后台安装。

> 验真状态：`v0.3.0 → v0.3.1 → v0.3.2 → v0.3.3` 手机真机连续一键覆盖升级已验证通过；下载中途取消与校验失败阻断的真机边界及应用更新强制清单签名校验归入 `v0.4.0` 补齐与补验。

#### Scenario: 校验通过后移交系统原生包安装器
- **WHEN** 用户点击下载正式版更新且 APK 通过 SHA-256、包名、递增 `versionCode` 与签名指纹四重校验
- **THEN** 系统通过 `FileProvider` 授权只读 URI 并以 `ACTION_VIEW` 唤起 Android 原生安装确认页，由用户最终确认安装

#### Scenario: 校验失败或签名不一致时拒绝唤起安装并清理缓存
- **WHEN** 下载的 APK 出现 SHA-256 不匹配、`versionCode` 未递增或签名证书指纹与当前已装正式包不一致
- **THEN** 系统立即删除该临时 APK 文件、阻断安装唤起并向用户展示明确中文校验失败提示

### Requirement: 云端纯声明式兼容规则热更与 ECDSA P-256 验签
云端兼容规则热更 MUST 仅下发纯文本声明式配置（引擎指纹、Adreno/渲染与 `ddraw.ini` 参数、`CrashDoctorEngine` 规则及 `RuntimeCatalog` 公开白名单元数据），严禁下发 `.so`/`.dex`/`.jar`/`.dll`/`.exe`/脚本或专有二进制；客户端 MUST 使用内嵌只读公钥执行 ECDSA P-256（`SHA256withECDSA`，兼容 `minSdk = 26`）验签，并通过 Schema 与应用版本区间校验后原子切换生效，且 MUST NOT 静默覆写用户手改的单游戏配置。

> 验真状态：ECDSA P-256 验签与热更拉取生效已于手机真机 `#2026122502` 及 `#2026122601` 验真；非 `DIRECTX9` 开源组件公开受信任主机白名单硬校验与规则级版本区间归入 `v0.4.0` 补齐。

#### Scenario: 合法签名且版本匹配的声明式规则包原子生效
- **WHEN** 客户端拉取到新版云端规则包且通过 ECDSA P-256 验签、Schema 校验与当前应用 `versionCode` 区间匹配
- **THEN** 规则包经临时文件校验后原子切换为生效热更层，不覆写用户已手动调整的单游戏参数

#### Scenario: 伪造签名、格式损坏或含非白名单载荷的规则包被拒绝
- **WHEN** 规则包签名校验失败、JSON 结构非法或声明超出当前应用兼容范围
- **THEN** 客户端丢弃该规则包并维持原有生效规则或内置基线不变，不弹窗打断用户正常使用

### Requirement: 云端规则热更 2 次异常熔断与自动回滚内置基线
启用某版云端热更规则后，系统 MUST 持久化跟踪该规则版本下的连续启动异常与未捕获崩溃计数；当同一热更规则版本连续发生 2 次异常崩溃或启动失败时，熔断器 MUST 自动将该规则版本号加入本地黑名单并瞬间回滚至 APK 内置只读基线，确保应用在任何异常热更包下均可恢复正常启动。

> 验真状态：纯 JVM 单元测试已覆盖 1 次不误触、2 次触发熔断隔离与更高版本恢复；手机真机一键恢复内置与模拟坏包 2 次熔断待补验。

#### Scenario: 连续 2 次异常触发熔断并自动回滚内置基线
- **WHEN** 应用激活规则版本 `rulesVersion = N` 后连续发生 2 次未捕获崩溃或启动失败并在第 3 次冷启动恢复
- **THEN** 熔断器将版本 `N` 写入本地拉黑列表并切换回内置只读基线，后续静默检查跳过拉黑版本 `N` 直至远端发布更高已验签版本 `N+1`
