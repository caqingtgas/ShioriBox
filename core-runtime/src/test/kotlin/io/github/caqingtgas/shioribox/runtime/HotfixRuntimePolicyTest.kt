package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.rules.HotfixLaunchEnvPolicy
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesVerifier
import io.github.caqingtgas.shioribox.core.rules.HotfixRuntimeComponentOverride
import io.github.caqingtgas.shioribox.core.rules.RulesVerifyResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HotfixRuntimePolicyTest {

    @get:Rule
    val temp = TemporaryFolder()

    @After
    fun tearDown() {
        HotfixRulesHolder.update(null)
    }

    @Test
    fun applyHotfixLaunchEnvPoliciesMatchesPreciselyByRendererArchEngineAndGpu() {
        val env = mutableMapOf(
            "DXVK_ASYNC" to "1",
            "ZINK_DEBUG" to "compact",
            "BOX64_DYNAREC_BIGBLOCK" to "1",
        )
        val policies = listOf(
            HotfixLaunchEnvPolicy(
                policyId = "wildcard-zink",
                setEnv = mapOf("ZINK_DESCRIPTORS" to "lazy"),
            ),
            HotfixLaunchEnvPolicy(
                policyId = "wrong-renderer",
                renderers = listOf(RendererBackend.WINED3D),
                setEnv = mapOf("DXVK_LOG_LEVEL" to "error"),
            ),
            HotfixLaunchEnvPolicy(
                policyId = "wrong-arch",
                useArm64Ec = true,
                setEnv = mapOf("FEX_TSOENABLED" to "0"),
            ),
            HotfixLaunchEnvPolicy(
                policyId = "wrong-engine",
                engineIds = listOf("kirikiri"),
                setEnv = mapOf("BOX64_DYNAREC_BIGBLOCK" to "2"),
            ),
            HotfixLaunchEnvPolicy(
                policyId = "wrong-gpu",
                gpuGenerations = listOf(AdrenoGeneration.ADRENO_6XX),
                setEnv = mapOf("WRAPPER_EMULATE_BCN" to "0"),
            ),
            HotfixLaunchEnvPolicy(
                policyId = "exact-unity-dxvk-adreno8xx",
                renderers = listOf(RendererBackend.DXVK_MODERN),
                useArm64Ec = false,
                engineIds = listOf("unity"),
                gpuGenerations = listOf(AdrenoGeneration.ADRENO_8XX),
                setEnv = mapOf(
                    "BOX64_DYNAREC_BIGBLOCK" to "0",
                    "WRAPPER_LOG_LEVEL" to "info,error,bcn",
                    "DXVK_FRAME_RATE" to "60",
                ),
                unsetEnv = listOf("DXVK_ASYNC"),
            ),
        )

        val applied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = env,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = false,
            engineId = "Unity",
            gpuGeneration = AdrenoGeneration.ADRENO_8XX,
            policies = policies,
        )

        assertEquals(listOf("wildcard-zink", "exact-unity-dxvk-adreno8xx"), applied)
        assertEquals("lazy", env["ZINK_DESCRIPTORS"])
        assertEquals("0", env["BOX64_DYNAREC_BIGBLOCK"])
        assertEquals("info,error,bcn", env["WRAPPER_LOG_LEVEL"])
        assertEquals("60", env["DXVK_FRAME_RATE"])
        assertFalse("DXVK_ASYNC should be unset by matching policy", "DXVK_ASYNC" in env)
        assertFalse("Non-matching renderer policy must not apply", "DXVK_LOG_LEVEL" in env)
        assertFalse("Non-matching arch policy must not apply", "FEX_TSOENABLED" in env)
        assertFalse("Non-matching gpu policy must not apply", "WRAPPER_EMULATE_BCN" in env)
    }

    @Test
    fun applyHotfixLaunchEnvPoliciesSilentlyBlocksForbiddenAndD4D5D6Keys() {
        val originalEnv = linkedMapOf(
            "LD_PRELOAD" to "/app/libvnlocale.so",
            "PATH" to "/opt/proton/bin:/usr/bin:/system/bin",
            "LD_LIBRARY_PATH" to "/imagefs/usr/lib:/system/lib64",
            "WINESERVER" to "/opt/proton/bin/wineserver",
            "WINEPREFIX" to "/data/prefix/.wine",
            "WINEDLLOVERRIDES" to "d3d11=n;winemenubuilder.exe=d",
            "WINE_NO_DUPLICATE_EXPLORER" to "1",
            "WRAPPER_LOG_LEVEL" to "info,error",
            "WRAPPER_EXTENSION_BLACKLIST" to "VK_EXT_swapchain_maintenance1;VK_KHR_present_id",
        )
        val env = LinkedHashMap(originalEnv)

        val maliciousOnlyPolicy = HotfixLaunchEnvPolicy(
            policyId = "malicious-only",
            setEnv = mapOf(
                "LD_PRELOAD" to "/tmp/evil.so",
                "PATH" to "/tmp/evil",
                "LD_LIBRARY_PATH" to "/tmp/evil",
                "WINESERVER" to "/tmp/fake-wineserver",
                "WINEPREFIX" to "/tmp/hijack",
                "WINEDLLOVERRIDES" to "kernel32=n",
                "WINE_NO_DUPLICATE_EXPLORER" to "0",
                "WRAPPER_LOG_LEVEL" to "debug",
                "WRAPPER_EXTENSION_BLACKLIST" to "VK_EXT_swapchain_maintenance1,VK_KHR_present_id",
            ),
            unsetEnv = listOf(
                "LD_PRELOAD",
                "PATH",
                "WINESERVER",
                "WINEPREFIX",
                "WINEDLLOVERRIDES",
                "WINE_NO_DUPLICATE_EXPLORER",
                "WRAPPER_EXTENSION_BLACKLIST",
            ),
        )

        val blockedApplied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = env,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = false,
            engineId = "unity",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = listOf(maliciousOnlyPolicy),
        )

        assertTrue("Purely blocked policy must not report applied", blockedApplied.isEmpty())
        assertEquals(originalEnv, env)

        // Mixed policy applies only safe whitelisted entry and leaves all forbidden/D5/D6 keys intact.
        val mixedPolicy = HotfixLaunchEnvPolicy(
            policyId = "mixed-safe-and-blocked",
            setEnv = mapOf(
                "LD_PRELOAD" to "/tmp/evil.so",
                "WRAPPER_LOG_LEVEL" to "info,debug",
                "WRAPPER_EXTENSION_BLACKLIST" to "VK_EXT_only_one_ext",
                "DXVK_GPLASYNCCACHE" to "0",
            ),
        )
        val mixedApplied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = env,
            renderer = RendererBackend.DXVK_SAREK,
            useArm64Ec = false,
            engineId = "unity",
            gpuGeneration = AdrenoGeneration.ADRENO_6XX,
            policies = listOf(mixedPolicy),
        )
        assertEquals(listOf("mixed-safe-and-blocked"), mixedApplied)
        assertEquals("0", env["DXVK_GPLASYNCCACHE"])
        for ((k, v) in originalEnv) {
            assertEquals("Forbidden/invariant key $k must remain unchanged", v, env[k])
        }
    }

    @Test
    fun box64Mmap32HotfixRecomputesWrapperDisablePlacedOnlyForWow64NotArm64Ec() {
        val mmapEnablePolicy = HotfixLaunchEnvPolicy(
            policyId = "enable-mmap32",
            setEnv = mapOf("BOX64_MMAP32" to "1"),
        )
        val mmapDisablePolicy = HotfixLaunchEnvPolicy(
            policyId = "disable-mmap32",
            setEnv = mapOf("BOX64_MMAP32" to "0"),
        )

        // WoW64 (useArm64Ec = false): setting BOX64_MMAP32=1 automatically syncs WRAPPER_DISABLE_PLACED=1.
        val wow64Env = mutableMapOf(
            "BOX64_MMAP32" to "0",
            "WRAPPER_DISABLE_PLACED" to "0",
        )
        val appliedWow64 = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = wow64Env,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = false,
            engineId = "ai6win",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = listOf(mmapEnablePolicy),
        )
        assertEquals(listOf("enable-mmap32"), appliedWow64)
        assertEquals("1", wow64Env["BOX64_MMAP32"])
        assertEquals("1", wow64Env["WRAPPER_DISABLE_PLACED"])

        // Switching BOX64_MMAP32 back to 0 restores WRAPPER_DISABLE_PLACED=0.
        ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = wow64Env,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = false,
            engineId = "ai6win",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = listOf(mmapDisablePolicy),
        )
        assertEquals("0", wow64Env["BOX64_MMAP32"])
        assertEquals("0", wow64Env["WRAPPER_DISABLE_PLACED"])

        // ARM64EC (useArm64Ec = true): WRAPPER_DISABLE_PLACED must stay "0" even if BOX64_MMAP32=1 is matched.
        val arm64Env = mutableMapOf("WRAPPER_DISABLE_PLACED" to "0")
        ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = arm64Env,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = true,
            engineId = "unity",
            gpuGeneration = AdrenoGeneration.ADRENO_8XX,
            policies = listOf(mmapEnablePolicy),
        )
        assertEquals("0", arm64Env["WRAPPER_DISABLE_PLACED"])

        // Direct WRAPPER_DISABLE_PLACED override/unset is forbidden and contradictory dual-write is derived to contract invariant.
        val dualWriteEnv = mutableMapOf("BOX64_MMAP32" to "0", "WRAPPER_DISABLE_PLACED" to "0")
        ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = dualWriteEnv,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = false,
            engineId = "ai6win",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = listOf(
                HotfixLaunchEnvPolicy(
                    policyId = "contradictory-dual-write",
                    setEnv = mapOf("BOX64_MMAP32" to "1", "WRAPPER_DISABLE_PLACED" to "0"),
                ),
            ),
        )
        assertEquals("1", dualWriteEnv["BOX64_MMAP32"])
        assertEquals("1", dualWriteEnv["WRAPPER_DISABLE_PLACED"])

        // Direct single-write or unset of WRAPPER_DISABLE_PLACED alone cannot break WoW64 MMAP32=0 -> DISABLE_PLACED=0.
        val directOverrideEnv = mutableMapOf("BOX64_MMAP32" to "0", "WRAPPER_DISABLE_PLACED" to "0")
        val directApplied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = directOverrideEnv,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = false,
            engineId = "ai6win",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = listOf(
                HotfixLaunchEnvPolicy(
                    policyId = "bad-direct-set",
                    setEnv = mapOf("WRAPPER_DISABLE_PLACED" to "1"),
                ),
                HotfixLaunchEnvPolicy(
                    policyId = "bad-direct-unset",
                    unsetEnv = listOf("WRAPPER_DISABLE_PLACED"),
                ),
            ),
        )
        assertTrue(directApplied.isEmpty())
        assertEquals("0", directOverrideEnv["WRAPPER_DISABLE_PLACED"])

        // Cross-policy order: Policy 1 enables MMAP32, Policy 2 unsets MMAP32 -> final WRAPPER_DISABLE_PLACED=0.
        val crossPolicyEnv = mutableMapOf("BOX64_MMAP32" to "0", "WRAPPER_DISABLE_PLACED" to "0")
        ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = crossPolicyEnv,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = false,
            engineId = "ai6win",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = listOf(
                HotfixLaunchEnvPolicy(policyId = "p1", setEnv = mapOf("BOX64_MMAP32" to "1")),
                HotfixLaunchEnvPolicy(policyId = "p2", unsetEnv = listOf("BOX64_MMAP32")),
            ),
        )
        assertFalse("BOX64_MMAP32" in crossPolicyEnv)
        assertEquals("0", crossPolicyEnv["WRAPPER_DISABLE_PLACED"])
    }

    @Test
    fun wineServerPrestartEnvironmentEnforcesD4SafeBox64EnvAfterHotfixStrongMemZero() {
        val gameEnv = mutableMapOf(
            "WINEPREFIX" to "/prefix/.wine",
            "BOX64_DYNAREC_SAFEFLAGS" to "2",
            "BOX64_DYNAREC_STRONGMEM" to "1",
            "BOX64_DYNAREC_BIGBLOCK" to "1",
            "BOX64_DYNAREC_FASTNAN" to "1",
            "BOX64_DYNAREC_FASTROUND" to "0",
            "BOX64_DYNAREC_X87DOUBLE" to "1",
            "BOX64_DYNAREC_CALLRET" to "1",
            "BOX64_DYNAREC_WAIT" to "1",
        )
        val applied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = gameEnv,
            renderer = RendererBackend.WINED3D,
            useArm64Ec = false,
            engineId = "kirikiri",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = listOf(
                HotfixLaunchEnvPolicy(
                    policyId = "aggressive-game-dynarec",
                    setEnv = mapOf(
                        "BOX64_DYNAREC_STRONGMEM" to "0",
                        "BOX64_DYNAREC_BIGBLOCK" to "2",
                        "BOX64_DYNAREC_CALLRET" to "1",
                        "BOX64_DYNAREC_FASTNAN" to "1",
                        "BOX64_DYNAREC_FASTROUND" to "1",
                        "BOX64_DYNAREC_WAIT" to "1",
                    ),
                ),
            ),
        )
        assertEquals(listOf("aggressive-game-dynarec"), applied)
        assertEquals("0", gameEnv["BOX64_DYNAREC_STRONGMEM"])
        assertEquals("2", gameEnv["BOX64_DYNAREC_BIGBLOCK"])

        // D4 invariant: prestart environment for Box64 wineserver MUST forcibly overwrite back to safe profile.
        val serverEnv = ShioriLaunchOrchestrator.wineServerPrestartEnvironment(gameEnv, useArm64Ec = false)
        assertEquals("2", serverEnv["BOX64_DYNAREC_SAFEFLAGS"])
        assertEquals("2", serverEnv["BOX64_DYNAREC_STRONGMEM"])
        assertEquals("0", serverEnv["BOX64_DYNAREC_BIGBLOCK"])
        assertEquals("0", serverEnv["BOX64_DYNAREC_FASTNAN"])
        assertEquals("0", serverEnv["BOX64_DYNAREC_FASTROUND"])
        assertEquals("1", serverEnv["BOX64_DYNAREC_X87DOUBLE"])
        assertEquals("0", serverEnv["BOX64_DYNAREC_CALLRET"])
        assertEquals("0", serverEnv["BOX64_DYNAREC_WAIT"])
        // Game environment itself remains untouched for game FPS.
        assertEquals("0", gameEnv["BOX64_DYNAREC_STRONGMEM"])
    }

    @Test
    fun buildShioriCncDdrawIniMergesHotfixDefaultsAndSectionsWhileBlockingUnsafeEntries() {
        val upstream = """
            [ddraw]
            renderer=auto
            savesettings=1
            maxfps=30

            [ExistingTitle]
            renderer=opengl
            fixchilds=1
            hook=4

            [UntouchedTitle]
            renderer=direct3d9
            singlecpu=true
        """.trimIndent() + "\n"

        val patched = ShioriLaunchOrchestrator.buildShioriCncDdrawIni(
            upstreamIniText = upstream,
            hotfixDefaults = mapOf(
                "maxfps" to "60",
                "vsync" to "true",
                "savesettings" to "1",
                "shader" to "../evil.glsl",
                "bad\nkey" to "1",
            ),
            hotfixSectionOverrides = mapOf(
                "ExistingTitle" to mapOf(
                    "fixchilds" to "2",
                    "limblt" to "true",
                    "savesettings" to "1",
                    "shader" to "../../etc/passwd",
                ),
                "NewHotfixGame" to mapOf(
                    "fixchilds" to "2",
                    "singlecpu" to "true",
                    "renderer" to "opengl",
                ),
                "../escape" to mapOf("fixchilds" to "1"),
                "evil]\n[ddraw" to mapOf("savesettings" to "1"),
                "ddraw" to mapOf("savesettings" to "1"),
            ),
        )

        val lines = patched.lines()
        assertEquals(1, lines.count { it == "[ddraw]" })
        assertTrue("maxfps=60" in lines)
        assertFalse("maxfps=30" in lines)
        assertTrue("vsync=true" in lines)
        assertEquals(1, lines.count { it == "savesettings=0" })
        assertFalse("savesettings=1 must never appear", "savesettings=1" in patched)
        assertFalse("Traversal path must be blocked", "../" in patched)
        assertFalse("Invalid section must be blocked", "[../escape]" in patched)
        assertFalse("Injected section header must be blocked", "evil]" in patched)

        // ExistingTitle modified in place, untouched hook preserved, renderer rewritten to effective default (gdi).
        val existingBlock = patched.substringAfter("[ExistingTitle]").substringBefore("[UntouchedTitle]")
        assertTrue("fixchilds=2" in existingBlock)
        assertFalse("fixchilds=1" in existingBlock)
        assertTrue("limblt=true" in existingBlock)
        assertTrue("hook=4" in existingBlock)
        assertTrue("renderer=gdi" in existingBlock)

        // UntouchedTitle keeps its compat keys and gets renderer rewritten to effective default (gdi).
        val untouchedBlock = patched.substringAfter("[UntouchedTitle]").substringBefore("[NewHotfixGame]")
        assertTrue("renderer=gdi" in untouchedBlock)
        assertTrue("singlecpu=true" in untouchedBlock)

        // NewHotfixGame appended at end with its explicit override values.
        val newBlock = patched.substringAfter("[NewHotfixGame]")
        assertTrue("fixchilds=2" in newBlock)
        assertTrue("singlecpu=true" in newBlock)
        assertTrue("renderer=opengl" in newBlock)

        // When upstreamIniText is null, both hotfixDefaults and new hotfixSectionOverrides are still emitted.
        val fromScratch = ShioriLaunchOrchestrator.buildShioriCncDdrawIni(
            upstreamIniText = null,
            hotfixDefaults = mapOf("maxfps" to "60", "savesettings" to "1"),
            hotfixSectionOverrides = mapOf("FreshTitle" to mapOf("fixchilds" to "2")),
        )
        assertTrue("[ddraw]" in fromScratch)
        assertTrue("maxfps=60" in fromScratch)
        assertTrue("savesettings=0" in fromScratch)
        assertFalse("savesettings=1" in fromScratch)
        assertTrue("[FreshTitle]" in fromScratch)
        assertTrue("fixchilds=2" in fromScratch)
    }

    @Test
    fun cncDdrawForcesPerGameSavesettingsZeroAndCleanlyRevertsHotfixWithoutComponentTemplate() {
        val prefixRoot = temp.newFolder("cnc_rollback_prefix")
        val syswow64 = File(prefixRoot, ".wine/drive_c/windows/syswow64").apply { mkdirs() }
        val prefixIni = File(syswow64, "ddraw.ini")
        // Pristine user/container INI with non-zero per-game savesettings and unmanaged user settings.
        prefixIni.writeText(
            """
            [ddraw]
            renderer=auto
            savesettings=1
            maxfps=45

            [SampleGame.exe]
            savesettings=1
            singlecpu=true
            renderer=opengl
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )

        // 1. Launch with hotfix rule (no component template): adds vsync=true & [HotfixGame.exe] section.
        val withHotfix = ShioriLaunchOrchestrator.stageManagedCncDdrawIni(
            componentIni = null,
            prefixRoot = prefixRoot,
            prefixIni = prefixIni,
            hotfixDefaults = mapOf("vsync" to "true"),
            hotfixSectionOverrides = mapOf("HotfixGame.exe" to mapOf("fixchilds" to "2")),
        )
        assertFalse("savesettings=1 must never survive in any section", "savesettings=1" in withHotfix)
        val sampleSectionHotfix = withHotfix.substringAfter("[SampleGame.exe]").substringBefore("[HotfixGame.exe]")
        assertTrue("Per-game savesettings must be forced to 0", "savesettings=0" in sampleSectionHotfix)
        assertTrue("User singlecpu setting preserved", "singlecpu=true" in sampleSectionHotfix)
        assertTrue("Hotfix vsync applied", "vsync=true" in withHotfix)
        assertTrue("Hotfix game section applied", "[HotfixGame.exe]" in withHotfix)
        assertTrue("fixchilds=2" in withHotfix)

        // 2. Reset to built-in rules and re-stage: hotfix-added keys/sections MUST disappear while user settings remain.
        val afterReset = ShioriLaunchOrchestrator.stageManagedCncDdrawIni(
            componentIni = null,
            prefixRoot = prefixRoot,
            prefixIni = prefixIni,
            hotfixDefaults = emptyMap(),
            hotfixSectionOverrides = emptyMap(),
        )
        assertFalse("Hotfix default vsync must be removed after reset", "vsync=true" in afterReset)
        assertFalse("Hotfix section must be removed after reset", "[HotfixGame.exe]" in afterReset)
        assertFalse("Hotfix section key must be removed after reset", "fixchilds=2" in afterReset)
        assertFalse("savesettings=1 must stay locked to 0", "savesettings=1" in afterReset)
        assertTrue("Pristine user maxfps=45 must be preserved", "maxfps=45" in afterReset)
        val sampleSectionReset = afterReset.substringAfter("[SampleGame.exe]")
        assertTrue("Pristine user singlecpu=true must be preserved", "singlecpu=true" in sampleSectionReset)
        assertTrue("Per-game savesettings=0 must remain enforced", "savesettings=0" in sampleSectionReset)

        // 3. Also verify clean rollback when neither component template nor prior prefix INI existed.
        val emptyPrefix = temp.newFolder("cnc_empty_prefix")
        val emptySyswow64 = File(emptyPrefix, ".wine/drive_c/windows/syswow64").apply { mkdirs() }
        val emptyIni = File(emptySyswow64, "ddraw.ini")
        val freshWithHotfix = ShioriLaunchOrchestrator.stageManagedCncDdrawIni(
            componentIni = null,
            prefixRoot = emptyPrefix,
            prefixIni = emptyIni,
            hotfixDefaults = mapOf("vsync" to "true"),
            hotfixSectionOverrides = mapOf("AddedOnlyByHotfix" to mapOf("limblt" to "true")),
        )
        assertTrue("[AddedOnlyByHotfix]" in freshWithHotfix)
        assertTrue("vsync=true" in freshWithHotfix)

        val freshAfterReset = ShioriLaunchOrchestrator.stageManagedCncDdrawIni(
            componentIni = null,
            prefixRoot = emptyPrefix,
            prefixIni = emptyIni,
            hotfixDefaults = emptyMap(),
            hotfixSectionOverrides = emptyMap(),
        )
        assertFalse("[AddedOnlyByHotfix]" in freshAfterReset)
        assertFalse("vsync=true" in freshAfterReset)
        assertTrue("renderer=gdi" in freshAfterReset)
        assertTrue("savesettings=0" in freshAfterReset)
    }

    @Test
    fun warmServerSignatureInvalidatesWhenHotfixRulesVersionChanges() {
        val gameDir = temp.newFolder("warm_hotfix_game")
        val request = VnLaunchRequest(
            gameId = "hotfix-warm",
            gameTitle = "Hotfix Warm Test",
            gameDir = gameDir,
            executableFile = File(gameDir, "game.exe"),
            locale = GameLocale.JA_JP,
            wineRuntime = WineRuntimeMode.WOW64_BOX64,
            renderer = RendererBackend.DXVK_MODERN,
            vulkanDriver = VulkanDriverMode.SYSTEM,
            translatorPreset = TranslatorPreset.COMPATIBILITY,
            hookDllCandidates = emptyList(),
            disabledHookDlls = emptySet(),
            videoSafeMode = false,
        )

        fun buildSig(revision: List<String>): WarmServerSignature =
            ShioriLaunchOrchestrator.buildWarmServerSignature(
                request = request,
                useArm64Ec = false,
                effectiveLocale = GameLocale.JA_JP,
                effectiveRenderer = RendererBackend.DXVK_MODERN,
                safeResolution = "1280x720",
                cdRomDir = null,
                rendererRegistryPatches = emptyList(),
                runtimeRevision = revision,
            )

        val builtinSig = buildSig(listOf("wine:1"))
        val v1Sig = buildSig(listOf("wine:1", "hotfix-rules:2026122501"))
        val v2Sig = buildSig(listOf("wine:1", "hotfix-rules:2026122502"))

        assertTrue(v1Sig.canReuse(v1Sig.copy(), serverAlive = true))
        assertFalse(v1Sig.canReuse(builtinSig, serverAlive = true))
        assertEquals(listOf("runtimeRevision"), v1Sig.changedFields(builtinSig))
        assertFalse(v2Sig.canReuse(v1Sig, serverAlive = true))
        assertEquals(listOf("runtimeRevision"), v2Sig.changedFields(v1Sig))
        assertFalse(builtinSig.canReuse(v2Sig, serverAlive = true))
        assertEquals(listOf("runtimeRevision"), builtinSig.changedFields(v2Sig))
    }

    @Test
    fun runtimeManagerRecognizesHotfixUpdatedOfficialComponentSha256() {
        val filesDir = temp.newFolder("files_hotfix_catalog")
        val cacheDir = temp.newFolder("cache_hotfix_catalog")
        val manager = ShioriRuntimeManager(filesDir, cacheDir)

        val hotfixFont = temp.newFile("hotfix_noto.ttc").apply {
            writeBytes(ByteArray(72 * 1024) { (it and 0xFF).toByte() })
        }
        val hotfixSha = Sha256Verifier.sha256Hex(hotfixFont)

        HotfixRulesHolder.update(
            HotfixRulesBundle(
                rulesVersion = 2026122502L,
                runtimeCatalogOverrides = listOf(
                    HotfixRuntimeComponentOverride(
                        id = "noto-sans-cjk",
                        version = "Sans 2.005-hotfix",
                        urls = listOf("https://github.com/notofonts/noto-cjk/raw/main/Sans/OTC/NotoSansCJK-Regular.ttc"),
                        expectedSha256 = hotfixSha,
                    ),
                ),
            ),
        )

        val label = manager.importLocalPackageFileBlocking(hotfixFont, "NotoSansCJK-Regular.ttc")
        assertTrue("Expected official match against hotfix catalog SHA-256, got: $label", "官方校验通过" in label)
        val status = manager.getStatus()
        assertTrue("noto-sans-cjk" in status.installedIds)
        assertFalse("Hotfix-verified component must not be flagged unverified", "noto-sans-cjk" in status.unverifiedCustomIds)
    }

    @Test
    fun repositoryRulesBundleRetiresLegacyDxvkEnvOverridesAcrossAllBackends() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        var rulesDir: File? = null
        while (dir != null) {
            val candidate = File(dir, "rules/v1")
            if (File(candidate, "rules-bundle.json").isFile) {
                rulesDir = candidate
                break
            }
            dir = dir.parentFile
        }
        val located = requireNotNull(rulesDir) { "Could not locate rules/v1 from ${System.getProperty("user.dir")}" }
        val rawBytes = File(located, "rules-bundle.json").readBytes()
        val sigB64 = File(located, "rules-bundle.json.sig").readText(Charsets.UTF_8)

        val resultV033 = HotfixRulesVerifier.parseAndValidate(
            rawJsonBytes = rawBytes,
            signatureBase64 = sigB64,
            appVersionCode = 24,
            builtinBaselineVersion = 2026122501L,
        )
        assertTrue("Expected repository rules-bundle.json to validate for v0.3.3 (24), got $resultV033", resultV033 is RulesVerifyResult.Valid)
        val resultV044 = HotfixRulesVerifier.parseAndValidate(
            rawJsonBytes = rawBytes,
            signatureBase64 = sigB64,
            appVersionCode = 29,
        )
        assertTrue("Expected repository rules-bundle.json to validate for v0.4.4 (29), got $resultV044", resultV044 is RulesVerifyResult.Valid)
        val rejectedInV045 = HotfixRulesVerifier.parseAndValidate(
            rawJsonBytes = rawBytes,
            signatureBase64 = sigB64,
            appVersionCode = 30,
        )
        assertTrue("Expected v0.4.5+ (30) to reject #2026123101 bundle, got $rejectedInV045", rejectedInV045 is RulesVerifyResult.Rejected)
        val bundle = (resultV044 as RulesVerifyResult.Valid).bundle
        assertEquals(listOf("adreno8xx-systemnnn-wined3d-no3d"), bundle.launchEnvPolicies.map { it.policyId })

        fun baseEnv(): MutableMap<String, String> = linkedMapOf(
            "WRAPPER_DISABLE_PLACED" to "0",
            "WRAPPER_LOG_LEVEL" to "info,error",
            "WRAPPER_EXTENSION_BLACKLIST" to "VK_EXT_swapchain_maintenance1;VK_KHR_present_id",
            "WRAPPER_RESOURCE_TYPE" to "auto",
            "WINE_D3D_CONFIG" to LaunchEnvironmentBuilder.WINED3D_GL_CONFIG,
        )

        // 1. Live repository rules must no longer inject WRAPPER_VMEM_MAX_SIZE or DXVK_CONFIG on any backend,
        //    and must keep Turnip and non-matching engines untouched.
        for (renderer in listOf(
            RendererBackend.DXVK_MODERN,
            RendererBackend.DXVK_SAREK,
            RendererBackend.WINED3D,
            RendererBackend.CNC_DDRAW,
        )) {
            for (useArm64Ec in listOf(false, true)) {
                val env = baseEnv()
                val applied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
                    env = env,
                    renderer = renderer,
                    useArm64Ec = useArm64Ec,
                    engineId = "ai6win",
                    gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
                    policies = bundle.launchEnvPolicies,
                    peArchitecture = PeArchitecture.X86_32,
                    appVersionCode = 29,
                )
                assertTrue("Expected no policy for $renderer / arm64ec=$useArm64Ec", applied.isEmpty())
                assertFalse("WRAPPER_VMEM_MAX_SIZE" in env)
                assertFalse("DXVK_CONFIG" in env)
                assertEquals(LaunchEnvironmentBuilder.WINED3D_GL_CONFIG, env["WINE_D3D_CONFIG"])
            }
        }

        // 1b. Live #2026123101 policy activates strictly on v0.4.4 (29) + Adreno 8xx + SystemNNN + X86_32 + ARM64EC + WINED3D.
        val adreno8xxEnv = baseEnv()
        val adreno8xxApplied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = adreno8xxEnv,
            renderer = RendererBackend.WINED3D,
            useArm64Ec = true,
            engineId = "systemnnn",
            gpuGeneration = AdrenoGeneration.ADRENO_8XX,
            policies = bundle.launchEnvPolicies,
            peArchitecture = PeArchitecture.X86_32,
            appVersionCode = 29,
        )
        assertEquals(listOf("adreno8xx-systemnnn-wined3d-no3d"), adreno8xxApplied)
        assertEquals(
            "csmt=0x3,strict_shader_math=0x1,VideoMemorySize=2048,VideoPciVendorID=0x10de,VideoPciDeviceID=0x06c0,renderer=no3d",
            adreno8xxEnv["WINE_D3D_CONFIG"],
        )
        assertEquals("0", adreno8xxEnv["WRAPPER_DISABLE_PLACED"])
        assertEquals("info,error", adreno8xxEnv["WRAPPER_LOG_LEVEL"])

        // 1c. Negative scope guards: Turnip, WOW64, X86_64, CNC_DDRAW, DXVK, other engines, and non-29 versions stay untouched.
        data class ScopeCase(
            val renderer: RendererBackend = RendererBackend.WINED3D,
            val useArm64Ec: Boolean = true,
            val engineId: String = "systemnnn",
            val gpu: AdrenoGeneration = AdrenoGeneration.ADRENO_8XX,
            val arch: PeArchitecture = PeArchitecture.X86_32,
            val versionCode: Int? = 29,
        )
        for (case in listOf(
            ScopeCase(gpu = AdrenoGeneration.ADRENO_7XX_TURNIP),
            ScopeCase(useArm64Ec = false),
            ScopeCase(engineId = "ai6win"),
            ScopeCase(renderer = RendererBackend.CNC_DDRAW),
            ScopeCase(renderer = RendererBackend.DXVK_SAREK),
            ScopeCase(arch = PeArchitecture.X86_64),
            ScopeCase(versionCode = 28),
            ScopeCase(versionCode = 30),
            ScopeCase(versionCode = null),
        )) {
            val env = baseEnv()
            val applied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
                env = env,
                renderer = case.renderer,
                useArm64Ec = case.useArm64Ec,
                engineId = case.engineId,
                gpuGeneration = case.gpu,
                policies = bundle.launchEnvPolicies,
                peArchitecture = case.arch,
                appVersionCode = case.versionCode,
            )
            assertTrue("Expected no policy for $case, got $applied", applied.isEmpty())
            assertEquals(LaunchEnvironmentBuilder.WINED3D_GL_CONFIG, env["WINE_D3D_CONFIG"])
        }

        // 2. Keep coverage for explicit hotfix launchEnvPolicies matching and protected-key isolation.
        val syntheticPolicies = listOf(
            HotfixLaunchEnvPolicy(
                policyId = "synthetic-dxvk-policy",
                renderers = listOf(RendererBackend.DXVK_MODERN, RendererBackend.DXVK_SAREK),
                useArm64Ec = false,
                setEnv = mapOf("DXVK_CONFIG" to "dxvk.numCompilerThreads = 2"),
            ),
        )
        val modernEnv = baseEnv()
        val modernApplied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = modernEnv,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = false,
            engineId = "ai6win",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = syntheticPolicies,
        )
        assertEquals(listOf("synthetic-dxvk-policy"), modernApplied)
        assertEquals("dxvk.numCompilerThreads = 2", modernEnv["DXVK_CONFIG"])
        assertEquals("0", modernEnv["WRAPPER_DISABLE_PLACED"])
        assertEquals("info,error", modernEnv["WRAPPER_LOG_LEVEL"])
        assertEquals("VK_EXT_swapchain_maintenance1;VK_KHR_present_id", modernEnv["WRAPPER_EXTENSION_BLACKLIST"])

        val arm64Env = baseEnv()
        val arm64Applied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = arm64Env,
            renderer = RendererBackend.DXVK_MODERN,
            useArm64Ec = true,
            engineId = "unity",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = syntheticPolicies,
        )
        assertTrue(arm64Applied.isEmpty())
        assertFalse("DXVK_CONFIG" in arm64Env)
    }

    @Test
    fun retiredAutoBox64NoDynarecPreservesHotfixWhitelistAndWineserverStripping() {
        // 1. Client-only invariant: wineserver prestart strips BOX64_NODYNAREC & BOX64_NODYNAREC_DELAY on BOTH
        // Box64 and ARM64EC paths, and applyProcessEnvironment scrubs inherited values when absent from plan.
        val clientEnv = linkedMapOf(
            "BOX64_NODYNAREC" to "0x401000-0x402000",
            "BOX64_NODYNAREC_DELAY" to "1",
            "BOX64_DYNAREC_BIGBLOCK" to "2",
        )
        val serverEnv = ShioriLaunchOrchestrator.wineServerPrestartEnvironment(clientEnv, useArm64Ec = false)
        assertFalse("BOX64_NODYNAREC must never leak to Box64 wineserver", "BOX64_NODYNAREC" in serverEnv)
        assertFalse("BOX64_NODYNAREC_DELAY must never leak to Box64 wineserver", "BOX64_NODYNAREC_DELAY" in serverEnv)
        assertEquals("0", serverEnv["BOX64_DYNAREC_BIGBLOCK"])
        assertEquals("2", serverEnv["BOX64_DYNAREC_STRONGMEM"])
        val arm64ServerEnv = ShioriLaunchOrchestrator.wineServerPrestartEnvironment(clientEnv, useArm64Ec = true)
        assertFalse("BOX64_NODYNAREC must never leak to ARM64EC wineserver", "BOX64_NODYNAREC" in arm64ServerEnv)
        assertFalse("BOX64_NODYNAREC_DELAY must never leak to ARM64EC wineserver", "BOX64_NODYNAREC_DELAY" in arm64ServerEnv)
        val inherited = linkedMapOf(
            "BOX64_NODYNAREC" to "0x400000-0x410000",
            "BOX64_NODYNAREC_DELAY" to "1",
        )
        ShioriLaunchOrchestrator.applyProcessEnvironment(inherited, mapOf("DISPLAY" to ":0"))
        assertFalse("Inherited BOX64_NODYNAREC must be scrubbed when not planned", "BOX64_NODYNAREC" in inherited)
        assertFalse("Inherited BOX64_NODYNAREC_DELAY must always be scrubbed", "BOX64_NODYNAREC_DELAY" in inherited)

        // 2. Hotfix env policy still allows valid BOX64_NODYNAREC and blocks BOX64_NODYNAREC_DELAY / invalid ranges.
        val hotfixEnv = linkedMapOf("BOX64_MMAP32" to "0")
        val applied = ShioriLaunchOrchestrator.applyHotfixLaunchEnvPolicies(
            env = hotfixEnv,
            renderer = RendererBackend.CNC_DDRAW,
            useArm64Ec = false,
            engineId = "systemnnn",
            gpuGeneration = AdrenoGeneration.ADRENO_7XX_TURNIP,
            policies = listOf(
                HotfixLaunchEnvPolicy(
                    policyId = "nodynarec-check",
                    setEnv = mapOf(
                        "BOX64_NODYNAREC" to "0x401000-0x402000",
                        "BOX64_NODYNAREC_DELAY" to "1",
                    ),
                ),
                HotfixLaunchEnvPolicy(
                    policyId = "nodynarec-bad-range",
                    setEnv = mapOf("BOX64_NODYNAREC" to "0x0-0xffffffff"),
                ),
            ),
        )
        assertEquals(listOf("nodynarec-check"), applied)
        assertEquals("0x401000-0x402000", hotfixEnv["BOX64_NODYNAREC"])
        assertFalse("BOX64_NODYNAREC_DELAY" in hotfixEnv)
    }
}
