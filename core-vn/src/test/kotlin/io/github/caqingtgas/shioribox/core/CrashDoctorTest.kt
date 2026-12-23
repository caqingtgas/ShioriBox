package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.doctor.*
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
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
            RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE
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
            assertTrue("DXVK 1.11.1 Sarek" in finding.explanationZh)
            assertTrue("底座" in finding.explanationZh)
        }
        assertTrue(CrashDoctorEngine.diagnose(exact, launch.copy(exitCode = 0, runDurationMs = 30_000)).isEmpty())
        assertTrue(CrashDoctorEngine.diagnose(exact, launch.copy(terminatedByUser = true)).isEmpty())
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
        assertEquals(
            "early-exit",
            CrashDoctorEngine.diagnose("# Command=wine regedit.exe\n", launch.copy(isRegistryHelper = true)).single().ruleId,
        )
        assertEquals(
            "early-exit",
            CrashDoctorEngine.diagnose(
                """0024:err:module:LdrInitializeThunk "regedit.exe" failed to initialize, aborting""",
                launch.copy(isRegistryHelper = true),
            ).single().ruleId,
        )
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
