# Spec Delta: crash-doctor

## REMOVED Requirements

### Requirement: Debug 双模隔离注入、仅 Debug 深链确认与 Release 零遥测硬隔离
**Reason**: 依据受控回溯 `intent-v0.3-signed-update`，正式交付统一收口至正式签名包名 `io.github.caqingtgas.shioribox`，废除编译期 `telemetry.properties` 硬编码与外部 `BROWSABLE` 调试深链（`shioribox-debug://telemetry`）。
**Migration**: 迁移至下方新增的「正式包三零默认与设置页常驻显式配对诊断回传」规格，由用户在设置页「高级/诊断」常驻入口主动一次配对自有 HTTPS 收件端并永久本地保存。

## ADDED Requirements

### Requirement: 正式包三零默认与设置页常驻显式配对诊断回传
正式签名包 `io.github.caqingtgas.shioribox` MUST 严格坚持三零默认（默认完全关闭远程回传、包内零私域地址/令牌硬编码、零外部 `BROWSABLE` 调试深链）并完整保留 D7 详细诊断与本地手动导出 ZIP；用户可在设置页「高级/诊断」常驻显式入口粘贴或手填自有 HTTPS 接收端配对串（无需隐藏连点手势），系统 MUST 校验 `https://`、弹窗展示目标域名与脱敏口令并实调 `/v1/healthz` 返回 `200` 后方永久本地保存，且支持一键解绑清空。

#### Scenario: 未配对正式签名包保持三零默认且完整保留本地诊断导出
- **WHEN** 用户安装并运行默认未配对的 `v0.3.0+` 正式签名包
- **THEN** 应用内不含预设私域地址或令牌、清单无外部 `BROWSABLE` 诊断深链、不发起任何诊断网络上传请求，本地 5 维详细诊断采集与手动导出诊断 ZIP 完全可用

#### Scenario: 用户通过设置页显式配对自有 HTTPS 收件端并一键解绑
- **WHEN** 用户在设置页「高级/诊断」粘贴合法 `https://` 配对串、在确认弹窗核对目标域名与脱敏口令并确认，目标端 `/v1/healthz` 返回 `HTTP 200`
- **THEN** 配置永久写入应用私有存储并激活既有单局增量 ZIP 异步回传队列；若传入 `http://` 或 `/v1/healthz` 非 `200` 则拒绝保存并展示中文原因；点击「一键解绑」立即清除凭据并停用回传
