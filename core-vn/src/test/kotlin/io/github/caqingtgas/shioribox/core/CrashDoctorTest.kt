package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.doctor.*
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.rules.HotfixCrashDoctorRule
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import java.io.RandomAccessFile
import java.nio.file.Path
import java.util.zip.ZipFile
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class CrashDoctorTest {
    @TempDir lateinit var temp: Path
    private val context = CrashContext(1, 3000, GameLocale.ZH_CN, WineRuntimeMode.ARM64EC_FEX, RendererBackend.DXVK_MODERN,
        videoSafeMode = false, detectedDisabledHookDlls = listOf("version.dll"))

    @Test
    fun startupWarningsAndRecoveredVulkanAreNotNullPNextFailures() {
        val retry = "Forcing device creation with a NULL pNext chain"
        val failed = "vkCreateDevice failed: VK_ERROR_INITIALIZATION_FAILED"
        val recovered = "Vulkan device created successfully\nfirst frame presented"
        assertTrue(CrashDoctorEngine.diagnose("$retry\nUnrelated fatal error", context)
            .none { it.ruleId == "vulkan-null-pnext" })
        assertTrue(CrashDoctorEngine.diagnose("$retry\n$failed\nno frames presented\n$recovered\nUnrelated fatal error", context)
            .none { it.ruleId == "vulkan-null-pnext" })
        assertTrue(CrashDoctorEngine.diagnose("$retry\n$failed\n$recovered", context.copy(exitCode = 0))
            .none { it.ruleId == "vulkan-null-pnext" })
    }

    @Test
    fun effectiveWineD3dWinsOverDxvkFallbackTextAndCdRomIsInformationalOnSuccess() {
        val ctx = context.copy(renderer = RendererBackend.WINED3D)
        val findings = CrashDoctorEngine.diagnose("DXVK -> WineD3D\nUnityPlayer: black screen\n" +
            "Forcing device creation with a NULL pNext chain\nvkCreateDevice failed", ctx)
        assertTrue(findings.none { it.ruleId == "vulkan-null-pnext" || it.ruleId == "unity-dxvk-blackscreen" })
        val warning = "Game reports: no CD-ROM drives"
        val id = "cdrom-missing"
        assertEquals(io.github.caqingtgas.shioribox.core.doctor.DiagnosisSeverity.INFO,
            CrashDoctorEngine.diagnose(warning, ctx.copy(exitCode = 0)).single { it.ruleId == id }.severity)
        assertEquals(io.github.caqingtgas.shioribox.core.doctor.DiagnosisSeverity.HIGH,
            CrashDoctorEngine.diagnose(warning, ctx).single { it.ruleId == id }.severity)
    }

    @Test
    fun recognizesSpecificCausesAndOnlyUsesFallbackIfNeeded() {
        val log = """
            err:module:import_dll Library MSVCP140.dll needed by "C:\My Folder\Game.exe" not found
            err:module:import_dll Library d3dx9_43.dll not found
            0010:err:quartz:filtergraph GStreamer error
            err:module invalid multibyte sequence (CP932)
            DXVK error: vkCreateDevice VK_ERROR_INITIALIZATION_FAILED
            FEX error: unsupported i386 image
        """.trimIndent()
        val results = CrashDoctorEngine.diagnose(log, context)
        assertEquals(setOf(
            RepairActionType.INSTALL_VC_REDIST, RepairActionType.ENABLE_HOOK_DLLS,
            RepairActionType.ENABLE_VIDEO_SAFE_MODE, RepairActionType.SWITCH_LOCALE_JP,
            RepairActionType.SWITCH_DRIVER_SYSTEM, RepairActionType.SWITCH_WINE_WOW64_BOX64,
            RepairActionType.OPEN_RUNTIME_DX9
        ), results.map { it.actionType }.toSet())
        assertEquals("缺少 Visual C++ 2015–2022 运行库", results.first().titleZh)
        assertFalse(results.any { "My Folder" in it.matchedEvidence })
        val unrevealing = context.copy(detectedDisabledHookDlls = emptyList())
        assertEquals("early-exit", CrashDoctorEngine.diagnose("", unrevealing).single().ruleId)
        assertTrue(CrashDoctorEngine.diagnose("", unrevealing.copy(exitCode = 0)).isEmpty())
        assertFalse(CrashDoctorEngine.diagnose("err:quartz startup error", context.copy(videoSafeMode = true))
            .any { it.actionType == RepairActionType.ENABLE_VIDEO_SAFE_MODE })

        val prefixCrash = CrashDoctorEngine.diagnose(
            """0024:err:module:init_wow64 could not load L"C:\windows\system32\wow64.dll", status c0000135""",
            unrevealing,
        )
        assertEquals("wine-prefix-incomplete", prefixCrash.first().ruleId)
        assertEquals(RepairActionType.OPEN_RUNTIME_PREFIX, prefixCrash.first().actionType)
        assertTrue("<WIN_SYS>/wow64.dll" in prefixCrash.first().matchedEvidence)
    }

    @Test
    fun nullPNextIdentifiesAdrenoDxvkAndPrefersTheWineD3dRepair() {
        val launch = context.copy(detectedDisabledHookDlls = emptyList())
        val exact = "Forcing device creation with a NULL pNext chain\nvkCreateDevice failed: VK_ERROR_INITIALIZATION_FAILED"
        val alternatively = "DXVK - Adreno 735\nVulkan extension chain rejected\nno frames presented"
        for (log in listOf(exact, alternatively)) {
            val finding = CrashDoctorEngine.diagnose(log, launch).single()
            assertEquals("vulkan-null-pnext", finding.ruleId)
            assertEquals(RepairActionType.SWITCH_RENDERER_WINED3D, finding.actionType)
            assertTrue("DXVK 1.11.0 Sarek" in finding.explanationZh)
            assertTrue("底座" in finding.explanationZh)
        }
        assertTrue(CrashDoctorEngine.diagnose(exact, launch.copy(exitCode = 0, runDurationMs = 30_000)).isEmpty())
        assertTrue(CrashDoctorEngine.diagnose(exact, launch.copy(terminatedByUser = true)).isEmpty())
    }

    @Test
    fun excludesLauncherMetadataFromAllCorrelatedEvidence() {
        val launch = context.copy(detectedDisabledHookDlls = emptyList(), runDurationMs = 20_000)
        val appHeaders = """
            # ENV BOX64_UNITYPLAYER=1
            # ENV GALLIUM_DRIVER=zink
            # Header: could not load kernel32.dll
            # Command: 32-bit FEX error
            # ENV DXVK_HUD=full
        """.trimIndent()
        assertTrue(CrashDoctorEngine.diagnose("$appHeaders\nno frames presented", launch).isEmpty())
        val loss = CrashDoctorEngine.diagnose("$appHeaders\nVK_ERROR_DEVICE_LOST", launch)
        assertTrue(loss.none { it.ruleId == "zink-device-lost" || it.matchedEvidence.startsWith("#") })
        assertTrue(CrashDoctorEngine.diagnose("$appHeaders\nUnityPlayer: black screen", launch)
            .any { it.ruleId == "unity-dxvk-blackscreen" })
        assertTrue(CrashDoctorEngine.diagnose("$appHeaders\nZink\nVK_ERROR_DEVICE_LOST", launch)
            .any { it.ruleId == "zink-device-lost" })
    }

    @Test
    fun disablesSafeModeForBrokenMediaChainAndNeverOffersAnOpposingRepair() {
        val launch = context.copy(videoSafeMode = true, detectedDisabledHookDlls = emptyList())
        val policy = HotfixRulesBundle(crashDoctorRules = listOf(HotfixCrashDoctorRule(
            "old-media", titleZh = "旧规则", explanationZh = "测试", actionLabelZh = "启用",
            actionType = RepairActionType.ENABLE_VIDEO_SAFE_MODE, containsAny = listOf("quartz"),
        )))
        for (marker in listOf("DelayLoadFailureHook", "winegstreamer_create_wm_sync_reader", "0x80000100")) {
            val log = "err:quartz failed\n$marker"
            val result = CrashDoctorEngine.diagnose(log, launch, policy).single()
            assertEquals(RepairActionType.DISABLE_VIDEO_SAFE_MODE, result.actionType)
            assertTrue("恢复完整媒体链" in result.explanationZh)
            assertTrue(CrashDoctorEngine.diagnose(log, launch.copy(videoSafeMode = false), policy)
                .none { it.actionType == RepairActionType.ENABLE_VIDEO_SAFE_MODE || it.actionType == RepairActionType.DISABLE_VIDEO_SAFE_MODE })
            assertTrue(CrashDoctorEngine.diagnose(log, launch.copy(exitCode = 0)).isEmpty())
        }
    }

    @Test
    fun offersDirectRepairsOnlyWhenTheAlternateTrackOrDriveIsAvailable() {
        val probe = WebGameProbeResult(canRunInNativeWebView = true, entryRelativePath = "www/index.html")
        val windows = context.copy(detectedDisabledHookDlls = emptyList(), webProbe = probe)
        assertEquals(RepairActionType.SWITCH_TRACK_WEBVIEW, CrashDoctorEngine.diagnose("fatal chromium", windows).single().actionType)
        val web = windows.copy(launchTrack = LaunchTrack.NATIVE_WEBVIEW)
        assertEquals(RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, CrashDoctorEngine.diagnose("net::ERR_FAILED", web).single().actionType)
        assertEquals(RepairActionType.SWITCH_TRACK_WINDOWS,
            CrashDoctorEngine.diagnose("net::ERR_FAILED", web.copy(hasWindowsExecutable = true)).single().actionType)
        assertEquals(RepairActionType.ENABLE_VIRTUAL_CDROM,
            CrashDoctorEngine.diagnose("no CD-ROM", windows).first().actionType)
        assertFalse(CrashDoctorEngine.diagnose("no CD-ROM", windows.copy(mountVirtualCdRom = true))
            .any { it.actionType == RepairActionType.ENABLE_VIRTUAL_CDROM })
    }

    @Test
    fun genericAllocatorRuleCannotHideSpecificMappingFailure() {
        val launch = context.copy(detectedDisabledHookDlls = emptyList(), wineRuntime = WineRuntimeMode.WOW64_BOX64)
        val line = "DxvkMemoryAllocator: Memory allocation failed"
        assertEquals("dxvk-memory-alloc-failed", CrashDoctorEngine.diagnose(line, launch).single().ruleId)
        val policy = HotfixRulesBundle(crashDoctorRules = listOf(HotfixCrashDoctorRule(
            "dxvk-memory-alloc-failed", titleZh = "分配失败", explanationZh = "测试", actionLabelZh = "导出",
            actionType = RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, containsAny = listOf(line),
            suppressRuleIds = listOf("dxvk-memory-map-oom"),
        )))
        val detailed = "$line\nDxvkMemoryAllocator: Mapping memory failed with VK_ERROR_OUT_OF_HOST_MEMORY"
        assertEquals("dxvk-memory-map-oom", CrashDoctorEngine.diagnose(detailed, launch, policy).single().ruleId)
    }

    @Test
    fun blackScreenAndMissingCdRomProvideSpecificGuidance() {
        val launch = context.copy(detectedDisabledHookDlls = emptyList())
        assertTrue(CrashDoctorEngine.diagnose("UnityPlayer DXVK: black screen", launch)
            .any { it.ruleId == "unity-dxvk-blackscreen" })
        assertTrue(CrashDoctorEngine.diagnose("没有光驱请退出", launch)
            .any { it.ruleId == "cdrom-missing" && "虚拟光驱（E:）" in it.explanationZh })
        val regFinding = CrashDoctorEngine.diagnose(
            "",
            launch.copy(detectedRegistryTool = "注册表修复工具.exe"),
        ).single()
        assertEquals("registry-recovery-tool", regFinding.ruleId)
        assertTrue("注册表修复工具.exe" in regFinding.explanationZh)
        assertTrue(CrashDoctorEngine.diagnose("", launch.copy(detectedRegistryTool = "注册表修复工具.exe", terminatedByUser = true)).isEmpty())
        // Registry helper that ran regedit.exe cleanly and exited 1 from ping countdown must not raise an early-exit alarm.
        assertTrue(
            CrashDoctorEngine.diagnose(
                """0200:trace:loaddll:build_module Loaded L"C:\windows\syswow64\regedit.exe" at 00400000: builtin""",
                launch.copy(isRegistryHelper = true),
            ).isEmpty(),
        )
        assertTrue(CrashDoctorEngine.diagnose("# Command=wine regedit.exe\n", launch.copy(isRegistryHelper = true)).isEmpty())
        assertEquals(
            "early-exit",
            CrashDoctorEngine.diagnose(
                """0024:err:module:LdrInitializeThunk "regedit.exe" failed to initialize, aborting""",
                launch.copy(isRegistryHelper = true),
            ).single().ruleId,
        )
    }

    @Test
    fun registryHelperCompletionDoesNotHideCrashesOrUnconfirmedShutdown() {
        val helper = context.copy(isRegistryHelper = true, detectedDisabledHookDlls = emptyList())
        val loaded = "trace:loaddll:build_module Loaded regedit.exe"
        for (exit in listOf(0, 1, 137)) {
            val run = helper.copy(exitCode = exit)
            assertTrue(CrashDoctorEngine.diagnose("No X11 window was mapped", run).isEmpty())
            assertTrue(CrashDoctorEngine.diagnose(loaded, run).isEmpty())
            for (fatal in listOf("Unhandled exception", "page fault", "SEGFAULT", "wine: Unhandled", "Assertion failed",
                "regedit: access is denied", "Wine shutdown not confirmed")) {
                val finding = CrashDoctorEngine.diagnose("$loaded\n$fatal", run.copy(runDurationMs = 20_000)).single()
                assertEquals("early-exit", finding.ruleId)
                assertEquals(fatal, finding.matchedEvidence)
            }
        }
        assertEquals("early-exit", CrashDoctorEngine.diagnose(loaded, helper.copy(exitCode = -1, runDurationMs = 18_000)).single().ruleId)
        assertEquals("early-exit", CrashDoctorEngine.diagnose(loaded, helper.copy(exitCode = 139)).single().ruleId)
        assertEquals("early-exit", CrashDoctorEngine.diagnose("", helper.copy(isRegistryHelper = false, exitCode = 137)).single().ruleId)
    }

    @Test
    fun skipsAllDiagnosesForUserStopEvenWhenExit143HasErrorEvidence() {
        val log = """
            err:wgl:context Couldn't create an OpenGL 4.4 context, trying fallback
            err:wgl:context PolygonOffset scale factor detection failed, using fallback
            err:module:import_dll Library MSVCP140.dll not found
        """.trimIndent()
        val exited = context.copy(exitCode = 143)
        assertTrue(CrashDoctorEngine.diagnose(log, exited.copy(terminatedByUser = true)).isEmpty())
        assertTrue(CrashDoctorEngine.diagnose(log, exited).any { it.ruleId == "missing-vc-redist" })
    }

    @Test
    fun ignoresRecoverableWglFallbacksButKeepsRealGraphicsFailures() {
        val fallback = """
            DXVK err:wgl:context Couldn't create an OpenGL 4.4 context, trying fallback
            Vulkan err:wgl:context PolygonOffset scale factor detection failed, using fallback
        """.trimIndent()
        val earlyExit = context.copy(detectedDisabledHookDlls = emptyList())
        val earlyFinding = CrashDoctorEngine.diagnose(fallback, earlyExit).single()
        assertEquals("early-exit", earlyFinding.ruleId)
        assertTrue(earlyFinding.matchedEvidence.startsWith("exitCode="))
        assertTrue(CrashDoctorEngine.diagnose(fallback, earlyExit.copy(runDurationMs = 20_000)).isEmpty())
        val fatal = "DXVK error: vkCreateDevice VK_ERROR_INITIALIZATION_FAILED"
        val graphics = CrashDoctorEngine.diagnose("$fallback\n$fatal", earlyExit).single()
        assertEquals("graphics-init", graphics.ruleId)
        assertEquals(fatal, graphics.matchedEvidence)
    }

    @Test
    fun preservesEvidenceAtBothEndsOfAnOversizedLogLine() {
        val head = "err:module:import_dll Library MSVCP140.dll not found"
        val tail = "DXVK error: vkCreateDevice VK_ERROR_INITIALIZATION_FAILED"
        val log = "$head ${"trace ".repeat(2000)}$tail"
        val results = CrashDoctorEngine.diagnose(log, context.copy(detectedDisabledHookDlls = emptyList()))
        assertEquals(setOf("missing-vc-redist", "graphics-init"), results.map { it.ruleId }.toSet())
        for (result in results) {
            assertTrue(result.matchedEvidence.startsWith(head))
            assertTrue(result.matchedEvidence.endsWith(tail))
            assertTrue(result.matchedEvidence.length <= 400)
        }
    }

    @Test
    fun detectsEnigmaVirtualBoxPackerSignatureInLogs() {
        val log = """
            0024:warn:module:LdrGetProcedureAddress "ZwExtendSection" (ordinal 0) not found in L"C:\windows\system32\ntdll.dll"
            0024:warn:module:LdrGetProcedureAddress "ZwQueryDirectoryFileEx" (ordinal 0) not found in L"C:\windows\system32\ntdll.dll"
        """.trimIndent()
        val findings = CrashDoctorEngine.diagnose(log, context.copy(detectedDisabledHookDlls = emptyList()))
        assertTrue(findings.any { it.ruleId == "enigma-virtual-box" })
    }

    @Test
    fun registryHelperWithGbkReplacementCharsAndCleanRegeditIsExemptBeforeLocaleRule() {
        val gbkReplacement = "\uFFFD\uFFFD\uFFFD\uFFFD"
        val log = listOf(
            """0200:err:environ:init_peb starting L"C:\windows\syswow64\regedit.exe" in experimental wow64 mode""",
            """0200:trace:loaddll:build_module Loaded L"C:\windows\syswow64\regedit.exe" at 00400000: builtin""",
            "Console output: $gbkReplacement",
        ).joinToString("\n")
        val wow64Helper = context.copy(
            wineRuntime = WineRuntimeMode.WOW64_BOX64,
            detectedDisabledHookDlls = emptyList(),
            isRegistryHelper = true,
        )
        val arm64Helper = wow64Helper.copy(wineRuntime = WineRuntimeMode.ARM64EC_FEX)

        // Sanity check: the same U+FFFD output still triggers locale-or-path for non-helper launches.
        assertEquals(
            listOf("locale-or-path"),
            CrashDoctorEngine.diagnose(log, wow64Helper.copy(isRegistryHelper = false, runDurationMs = 18_000)).map { it.ruleId },
        )

        for (base in listOf(wow64Helper, arm64Helper)) {
            assertTrue(CrashDoctorEngine.diagnose(log, base.copy(runDurationMs = 9200)).isEmpty())
            assertTrue(CrashDoctorEngine.diagnose(log, base.copy(runDurationMs = 18_000)).isEmpty())
        }

        // Non-verbose mode (no trace+loaddll, only routine WoW64 init_peb banner) + U+FFFD must still be exempt.
        val nonVerboseLog = listOf(
            """0200:err:environ:init_peb starting L"C:\windows\syswow64\regedit.exe" in experimental wow64 mode""",
            "Console output: $gbkReplacement",
        ).joinToString("\n")
        assertTrue(CrashDoctorEngine.diagnose(nonVerboseLog, wow64Helper.copy(runDurationMs = 9200)).isEmpty())
        assertTrue(CrashDoctorEngine.diagnose(nonVerboseLog, arm64Helper.copy(runDurationMs = 9200)).isEmpty())

        // Loaded regedit.exe followed by an explicit file-open failure MUST NOT be swallowed,
        // whether the path is non-ASCII (locale-or-path) or plain ASCII (early-exit keeping regedit evidence).
        val regOpenFailLog = listOf(
            """0200:trace:loaddll:build_module Loaded L"C:\windows\syswow64\regedit.exe" at 00400000: builtin""",
            """regedit: failed to open D:\恢复.reg""",
        ).joinToString("\n")
        assertEquals(
            listOf("locale-or-path"),
            CrashDoctorEngine.diagnose(regOpenFailLog, wow64Helper.copy(runDurationMs = 9200)).map { it.ruleId },
        )

        val asciiRegOpenFailLog = listOf(
            """0200:err:environ:init_peb starting L"C:\windows\syswow64\regedit.exe" in experimental wow64 mode""",
            """0200:trace:loaddll:build_module Loaded L"C:\windows\syswow64\regedit.exe" at 00400000: builtin""",
            """regedit: failed to open D:\restore.reg""",
        ).joinToString("\n")
        val asciiRegFailure = CrashDoctorEngine.diagnose(asciiRegOpenFailLog, wow64Helper.copy(runDurationMs = 9200)).single()
        assertEquals("early-exit", asciiRegFailure.ruleId)
        assertTrue(asciiRegFailure.matchedEvidence.startsWith("regedit: failed to open "))
        assertFalse("restore.reg" in asciiRegFailure.matchedEvidence)

        // Slow cold-start (>15s) or Wine reg: / :err:regedit: failures must also be preserved.
        val regChannelFailLog = listOf(
            """0200:err:environ:init_peb starting L"C:\windows\syswow64\reg.exe" in experimental wow64 mode""",
            """reg: The system was unable to find the specified registry key or value.""",
        ).joinToString("\n")
        val regChannelFailure = CrashDoctorEngine.diagnose(regChannelFailLog, wow64Helper.copy(runDurationMs = 18_000)).single()
        assertEquals("early-exit", regChannelFailure.ruleId)
        assertTrue("unable to find" in regChannelFailure.matchedEvidence)

        // Genuine fatal errors must never be masked even when regedit.exe loaded cleanly.
        val withMissingVc = "$log\nerr:module:import_dll Library MSVCP140.dll not found"
        val findings = CrashDoctorEngine.diagnose(withMissingVc, wow64Helper.copy(runDurationMs = 9200))
        assertEquals(listOf("missing-vc-redist"), findings.map { it.ruleId })
    }

    @Test
    fun zinkDeviceLostDuringVideoPlaybackSuggestsVideoSafeModeEvenAfterFifteenSeconds() {
        val longRun = context.copy(
            runDurationMs = 31_535,
            wineRuntime = WineRuntimeMode.WOW64_BOX64,
            renderer = RendererBackend.WINED3D,
            videoSafeMode = false,
            detectedDisabledHookDlls = emptyList(),
        )
        val zinkLine = "ZINK: vkQueueSubmit failed (VK_ERROR_DEVICE_LOST)"
        val videoMarkers = listOf(
            "0120:fixme:winegstreamer:amt_from_gst_caps Unhandled caps",
            "0120:trace:quartz:filtergraph_render Rendering movie stream",
            "0120:trace:wgl:glxdrv_wglBindTexImageARB Creating GLXPixmap surface",
        )
        for (marker in videoMarkers) {
            val log = "$marker\n$zinkLine"
            val findings = CrashDoctorEngine.diagnose(log, longRun)
            assertEquals(listOf("op-video-decode", "zink-device-lost"), findings.map { it.ruleId }, marker)
            assertEquals(DiagnosisSeverity.HIGH, findings[0].severity)
            assertEquals("过场视频播放触发图形设备丢失", findings[0].titleZh)
            assertEquals(RepairActionType.ENABLE_VIDEO_SAFE_MODE, findings[0].actionType)
            assertEquals("开启视频安全模式", findings[0].actionLabelZh)
            assertEquals(DiagnosisSeverity.HIGH, findings[1].severity)
            assertEquals(RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, findings[1].actionType)
            assertTrue(findings.none { it.ruleId == "graphics-init" })

            val safeFindings = CrashDoctorEngine.diagnose(log, longRun.copy(videoSafeMode = true))
            assertEquals(listOf("zink-device-lost"), safeFindings.map { it.ruleId }, marker)
            assertEquals(RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, safeFindings.single().actionType)
        }

        // Pure Zink failure WITH real verbose launcher `# ENV WINEDEBUG=...warn+dshow,warn+quartz...`
        // header (no runtime video/GLXPixmap events) must NOT recommend video safe mode.
        val headerOnlyZinkLog = listOf(
            "# ShioriBox Session sess-header | SampleTitle",
            "# ENV WINEDEBUG=err+all,warn+x11drv,warn+wgl,warn+d3d,warn+vulkan,trace+loaddll,warn+dshow,warn+quartz,warn+font,fixme-all",
            zinkLine,
        ).joinToString("\n")
        val headerOnlyFindings = CrashDoctorEngine.diagnose(headerOnlyZinkLog, longRun)
        assertEquals(listOf("zink-device-lost"), headerOnlyFindings.map { it.ruleId })
        assertEquals(RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, headerOnlyFindings.single().actionType)

        val noVideoFindings = CrashDoctorEngine.diagnose(zinkLine, longRun)
        assertEquals(listOf("zink-device-lost"), noVideoFindings.map { it.ruleId })
        assertEquals(RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, noVideoFindings.single().actionType)
    }

    @Test
    fun pointsShaderFailuresToOptionalDx9Component() {
        val log = "0124:err:d3dcompiler:D3DCompile2 Failed to compile shader, vkd3d result -4"
        val launch = context.copy(
            wineRuntime = WineRuntimeMode.WOW64_BOX64,
            renderer = RendererBackend.DXVK_MODERN,
            detectedDisabledHookDlls = emptyList(),
        )
        val finding = CrashDoctorEngine.diagnose(log, launch).single()
        assertEquals("d3dcompiler-shader-error", finding.ruleId)
        assertEquals(DiagnosisSeverity.MEDIUM, finding.severity)
        assertEquals("内置着色器编译器无法解析游戏 HLSL 特效", finding.titleZh)
        assertEquals("查看 DirectX 9 组件", finding.actionLabelZh)
        assertEquals(RepairActionType.OPEN_RUNTIME_DX9, finding.actionType)
        assertTrue("d3dcompiler" in finding.explanationZh)
        assertTrue("渲染后端" in finding.explanationZh)
        assertTrue("Microsoft DirectX 9.0c (D3DX9)" in finding.explanationZh)
        assertTrue("底座" in finding.explanationZh)
        assertTrue(CrashDoctorEngine.diagnose(log, launch.copy(exitCode = 0)).isEmpty())
        assertTrue(CrashDoctorEngine.diagnose(log, launch.copy(terminatedByUser = true)).isEmpty())
        assertTrue(
            CrashDoctorEngine.diagnose(log, launch.copy(terminatedByUser = true, lastCanvasBlackRatio = 0.89f)).isEmpty(),
        )
        val blackScreenStop = CrashDoctorEngine.diagnose(
            log,
            launch.copy(exitCode = 143, terminatedByUser = true, lastCanvasBlackRatio = 0.95f),
        ).single()
        assertEquals("d3dcompiler-shader-error", blackScreenStop.ruleId)
        assertEquals(finding.titleZh, blackScreenStop.titleZh)
        assertEquals(finding.explanationZh, blackScreenStop.explanationZh)
        assertEquals(finding.actionType, blackScreenStop.actionType)
        assertEquals(
            "d3dcompiler-shader-error",
            CrashDoctorEngine.diagnose(
                log,
                launch.copy(exitCode = 0, terminatedByUser = true, lastCanvasBlackRatio = 0.90f),
            ).single().ruleId,
        )
        assertTrue(
            CrashDoctorEngine.diagnose(
                "0124:err:module:import_dll Library MSVCP140.dll not found",
                launch.copy(terminatedByUser = true, lastCanvasBlackRatio = 0.98f),
            ).isEmpty(),
        )
    }

    @Test
    fun diagnoses32BitVulkanMapOverflowAndSuppressesGenericGraphicsInit() {
        val launch = context.copy(
            exitCode = 137,
            runDurationMs = 4_200,
            wineRuntime = WineRuntimeMode.WOW64_BOX64,
            renderer = RendererBackend.DXVK_MODERN,
            detectedDisabledHookDlls = emptyList(),
        )
        val fullLog = """
            0024:fixme:vulkan:wine_vkMapMemory2KHR returned mapping 0x7206e00000 does not fit 32-bit pointer
            err:   DxvkMemoryAllocator: Mapping memory failed with VK_ERROR_OUT_OF_HOST_MEMORY
            err:   DxvkMemoryAllocator: Memory allocation failed
        """.trimIndent()
        val fullFinding = CrashDoctorEngine.diagnose(fullLog, launch).single()
        assertEquals("vk-32bit-map-overflow", fullFinding.ruleId)
        assertEquals(DiagnosisSeverity.HIGH, fullFinding.severity)
        assertEquals(RepairActionType.SWITCH_RENDERER_WINED3D, fullFinding.actionType)
        assertEquals("切换到 WineD3D", fullFinding.actionLabelZh)
        assertTrue("does not fit 32-bit pointer" in fullFinding.matchedEvidence)

        // Pure DXVK allocator OOM on a 64-bit game must NOT diagnose 32-bit overflow or force WineD3D switch,
        // while still presenting clear mapping-failure evidence and suppressing generic graphics-init.
        val oomOnly = "err:   DxvkMemoryAllocator: Mapping memory failed with VK_ERROR_OUT_OF_HOST_MEMORY"
        val launch64 = launch.copy(wineRuntime = WineRuntimeMode.ARM64EC_FEX)
        val oomFinding = CrashDoctorEngine.diagnose(oomOnly, launch64).single()
        assertEquals("dxvk-memory-map-oom", oomFinding.ruleId)
        assertEquals(DiagnosisSeverity.HIGH, oomFinding.severity)
        assertEquals(RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, oomFinding.actionType)
        assertFalse("32 位" in oomFinding.titleZh, "Must not misdiagnose 64-bit OOM as 32-bit overflow")
        assertTrue("VK_ERROR_OUT_OF_HOST_MEMORY" in oomFinding.matchedEvidence)

        // Comment headers, exitCode=0, and user-initiated stop must not trigger either rule.
        assertTrue(
            CrashDoctorEngine.diagnose(
                "# diagnostic note: wine_vkMapMemory2KHR returned mapping 0x7206e00000 does not fit 32-bit pointer",
                launch.copy(runDurationMs = 20_000),
            ).isEmpty(),
        )
        assertTrue(CrashDoctorEngine.diagnose(fullLog, launch.copy(exitCode = 0)).isEmpty())
        assertTrue(CrashDoctorEngine.diagnose(fullLog, launch.copy(terminatedByUser = true)).isEmpty())
        assertTrue(CrashDoctorEngine.diagnose(oomOnly, launch64.copy(exitCode = 0)).isEmpty())
        assertTrue(CrashDoctorEngine.diagnose(oomOnly, launch64.copy(terminatedByUser = true)).isEmpty())
    }

    @Test
    fun diagnosticZipKeepsUsefulMetadataButScrubsPrivatePathsAndUnapprovedFields() {
        val game = "/storage/emulated/0/My Private Folder/SecretGame"
        val log = """
            start "$game/game.exe"
            "Z:\storage\emulated\0\My Private Folder\SecretSet\save.dat"
            opening /home/alice/Private Notes/some.file
            "C:\Users\Bob Hidden\AppData\Roaming\slot.sav"
            url content://com.android.externalstorage.documents/document/primary%3ASecretPhoto
            Authorization: Bearer a-secret-token
        """.trimIndent()
        val zipFile = temp.resolve("diag.zip").toFile()
        DiagnosticBundleBuilder.createSanitizedZip(zipFile, "session-001",
            """{"gpuRenderer":"Adreno (TM) 740","androidSdk":35,"locale":"JA_JP","gameDirPath":"$game","privateField":"private text"}""",
            mapOf("wine.log" to log, "private/session-other.log" to "second line"), game)
        ZipFile(zipFile).use { zip ->
            val artifact = zip.entries().toList().associate { entry ->
                assertFalse(entry.name.contains("private/") || entry.name.startsWith("/"))
                entry.name to zip.getInputStream(entry).bufferedReader().readText()
            }
            val combined = artifact.values.joinToString("\n")
            for (secret in listOf("My Private Folder", "SecretGame", "SecretSet", "alice", "Bob Hidden", "a-secret-token",
                "SecretPhoto", "privateField", "private text", "gameDirPath")) assertFalse(secret in combined, secret)
            assertTrue("<GAME_DIR>/game.exe" in combined)
            assertTrue("<USER_STORAGE>/..." in combined)
            assertTrue("Adreno (TM) 740" in artifact.getValue("metadata.json"))
            assertTrue("session-001" in artifact.getValue("metadata.json"))
        }
    }

    @Test
    fun deletesExpiredLogsThenEvictsOldestUntilWithinQuotaWithoutFollowingLinks() {
        val now = 1_800_000_000_000L
        val day = 86_400_000L
        val logs = temp.resolve("logs").toFile().apply { mkdir() }
        val expired = logs.resolve("expired.log").apply { writeText("old"); setLastModified(now - 8 * day) }
        val older = logs.resolve("older/roll.log").apply {
            parentFile.mkdirs()
            RandomAccessFile(this, "rw").use { it.setLength(20L * 1024 * 1024) }
            setLastModified(now - 2 * day)
        }
        val newer = logs.resolve("newer.log").apply {
            RandomAccessFile(this, "rw").use { it.setLength(20L * 1024 * 1024) }
            setLastModified(now - day)
        }
        DiagnosticBundleBuilder.enforceLogQuota(logs, now)
        assertFalse(expired.exists())
        assertFalse(older.exists())
        assertTrue(newer.exists())
        assertTrue(newer.length() <= DiagnosticBundleBuilder.MAX_TOTAL_LOG_BYTES)
        assertEquals(7, DiagnosticBundleBuilder.MAX_RETENTION_DAYS)
    }

    @Test
    fun diagnosticZipKeepsTheFirstSixtyFourLogsInCallerOrder() {
        val zipFile = temp.resolve("diag-order.zip").toFile()
        val names = listOf("zz-pinned.log") + (69 downTo 1).map { "session_$it.log" }
        val logs = names.associateWith { "contents of $it" }
        DiagnosticBundleBuilder.createSanitizedZip(zipFile, "recent", "{}", logs, null)
        ZipFile(zipFile).use { zip ->
            val entries = zip.entries().toList()
            assertEquals("metadata.json", entries.first().name)
            val contents = entries.drop(1).map { entry ->
                assertTrue(entry.name.startsWith("logs/"))
                zip.getInputStream(entry).bufferedReader().use { it.readText() }
            }
            // The default export may anonymize the labels; verify the actual payload sequence and limit.
            assertEquals(names.take(64).map(logs::getValue), contents)
        }
    }

    @Test
    fun diagnosticZipRawDebugModePreservesExactPathsAndFilenames() {
        val zipFile = temp.resolve("diag-raw.zip").toFile()
        DiagnosticBundleBuilder.createSanitizedZip(
            outputZip = zipFile,
            sessionId = "debug-001",
            metadataJson = """{"gpuRenderer":"Adreno (TM) 735","androidSdk":36}""",
            rawLogs = mapOf(
                "xserver.log" to "GL onSurfaceCreated renderer=Adreno 735",
                "env_snapshot.txt" to "path=/storage/emulated/0/Games/SampleNovel/Game.exe",
                "session_c516d8c1.log" to "Failed to open /etc/machine-id, error No such file",
            ),
            gameDirPath = "/storage/emulated/0/Games/SampleNovel",
            sanitizePaths = false,
        )
        ZipFile(zipFile).use { zip ->
            val entries = zip.entries().toList().associate { it.name to zip.getInputStream(it).bufferedReader().readText() }
            assertTrue("logs/xserver.log" in entries)
            assertTrue("logs/env_snapshot.txt" in entries)
            assertTrue("logs/session_c516d8c1.log" in entries)
            assertTrue("/storage/emulated/0/Games/SampleNovel/Game.exe" in entries.getValue("logs/env_snapshot.txt"))
            assertTrue("/etc/machine-id" in entries.getValue("logs/session_c516d8c1.log"))
        }
    }
}
