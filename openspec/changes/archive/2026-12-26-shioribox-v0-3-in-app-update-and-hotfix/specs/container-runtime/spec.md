# Spec Delta: container-runtime

## ADDED Requirements

### Requirement: 已验签云端兼容规则热更叠加与开源许可动态合并
`RuntimeCatalog` 与容器运行环境策略（如环境变量覆写、`ddraw.ini` 兼容参数）MUST 支持在内置基线之上叠加经 ECDSA P-256 验签的云端声明式热更层：热更组件指针 MUST 严格校验 `https://`、锁定公开受信任主机白名单与 64 位 SHA-256，严守 D1（专有组件零内置、`.shioripack` 原子拒绝打包非开源组件）与 D4/D5/D6 硬不变量；应用内开源许可展示 MUST 动态合并内置 `THIRD_PARTY_NOTICES.txt` 与当前生效热更组件归属声明。

#### Scenario: 热更升级开源组件指针并同步展示开源许可归属
- **WHEN** 已验签云端规则包更新某开源运行时组件版本号、公开白名单 HTTPS URL、SHA-256 与许可证元数据
- **THEN** 「底座」页按新指针下载并校验 64 位 SHA-256，应用内「开源许可」页同步展示该热更组件的许可证与上游来源声明

#### Scenario: 热更组件指针命中非白名单域名或试图将专有组件标为可打包时被拦截
- **WHEN** 规则包包含未列入公开主机白名单的 URL 或缺少合法 64 位 SHA-256
- **THEN** 运行时目录拒绝加载该组件条目并安全回退内置目录定义，同时保持 D4/D5/D6 与 `.shioripack` 开源纯净性不受破坏
