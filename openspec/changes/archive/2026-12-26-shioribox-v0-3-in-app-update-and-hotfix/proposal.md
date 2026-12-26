# Proposal: ShioriBox v0.3.0 统一签名发布、双轨应用内更新与显式配对诊断

## Why
当前 `v0.2.x` 系列以 `.debug` 预览包与未签名 `release-unsigned` 双轨交付，玩家每次迭代均需手动下载侧载 APK，新游戏兼容参数或上游组件版本调整也必须等待整包重编译发布；同时旧版编译期注入 `telemetry.properties` 与外部 `BROWSABLE` 深链仅限 `.debug` 使用，既无法统一至正式包名，也存在外部唤起面。本变更依据受控回溯 `intent-v0.3-signed-update` 合并一步到位面向 **`v0.3.0`（`versionCode = 21`）**，统一正式签名发布 `io.github.caqingtgas.shioribox`，交付「GitHub 双静态资产直连静默检查 + 系统原生安装器一键更新」与「ECDSA P-256 验签 + 2 次熔断回滚的纯声明式云端兼容规则热更」双轨更新能力，并将诊断回传升级为正式包默认零遥测、零深链、设置页「高级/诊断」常驻显式一次配对模式。

## What Changes
- **统一正式签名发布与 16 KiB 指纹门禁（`:app` + 发布流水线）**：
  - **BREAKING（一次性切换）**：正式交付统一至正式包名 `io.github.caqingtgas.shioribox` 与持久化 PKCS12 签名证书（旧 `.debug` 预览包用户首次升级需并行安装并借 `.vnsave.zip` 存档与 `.shioripack` 底座迁移后卸载旧包，此后全量正式版支持原地覆盖升级）；
  - 严格执行 `zipalign -f -P 16 4` → `apksigner sign` → 官方证书 SHA-256 公钥指纹核验与 9/9 ARM64 `.so` 16 KiB / `GNU_RELRO` 校验；持久化签名证书与规则签名私钥定级为 Tier-0 不可再生资产实施出仓隔离与双层 Git 防泄露。
- **轨道 A · GitHub 双静态资产应用内一键更新（`:app`，明确不做 Shizuku）**：
  - 绕开 `api.github.com` 未认证限流，通过双静态公开资产 URL 配合 `ETag` / `If-None-Match`（`304 Not Modified`）与 `6h` 启动静默检查冷却拉取版本元数据（只读零追踪、设置页可开关与手动触发）；
  - 下载 APK 支持进度展示与合作式取消，落地后依次校验 64 位 SHA-256 及 `PackageManager.getPackageArchiveInfo`（包名、递增 `versionCode` 与签名证书 SHA-256 指纹与当前已装包一致），随后经 `FileProvider` + `ACTION_VIEW`（声明 `REQUEST_INSTALL_PACKAGES`）唤起 Android 系统原生包安装器由用户确认安装。
- **轨道 B · 纯声明式云端兼容规则热更 + ECDSA P-256 验签 + 2 次异常熔断回滚（`:core-vn` + `:core-runtime` + `:app`）**：
  - 仅下发声明式纯文本配置（引擎指纹、Adreno/渲染与 `ddraw.ini` 参数、`CrashDoctorEngine` 规则、`RuntimeCatalog` 公开白名单 HTTPS URL + 64 位 SHA-256 + 许可证归属元数据），严禁任何可执行二进制、脚本或专有文件镜像；
  - 采用客户端内嵌公钥执行 **ECDSA P-256（`SHA256withECDSA`）** 验签（原生兼容 `minSdk = 26`）与 Schema/应用版本范围校验后原子生效；绝不静默覆写用户手动修改的单游戏配置，应用内许可页动态合并展示热更增量组件归属；
  - 落地 2 次异常熔断保护：启用某版云端热更规则后若连续触发 2 次异常崩溃或启动失败，自动拉黑该规则版本并无感回滚至内置只读基线。
- **正式包常驻显式配对诊断回传（`:app`，废除外部 `BROWSABLE` 深链）**：
  - **BREAKING**：彻底移除外部 `shioribox-debug://telemetry` `BROWSABLE` 深链与编译期 `telemetry.properties` 硬编码，正式签名包默认完全关闭远程回传且零私域/零令牌；
  - 在设置页「高级/诊断」提供常驻显式配对入口（剪贴板粘贴或手填配对串，无需隐藏连点手势），强制 `https://`、弹窗展示目标域名与脱敏口令、实调 `/v1/healthz` 返回 HTTP `200` 后永久本地持久化并支持一键解绑清空；完整继承 D7 5 维深化抓取、单局增量包、幂等队列、胶囊一键上报与本地手动导出 ZIP。

## Capabilities

### New Capabilities
- `app-distribution-and-updates`: 统一正式签名发布与指纹锁、绕开 GitHub API 限流的双静态资产静默检查（`ETag 304` + `6h` 冷却）、SHA-256 与签名预检后经 `FileProvider` + `ACTION_VIEW` 唤起系统原生安装器更新，以及 ECDSA P-256 验签、纯声明式白名单约束与 2 次崩溃熔断回滚的云端兼容规则热更。

### Modified Capabilities
- `crash-doctor`: 从「仅 `debug` 编译期注入 + 外部深链、`release` 硬禁用」演进为「统一正式签名包三零默认（默认关闭、零私域硬编码、零 `BROWSABLE` 深链）+ 设置页常驻显式配对（`/v1/healthz` 200 实调校验）+ 完整继承 D7 5 维抓取与增量异步队列」。
- `dual-device-ui`: 新增设置页更新检查/自动检查开关/规则热更状态刷新、更新提示与安装引导弹窗、以及设置页「高级/诊断」常驻显式诊断配对与解绑控件；更新悬浮胶囊「上报诊断」显示条件为「已配对启用时可见」，保持双端自适应与 360dp 窄屏单行排版。
- `container-runtime`: 支持将已验签云端热更层叠加至 `RuntimeCatalog` 与运行环境变量/驱动参数，强制公开受信任 HTTPS 主机白名单、64 位 SHA-256、D1 零专有再分发与 D4/D5/D6 硬不变量，并在许可页动态合并呈现热更组件归属声明。
- `vn-analysis`: 引擎指纹、Adreno 预设路由与 `CrashDoctorEngine` 规则支持「内置只读基线 + 已验签纯声明式云端热更层」双层叠加，解析或验签失败零影响回退内置基线且保持 `:core-vn` 纯 JVM 零 Android 依赖。

## Impact
- **受影响模块与文件**：`:core-vn`（规则热更 Schema、纯 JVM 规则合并器、ECDSA P-256 验签器与单测）、`:core-runtime`（`RuntimeCatalog` 热更叠加与主机白名单校验、`THIRD_PARTY_NOTICES` 动态合并与单测）、`:app`（统一正式签名配置、`REQUEST_INSTALL_PACKAGES` 与 `FileProvider` 更新安装器、双静态资产 `ETag 304`/`6h` 轮询客户端、2 次熔断保护器、移除 `BROWSABLE` 深链、设置页显式配对与更新 UI、`versionName = "0.3.0"` / `versionCode = 21`）、`docs/ADR-002-统一签名发布与双轨更新架构.md` 与 `docs/MODULE-CONTRACTS.md`。
- **兼容与合规**：不破坏 Room `v3` 数据表、既有 `.vnsave.zip` 存档格式与 `.shioripack` 开源底座；遵循 D1–D9 硬决策锁，承接原 `shioribox-v0-2-9-debug-telemetry` 移交的 `5.2`/`5.3` 真机待验项。
