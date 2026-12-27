package io.github.caqingtgas.shioribox.core.doctor

import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder

object CrashDoctorEngine {
    // Keep the original 4 Ki-character head window and an equally sized tail on oversized lines.
    private const val LINE_SCAN_LIMIT = 2 * 4096 + 3
    private const val BLACK_SCREEN_RATIO_THRESHOLD = 0.90f
    private val vc = Regex("""\b(?:msvcp|vcruntime|msvcr)[a-z0-9_]*\.dll\b""", RegexOption.IGNORE_CASE)
    private val dx9 = Regex("""\bd3dx9_[a-z0-9_]+\.dll\b""", RegexOption.IGNORE_CASE)
    private val missing = Regex("""(?i)\b(?:import_dll|not found|missing|cannot (?:find|load)|could not (?:find|load)|failed to (?:open|load)|unresolved)\b""")
    private val failure = Regex("""(?i)(?:\berr:|\b(?:error|fail(?:ed|ure)?|crash(?:ed)?|fatal|unsupported|exception|segfault|cannot|could not|not found|abort(?:ed)?)\b|\b(?:VK_ERROR_[A-Z_]+|c0000135|c0000005|0x800402[0-9a-f]{2})\b)""")
    private val video = Regex("""(?i)\b(?:directshow|dshow|quartz|winegstreamer|gstreamer|mfplat|media foundation|lav(?:video|splitter|audio))\b""")
    private val graphics = Regex("""(?i)\b(?:Vulkan|DXVK|Turnip|vkCreateInstance|vkCreateDevice|freedreno|VK_ERROR_[A-Z_]+)\b""")
    private val driverError = Regex("""(?i)\b(?:turnip|freedreno|vkCreateInstance|vkCreateDevice|VK_ERROR_(?:INCOMPATIBLE_DRIVER|INITIALIZATION_FAILED|DEVICE_LOST)|no (?:suitable )?(?:physical )?device)\b""")
    private val explicitLocaleOrPathError = Regex("""(?i)(?:invalid (?:byte|character|multibyte)(?: sequence)?|illegal (?:byte|character|multibyte) sequence|invalid (?:file ?name|path)|(?:code ?page|shift[- ]?jis|CP932|CP936|CP950|locale).{0,44}(?:mismatch|not supported|fail|invalid|wrong)|(?:failed to (?:open|find)|no such file).{0,200}[\u0080-\uFFFF]|乱码|文字化け)""")
    private val localeError = Regex("""(?i)(?:invalid (?:byte|character|multibyte)(?: sequence)?|illegal (?:byte|character|multibyte) sequence|invalid (?:file ?name|path)|(?:code ?page|shift[- ]?jis|CP932|CP936|CP950|locale).{0,44}(?:mismatch|not supported|fail|invalid|wrong)|(?:failed to (?:open|find)|no such file).{0,200}[\u0080-\uFFFF]|乱码|文字化け|\uFFFD)""")
    private val benignWow64InitPeb = Regex("""(?i):err:environ:init_peb\s+starting\b.*\bin experimental wow64 mode\b""")
    private val wantsJapanese = Regex("""(?i)\b(?:cp932|shift[-_ ]?jis|ja[_-]JP|932)\b|[\u3040-\u30ff]""")
    private val x86 = Regex("""(?i)\b(?:i[3-6]86|x86(?![_-]?64)|32[- ]?bit|win32|wow64|PE32(?!\+))\b""")
    private val translator = Regex("""(?i)\b(?:ARM64EC|FEX(?:Core)?|WOWBox64|STATUS_INVALID_IMAGE_FORMAT|c000007b)\b""")
    private val prefixCoreMissing = Regex("""(?i)(?:could not load kernel32\.dll|init_wow64 could not load)""")
    private val enigmaVirtualBox = Regex("""(?i)\b(?:ZwExtendSection|ZwQueryDirectoryFileEx|Enigma Virtual Box)\b""")

    private val noFrame = Regex("""(?i)\b(?:black[- ]screen|no X11 window was mapped|no (?:visible |rendered |presented )?frames?|(?:frames|presentedFrames|renderedFrames)\s*[=:]\s*0\b|0 frames (?:rendered|presented))\b|黑屏|无帧|未出画""")
    private val dxvkToWineD3d = Regex("""(?i)\bDXVK\b[^\r\n]{0,120}(?:->|→|fallback to|falling back to)\s*WineD3D\b""")
    private val graphicsRecovered = Regex("""(?i)\b(?:first frame (?:presented|rendered)|(?:(?:presented|rendered)\s+[1-9]\d*\s+frames?)|(?:[1-9]\d*\s+frames?\s+(?:presented|rendered))|(?:frames|presentedFrames|renderedFrames)\s*[=:]\s*[1-9]\d*|(?:device|swap ?chain) (?:creation succeeded|created successfully|successfully (?:created|initialized))|successfully (?:created|initialized) (?:a |the )?(?:Vulkan )?(?:device|swap ?chain))\b""")
    private val gpuVendor = Regex("""(?i)\b(?:Adreno|Qualcomm)\b""")
    private val extensionRejected = Regex("""(?i)(?:pNext|extension(?:s| chain)?|VK_[A-Za-z0-9_]+)""")
    private val rejection = Regex("""(?i)(?:reject|not supported|unsupported|not present|fail|VK_ERROR_(?:EXTENSION_NOT_PRESENT|FEATURE_NOT_PRESENT))""")
    private val missingCdRom = Regex("""(?i)(?:\bno (?:usable |available )?cd[- ]?rom(?: drives?)?\b|\bcd[- ]?rom(?: drive)? (?:not found|not detected|missing)\b|\b(?:cannot|could not|unable to) (?:find|detect) (?:a |the )?cd[- ]?rom(?: drive)?\b|(?:没有|未检测到|找不到|找不着|没有找到)(?:可用的)?(?:光驱|光碟机)|CD[- ]?ROMドライブが見つかりません)""")
    private val regToolBinary = Regex("""(?i)\b(?:regedit|reg)\.exe\b""")
    private val regToolLogSource = Regex("""(?i)(?:^\s*(?:regedit|reg)(?:\.exe)?\s*:|:(?:err|warn):(?:regedit|reg):)""")
    private val regToolErrorDetail = Regex("""(?i)\b(?:unable to|invalid|denied|access is denied)\b""")
    private val regHelperFatal = Regex(
        """(?i)\b(?:unhandled exception|page fault|segfault|segmentation fault|SIGSEGV|SIGABRT|fatal signal \d+|wine:\s*unhandled|assertion(?: .{1,160})? failed|Wine shutdown not confirmed)\b"""
    )
    private val d3dCompilerError = Regex("""(?i)\bd3dcompiler:D3DCompile2\b[^\r\n]{0,160}\bFailed to compile shader\b""")
    private val vk32BitPointerOverflow = Regex("""(?i)\b(?:wine_vkMapMemory2KHR|vkMapMemory2(?:KHR)?)\b[^\r\n]{0,160}\bdoes not fit 32-bit pointer\b""")
    private val dxvkMappingOom = Regex("""(?i)\bDxvkMemoryAllocator:\s*Mapping memory failed with VK_ERROR_OUT_OF_HOST_MEMORY\b""")
    private val dxvkAllocationFailed = Regex("""(?i)\bDxvkMemoryAllocator:\s*Memory allocation failed\b""")
    private val mediaChainFailure = Regex("""(?i)DelayLoadFailureHook|winegstreamer_create_wm_sync_reader|\b0x80000100\b""")

    fun isRegistryHelperCompletionCode(exitCode: Int): Boolean = exitCode == 0 || exitCode == 1 || exitCode == 137

    @JvmOverloads
    fun diagnose(
        logText: String,
        context: CrashContext,
        hotfixRules: HotfixRulesBundle? = HotfixRulesHolder.current(),
    ): List<DiagnosticFinding> {
        // Strip launcher headers once, before both line scans and cross-line correlations.
        val evidence = if ('#' !in logText) logText else logText.lineSequence()
            .filterNot { it.trimStart().startsWith("# ") }.joinToString("\n")
        return diagnoseEvidence(evidence, context, hotfixRules)
    }

    private fun diagnoseEvidence(
        logText: String,
        context: CrashContext,
        hotfixRules: HotfixRulesBundle?,
    ): List<DiagnosticFinding> {
        // Match against bounded text, but redact the original line before clipping displayed evidence.
        fun firstEvidence(matches: (String) -> Boolean): String? = logText.lineSequence().firstOrNull {
            val bounded = abbreviateMiddle(it, LINE_SCAN_LIMIT)
            bounded.isNotBlank() && matches(bounded)
        }
        val unconfirmedHelperExit = context.isRegistryHelper && context.exitCode == -1
        if (context.terminatedByUser && !unconfirmedHelperExit) {
            if ((context.lastCanvasBlackRatio ?: -1f) >= BLACK_SCREEN_RATIO_THRESHOLD) {
                firstEvidence { d3dCompilerError.containsMatchIn(it) }?.let { line ->
                    return listOf(d3dCompilerFinding(line))
                }
            }
            return emptyList()
        }
        val earlyAbort = context.exitCode != 0 && context.runDurationMs in 0..15_000
        val findings = mutableListOf<DiagnosticFinding>()
        // Batch-wrapped registry tools commonly run regedit.exe cleanly, print GBK console text
        // decoded as U+FFFD, and exit 1 from an unprivileged `ping` countdown on Android.
        // Recognize both trace+loaddll lines and Wine's routine WoW64 init_peb startup banner,
        // while keeping genuine regedit failures and explicit file-open/path errors unmasked.
        var regToolExecuted = false
        var regToolFailed = false
        var regToolFailureLine: String? = null
        var fatalHelperLine: String? = null
        if (context.isRegistryHelper) {
            for (raw in logText.lineSequence()) {
                val line = abbreviateMiddle(raw, LINE_SCAN_LIMIT)
                if (line.trimStart().startsWith("#")) continue
                if (fatalHelperLine == null && regHelperFatal.containsMatchIn(line)) fatalHelperLine = raw
                val isBinaryRef = regToolBinary.containsMatchIn(line)
                val isToolLog = regToolLogSource.containsMatchIn(line)
                if (!isBinaryRef && !isToolLog) continue
                val isRealFailure = !benignWow64InitPeb.containsMatchIn(line) && (
                    failure.containsMatchIn(line) ||
                        (isToolLog && regToolErrorDetail.containsMatchIn(line))
                    )
                if (isRealFailure) {
                    regToolFailed = true
                    if (regToolFailureLine == null) regToolFailureLine = raw
                } else if (isBinaryRef) {
                    regToolExecuted = true
                }
            }
        }
        val regToolCleanRun = regToolExecuted && !regToolFailed
        fun find(
            id: String, severity: DiagnosisSeverity, title: String, explanation: String, label: String,
            action: RepairActionType, line: String
        ) {
            val evidence = abbreviateMiddle(scrubSensitivePaths(line), 400)
            findings.add(DiagnosticFinding(id, severity, title, explanation, label, action, evidence))
        }
        if (context.launchTrack == LaunchTrack.NATIVE_WEBVIEW) {
            if (context.exitCode == 0) return emptyList()
            val line = firstEvidence { failure.containsMatchIn(it) || it.contains("net::ERR_") }
                ?: context.webProbe.fallbackReasonZh ?: "exitCode=${context.exitCode}"
            if (context.hasWindowsExecutable) {
                find("webview-runtime", DiagnosisSeverity.HIGH, "内置轻运行舱无法运行此作品",
                    context.webProbe.fallbackReasonZh ?: "网页运行中断，可以使用作品自带的 Windows 程序重试。",
                    "切换到 Windows 兼容层", RepairActionType.SWITCH_TRACK_WINDOWS, line)
            } else {
                find("webview-runtime", DiagnosisSeverity.HIGH, "网页运行中断",
                    "请检查网页入口及资源文件是否完整。", "导出诊断包", RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, line)
            }
            return findings
        }
        val mediaFailure = if (context.exitCode != 0) firstEvidence(mediaChainFailure::containsMatchIn) else null
        if (context.videoSafeMode && mediaFailure != null) {
            find("video-safe-mode-media-chain", DiagnosisSeverity.HIGH, "视频安全模式中断了媒体组件加载",
                "作品需要完整的媒体组件。关闭视频安全模式恢复完整媒体链，再启动作品。",
                "关闭视频安全模式", RepairActionType.DISABLE_VIDEO_SAFE_MODE, mediaFailure)
        }
        firstEvidence { prefixCoreMissing.containsMatchIn(it) }?.let { line ->
            find("wine-prefix-incomplete", DiagnosisSeverity.HIGH, "Wine 容器系统目录尚未完整初始化",
                "缺少核心系统 DLL（如 kernel32 / wow64）。请回到「底座」页点击初始化容器或重装 Proton 引擎后再试。",
                "打开底座初始化", RepairActionType.OPEN_RUNTIME_PREFIX, line)
        }
        if (context.exitCode != 0 &&
            logText.contains("ZwExtendSection", ignoreCase = true) &&
            (logText.contains("ZwQueryDirectoryFileEx", ignoreCase = true) || logText.contains("ZwCreateProcessEx", ignoreCase = true))
        ) {
            firstEvidence { enigmaVirtualBox.containsMatchIn(it) }?.let { line ->
                find("enigma-virtual-box", DiagnosisSeverity.HIGH, "检测到 Enigma Virtual Box 单文件封包",
                    "此类单文件整合汉化补丁通过底层 NT 钩子虚拟化文件，在 Wine WoW64 下极易卡死黑屏。建议改用同目录未封包的原版主程序，或在电脑上用开源工具 evbunpack 解出补丁文件后运行。",
                    "导出诊断包", RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, line)
            }
        }
        firstEvidence { vc.containsMatchIn(it) && missing.containsMatchIn(it) }?.let { line ->
            val dll = vc.find(abbreviateMiddle(line, LINE_SCAN_LIMIT))?.value.orEmpty()
            val is14 = Regex("""(?i)(?:msvcp|msvcr|vcruntime)14\d""").containsMatchIn(dll)
            find("missing-vc-redist", DiagnosisSeverity.HIGH,
                if (is14) "缺少 Visual C++ 2015–2022 运行库" else "缺少 Visual C++ 运行库",
                "程序找不到 $dll。按游戏位数从微软官方安装对应运行库后再试。",
                "查看安装指引", RepairActionType.INSTALL_VC_REDIST, line)
        }
        firstEvidence { dx9.containsMatchIn(it) && missing.containsMatchIn(it) }?.let { line ->
            val dll = dx9.find(abbreviateMiddle(line, LINE_SCAN_LIMIT))?.value.orEmpty()
            find("missing-d3dx9", DiagnosisSeverity.HIGH, "缺少旧版 DirectX 9 组件",
                "程序找不到 $dll。可在底座页选择微软官方 DirectX 9 组件，按需安装后重试。",
                "查看 DirectX 9 组件", RepairActionType.OPEN_RUNTIME_DX9, line)
        }
        if (context.detectedDisabledHookDlls.isNotEmpty() && context.exitCode != 0) {
            val safeNames = context.detectedDisabledHookDlls.mapNotNull { name ->
                name.takeIf { Regex("""(?i)[a-z0-9_.-]{1,80}""").matches(it) }
            }.sorted().distinct()
            find("disabled-hook-dlls", DiagnosisSeverity.MEDIUM, "同目录的外挂补丁尚未启用",
                "如这款游戏依赖汉化或兼容补丁，可以启用已识别的同目录代理库后重试。",
                "启用外挂 DLL", RepairActionType.ENABLE_HOOK_DLLS, safeNames.joinToString("、"))
        }
        if (!context.videoSafeMode && mediaFailure == null && earlyAbort) firstEvidence {
            !it.trimStart().startsWith("#") && video.containsMatchIn(it) && failure.containsMatchIn(it)
        }?.let { line ->
            find("op-video-decode", DiagnosisSeverity.HIGH, "片头过场视频解码异常",
                "游戏在初始化视频时退出。开启视频安全模式再试，游戏原文件不会被改动。",
                "开启视频安全模式", RepairActionType.ENABLE_VIDEO_SAFE_MODE, line)
        }
        if (context.exitCode != 0) {
            val activeLocaleRegex = if (regToolCleanRun) explicitLocaleOrPathError else localeError
            firstEvidence { !it.trimStart().startsWith("#") && activeLocaleRegex.containsMatchIn(it) }?.let { line ->
                val useJp = when {
                    context.activeLocale == GameLocale.JA_JP -> false
                    wantsJapanese.containsMatchIn(abbreviateMiddle(line, LINE_SCAN_LIMIT)) -> true
                    context.activeLocale in listOf(GameLocale.ZH_TW, GameLocale.EN_US) -> false
                    else -> true
                }
                find("locale-or-path", DiagnosisSeverity.MEDIUM, "疑似区域编码或游戏路径不兼容",
                    "尝试${if (useJp) "日区" else "简体中文"}重试。若仍找不到文件，可先把游戏移到较短、仅含英文字母和数字的目录。",
                    if (useJp) "切换到日区" else "切换到简体中文",
                    if (useJp) RepairActionType.SWITCH_LOCALE_JP else RepairActionType.SWITCH_LOCALE_ZH_CN, line)
            }
        }
        if (context.exitCode != 0) {
            fun markerLine(vararg markers: String): String? = logText.lineSequence().firstOrNull { line ->
                markers.any { line.contains(it, ignoreCase = true) }
            }
            val dxgiMismatch = markerLine("Adapter is not a DXVK adapter")
                ?: if (logText.contains("This is not the device we're looking for", ignoreCase = true)) {
                    markerLine("dxgi_factory_CreateSwapChainForHwnd")
                } else null
            dxgiMismatch?.let { line ->
                find("dxgi-dxvk-mismatch", DiagnosisSeverity.HIGH, "DXVK 与 Wine 图形组件不匹配",
                    "游戏加载的 DXGI 与当前 DXVK 渲染设备不匹配，无法创建游戏画面。请切换到 WineD3D 后重试。",
                    "切换到 WineD3D", RepairActionType.SWITCH_RENDERER_WINED3D, line)
            }
            val zinkLost = markerLine("ZINK: vkQueueSubmit failed", "zink_screen_check_last_finished")
                ?: if (logText.contains("zink", ignoreCase = true)) markerLine("VK_ERROR_DEVICE_LOST") else null
            zinkLost?.let { line ->
                if (!context.videoSafeMode && mediaFailure == null && findings.none { it.ruleId == "op-video-decode" } &&
                    firstEvidence {
                        !it.trimStart().startsWith("#") &&
                            (video.containsMatchIn(it) || it.contains("GLXPixmap", ignoreCase = true))
                    } != null
                ) {
                    find(
                        "op-video-decode", DiagnosisSeverity.HIGH, "过场视频播放触发图形设备丢失",
                        "游戏在播放视频或过场画面时触发 Zink 图形设备丢失。开启视频安全模式可跳过问题解码路径，游戏原文件不会被改动。",
                        "开启视频安全模式", RepairActionType.ENABLE_VIDEO_SAFE_MODE, line,
                    )
                }
                find("zink-device-lost", DiagnosisSeverity.HIGH, "Zink 图形驱动丢失 Vulkan 设备",
                    "游戏运行时 Zink 无法继续向显卡提交画面。请导出诊断包，便于判断是否需要调整驱动或渲染设置。",
                    "导出诊断包", RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, line)
            }
            firstEvidence { d3dCompilerError.containsMatchIn(it) }?.let { line ->
                findings.add(d3dCompilerFinding(line))
            }
            val vk32BitMapLine = firstEvidence { !it.trimStart().startsWith("#") && vk32BitPointerOverflow.containsMatchIn(it) }
            if (vk32BitMapLine != null) {
                find(
                    "vk-32bit-map-overflow",
                    DiagnosisSeverity.HIGH,
                    "32 位程序显存映射超出 32 位地址空间",
                    "DXVK 申请的显存映射地址超出了 32 位程序可寻址范围，导致渲染初始化失败。请尝试切换到 WineD3D 后重试，或导出诊断包排查 Vulkan 封装层配置。",
                    "切换到 WineD3D",
                    RepairActionType.SWITCH_RENDERER_WINED3D,
                    vk32BitMapLine,
                )
            } else {
                firstEvidence(dxvkMappingOom::containsMatchIn)?.let { line ->
                    find(
                        "dxvk-memory-map-oom",
                        DiagnosisSeverity.HIGH,
                        "DXVK 显存映射失败（内存或地址空间不足）",
                        "DXVK 调用 Vulkan 映射显存时返回 VK_ERROR_OUT_OF_HOST_MEMORY，可能因设备可用内存紧张、分辨率过高，或 32 位程序地址空间受限。建议先清理后台重试，或在游戏详情页调整渲染设置并导出诊断包排查。",
                        "导出诊断包",
                        RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE,
                        line,
                    )
                } ?: firstEvidence(dxvkAllocationFailed::containsMatchIn)?.let { line ->
                    find("dxvk-memory-alloc-failed", DiagnosisSeverity.HIGH, "DXVK 显存分配失败",
                        "渲染器申请显存失败。可以降低分辨率或切换到 WineD3D 后重试。",
                        "切换到 WineD3D", RepairActionType.SWITCH_RENDERER_WINED3D, line)
                }
            }
        }
        val usingDxvk = context.renderer == RendererBackend.DXVK_MODERN ||
            context.renderer == RendererBackend.DXVK_SAREK
        var frameFailure: String? = null
        var pendingPNext: String? = null
        var pendingPNextFailed = false
        var pendingExtensionRejection: String? = null
        for (line in logText.lineSequence()) {
            val bounded = abbreviateMiddle(line, LINE_SCAN_LIMIT)
            if (graphicsRecovered.containsMatchIn(bounded) || dxvkToWineD3d.containsMatchIn(bounded)) {
                frameFailure = null
                pendingPNext = null
                pendingPNextFailed = false
                pendingExtensionRejection = null
                continue
            }
            if (bounded.contains("Forcing device creation with a NULL pNext chain", ignoreCase = true)) {
                // This line announces a retry, not the outcome of the retry.
                pendingPNext = line
                pendingPNextFailed = false
                continue
            }
            val noOutput = noFrame.containsMatchIn(bounded)
            if (noOutput) frameFailure = line
            if (pendingPNext != null && (noOutput ||
                (graphics.containsMatchIn(bounded) && failure.containsMatchIn(bounded) && !isRecoverableWglFallback(bounded)))) {
                pendingPNextFailed = true
            }
            if (extensionRejected.containsMatchIn(bounded) && rejection.containsMatchIn(bounded)) {
                pendingExtensionRejection = line
            }
        }
        val nullPNext = if (usingDxvk && (context.exitCode != 0 || frameFailure != null)) {
            pendingPNext?.takeIf { pendingPNextFailed }
                ?: pendingExtensionRejection?.takeIf {
                    frameFailure != null && firstEvidence(gpuVendor::containsMatchIn) != null
                }
        } else null
        if (nullPNext != null) {
            find("vulkan-null-pnext", DiagnosisSeverity.HIGH, "Vulkan 扩展链协商失败，游戏未能出画",
                "驱动拒绝了 DXVK 请求的 Vulkan 扩展链。可切换到 WineD3D，或在底座页安装 DXVK 1.11.0 Sarek 后重试。",
                "切换到 WineD3D", RepairActionType.SWITCH_RENDERER_WINED3D, nullPNext)
        } else if (usingDxvk && frameFailure != null &&
            firstEvidence { it.contains("Unity", ignoreCase = true) } != null
        ) {
            find("unity-dxvk-blackscreen", DiagnosisSeverity.HIGH, "Unity 游戏在 DXVK 下未能出画",
                "Unity 的窗口或交换链未正常出画。请在游戏详情页改用 DXVK 1.11.0 Sarek 或 WineD3D。",
                "切换到 WineD3D", RepairActionType.SWITCH_RENDERER_WINED3D, frameFailure)
        }
        if (!context.mountVirtualCdRom) firstEvidence(missingCdRom::containsMatchIn)?.let { line ->
            val severity = if (context.exitCode == 0) DiagnosisSeverity.INFO else DiagnosisSeverity.HIGH
            find("cdrom-missing", severity, "游戏没有检测到光驱",
                "在游戏详情页开启「映射为虚拟光驱（E:）」后重新启动，Wine 会以标准虚拟光驱挂载所选游戏目录。",
                "启用虚拟光驱", RepairActionType.ENABLE_VIRTUAL_CDROM, line)
        }
        if (context.exitCode != 0 && findings.none {
                it.ruleId == "vulkan-null-pnext" ||
                    it.ruleId == "unity-dxvk-blackscreen" ||
                    it.ruleId == "zink-device-lost" ||
                    it.ruleId == "vk-32bit-map-overflow" ||
                    it.ruleId == "dxvk-memory-map-oom" ||
                    it.ruleId == "dxvk-memory-alloc-failed"
            }
        ) firstEvidence {
            graphics.containsMatchIn(it) && failure.containsMatchIn(it) && !isRecoverableWglFallback(it)
        }?.let { line ->
            val system = driverError.containsMatchIn(abbreviateMiddle(line, LINE_SCAN_LIMIT)) ||
                context.renderer == RendererBackend.WINED3D
            find("graphics-init", DiagnosisSeverity.HIGH, "图形驱动或渲染后端初始化失败",
                if (system) "改用设备原生 Vulkan 驱动重试，避开当前驱动兼容问题。"
                else "改用 WineD3D 重试，避开当前 DXVK 初始化问题。",
                if (system) "使用系统驱动" else "切换到 WineD3D",
                if (system) RepairActionType.SWITCH_DRIVER_SYSTEM else RepairActionType.SWITCH_RENDERER_WINED3D, line)
        }
        if (context.wineRuntime == WineRuntimeMode.ARM64EC_FEX && context.exitCode != 0) {
            val bit = firstEvidence { x86.containsMatchIn(it) }
            val transFail = firstEvidence { translator.containsMatchIn(it) && failure.containsMatchIn(it) }
            if (bit != null && (transFail != null || (earlyAbort && !regToolCleanRun))) {
                find("x86-translation", DiagnosisSeverity.HIGH, "当前运行时与 32 位游戏可能不兼容",
                    "对老旧 32 位游戏，WoW64 + Box64 是更稳妥的默认选项。",
                    "切换到 WoW64 + Box64", RepairActionType.SWITCH_WINE_WOW64_BOX64, transFail ?: bit)
            }
        }
        if (context.exitCode != 0) firstEvidence {
            it.contains("import_dll", ignoreCase = true) && missing.containsMatchIn(it) &&
                !vc.containsMatchIn(it) && !dx9.containsMatchIn(it) && !video.containsMatchIn(it)
        }?.let { line ->
            find("missing-import-dll", DiagnosisSeverity.HIGH, "缺少游戏依赖的 DLL",
                "程序启动时没找到一个依赖库。先确认游戏文件齐全，再用脱敏日志核对缺失项。",
                "导出诊断包", RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, line)
        }
        val extraDoctorRules = hotfixRules?.crashDoctorRules.orEmpty()
        if (extraDoctorRules.isNotEmpty()) {
            val nonCommentLines = logText.lineSequence()
                .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
                .map { raw -> raw to abbreviateMiddle(raw, LINE_SCAN_LIMIT) }
                .toList()
            for (rule in extraDoctorRules) {
                if (rule.ruleId == "dxvk-memory-alloc-failed" &&
                    findings.any { it.ruleId == "vk-32bit-map-overflow" || it.ruleId == "dxvk-memory-map-oom" }
                ) continue
                if (rule.actionType == RepairActionType.ENABLE_VIDEO_SAFE_MODE &&
                    (context.videoSafeMode || mediaFailure != null)
                ) continue
                if (rule.exitCodeNonZeroOnly && context.exitCode == 0) continue
                if (rule.ruleId.isBlank() || rule.titleZh.isBlank() ||
                    rule.explanationZh.isBlank() || rule.actionLabelZh.isBlank()
                ) {
                    continue
                }
                val allTokens = rule.containsAll.filter { it.isNotBlank() }
                val anyTokens = rule.containsAny.filter { it.isNotBlank() }
                if (allTokens.isEmpty() && anyTokens.isEmpty()) continue
                val allMatched = allTokens.all { token ->
                    nonCommentLines.any { (_, bounded) -> bounded.contains(token, ignoreCase = true) }
                }
                if (!allMatched) continue
                val anyMatched = anyTokens.isEmpty() || anyTokens.any { token ->
                    nonCommentLines.any { (_, bounded) -> bounded.contains(token, ignoreCase = true) }
                }
                if (!anyMatched) continue
                val evidenceLine = nonCommentLines.firstOrNull { (_, bounded) ->
                    allTokens.all { bounded.contains(it, ignoreCase = true) } &&
                        (anyTokens.isEmpty() || anyTokens.any { bounded.contains(it, ignoreCase = true) })
                }?.first
                    ?: nonCommentLines.firstOrNull { (_, bounded) ->
                        anyTokens.any { bounded.contains(it, ignoreCase = true) }
                    }?.first
                    ?: nonCommentLines.firstOrNull { (_, bounded) ->
                        allTokens.firstOrNull()?.let { bounded.contains(it, ignoreCase = true) } == true
                    }?.first
                    ?: continue
                if (rule.suppressRuleIds.isNotEmpty()) {
                    val suppressSet = rule.suppressRuleIds.toSet()
                    findings.removeAll { it.ruleId in suppressSet }
                }
                if (findings.none { it.ruleId == rule.ruleId }) {
                    find(
                        id = rule.ruleId,
                        severity = rule.severity,
                        title = rule.titleZh,
                        explanation = rule.explanationZh,
                        label = rule.actionLabelZh,
                        action = rule.actionType,
                        line = evidenceLine,
                    )
                }
            }
        }
        if (context.exitCode != 0 && context.webProbe.canRunInNativeWebView && !context.webProbe.requiresWindowsFallback &&
            !context.isRegistryHelper && findings.none { it.actionType == RepairActionType.SWITCH_TRACK_WEBVIEW }
        ) {
            find("webview-available", DiagnosisSeverity.MEDIUM, "可改用内置轻运行舱",
                "已找到可直接运行的网页入口，可以切换后重试。",
                "切换到内置轻运行舱", RepairActionType.SWITCH_TRACK_WEBVIEW,
                context.webProbe.entryRelativePath ?: "index.html")
        }
        val helperFailed = regToolFailed || fatalHelperLine != null || unconfirmedHelperExit
        if (context.isRegistryHelper && findings.isEmpty() && !helperFailed && isRegistryHelperCompletionCode(context.exitCode)) {
            return emptyList()
        }
        if (findings.isEmpty() && (earlyAbort || helperFailed)) {
            val regTool = if (context.isRegistryHelper) null else context.detectedRegistryTool?.trim()
                ?.substringAfterLast('/')?.substringAfterLast('\\')
                ?.takeIf { it.isNotEmpty() && it.length <= 80 && !it.contains('\n') && !it.contains('\r') }
            if (regTool != null) {
                find(
                    "registry-recovery-tool", DiagnosisSeverity.MEDIUM,
                    "可能需要先运行目录中的注册表工具",
                    "游戏目录中存在「$regTool」。部分老牌日系视觉小说首次运行前需先运行一次该注册表工具（可在「切换启动项」或添加该程序后运行），写入安装路径后再启动主程序。",
                    "导出诊断包", RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, regTool,
                )
            } else {
                val line = regToolFailureLine ?: fatalHelperLine
                    ?: firstEvidence {
                        !it.trimStart().startsWith("#") &&
                            failure.containsMatchIn(it) &&
                            !isRecoverableWglFallback(it) &&
                            !benignWow64InitPeb.containsMatchIn(it)
                    }
                    ?: "exitCode=${context.exitCode}, durationMs=${context.runDurationMs}"
                find("early-exit", DiagnosisSeverity.INFO, "游戏启动后很快退出",
                    "日志没有足够信息定位原因。导出脱敏诊断包便于定位问题。",
                    "导出诊断包", RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, line)
            }
        }
        return findings.sortedBy { it.severity.ordinal }
    }

    private fun d3dCompilerFinding(line: String): DiagnosticFinding = DiagnosticFinding(
        ruleId = "d3dcompiler-shader-error",
        severity = DiagnosisSeverity.MEDIUM,
        titleZh = "内置着色器编译器无法解析游戏 HLSL 特效",
        explanationZh = "Wine 内置 d3dcompiler 编译游戏特效着色器失败，可能导致画面空白、贴图异常或退出。请前往「底座」组件清单下载安装「Microsoft DirectX 9.0c (D3DX9)」后重试，或在游戏详情页尝试切换渲染后端、在游戏自带配置工具中调整渲染/兼容模式；也可导出诊断包进一步排查。",
        actionLabelZh = "查看 DirectX 9 组件",
        actionType = RepairActionType.OPEN_RUNTIME_DX9,
        matchedEvidence = abbreviateMiddle(scrubSensitivePaths(line), 400),
    )

    private fun isRecoverableWglFallback(line: String): Boolean =
        line.contains("Couldn't create an OpenGL 4.4 context, trying fallback", ignoreCase = true) ||
            line.contains("PolygonOffset scale factor detection failed, using fallback", ignoreCase = true)

    private fun abbreviateMiddle(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val marker = " … "
        val head = (limit - marker.length) / 2
        return text.take(head) + marker + text.takeLast(limit - marker.length - head)
    }

    fun scrubSensitivePaths(logText: String, gameDirPath: String? = null): String {
        var result = logText
        val game = gameDirPath?.trim()?.trimEnd('/', '\\')
        if (!game.isNullOrEmpty() && game.length > 2) {
            val gamePath = game.replace('\\', '/')
            val segments = gamePath.split('/').filter(String::isNotEmpty)
            val flexible = segments.joinToString(SLASH) { Regex.escape(it) }
            val rooted = if (gamePath.startsWith('/')) "(?:[a-z]:)?$SLASH$flexible" else flexible
            val knownGame = Regex("""(?i)(?<![\w./\\])$rooted(?=$SLASH|["'\s,;)\]}]|$)(?:$SLASH([^"'\r\n\t,;<>|]+))?""")
            result = knownGame.replace(result) { match ->
                val tail = match.groups[1]?.value.orEmpty()
                val simpleExe = Regex("""(?i)^[\w.-]{1,100}\.exe(?=$|[ )\]}])""").find(tail)?.value
                when {
                    simpleExe != null -> "<GAME_DIR>/$simpleExe"
                    tail.isNotEmpty() -> "<GAME_DIR>/..."
                    else -> "<GAME_DIR>"
                }
            }
        }
        result = winSystemDll.replace(result, "<WIN_SYS>/$1")
        result = privateUri.replace(result, "<PRIVATE_URI>")
        result = storage.replace(result, "<USER_STORAGE>/...")
        result = privatePosix.replace(result, "<PRIVATE_PATH>/...")
        result = windowsDrive.replace(result, "<PRIVATE_PATH>/...")
        result = unc.replace(result, "<PRIVATE_PATH>/...")
        result = genericPosix.replace(result, "<PRIVATE_PATH>/...")
        result = urlCredentials.replace(result, "$1<REDACTED>@")
        result = bearer.replace(result, "Bearer <REDACTED>")
        return secretAssignment.replace(result, "$1<REDACTED>")
    }

    // One or two backslashes: Wine paths can arrive in ordinary logs or JSON-escaped logs.
    private const val SLASH = """(?:/|\\{1,2})"""
    private const val TAIL = """[^"'\r\n\t,;<>|]*"""
    private val winSystemDll = Regex("""(?i)(?<![\w])c:$SLASH(?:windows|winnt)$SLASH(?:system32|syswow64)$SLASH([a-z0-9_.-]{1,64}\.(?:dll|exe|drv|ax|nls))""")
    private val privateUri = Regex("""(?i)\b(?:content|file):/{2,3}$TAIL""")
    private val storage = Regex("""(?i)(?:file:/{2,3})?(?:[a-z]:)?$SLASH(?:storage|sdcard|mnt$SLASH(?:user|media_rw|runtime|sdcard))(?=$SLASH|["'\s,;]|$)$TAIL""")
    private val privatePosix = Regex("""(?i)(?:file:/{2,3})?(?:[a-z]:)?$SLASH(?:home|users|data|root|private|var|tmp|run${SLASH}media)(?=$SLASH|["'\s,;]|$)$TAIL""")
    private val windowsDrive = Regex("""(?i)(?<![\w])([a-z]:$SLASH)$TAIL""")
    private val unc = Regex("""(?<!\\)\\{2,4}[^"'\s\\]+\\{1,2}$TAIL""")
    private val genericPosix = Regex("""(?<![\w.:/<>])/(?!/)[\p{L}\d._~-]+/(?![.\s"']|$)$TAIL""")
    private val urlCredentials = Regex("""(?i)(https?://)[^/\s"']+:[^/@\s"']+@""")
    private val bearer = Regex("""(?i)\bbearer[ \t]+[a-z0-9_~+/=-]+""")
    private val secretAssignment = Regex("""(?i)(\b(?:access[_-]?token|refresh[_-]?token|api[_-]?key|password|authorization|cookie)\b["']?\s*[:=]\s*)[^,\r\n;<>]+""")
}
