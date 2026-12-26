# Contributing to ShioriBox（栞匣）

欢迎任何面向视觉小说运行稳定性、双端交互体验与开源生态兼容性的改进！

## 开发环境要求
- JDK 17（Temurin / OpenJDK）
- Android SDK API 35 + Build-Tools 35.0.0 + NDK `27.2.12479018` + CMake `3.22.1`
- 推荐通过 `gradle.properties` 与单路串行构建参数控制内存峰值，避免在低内存 Linux 主机上发生 OOM。

## 常用构建与验证命令
```bash
# 运行纯 JVM 核心（PE/Asar 解析、DLL 覆盖、引擎指纹、CJK 多字体注册表、诊断、存档与四源归属门禁）全量单元测试
./gradlew :core-vn:test --no-daemon --max-workers=2

# 运行运行时层与应用层单元测试（含多视口深浅双主题 Compose 截图测试）
./gradlew :core-runtime:testDebugUnitTest :app:testDebugUnitTest --no-daemon --max-workers=2

# 构建 Debug 与 Release APK 并运行 Lint 校验
./gradlew :app:assembleDebug :app:assembleRelease :app:lintVitalRelease --no-daemon --max-workers=2
```

## 合规与安全红线（提交必查）
1. 严禁提交任何受版权保护的游戏资产、破解/绕过 DRM 逻辑、商业下载源或私有测试样例。
2. 严禁将微软专有字体（如 `msyh.ttc`/`msgothic.ttc`/`simsun.ttc`/`arial.ttf`）或专有 DLL 提交进源码仓库，亦不得在运行时底座或离线 `.shioripack` 中保留上游镜像暗藏的不可再分发微软字体；内置/受管字体必须使用纯开源字体（如 SIL OFL 1.1 的 Noto CJK 与 Morisawa BIZ UD 系列）。
3. 严禁提交签名密钥或私有凭据（`.jks`/`.keystore`/`.p12`/`.pfx`/`.pem`/`.key`/`keystore.properties`/`signing.properties`/`rules-signing.*`/`telemetry.properties`）。
4. 新增视觉小说引擎指纹规则、CJK 字体别名、网页内核识别或闪退诊断规则时，请同步在 `:core-vn` 补充对应的 JUnit 回归测试。
5. 调整 `RuntimeCatalog` 开源组件时，URL 必须锁定 40 位固定 Git Commit SHA 或明确 Release Tag（严禁 `/main/`、`/master/`、`/latest/` 浮动链接），并同步更新 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)、`app/src/main/assets/THIRD_PARTY_NOTICES.txt` 与 `scripts/fetch-runtime-pack.sh`，确保 `RuntimeNoticesConsistencyTest` 100% 通过。
6. 提交 `rules/v1/rules-bundle.json` 兼容规则 PR 时须逐项自检：
   - 仅允许声明式纯文本配置（引擎指纹、路由/渲染与 `ddraw.ini` 参数、诊断规则、开源组件指针），严禁夹带二进制、可执行脚本、游戏资产或专有文件镜像；
   - `RuntimeCatalog` 热更组件指针必须使用锁定的公开受信任 `https://` 主机白名单（`raw.githubusercontent.com`、`github.com`、`objects.githubusercontent.com`、`downloads.gamenative.app`，可选专有 `DIRECTX9` 仅限 `download.microsoft.com`）、固定 commit/tag URL、64 位 SHA-256 与准确 `licenseSpdx` 字段（禁止将专有组件标为必装或打入 `.shioripack`）；
   - 规则包与高影响 `launchEnvPolicies` 须明确设置 `minAppVersionCode`/`maxAppVersionCode` 与 `peArchitectures`（避免旧热更反噬新版本），严禁同策略 `setEnv`/`unsetEnv` 重叠或清空 D7 诊断键；新本体若已内化历史热更，发版时须同步递增 `HotfixRulesConstants.BUILTIN_RULES_VERSION`；
   - PR 仅修改 `rules/v1/rules-bundle.json` 与对应回归测试，请勿伪造或手工提交 `rules/v1/rules-bundle.json.sig`（签名由维护者 / 正式发布流水线使用 ECDSA P-256 私钥统一签发）。
