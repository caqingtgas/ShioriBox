# Contributing to ShioriBox（栞匣）

欢迎任何面向视觉小说运行稳定性、双端交互体验与开源生态兼容性的改进！

## 开发环境要求
- JDK 17（Temurin / OpenJDK）
- Android SDK API 35 + Build-Tools 35.0.0 + NDK `27.2.12479018` + CMake `3.22.1`
- 推荐通过 `gradle.properties` 控制内存峰值，避免在低内存 Linux 主机上发生 OOM。

## 常用构建与验证命令
```bash
# 运行纯 JVM 核心（PE 解析 / DLL 覆盖 / 引擎指纹 / CJK 注册表 / 诊断 / 存档）全量单元测试
./gradlew :core-vn:test --no-daemon --max-workers=2

# 运行运行时层与应用层单元测试
./gradlew :core-runtime:testDebugUnitTest :app:testDebugUnitTest --no-daemon --max-workers=2

# 构建 Debug 与 Release APK（含 arm64-v8a libwinlator.so 与 libvnlocale.so）
./gradlew :app:assembleDebug :app:assembleRelease --no-daemon --max-workers=2
```

## 合规与安全红线（提交必查）
1. 严禁提交任何受版权保护的游戏资产、破解/绕过 DRM 逻辑、商业下载源或私有测试样例。
2. 严禁将微软专有字体（如 `msyh.ttc`/`msgothic.ttc`/`arial.ttf`）或专有 DLL 提交进源码仓库；内置字体必须使用开源字体（如 SIL OFL 1.1 的 Noto Sans CJK）。
3. 严禁提交签名密钥或私有凭据（`.jks`/`.keystore`/`.p12`/`.pfx`/`.pem`/`.key`/`keystore.properties`/`signing.properties`/`rules-signing.*`/`telemetry.properties`）。
4. 新增视觉小说引擎指纹规则、CJK 字体别名或闪退诊断规则时，请同步在 `:core-vn` 补充对应的 JUnit 回归测试。
5. 提交 `rules/v1/rules-bundle.json` 兼容规则 PR 时须逐项自检：
   - 仅允许声明式纯文本配置（引擎指纹、路由/渲染与 `ddraw.ini` 参数、诊断规则、开源组件指针），严禁夹带二进制、可执行脚本、游戏资产或专有文件镜像；
   - `RuntimeCatalog` 组件指针必须使用锁定的公开受信任 `https://` 主机白名单 URL、64 位 SHA-256 与准确 `license`/`upstreamUrl` 字段（可选专有组件必须标注不可打入 `.shioripack`）；
   - 凡新增或升级受管开源运行时组件指针，须同步更新仓库根部 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) §2 与 `app/src/main/assets/THIRD_PARTY_NOTICES.txt`；
   - PR 仅修改 `rules/v1/rules-bundle.json` 与对应回归测试，请勿伪造或手工提交 `rules/v1/rules-bundle.json.sig`（签名由维护者 / 正式发布流水线使用 ECDSA P-256 私钥统一签发）。
