# Spec Delta: app-distribution-and-updates

## MODIFIED Requirements

### Requirement: 应用内 APK 全链校验与系统原生安装器更新
`AppUpdateChecker` MUST 默认强制校验发布清单 `release-manifest.json` 的 ECDSA P-256 签名（`requireSignature = true`），并缓存原始清单字节、签名与 `ETag`；用户下载新版 APK 时提供实时进度、独立下载代次与合作式取消，落地后依次校验 64 位 SHA-256 及 `PackageManager.getPackageArchiveInfo`（包名、递增 `versionCode`、签名证书指纹一致），任一失败立即清理坏缓存，校验通过后经 `FileProvider` + `ACTION_VIEW` 唤起系统原生安装器（零 Shizuku）。

#### Scenario: 发布清单缺少合法 ECDSA P-256 签名时拒绝更新提示
- **WHEN** `AppUpdateChecker` 获取到无 `.sig` 或签名校验失败的 `release-manifest.json`
- **THEN** 更新检查器拒绝采信该清单、不展示更新弹窗并保留当前稳定状态

#### Scenario: 校验通过后移交系统原生包安装器
- **WHEN** 用户点击下载正式版更新且 APK 通过 SHA-256、包名、递增 `versionCode` 与签名指纹四重校验
- **THEN** 系统通过 `FileProvider` 授权只读 URI 并以 `ACTION_VIEW` 唤起 Android 原生安装确认页，由用户最终确认安装

#### Scenario: 校验失败或签名不一致时拒绝唤起安装并清理缓存
- **WHEN** 下载的 APK 出现 SHA-256 不匹配、`versionCode` 未递增或签名证书指纹与当前已装正式包不一致
- **THEN** 系统立即删除该临时 APK 文件、阻断安装唤起并向用户展示明确中文校验失败提示

### Requirement: 云端纯声明式兼容规则热更与 ECDSA P-256 验签
云端热更 MUST 仅下发纯文本声明式配置（严禁二进制、脚本或专有镜像），客户端内嵌公钥执行 ECDSA P-256 验签并强制实施防反噬与安全门禁：`BUILTIN_RULES_VERSION` 升级至 `2026122602L` 自动淘汰旧缓存；`HotfixLaunchEnvPolicy` 支持规则级 `minAppVersionCode`/`maxAppVersionCode` 与 `peArchitectures` 过滤；`HotfixRulesVerifier` 强制非 `DIRECTX9` 开源组件公开受信任主机白名单（`raw.githubusercontent.com`/`github.com`/`objects.githubusercontent.com`/`downloads.gamenative.app`，`DIRECTX9` 仅限 `download.microsoft.com`）、拦截同策略 `setEnv`/`unsetEnv` 重叠键并保护 D7 诊断键；`HotfixRulesStore` 单文件原子持久化且不覆写用户手改配置。

#### Scenario: 合法签名且版本匹配的声明式规则包原子生效
- **WHEN** 客户端拉取到新版云端规则包且通过 ECDSA P-256 验签、主机白名单、冲突检查与版本/架构区间匹配
- **THEN** 规则包经单文件原子落盘切换为生效热更层，不覆写用户已手动调整的单游戏参数

#### Scenario: 非白名单开源组件 URL 或同策略冲突键被直接拒收
- **WHEN** 规则包包含指向 `https://example.org/foo.tar.zst` 的开源组件覆盖，或同一 `launchEnvPolicy` 的 `setEnv` 与 `unsetEnv` 出现同名键，或试图清空 `WRAPPER_LOG_LEVEL`
- **THEN** `HotfixRulesVerifier` 拒绝加载该规则包并维持现有稳定配置或内置基线不变

#### Scenario: 新本体升级后自动淘汰旧热更且支持规则级版本与架构过滤
- **WHEN** `v0.4.0`（`BUILTIN_RULES_VERSION = 2026122602L`）冷启动时磁盘遗留 `#2026122601` 旧缓存，或新规则包中某策略声明 `peArchitectures = [X86_32]` 且 `maxAppVersionCode = 25`
- **THEN** 旧缓存被自动淘汰回归新内置基线；新规则仅在匹配 PE32 与版本区间内生效

#### Scenario: 伪造签名、格式损坏或含非白名单载荷的规则包被拒绝
- **WHEN** 规则包签名校验失败、JSON 结构非法或声明超出当前应用兼容范围
- **THEN** 客户端丢弃该规则包并维持原有生效规则或内置基线不变，不弹窗打断用户正常使用
