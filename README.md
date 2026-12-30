# 栞匣 · ShioriBox

<p align="center">
  <strong>面向主流骁龙 Android 手机与日用安卓平板的视觉小说 / Galgame 专用本地运行平台</strong><br/>
  A modern, isolated, dual-track visual novel &amp; galgame runner for Snapdragon Android phones and tablets.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-E5A96D.svg?style=flat-square" alt="License: MIT" /></a>
  <a href="https://github.com/caqingtgas/ShioriBox/releases/latest"><img src="https://img.shields.io/badge/Release-v0.4.4-5B8DEF.svg?style=flat-square" alt="Release: v0.4.4" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(arm64--v8a)-3DDC84.svg?style=flat-square" alt="Android 8.0+ arm64-v8a" />
  <img src="https://img.shields.io/badge/Kotlin-2.1%20%2B%20Jetpack%20Compose-7F52FF.svg?style=flat-square" alt="Kotlin + Jetpack Compose" />
</p>

> **当前版本：`v0.4.4`（`versionCode = 29` · 全覆盖视觉小说触控与键鼠操控体系版）**  
> 统一正式签名包名 **`io.github.caqingtgas.shioribox`**，可直接从 [GitHub Releases 最新版](https://github.com/caqingtgas/ShioriBox/releases/latest) 安装或由 `v0.3.x` / `v0.4.x` 应用内一键原地覆盖升级。  
> **四层验真实态**：1）**离线检查、隔离实调与真图门禁（已通过）**：三模块全量单元测试 **625/625 PASS**（含 `RuntimeNoticesConsistencyTest`、`WebGameTest`、`X11QueryKeymapTest`、`GameLibraryV5Test` 与 `WebVnInputDispatcherTest`）、X11 线上字节 / Room `v4 → v5` 真表迁移 / Chromium 106 段 JS 隔离实调通过、新增 9 张操控与设置真图（累计 **32/32** 多视口真实 Compose 渲染截图经目视签收）、全部 9/9 自有 ARM64 `.so` 满足 Android 16 16 KiB 页对齐与双侧非空 `GNU_RELRO` 隔离、全 DEX 零 API 34 `Path.of`、零 `BROWSABLE` 深链、全公仓脱敏零泄露、`apksigner verify` v2+v3 与官方证书指纹锁核验通过，并完成跨模型独立 `1+1` 复核 `PASS`；2）**连接健康（已通过）**：GitHub Releases `v0.4.4` 4 件套与最新清单共 5/5 外网 `HTTP 200` 及发布清单 ECDSA P-256 独立验签通过；3）**真机自然体验（待验）**：物理骁龙手机与实体安卓平板升级 `v0.4.4` 后的全覆盖操控体验（X11 轮询快进与 Alt 组合键、触控板四边悬停、5 模式快进单作品记忆与防卡键、左右黑边拇指快捷栏与底置 PC 功能小键盘及 `v0.4.0`–`v0.4.3` 待验链路）均标为**待用户升级 `v0.4.4` 实机补证**。详见 [路线图与里程碑](docs/路线图与里程碑.md)、[意图与产品蓝图](docs/意图与产品蓝图.md) 与 [ADR-003](docs/ADR-003-现代隔离架构与双轨运行重构.md)。

---

## 为什么做「栞匣 ShioriBox」？

现有 Android 端运行 PC 视觉小说的方案存在明显断层：
- **专用原生解释器**只覆盖少数老引擎，面对外挂补丁 DLL、加密封包或数十种私有 PC AVG 引擎无能为力；
- **通用 PC 模拟器**围绕 3D 大作跑分设计，在视觉小说场景下普遍存在多架构单容器串扰、CJK 字体度量失配与乱码、视频解码器缺位或安全模式致崩、网页内核作品误走重型转译、以及触控与界面极客化等问题。

**ShioriBox（栞匣）** 在 `v0.4.0` 完成面向视觉小说场景的现代架构全栈重塑，将全部底层复杂度收在后台，前台只留玩家秒懂的优雅体验：

1. **双架构干净隔离模板 + 按作品轻隔离 Prefix（告别单容器串扰）**
   - 彻底淘汰全游戏共用单容器热改注册表的旧方案，改由 **`ARM64EC` 与 `WoW64` 两套干净隔离的基础模板 + 每部作品独立轻量可变档案**（绝不硬链可写文件），并独立管理 `runtimes/` 生命周期（重装 `imagefs` 不抹除 Proton 与字体）；
   - 双引擎采用「**主力引擎先行 + 备用引擎按需补装**」，任一完整引擎栈（`ARM64EC + FEXCore` 或 `WoW64 + Box64`）就绪即可开推。
2. **统一书架双轨运行：Windows 兼容层 + 原生 Android WebView 轻运行舱**
   - 自动识别明文 HTML5、TyranoScript、RPG Maker MV/MZ 及标准非加密 Electron（纯 JVM 只读 `AsarArchiveReader` 零解包流式切片解析 `app.asar`），自动分流至内置 **原生 Android WebView 轻运行舱**满帧低发热运行；
   - 遇 `.node` 原生插件或加密封包自动无缝回落 Windows 兼容层（排障抽屉支持手动互切），双轨完整共享同一书架、贴边「栞」悬浮控条、退游首帧封面与 `.vnsave.zip` 跨设备存档管家。
3. **P0 开源合规清雷 + 6 文件纯开源多字体族 + 真实激活 LAVFilters**
   - 解包层与离线脚本 v3 双保险彻底清除上游 `imagefs` 暗藏的 18 个不可再分发微软字体；100% 换装 SIL OFL 1.1 纯开源多字体族（**Noto Sans/Mono CJK + Noto Serif CJK + BIZ UD 四族**），单一受管字体目录按「地区 × 衬线/无衬线 × 等宽/比例」生成映射并绕开 Proton 启动覆写，配合自研 `libvnlocale.so` 双通道拦截根治乱码、标题栏空白与对话裁切；
   - 模板首次初始化经 32 位 `regsvr32.exe /s` **真正注册激活开源 LAV Filters** 解码器；重做无毒「OP 视频安全模式」，严禁误禁 `mfplat` 保护音频依赖闭包，且绝不改删游戏原文件；
   - 19 项运行时目录 **100% 锁定固定 Git Commit / Release Tag 与 64 位 SHA-256**（0 浮动分支链接），并由纯 JVM `RuntimeNoticesConsistencyTest` 锁死三源归属一致。
4. **DRI3 硬件零拷贝直显 + 16 KiB Wrapper/Turnip HAL 智能路由 + 音画输入修复**
   - 升级 16 KiB 对齐修复版 `wrapper-gamenative-20261212` 与 `adrenotools-turnip26.0.0_R8`，正式打通受支持 Adreno 6xx/7xx 的 **Turnip HAL 智能路由**（不兼容芯片自动安全回退系统驱动）；
   - 落地 DRI3 `modifier 1255` 整帧 AHB **硬件零拷贝直绑 EGLImage**（锁外同步、分离 `Complete`/`Idle` 回执、局部更新或异常无感降级双缓冲），并修复 ALSA 短写补交、X11 `ButtonRelease` 掩码与有序 UTF-8 中文软键盘提交。
5. **零丢档高速空间三向比对 + 7 落点跨设备存档 + 安全双轨更新与 D7 诊断**
   - 针对 Android 16 外部存储 FUSE 延迟提供单游戏目录级**内部高速空间（`F:`）**，独立控制清单 + **SHA-256 共同基线三向比对** + 目录级会话占用锁，双端同时改动保留双份弹窗二选一、受损副本支持 SAF 救急导出；Room `v5` 显式记录配置来源列（`AUTO`/`MANUAL`）与单作品快进模式偏好，永不覆写玩家手调；
   - 自动扫描 7 类存档落点（含 Unity `AppData/LocalLow` 与轻运行舱 `WEBVIEW_DATA`），一键打包带 SHA-256 清单与防程序覆写的 `.vnsave.zip`；
   - 应用内更新强制校验发布清单 ECDSA P-256 签名与安装包指纹后唤起系统原生安装器（不做 Shizuku）；云端纯声明式热更落地公开受信任主机白名单、规则级版本上限、新本体自动退场与 2 次崩溃熔断；正式包严守三零默认与设置页常驻显式配对诊断。
6. **「藏书阁」双端一等美学与零误触手感**
   - 完整 Material 3 Design System（深浅双主题消冷启黑闪），360dp 手机竖屏双列不坍塌 `16:10` 横版画框（退游自动留存首帧封面 + 程序化古纸装帧卡 + 搜索排序），平板横屏常驻主从分栏（内容区 `max 760dp`）与竖屏侧滑抽屉，详情/设置/底座践行「前景说人话、排障折一层、专业折二层」渐进披露；
   - 全屏游玩页默认 Direct Touch（75ms 按压 + 低帧防连跳 + 直触滑块拖拽 + 触控板 `4dp` 轻点与四边悬停精准钳制）、修正双指上滑自然回看、默认关闭屏幕长按静默快进；双轨统一提供升级版贴边「栞」悬浮条（5 模式自由绑定快进单作品记忆 + 100% 防卡键释放）、可选「左右黑边拇指快捷栏」（4:3 黑边居中零遮挡 / 16:9 通透贴边）与底置折叠「PC 功能小键盘」（`F1–F12`、可锁修饰键与 5 项鼠标补充键），拦截系统侧滑误返并增设退出二次确认，透传外接键鼠与触控笔。

---

## 系统架构

```mermaid
flowchart TB
    subgraph App[":app · Kotlin + Jetpack Compose + Material 3 + Room v5"]
        Bookshelf["藏书阁双端界面（360dp 双列手机 / 平板主从分栏 / 16:10 封面）"]
        Detail["三层渐进披露详情 · 7 落点跨设备存档 · 双端冲突二选一"]
        GameUI["双轨全屏游玩页（Wine / WebView）· 栞栏/黑边快捷栏/PC小键盘"]
    end

    subgraph CoreVN[":core-vn · 纯 JVM 智能核心（零 Android 依赖）"]
        PE["PE32/PE64 + 延迟导入表 & 图标提取"]
        WebProbe["AsarArchiveReader & WebGameDetector"]
        Engine["30+ 引擎指纹 · 外挂白名单 · 双轨/Adreno 路由"]
        CJK["纯开源 6 字体族映射 · 动态 fonts.conf · 注册表直写"]
        Rules["19 项固定源目录 · P-256 热更验签 · 三源一致门禁"]
        DoctorSave["零误判闪退诊断 · 7 落点 .vnsave.zip 存档管家"]
    end

    subgraph Runtime[":core-runtime · 隔离双模板内核 + 零拷贝 + WebView 舱"]
        Prefix["ARM64EC / WoW64 独立模板 + 每作品轻隔离前缀 + LAV 激活"]
        Gfx["DRI3 AHB 硬件零拷贝 · 16 KiB Wrapper & Turnip HAL · ALSA/X11"]
        FastStore["高速空间 F:（独立清单 · SHA-256 三向比对 · 会话占用锁）"]
        WebPod["WebVnAssetServer（严格同源流式）& WebVnSaveBridge"]
        Touch["VnDirectTouchView（75ms 直触 · 滑块拖拽 · 中文软键盘）"]
    end

    App --> CoreVN
    App --> Runtime
    Runtime --> CoreVN
```

---

## 快速使用（玩家指南）

1. **安装正式签名本体 APK**：从 [GitHub Releases 最新版](https://github.com/caqingtgas/ShioriBox/releases/latest) 下载并安装正式签名包（当前最新为 **`ShioriBox-v0.4.4-arm64-release.apk`**，包名 `io.github.caqingtgas.shioribox`，`arm64-v8a`，约 14.6 MiB）。`v0.3.x` / `v0.4.x` 正式版用户可直接原地覆盖升级或通过应用内「检查更新」一键升级，书架记录与配对设置完整保留。
2. **安装一次「AVG 黄金底座」**：首次打开进入「底座」页，选择：
   - **一键在线拉取** 100% 锁定固定源的纯开源底座组件（主力引擎先行、备用引擎按需补装，自动校验 64 位 SHA-256），或
   - **导入离线包**（由 `./scripts/fetch-runtime-pack.sh` 生成的净空微软字体 `.shioripack v3` 或单个组件归档）。
3. **添加本地视觉小说目录**：将 PC 视觉小说文件夹放到手机或平板存储中，在「书架」点击添加目录，自动识别 Windows 原生或网页内核轨道、区域、外挂补丁并推荐最佳配置，一键开推；高频随机 I/O 作品可在详情页一键开启「内部高速空间」绕开 Android 16 FUSE 延迟。
4. **双轨应用内更新（可选，纯直连 GitHub）**：
   - 应用默认以 `6h` 冷却 + `ETag 304` 纯直连 GitHub 公开静态清单检查新版 APK（强制 ECDSA P-256 清单签名与安装证书指纹校验）与轻量兼容规则热更（可在设置页关闭自动检查回归纯离线模式）；
   - 兼容规则热更仅含纯文本配置并经 ECDSA P-256 验签与主机白名单校验，连续 2 次异常自动熔断回滚内置基线。

> **侧载与权限说明**：
> - 为兼容 Android 10+ 容器二进制执行权限，本体采用 `targetSdk = 28`；部分系统首次安装若提示“旧版应用”，点击继续安装即可。
> - `REQUEST_INSTALL_PACKAGES` 权限**仅用于在您确认更新并完成清单签名、SHA-256 与官方证书指纹校验后，唤起 Android 系统原生安装器更新 ShioriBox 本体**；绝不使用 Shizuku、绝不静默后台安装。
> - **首次从历史 `.debug` 测试包切换正式包迁移说明**：旧版 `.debug` 包（`.debug` 后缀）与正式包名不同，需并行安装过渡，导出 `.vnsave.zip` 备份存档并在正式版导回后即可卸载旧 `.debug` 包。

### 官方发布签名与规则验签公钥指纹（供社区验真）

| 公开验真项 | SHA-256 指纹 |
| --- | --- |
| **正式版 APK 签名证书（`io.github.caqingtgas.shioribox`）** | `c58487e413d555e1bc4402b936f1cce894fb263f5c622df0a8694f9b359d1797` |
| **ECDSA P-256 发布清单与规则热更公钥（SPKI）** | `ec8e80f890a1a3fd7351f77a35838bcec509c733234dd85a49308edcc6043bfe` |

---

## 开发者构建指南

### 环境依赖
- JDK 17
- Android SDK `platforms;android-35`、`build-tools;35.0.0`、`cmake;3.22.1`、`ndk;27.2.12479018`

### 常用命令
```bash
# 运行纯 JVM 核心全量单元测试（含四源归属一致性与 Asar/Web 探测）
./gradlew :core-vn:test --no-daemon --max-workers=2

# 运行运行时层与应用层单元测试（含多视口深浅双主题 Compose 截图测试）
./gradlew :core-runtime:testDebugUnitTest :app:testDebugUnitTest --no-daemon --max-workers=2

# 构建 Debug 与 Release APK 及 Lint 校验
./gradlew :app:assembleDebug :app:assembleRelease :app:lintVitalRelease --no-daemon --max-workers=2

# （可选）一键拉取并生成剔除隐藏微软字体、SHA-256 校验的离线黄金底座包（.shioripack v3）
./scripts/fetch-runtime-pack.sh
```

---

## 文档导航

- [意图与产品蓝图（`intent-v0.4-overhaul`）](docs/意图与产品蓝图.md)
- [路线图与里程碑](docs/路线图与里程碑.md)
- [ADR-001 架构决策记录（历史基线）](docs/ADR-001-架构决策记录.md)
- [ADR-002 统一签名发布与双轨更新架构](docs/ADR-002-统一签名发布与双轨更新架构.md)
- [ADR-003 现代隔离架构与双轨运行重构](docs/ADR-003-现代隔离架构与双轨运行重构.md)
- [模块接口契约（`contract-v4.0`）](docs/MODULE-CONTRACTS.md)
- [生态源码深研与架构选型报告](docs/生态源码深研与架构选型报告.md)
- [第三方开源归属与许可声明](THIRD_PARTY_NOTICES.md)
- [贡献指南](CONTRIBUTING.md)

---

## 合规与开源协议

- 本项目定位为**纯粹、通用、以本地离线游玩为核心的视觉小说兼容运行平台**，**不包含也不提供任何受版权保护的游戏资源、下载源、DRM 绕过逻辑、不可再分发商业/微软字体或微软专有二进制文件**（上游基础镜像内隐藏的微软字体已在解包层与 v3 离线打包脚本双保险彻底清除）。
- 正式签名包默认**零遥测、零内置私域地址与令牌、零外部 `BROWSABLE` 调试深链**；仅当用户在设置页「高级/诊断」常驻入口主动配对自有 HTTPS 诊断接收端（经主机/脱敏口令二次确认并实调 `/v1/healthz` 200）后才启用单局增量回传，且随时可一键解绑清空；本地手动导出脱敏诊断 ZIP 全程离线可用。
- 自有代码与精炼内核遵循 [MIT License](LICENSE)；全部 19 项运行时组件固定源与第三方开源归属详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
