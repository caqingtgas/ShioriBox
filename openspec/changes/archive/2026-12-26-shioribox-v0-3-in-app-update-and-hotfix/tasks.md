# Tasks: shioribox-v0-3-in-app-update-and-hotfix (v0.3.0)

## 1. `:core-vn` 纯 JVM 规则 Schema、ECDSA P-256 验签与基线合并层
- [x] 1.1 定义云端声明式兼容规则包 Schema（引擎指纹、Adreno/渲染与 `ddraw.ini` 参数、`CrashDoctorEngine` 规则及 `RuntimeCatalog` 公开白名单元数据）并实现纯 JVM ECDSA P-256（`SHA256withECDSA`，兼容 `minSdk = 26`）验签器与公开 HTTPS 主机白名单校验，经 `./gradlew :core-vn:test --no-daemon --max-workers=2`（78/78 PASS）验证合法签名、篡改拒收、越界版本与非白名单 URL 拦截全部通过
- [x] 1.2 实现「内置只读基线 + 已验签云端热更层」双层合并器与坏包/熔断回退逻辑（确保不覆写用户手改单游戏参数），纯 JVM 单元测试验证合并优先级与损坏 JSON 无感回退内置基线通过

## 2. `:core-runtime` 热更叠加与开源许可动态合并
- [x] 2.1 扩展 `RuntimeCatalog` 与运行环境策略消费已验签云端热更层（严守 64 位 SHA-256、公开受信任主机白名单、D1 `.shioripack` 原子拒绝非开源组件以及 D4/D5/D6 硬不变量零改动），并实现应用内 `THIRD_PARTY_NOTICES` 与热更组件归属声明的动态合并，经 `./gradlew :core-runtime:testDebugUnitTest --no-daemon --max-workers=2`（127/127 PASS）验证通过

## 3. `:app` 统一正式签名、双轨更新、熔断回滚与显式诊断配对
- [x] 3.1 升级正式构建至 `versionName = "0.3.0"` / `versionCode = 21`（统一正式包名 `io.github.caqingtgas.shioribox`）、补齐 `REQUEST_INSTALL_PACKAGES` 权限与更新缓存 `FileProvider` 路径；彻底移除外部 `shioribox-debug://telemetry` `BROWSABLE` 深链与编译期 `telemetry.properties` 硬编码，Release APK 571 条目核验零私域/零令牌/零外部深链通过
- [x] 3.2 实现绕开 `api.github.com` 限流的双静态资产更新客户端（`ETag` / `If-None-Match` `304` + `6h` 启动静默检查冷却 + 可关闭开关）、APK 下载进度/合作式取消、64 位 SHA-256 与 `PackageManager.getPackageArchiveInfo`（包名、递增 `versionCode`、签名证书 SHA-256 指纹）四重预检及 `FileProvider + ACTION_VIEW` 唤起系统原生安装器（零 Shizuku），`:app` 单元测试验证通过
- [x] 3.3 实现云端规则热更原子落盘（临时文件校验后原子切换）与 2 次连续异常崩溃/启动失败熔断器（自动拉黑坏版本并瞬回内置只读基线），单元测试验证 1 次异常不误触发、2 次连续异常触发拉黑回滚与更高版本解除跳过通过
- [x] 3.4 在设置页实现双轨更新控制区（版本展示、自动检查开关、立即检查、规则版本与熔断状态、更新进度/安装弹窗）与「高级/诊断」常驻显式配对入口（剪贴板粘贴或手填、无连点手势、`https://` 校验、确认弹窗展示域名与脱敏口令、实调 `/v1/healthz` 200 后永久持久化、一键解绑清空），调整悬浮胶囊「上报诊断」仅在已配对启用态渲染；`:app:testDebugUnitTest`（60/60 PASS）与 `docs/MODULE-CONTRACTS.md` `v3.0` 冻结完成（360dp 手机与平板宽屏实机目视归入第 5 节真机验收）

## 4. 签名门禁、CI 流水线、跨模型复核与文档同步（离线 / 隔离层）
- [x] 4.1 落实持久化 Release Keystore 与 ECDSA P-256 规则签名私钥出仓隔离（目录 `700` / 私钥 `400`）+ GitHub Secrets 配置与公开指纹锁定（APK 证书 SHA-256 `c58487e4...`、规则公钥 SPKI SHA-256 `ec8e80f8...`），CI/发布脚本强制 `zipalign -f -P 16 4` 先于 `apksigner sign`、`apksigner verify` v2+v3 与 `openssl dgst -sha256 -verify` 双验签均 `Verified OK`，扫描 APK 零私钥/凭据且 9/9 ARM64 `.so` 通过 16 KiB / `GNU_RELRO` 与全 DEX 零 `Path.of` 校验
- [x] 4.2 单路限内存跑通三模块全量单元测试 **265/265**（`:core-vn` 78 + `:core-runtime` 127 + `:app` 60）与 `:app:assembleRelease`/`:app:lintVitalRelease`，完成跨模型独立只读复核闭环（1 轮主审 + 1 次定向复验），并同步更新 `README.md`、`docs/意图与产品蓝图.md`、`docs/路线图与里程碑.md`、`CONTRIBUTING.md`（核验 `THIRD_PARTY_NOTICES.md` 13 项与 §4 口径完整对齐）

## 5. 真机实测验收清单（含承接原 `v0.2.9` 未验项 `5.2` / `5.3` · 核心主干已于 `v0.3.0`–`v0.3.3` 手机验真，余项保留未勾选并转入 `v0.4.0` 联合验收）
- [ ] 5.1 [2026-12-25 手机真机部分验真：已确认正式签名包 `io.github.caqingtgas.shioribox` 顺利安装、`WRAPPER_DISABLE_PLACED=0` 解除 32 位 DXVK 高地址溢出出画及 `cnc-ddraw` 托管 `renderer=gdi` 消除黑屏出画；余项待补验] 在骁龙 8s Gen 3 / Android 16 实测手机补验默认未配对态三零零外联、360dp 窄屏目视及 64 位 Unity 回归
- [ ] 5.2 [2026-12-25–26 手机真机部分验真：已确认 `v0.3.0 → v0.3.1 → v0.3.2 → v0.3.3` 连续跨版 App 内一键覆盖升级成功、云端规则热更 `#2026122502` 与 `#2026122601` 验签拉取生效；余项待补验] 实测启动静默检查（`ETag 304` + `6h` 冷却）、下载中途取消/校验失败阻断，以及热更一键恢复内置与模拟坏包 2 次崩溃熔断回滚
- [ ] 5.3 [2026-12-25 手机真机部分验真：已确认设置页「高级/诊断」常驻显式剪贴板一次配对成功并稳定自动回传完整 5 维诊断包（D7 等价原 Debug）；余项承接原 `shioribox-v0-2-9-debug-telemetry` 5.2 待补验] 补验一键解绑清空、游玩中悬浮胶囊一键手动上报，以及断网/关服场景零卡顿退服与恢复联网队列自动补传（含本地手动导出 ZIP 兜底）
- [ ] 5.4 [承接原 `shioribox-v0-2-9-debug-telemetry` 5.3 · 待实体平板补验] 确认正常日用安卓平板实机宽屏布局、更新交互与跨端存档体验（实体平板实机仍未发生，保留待平板真机验真标记并转入 `v0.4.0` 双端联合验收）

## Workflow follow-up
- `ADR-002` 阶段 B 退场清理已于 2026-12-25 获用户批准执行（下线临时 APK 分发清单与历史 `.debug` 预览包，永久保留个人自建诊断收件服务与离线黄金底座 `.shioripack`）。
- 2026-12-26 经全栈大审查与用户拍板 `intent-v0.4-overhaul`，核心主干能力（正式统一签名发布、跨版应用内更新、ECDSA P-256 规则热更、三零默认显式配对诊断）已在 `v0.3.0`–`v0.3.3` 真机验证生效；本变更携显式「待真机补验」标注同步至 `openspec/specs/` 并归档，以消除主规格与现行正式包的反向冲突，5.1–5.4 全部剩余边界项转入 `v0.4.0` 现代架构重构统一验收。
