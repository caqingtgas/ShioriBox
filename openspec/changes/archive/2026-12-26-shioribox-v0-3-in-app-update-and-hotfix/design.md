# Design: ShioriBox v0.3.0 统一签名发布、双轨应用内更新与显式配对诊断

## Context
详见 [proposal.md](proposal.md) 与 [ADR-002-统一签名发布与双轨更新架构.md](../../../../docs/ADR-002-统一签名发布与双轨更新架构.md)。截至 `v0.2.13`（`versionCode = 20`），ShioriBox 维持 `:core-vn`（纯 JVM）+ `:core-runtime`（Android Library + NDK 9 个 16 KiB 对齐 `.so`）+ `:app`（Compose + Room v3，`minSdk = 26`，`targetSdk = 28`）三模块分层。本变更合并一步到位发布 **`v0.3.0`（`versionCode = 21`）**，在不破坏既有容器底座、Room `v3` 表结构与 D1–D9 硬不变量的前提下，将分发、规则迭代与诊断回传重构为面向正式签名包的长期可持续架构。

## Goals / Non-Goals

**Goals:**
- 统一正式交付包名为 `io.github.caqingtgas.shioribox`，以持久化 PKCS12 证书签发并通过 16 KiB 页对齐与官方证书 SHA-256 指纹锁门禁；
- 以零限流风险、零用户追踪方式实现 GitHub 双静态资产静默检查（`ETag 304` + `6h` 冷却）与全链校验后的系统原生安装器一键更新；
- 实现纯声明式云端兼容规则热更（ECDSA P-256 验签 + 公开主机白名单 + `THIRD_PARTY_NOTICES` 动态合并 + 2 次异常熔断自动回滚内置基线）；
- 废除外部 `BROWSABLE` 深链与编译期 `telemetry.properties` 硬编码，在正式签名包提供三零默认 + 设置页「高级/诊断」常驻显式一次配对（实调 `/v1/healthz` 200 后永久持久化）与完整 D7 诊断能力。

**Non-Goals:**
- 不引入 Shizuku、Root 静默装包或任何绕过 Android 原生包安装器确认页的机制；
- 不通过规则热更下发 `.so`/`.dex`/`.jar`/`.dll`/`.exe`、脚本或微软专有文件镜像；
- 不新增自建公网中转更新服务器或用户账号体系；
- 不改动 D4（`WarmWineServer` 先 `-k15` 后清客户端与 Box64 保守配置）、D5（`libvulkan_wrapper.so` 约束）与 D6（ARM64EC 驱动重链）。

## Decisions

### 1. 规则验签选用 ECDSA P-256（`SHA256withECDSA`）而非 Ed25519
- **选择**：采用标准 NIST P-256（`EC` / `SHA256withECDSA`），公钥以只读常量内嵌于 `:core-vn` / 客户端，签名验证完全依赖标准 JVM / Android JCA（无需引入 BouncyCastle 等大体积第三方依赖）。
- **理由**：项目 `minSdk = 26`（Android 8.0），Android 原生 JCA 对 Ed25519 支持直至 API 33 才稳定落地；ECDSA P-256 在 API 26–36 与服务端 JDK 17 上均原生零依赖支持，且可直接在 `:core-vn` 纯 JVM 单测覆盖全部验签与篡改用例。

### 2. 绕开 `api.github.com` 限流：双静态公开资产 URL + `ETag 304` + `6h` 冷却
- **选择**：分别使用公开静态发布清单（如 GitHub Releases `latest/download/update-manifest.json`）与静态规则清单（如公开仓库/Release 静态 `rules-bundle.json` + 对应 ECDSA 签名），禁用未认证 `api.github.com/repos/.../releases/latest` 轮询。
- **理由**：未认证 `api.github.com` 按出口 IP 严格限制 `60 req/h`，移动蜂窝 NAT 或共享代理环境下极易误触 `403`；静态资产走 GitHub CDN，配合客户端本地持久化的 `ETag`（请求带 `If-None-Match`，未更新时返回 `HTTP 304` 零正文）与 `6h` 启动静默检查冷却，既零限流又近乎零流量开销。

### 3. APK 安装安全链：SHA-256 + `PackageManager.getPackageArchiveInfo` 签名预检 + `FileProvider` 原生安装器
- **选择**：APK 下载至应用私有缓存目录（`cacheDir/updates/`，声明于 `file_paths.xml`），落地后先校验 64 位 SHA-256，再经 `PackageManager.getPackageArchiveInfo(..., GET_SIGNING_CERTIFICATES / GET_SIGNATURES)` 校验包名等于 `io.github.caqingtgas.shioribox`、`versionCode` 严格大于当前版本、且证书 SHA-256 指纹与当前运行包完全一致；全部通过后才通过 `FileProvider.getUriForFile` + `Intent(ACTION_VIEW)` 唤起系统安装器（需 `REQUEST_INSTALL_PACKAGES`）。
- **替代否决**：否决 Shizuku 静默装包（增加玩家额外门槛、维护面与权限争议）。

### 4. 纯声明式规则分层合并与 2 次崩溃熔断回滚
- **模块边界**：
  - `:core-vn`（纯 JVM）：定义规则包 Schema、ECDSA P-256 验签器、公开主机白名单校验器与「内置基线 + 热更覆盖层」纯函数合并器（覆盖引擎指纹、Adreno 预设、环境变量/`ddraw.ini` 参数、`CrashDoctorEngine` 规则与 `RuntimeCatalog` 条目）；
  - `:core-runtime`：支持消费合并后的 `RuntimeCatalog` 与运行参数，严守 D1（非白名单域名拒绝、`.shioripack` 拒绝非开源）与 D4/D5/D6，提供动态合并 `THIRD_PARTY_NOTICES.txt` 与热更组件归属的汇总方法；
  - `:app`：将已验签规则包原子落盘至 `filesDir/hotfix_rules/`（先写 `.tmp` 校验再 `renameTo`），以共享偏好持久化熔断状态（`activeRulesVersion`、`consecutiveFailures`、`blocklistedVersions`）。
- **熔断机制**：应用启动加载热更规则前记录本次“待确认启动”（或捕获到未捕获异常 / 启动期关键崩溃时递增计数）；启动稳定进入主界面后复位计数；若同一规则版本连续累满 **2 次异常**，下次启动立即将该版本加入本地拉黑集并切回内置只读基线。

### 5. 正式包显式诊断配对（零 `BROWSABLE` 深链、零连点手势）
- **选择**：彻底删除 `app/src/debug/AndroidManifest.xml` 中的 `shioribox-debug://telemetry` `BROWSABLE` intent-filter 与 `BuildConfig` 中的私域默认注入逻辑，将诊断配对与异步回传模块统一至正式包主源码集，但默认处于未配对关闭态；在设置页「高级/诊断」提供常驻显式「配置诊断收件端」入口（支持剪贴板粘贴或手填配对串），弹出确认框展示目标主机名与脱敏口令，实调目标端 `GET /v1/healthz` 返回 `HTTP 200` 后持久化至应用私有存储，支持一键解绑清空。
- **理由**：既消除外部 `BROWSABLE` 深链被网页/第三方 App 恶意唤起的风险，又免除隐藏连点 7 次的高摩擦彩蛋式操作，同时严守正式包三零默认合规红线。

### 6. 构建、签名与 CI 分层（单路限内存 + Tier-0 保全）
- 本地重型 Gradle 构建沿用单路限内存参数（`./gradlew ... --no-daemon --max-workers=2`）；
- 正式签名严格按 `zipalign -f -P 16 4` → `apksigner sign` → `apksigner verify --print-certs` 指纹锁比对 → `llvm-readelf -lW` 9/9 ARM64 `.so` 16 KiB/RELRO 校验顺序执行；
- 持久化 Release Keystore 与 ECDSA P-256 规则签名私钥定级为 Tier-0 不可再生资产，物理出仓存放（目录 `700`、私钥 `400`），配 GitHub Secrets 签发槽与维护者离线加密副本，公开 `.gitignore` + 本地 `.git/info/exclude` + CI APK 扫描三层防泄露。

## Risks / Trade-offs
- **[首次切换正式包名需迁移]** 历史 `.debug` 预览包与正式包名不同，无法原地覆盖 → 在 Release Notes、README 与升级引导中提供明确的一步迁移说明（导出 `.vnsave.zip` 存档、复用 `.shioripack` 底座后安装正式包并卸载旧 `.debug` 包）。
- **[Tier-0 密钥永久丢失风险]** 若 Release Keystore 丢失将导致全量正式用户无法覆盖升级 → 强制三副本（宿主机独立密库 + GitHub Secrets + 用户离线加密备份）+ 证书 SHA-256 公钥指纹锁定门禁。
- **[规则热更引入意外兼容性回退]** 错误规则参数可能导致启动闪退 → 纯声明式白名单 + ECDSA P-256 验签 + 不覆盖用户单游戏手改项 + 2 次异常自动熔断回滚内置基线。
- **[旧临时分发通道过早下线风险]** 若在正式包未真机验真前即撤除旧 `.debug` 通道可能失去回退网 → 按 `ADR-002` 分两阶段退场：正式版真机闭环后再下线旧临时 APK 分发清单，个人自建诊断收件服务永久留存供正式包配对使用。

## Migration Plan
1. 完成双层防泄露加固、旧变更 `shioribox-v0-2-9-debug-telemetry` 归档与本 `v0.3.0` 提案及 `ADR-002` 冻结；
2. 宿主机受限密库建库（Release Keystore + ECDSA P-256 规则密钥）并配置 GitHub Secrets 与用户离线备份；
3. 按 `:core-vn` → `:core-runtime` → `:app` → CI/规则仓 顺序落地全量实现、单测、16 KiB/指纹门禁与跨模型独立只读复核；
4. 发布 `v0.3.0`（`versionCode = 21`）正式签名包至 GitHub Releases，在真机完成首次并行迁移、双轨更新实测、配对回传与原 `5.2` 胶囊/断网补传验收；
5. 正式版真机闭环后，再由用户/总主确认触发旧临时预览分发清理（阶段 B），并同步归档本 OpenSpec 变更。
