package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.rules.HotfixLaunchEnvPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun testRequest(dir: File) = VnLaunchRequest(
    "id", "novel", dir, File(dir, "game.exe"), GameLocale.JA_JP, WineRuntimeMode.ARM64EC_FEX,
    RendererBackend.WINED3D, VulkanDriverMode.AUTO, TranslatorPreset.COMPATIBILITY,
    emptyList(), emptySet(), videoSafeMode = false,
)

class LaunchEnvironmentTest {
    @get:Rule val temp = TemporaryFolder()
    private val manager by lazy { ShioriRuntimeManager(temp.newFolder("files"), temp.newFolder("cache")) }
    private val files get() = manager.files

    @Test
    fun nativePreloadListIncludesOnlyInstalledLibrariesInLocaleFirstOrder() {
        val image = manager.getImageFsRoot()
        val native = temp.newFolder("native")
        assertEquals(null, LaunchEnvironmentBuilder.preloads(native.path, image))
        val shm = File(image, "usr/lib/libandroid-sysvshm.so").writeFixture()
        assertEquals(shm.absolutePath, LaunchEnvironmentBuilder.preloads(null, image))
        val locale = File(native, "libvnlocale.so").writeFixture()
        assertEquals("${locale.absolutePath}:${shm.absolutePath}", LaunchEnvironmentBuilder.preloads(native.path, image))
    }

    @Test
    fun turnipTarAndZipUseMetadataAndFailClosedWhenUnsupportedOrIncomplete() {
        val entries = mapOf(
            "meta.json" to """{"schemaVersion":1,"libraryName":"vulkan.ad07xx.so","minApi":27}""",
            "vulkan.ad07xx.so" to "fixture",
        )
        val archive = temp.newFile("adrenotools-turnip.tzst").writeTar(entries)
        manager.importLocalPackageFileBlocking(archive, archive.name)
        assertTrue(manager.getStatus().turnipInstalled)
        assertEquals("vulkan.ad07xx.so", manager.getStatus().turnipLibraryName)
        val env = mutableMapOf("ADRENOTOOLS_DRIVER_NAME" to "stale")
        fun route(mode: VulkanDriverMode, gpu: AdrenoGeneration, api: Int = 35) =
            RendererDeployment.routeVulkan(env, mode, gpu, files, api)
        val gpu = AdrenoGeneration.ADRENO_7XX_TURNIP
        val turnip = VulkanDriverMode.TURNIP
        val system = VulkanDriverMode.SYSTEM
        assertEquals(system, route(turnip, gpu))
        val lib = File(manager.getImageFsRoot(), "usr/lib")
        for (so in listOf("vulkan_wrapper", "adrenotools", "main_hook", "hook_impl", "file_redirect_hook", "gsl_alloc_hook")) {
            File(lib, "lib$so.so").writeFixture()
        }
        for (generation in listOf(gpu, AdrenoGeneration.ADRENO_6XX)) {
            for (mode in listOf(VulkanDriverMode.AUTO, turnip)) {
                assertEquals(turnip, route(mode, generation))
                assertEquals("vulkan.ad07xx.so", env["ADRENOTOOLS_DRIVER_NAME"])
                assertEquals(files.turnip, File(env.getValue("ADRENOTOOLS_DRIVER_PATH")))
                assertEquals(lib, File(env.getValue("ADRENOTOOLS_HOOKS_PATH")))
                assertTrue(File(env.getValue("ADRENOTOOLS_REDIRECT_DIR")).isDirectory)
            }
        }
        assertEquals(system, route(system, gpu))
        assertEquals(system, route(turnip, gpu, 26))
        assertEquals(system, route(turnip, AdrenoGeneration.OTHER_GPU))
        assertEquals(system, route(VulkanDriverMode.AUTO, AdrenoGeneration.ADRENO_710_720_732))
        assertTrue(env.keys.none { it.startsWith("ADRENOTOOLS_") })
        val zip = temp.newFile("turnip.zip").writeZip(entries)
        manager.importLocalPackageFileBlocking(zip, zip.name)
        assertEquals(turnip, route(turnip, gpu))
        zip.writeZip(entries + ("meta.json" to """{"libraryName":"../other.so","minApi":27}"""))
        assertTrue(runCatching { manager.importLocalPackageFileBlocking(zip, zip.name) }.isFailure)
        assertEquals(turnip, route(turnip, gpu))
        File(files.turnip, "vulkan.ad07xx.so").delete()
        assertFalse(manager.getStatus().turnipInstalled)
        assertEquals(system, route(turnip, gpu))
    }

    @Test
    fun diagnosticsAndDesktopInvariantsSurviveHotfixAndInheritedProcessVariables() {
        val env = linkedMapOf(
            "WRAPPER_LOG_LEVEL" to "info,error",
            "WRAPPER_LOG_FILE" to "/tmp/wrapper.log",
            "DXVK_CONFIG" to "dxgi.maxDeviceMemory = 1024; dxvk.numCompilerThreads = 1",
            "WRAPPER_EXTENSION_BLACKLIST" to "VK_EXT_swapchain_maintenance1;VK_KHR_present_id",
        )
        val removed = mutableSetOf<String>()
        val policy = HotfixLaunchEnvPolicy(
            "target",
            peArchitectures = listOf(PeArchitecture.X86_32),
            minAppVersionCode = 25,
            maxAppVersionCode = 26,
            unsetEnv = listOf("ZINK_DEBUG", "WRAPPER_LOG_LEVEL", "WRAPPER_LOG_FILE", "WRAPPER_EXTENSION_BLACKLIST"),
            setEnv = mapOf("DXVK_CONFIG" to "dxvk.numCompilerThreads = 2; d3d9.maxFrameRate = 60"),
        )
        fun apply(arch: PeArchitecture, version: Int?) = LaunchEnvironmentBuilder.applyHotfixLaunchEnvPolicies(
            env, RendererBackend.DXVK_SAREK, true, "", AdrenoGeneration.ADRENO_6XX,
            listOf(policy, HotfixLaunchEnvPolicy("blocked", setEnv = mapOf(
                "WRAPPER_LOG_LEVEL" to "debug", "WRAPPER_LOG_FILE" to "custom",
                "WRAPPER_EXTENSION_BLACKLIST" to "VK_EXT_swapchain_maintenance1,VK_KHR_present_id",
                "DXVK_ASYNC" to "1", "DXVK_GPLASYNCCACHE" to "1", "WINE_NO_DUPLICATE_EXPLORER" to "1",
            ))), arch, version, removed,
        )
        assertTrue(apply(PeArchitecture.X86_64, 25).isEmpty())
        for (version in listOf(null, 24, 27)) assertTrue(apply(PeArchitecture.X86_32, version).isEmpty())
        for (version in listOf(25, 26)) assertEquals(listOf("target"), apply(PeArchitecture.X86_32, version))
        assertEquals(setOf("ZINK_DEBUG"), removed)
        assertEquals("dxgi.maxDeviceMemory = 1024; dxvk.numCompilerThreads = 2; d3d9.maxFrameRate = 60", env["DXVK_CONFIG"])
        val inherited = ProcessBuilder("/bin/sh", "-c", "exit 0").environment()
        inherited.putAll(mapOf("ZINK_DEBUG" to "before", "DXVK_ASYNC" to "1", "FEX_SMC_CHECKS" to "legacy",
            "ADRENOTOOLS_DRIVER_NAME" to "stale", "WINE_NO_DUPLICATE_EXPLORER" to "1"))
        LaunchEnvironmentBuilder.applyProcessEnvironment(inherited, env, removed)
        assertEquals("info,error", inherited["WRAPPER_LOG_LEVEL"])
        assertEquals("/tmp/wrapper.log", inherited["WRAPPER_LOG_FILE"])
        assertEquals("VK_EXT_swapchain_maintenance1;VK_KHR_present_id", inherited["WRAPPER_EXTENSION_BLACKLIST"])
        assertTrue(listOf("ZINK_DEBUG", "DXVK_ASYNC", "FEX_SMC_CHECKS", "ADRENOTOOLS_DRIVER_NAME",
            "WINE_NO_DUPLICATE_EXPLORER").none(inherited::containsKey))
    }

    @Test
    fun safeVideoNeverRemovesAudioOrImportedSourceFilters() {
        val game = temp.newFolder("game")
        File(game, "game.exe").writeFixture()
        val root = manager.getPrefixDir("novel", true)
        val container = WineContainer(true, manager.getWineRoot(true), manager.getImageFsRoot(), root)
        fun overrides(safe: Boolean, delayed: List<String>): List<String> {
            val req = testRequest(game).copy(videoSafeMode = safe, delayImportedDlls = delayed)
            return RendererDeployment(manager, req, container, game, null, mutableListOf())
                .rendererOverrides.wineDllOverrides.split(';')
        }
        for (safe in listOf(true, false)) {
            val modes = overrides(safe, listOf("xaudio2_9.dll", "mfplat.dll"))
            assertTrue("winedbg.exe=d" in modes && "winemenubuilder.exe=d" in modes && "tabtip.exe=d" in modes)
            assertEquals(safe, "qasf=" in modes)
            assertTrue(modes.none { it.substringBefore('=') in setOf("mfplat", "mfreadwrite", "winegstreamer", "wmvcore") ||
                it.startsWith("xaudio2") || it.startsWith("xactengine") })
            assertFalse("qasf=" in overrides(safe, listOf("QASF.DLL")))
        }
    }

    @Test
    fun dxvkStatusAndRendererRequireAnActual32BitD3d9() {
        files.seedManagedPins(setOf("dxvk-1.11.1-sarek"))
        val base = File(manager.getComponentsDir(), "dxvk/dxvk-1.11.1-sarek")
        for (arch in listOf("syswow64", "system32")) {
            for (dll in listOf("d3d11.dll", "dxgi.dll")) File(base, "$arch/$dll").writeFixture()
        }
        File(base, "system32/d3d9.dll").writeFixture()
        val game = temp.newFolder("game")
        val request = testRequest(game).copy(renderer = RendererBackend.DXVK_SAREK,
            peArchitecture = PeArchitecture.X86_32, delayImportedDlls = listOf("d3d9.dll"))
        val container = WineContainer(true, manager.getWineRoot(true), manager.getImageFsRoot(), manager.getPrefixDir("game", true))
        fun choose() = RendererDeployment(manager, request, container, game, null, mutableListOf()).effectiveRenderer
        assertFalse(manager.getStatus().dxvkSarekInstalled)
        assertEquals(RendererBackend.WINED3D, choose())
        File(base, "syswow64/d3d9.dll").writeFixture()
        assertTrue(manager.getStatus().dxvkSarekInstalled)
        assertEquals(RendererBackend.DXVK_SAREK, choose())
    }

    @Test
    fun changedPrefixOrMediaAssetsPreventWarmReuse() {
        val request = testRequest(temp.newFolder("novel"))
        val sig = LaunchEnvironmentBuilder.buildWarmServerSignature(
            request, true, request.locale, request.renderer, request.resolution, null,
            emptyList(), emptyList(), "/first", "lav1", "fonts1",
        )
        for ((name, changed) in mapOf(
            "prefixPath" to sig.copy(prefixPath = "/other"),
            "videoSafeMode" to sig.copy(videoSafeMode = true),
            "lavRevision" to sig.copy(lavRevision = "lav2"),
            "fontRevision" to sig.copy(fontRevision = "fonts2"),
        )) {
            assertEquals(listOf(name), changed.changedFields(sig))
            assertFalse(changed.canReuse(sig, true))
        }
    }

    @Test
    fun launcherSuccessDoesNotHideMissingOrCrashedChild() {
        val body = GameBodyObservation(expected = true)
        assertEquals(-1, body.sessionExit(0, false, false, 3_000))
        body.record(WineStopState.RUNNING)
        body.record(WineStopState.STOPPED)
        assertTrue(body.seen && body.disappeared)
        assertEquals(-1, body.sessionExit(0, false, true, 2_000))
        assertEquals(0, body.sessionExit(0, false, true, 120_000))
        body.output("wine: Unhandled page fault")
        assertEquals(-1, body.sessionExit(0, false, true, 120_000))
        assertEquals(21, body.sessionExit(21, false, true, 5_000))
        assertEquals(0, GameBodyObservation(false).sessionExit(0, false, true, 800))
    }

    @Test
    fun onlyProtonSwitchesSupportedByTheInstalledArchitectureArePassedThrough() {
        val keys = listOf("PROTON_VIDEO_CONVERT", "PROTON_AUDIO_CONVERT", "PROTON_DEMUX")
        val root = manager.getWineRoot(true)
        File(root, "lib/wine/aarch64-unix/winegstreamer.so").writeFixture("PROTON_AUDIO_CONVERT_BIN\u0000PROTON_VIDEO_CONVERT\u0000")
        val env = keys.associateWith { "1" }.toMutableMap()
        LaunchEnvironmentBuilder.applyMediaCapabilities(env, root, true)
        assertEquals(mapOf("PROTON_VIDEO_CONVERT" to "1"), env)
        LaunchEnvironmentBuilder.applyMediaCapabilities(env, root, false)
        assertTrue(env.isEmpty())
        LaunchEnvironmentBuilder.applyMediaCapabilities(env, root, true)
        assertTrue(env.isEmpty())
    }

    @Test
    fun serverSafeDynarecWinsEvenIfTheClientPolicyRemovedKeys() {
        val env = mutableMapOf("BOX64_DYNAREC_STRONGMEM" to "0", "BOX64_DYNAREC_BIGBLOCK" to "2")
        val removed = mutableSetOf<String>()
        LaunchEnvironmentBuilder.applyHotfixLaunchEnvPolicies(
            env, RendererBackend.WINED3D, false, "", AdrenoGeneration.OTHER_GPU,
            listOf(HotfixLaunchEnvPolicy("clear-client", unsetEnv = env.keys.toList())), unsetEnv = removed,
        )
        val client = mutableMapOf("BOX64_DYNAREC_STRONGMEM" to "0", "BOX64_DYNAREC_BIGBLOCK" to "2")
        LaunchEnvironmentBuilder.applyProcessEnvironment(client, env, removed)
        assertTrue(removed.none(client::containsKey))
        val prestart = LaunchEnvironmentBuilder.wineServerPrestartEnvironment(env, false)
        val server = mutableMapOf<String, String>()
        LaunchEnvironmentBuilder.applyProcessEnvironment(server, prestart, removed)
        assertEquals("2", server["BOX64_DYNAREC_STRONGMEM"])
        assertEquals("0", server["BOX64_DYNAREC_BIGBLOCK"])
    }

    @Test
    fun coldPlanUsesTheKeyedHomeAndStopsBeforeAnyWriteWhenItsLockIsUnknown() {
        val game = temp.newFolder("novel")
        File(game, "game.exe").writeFixture()
        val request = testRequest(game).copy(workKey = "work", vulkanDriver = VulkanDriverMode.TURNIP)
        files.seedStack(true)
        val root = manager.getPrefixDir("work", true)
        val container = WineContainer(true, manager.getWineRoot(true), manager.getImageFsRoot(), root)
        val proc = temp.newFolder("proc")
        fun buildPlan(): PreparedLaunchPlan {
            val scope = WineProcessScope(container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
            return LaunchEnvironmentBuilder(manager, container, request, "12345678", {}, scope).build().plan
        }
        val socket = File(container.winePrefix, ".wineserver/socket").writeFixture()
        val registry = File(container.winePrefix, "user.reg")
        assertTrue(runCatching { buildPlan() }.exceptionOrNull() is IllegalStateException)
        assertFalse(registry.exists())
        assertTrue(socket.isFile)
        socket.delete()
        val plan = buildPlan()
        assertEquals(root, plan.effectivePrefixDir)
        assertEquals(WineRuntimeMode.ARM64EC_FEX, plan.effectiveWineRuntime)
        assertEquals(VulkanDriverMode.SYSTEM, plan.effectiveVulkanDriver)
        assertEquals(container.winePrefix.absolutePath, plan.environment["WINEPREFIX"])
        assertEquals("mtrack", plan.environment["FEX_SMCCHECKS"])
        assertFalse("WINE_NO_DUPLICATE_EXPLORER" in plan.environment)
        assertTrue("winedbg.exe=d" in plan.wineDllOverrides)
        assertEquals("info,error", plan.environment["WRAPPER_LOG_LEVEL"])
        assertTrue(plan.environment.getValue("WRAPPER_LOG_FILE").endsWith("vulkan_wrapper_12345678.log"))
        assertTrue(plan.fontsConfPath.readText().contains(files.fonts.absolutePath))
        assertTrue(registry.readText().contains("Replacements"))
        assertTrue(File(container.winePrefix, "system.reg").readText().contains("libarm64ecfex.dll"))
        assertFalse(manager.getTemplateDir(false).exists())
    }

    @Test
    fun inheritedDxvkSubkeysSurviveTheProcessEnvironmentMerge() {
        val target = mutableMapOf("DXVK_CONFIG" to "dxgi.maxDeviceMemory = 2048; dxvk.numCompilerThreads = 1")
        LaunchEnvironmentBuilder.applyProcessEnvironment(target, mapOf("DXVK_CONFIG" to "dxvk.numCompilerThreads = 3"))
        assertEquals("dxgi.maxDeviceMemory = 2048; dxvk.numCompilerThreads = 3", target["DXVK_CONFIG"])
    }
}
