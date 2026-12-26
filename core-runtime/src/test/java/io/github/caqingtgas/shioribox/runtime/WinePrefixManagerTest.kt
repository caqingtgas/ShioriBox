package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun RuntimeInstallState.seedManagedPins(ids: Set<String>) {
    for (spec in RuntimeCatalog.effectiveComponents().filter { it.id in ids }) {
        recordInstalled(spec.id, spec.version, verifiedOfficial = true, sha256 = spec.expectedSha256)
    }
}

internal fun RuntimeInstallState.seedBase() {
    for (lib in listOf("libvulkan_wrapper.so", "libGL.so.1.5.0")) File(getImageFsRoot(), "usr/lib/$lib").writeFixture()
    for (name in CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.values) File(fonts, name).writeFixture()
    for (name in RuntimeInstallState.LAV_FILTERS) File(lav, name).writeFixture()
    seedManagedPins(RuntimeCatalog.REQUIRED_BASE_IDS)
}

internal fun RuntimeInstallState.seedStack(arm: Boolean) {
    val wine = getWineRoot(arm)
    val native = if (arm) "aarch64-windows" else "x86_64-windows"
    File(wine, "bin/wine").writeFixture()
    File(wine, "bin/wineserver").writeFixture()
    if (arm) {
        File(runtimes, "fexcore/libarm64ecfex.dll").writeFixture()
        File(runtimes, "fexcore/libwow64fex.dll").writeFixture()
    } else box64.writeFixture()
    File(wine, "lib/wine/$native/kernel32.dll").writeFixture(archName(arm))
    File(wine, "lib/wine/$native/mountmgr.sys").writeFixture(archName(arm))
    File(wine, "lib/wine/i386-windows/kernel32.dll").writeFixture(archName(arm))
    File(wine, "lib/wine/i386-windows/regsvr32.exe").writeFixture()
    val registry = "WINE REGISTRY Version 2\n\n#arch=win64\n"
    File(wine, "prefixPack.txz").writeTar(mapOf(
        ".wine/system.reg" to registry,
        ".wine/user.reg" to registry,
        ".wine/userdef.reg" to registry,
        ".wine/drive_c/windows/system32/locale.nls" to archName(arm),
        ".wine/drive_c/windows/syswow64/locale.nls" to archName(arm),
        ".wine/drive_c/users/xuser/Documents/slot.dat" to "original",
        ".wine/dosdevices/z:" to "invalid upstream link",
    ))
    seedManagedPins(if (arm) RuntimeCatalog.ARM64EC_STACK_IDS else RuntimeCatalog.WOW64_STACK_IDS)
}

class WinePrefixManagerTest {
    @get:Rule val temp = TemporaryFolder()
    private val manager by lazy { ShioriRuntimeManager(temp.newFolder("files"), temp.newFolder("cache")) }
    private val files get() = manager.files

    @Test
    fun baseAndEitherCompleteStackCanLaunchWithoutCreatingOtherStack() {
        files.seedBase()
        assertEquals(RuntimeCatalog.REQUIRED_BASE_IDS, manager.getStatus().installedIds)
        assertFalse(manager.getStatus().isReadyToLaunch)
        files.seedStack(true)
        with(manager.getStatus()) {
            assertTrue(isReadyToLaunch && hasArm64EcStack && !hasWow64Stack)
            assertTrue(missingRequiredIds.isEmpty())
            assertFalse(prefixInitialized)
            assertEquals(null, box64BinaryPath)
        }
        File(files.runtimes, "fexcore/libwow64fex.dll").delete()
        assertFalse(manager.getStatus().isReadyToLaunch)
        files.seedStack(false)
        with(manager.getStatus()) {
            assertTrue(isReadyToLaunch && hasWow64Stack && !hasArm64EcStack)
            assertTrue(missingRequiredIds.isEmpty())
            assertEquals(File(manager.getWineRoot(false), "bin/wine").absolutePath, wineBinaryPath)
        }
        File(files.fonts, "NotoSerifCJK-Regular.ttc").delete()
        assertEquals(listOf("noto-serif-cjk"), manager.getStatus().missingRequiredIds)
        assertFalse(manager.getStatus().isReadyToLaunch)
    }

    @Test
    fun keyedHomesKeepIndependentHivesUsersAndDrivesWithNoSharedWritableInodes() {
        files.seedStack(true)
        files.seedStack(false)
        for (name in CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.values) File(files.fonts, name).writeFixture()
        manager.ensurePrefixBootstrappedBlocking()
        val first = manager.ensurePrefixBootstrappedBlocking("novel", true)
        val second = manager.ensurePrefixBootstrappedBlocking("other", true)
        val wow = manager.ensurePrefixBootstrappedBlocking("novel", false)
        val template = manager.getTemplateDir(true)
        assertEquals(File(files.filesRootDir, "prefix/games/novel/arm64ec"), first)
        assertEquals(wow, manager.getPrefixDir())
        assertEquals(File(files.filesRootDir, "prefix/templates/arm64ec"), template)
        assertTrue(manager.getStatus().prefixInitialized)
        for ((root, arch) in listOf(first to "arm64ec", second to "arm64ec", wow to "wow64")) {
            val wine = File(root, ".wine")
            val system = File(wine, "drive_c/windows/system32")
            assertEquals(arch, File(system, "locale.nls").readText())
            assertEquals(arch, File(system, "kernel32.dll").readText())
            assertEquals(arch, File(system, "drivers/mountmgr.sys").readText())
            assertTrue(Files.isSymbolicLink(File(system, "locale.nls").toPath()))
            assertFalse(Files.isSymbolicLink(File(wine, "drive_c/users").toPath()))
            assertTrue(File(wine, "dosdevices").isRealDirectory())
            assertTrue(Files.isSymbolicLink(File(wine, "dosdevices/f:").toPath()))
            assertTrue(File(wine, "user.reg").readText().contains("Replacements"))
            val systemReg = File(wine, "system.reg").readText()
            for (key in listOf("FontSubstitutes", "SystemLink", "BIZUDGothic-Regular.ttf", "NotoSerifCJK-Regular.ttc")) {
                assertTrue(key, key in systemReg)
            }
            for (name in CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.values) {
                val link = File(wine, "drive_c/windows/Fonts/$name")
                assertTrue(Files.isSymbolicLink(link.toPath()))
                assertEquals(File(files.fonts, name), link.canonicalFile)
            }
        }
        val config = File(manager.getImageFsRoot(), "usr/etc/fonts/fonts.conf").readText()
        assertTrue(files.fonts.absolutePath in config && "BIZ UDGothic" in config && "/system/fonts" !in config)
        for (name in listOf("user.reg", "system.reg", "userdef.reg", "drive_c/users/xuser/Documents/slot.dat")) {
            val writable = File(first, ".wine/$name")
            for (other in listOf(second, wow, template)) {
                assertFalse(Files.isSameFile(writable.toPath(), File(other, ".wine/$name").toPath()))
            }
        }
        val override = File(first, ".wine/drive_c/windows/system32/kernel32.dll")
        ArchiveExtractor.safeWriteBytesNoFollow(first, override, "local".toByteArray())
        assertEquals("arm64ec", File(second, ".wine/drive_c/windows/system32/kernel32.dll").readText())
        assertTrue(runCatching { manager.getPrefixDir("../escape", false) }.isFailure)
    }

    @Test
    fun missingAssetsAreRepairedInPlaceWithoutReplacingHealthyHivesOrSaves() {
        files.seedStack(true)
        val root = manager.ensurePrefixBootstrappedBlocking("game", true)
        val prefix = File(root, ".wine")
        val save = File(prefix, "drive_c/users/xuser/Documents/slot.dat").writeFixture("chapter 11")
        val hives = listOf("user.reg", "system.reg").associateWith {
            File(prefix, it).apply { appendText("\n[Custom]\n\"slot\"=\"mine\"\n") }.readText()
        }
        val locale = File(prefix, "drive_c/windows/system32/locale.nls")
        assertTrue(locale.delete())
        manager.ensurePrefixBootstrappedBlocking("game", true)
        assertEquals("arm64ec", locale.readText())
        for ((name, text) in hives) assertEquals(text, File(prefix, name).readText())
        File(prefix, "userdef.reg").delete()
        manager.ensurePrefixBootstrappedBlocking("game", true)
        assertTrue(File(prefix, "userdef.reg").isRegular())
        for ((name, text) in hives) assertEquals(text, File(prefix, name).readText())
        assertEquals("chapter 11", save.readText())
        assertTrue(manager.getBackupsDir().walkTopDown().any { it.name == "slot.dat" && it.readText() == "chapter 11" })
        val template = manager.getTemplateDir(true)
        val meta = File(template, ".wine/.shiori_template_meta.json")
        assertTrue(meta.isRegular() && "11.0-7" in meta.readText())
        assertFalse(File(template, ".wine/.update-timestamp").exists())
    }

    @Test
    fun workKeyUsesCanonicalExternalDirectoryAndFastCopyCanReuseIt() {
        val dir = temp.newFolder("novel")
        val key = ShioriRuntimeManager.workKeyForDirectory(dir)
        assertEquals(Sha256Verifier.sha256Hex(dir.canonicalPath.toByteArray()).take(16), key)
        val original = testRequest(dir)
        assertEquals(key, manager.resolveWorkKey(original))
        assertEquals(key, manager.resolveWorkKey(original.copy(executableFile = File(dir, "patch.exe"))))
        val fast = File(manager.getFastGamesDir(), key)
        assertEquals(key, manager.resolveWorkKey(original.copy(gameDir = fast)))
        assertEquals("manual", manager.resolveWorkKey(original.copy(workKey = "manual")))
    }

    @Test
    fun lavRegistrationInvokes32BitRegsvrThenFlushesForBothArchitecturesAndStampsSuccess() {
        val invocations = temp.newFile("calls")
        val proc = temp.newFolder("proc")
        val registration = LavFilterRegistration(files, 2_000L) {
            WineProcessScope(it, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
        }
        val prefixes = WinePrefixManager(files, registration)
        for (name in RuntimeInstallState.LAV_FILTERS + listOf("avcodec-lav-61.dll", "LAVFilters.Dependencies.manifest")) File(files.lav, name).writeFixture("hello")
        for (arm in listOf(true, false)) {
            files.seedStack(arm)
            if (!arm) assertTrue(files.box64.writeFixture("#!/bin/sh\nexec \"\$@\"\n").setExecutable(true))
            for (bin in listOf("wine", "wineserver")) {
                val script = "#!/bin/sh\nprintf '%s %s\\n' \"\$WINEPREFIX\" \"\$*\" >> '${invocations.path}'\nexit 0\n"
                assertTrue(File(files.getWineRoot(arm), "bin/$bin").writeFixture(script).setExecutable(true))
            }
        }
        prefixes.initializeTemplates({})
        assertEquals(setOf("arm64ec", "wow64"), manager.getStatus().lavRegisteredArchs)
        assertEquals(8, invocations.readLines().size)
        for (group in invocations.readLines().chunked(4)) {
            RuntimeInstallState.LAV_FILTERS.forEachIndexed { index, filter ->
                assertTrue(group[index].contains("syswow64\\regsvr32.exe /s C:\\windows\\syswow64\\LAVFilters\\$filter"))
            }
            assertTrue(group.last().endsWith(" -k15"))
        }
        val root = prefixes.prepareGame("novel", true, true) {}
        assertTrue(File(root, ".wine/drive_c/windows/syswow64/LAVFilters/LAVFilters.Dependencies.manifest").isFile)
        val reg = File(root, ".wine/user.reg").readText()
        for (key in listOf("wma", "wmapro", "wmalossless")) assertTrue("\"$key\"=dword:00000001" in reg)
        for (key in listOf("UseWMV9", "MSWMV9DMO", "HWAccel")) assertTrue("\"$key\"=dword:00000000" in reg)
        val dest = File(files.template(true), ".wine/drive_c/windows/syswow64/LAVFilters/LAVVideo.ax")
        dest.setWritable(true)
        dest.writeText("other")
        prefixes.initializeTemplates({})
        assertEquals("hello", dest.readText())
        assertEquals(8, invocations.readLines().size)
        File(files.lav, "LAVVideo.ax").writeText("fixed")
        prefixes.initializeTemplates({})
        assertEquals(16, invocations.readLines().size)
        assertEquals("fixed", dest.readText())
    }

    @Test
    fun failedRegistrationDoesNotStampAndRetriesAfterConfirmedFlush() {
        files.seedStack(true)
        for (name in RuntimeInstallState.LAV_FILTERS) File(files.lav, name).writeFixture("codec")
        val wine = File(files.getWineRoot(true), "bin/wine")
        val server = File(files.getWineRoot(true), "bin/wineserver")
        val log = temp.newFile("commands")
        wine.writeFixture("#!/bin/sh\nexit 4\n").setExecutable(true)
        server.writeFixture("#!/bin/sh\nprintf '%s\\n' \"\$*\" >> '${log.path}'\nexit 0\n").setExecutable(true)
        val proc = temp.newFolder("proc")
        val loader = LavFilterRegistration(files, 2000) {
            WineProcessScope(it, proc = proc, myPid = 10, myUid = 100, uidOf = { 100 })
        }
        val prefixes = WinePrefixManager(files, loader)
        prefixes.initializeTemplates({})
        assertEquals(listOf("-k15"), log.readLines())
        assertTrue(manager.getStatus().lavRegisteredArchs.isEmpty())
        assertEquals(null, files.pendingContainer())
        wine.writeFixture("#!/bin/sh\nexit 0\n")
        prefixes.initializeTemplates({})
        assertEquals(setOf("arm64ec"), manager.getStatus().lavRegisteredArchs)
        assertEquals(listOf("-k15", "-k15"), log.readLines())
    }

    @Test
    fun restartedManagerResolvesActiveGameAndPendingServerByArchitecture() {
        files.seedStack(false)
        val home = manager.ensurePrefixBootstrappedBlocking("novel", false)
        val container = WineContainer(false, files.getWineRoot(false), manager.getImageFsRoot(), home)
        files.noteWineStarted(container)
        val restored = ShioriRuntimeManager(files.filesRootDir, files.cacheRootDir)
        assertEquals(home, restored.getPrefixDir())
        assertEquals(container, restored.files.pendingContainer())
        files.noteWineStopped()
        assertEquals(null, restored.files.pendingContainer())
        File(files.filesRootDir, "prefix/.shiori_running").writeFixture("games/../arm64ec")
        assertTrue(runCatching { restored.files.pendingContainer() }.isFailure)
    }

    @Test
    fun missingStackPlanOffersOnlyChosenComponentsAndUninstalledBase() {
        files.seedStack(true)
        val primary = manager.missingComponentsFor(io.github.caqingtgas.shioribox.core.model.WineRuntimeMode.ARM64EC_FEX)
        assertEquals(RuntimeCatalog.REQUIRED_BASE_IDS, primary.map { it.id }.toSet())
        val secondary = manager.missingComponentsFor(io.github.caqingtgas.shioribox.core.model.WineRuntimeMode.WOW64_BOX64)
        assertEquals(RuntimeCatalog.REQUIRED_BASE_IDS + RuntimeCatalog.WOW64_STACK_IDS, secondary.map { it.id }.toSet())
    }
}
