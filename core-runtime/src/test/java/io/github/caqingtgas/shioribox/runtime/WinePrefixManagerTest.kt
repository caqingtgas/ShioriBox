package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
    fun existingPrefixRecognizesEachHiveMetadataOrUsersWithoutFollowingLinks() {
        val root = files.filesRootDir
        val wow = manager.getPrefixDir("work", false)
        val wine = File(wow, ".wine").apply { mkdirs() }
        fun exists() = hasExistingIsolatedPrefix(root, "work")
        assertFalse(exists())
        for (name in listOf("user.reg", "system.reg", "userdef.reg", ".shiori_game_meta.json", ".shiori_prefix_meta.json")) {
            val marker = File(wine, name).apply { writeText("fixture") }
            assertTrue(name, exists())
            assertFalse(hasExistingIsolatedPrefix(root, "work", useArm64Ec = true))
            assertTrue(marker.delete())
        }
        val other = manager.getPrefixDir("other", true)
        File(other, ".wine/user.reg").writeFixture()
        File(other, ".wine/drive_c/users").mkdirs()
        assertTrue(hasExistingIsolatedPrefix(root, "other", useArm64Ec = true))
        Files.createSymbolicLink(File(wine, "user.reg").toPath(), File(other, ".wine/user.reg").toPath())
        val drive = File(wine, "drive_c")
        Files.createSymbolicLink(drive.toPath(), File(other, ".wine/drive_c").toPath())
        assertFalse(exists())
        Files.delete(drive.toPath())
        val users = File(drive, "users").apply { mkdirs() }
        assertTrue(exists())
        assertTrue(users.delete())
        Files.createSymbolicLink(users.toPath(), File(other, ".wine/drive_c/users").toPath())
        assertFalse(exists())
        val linked = manager.getPrefixDir("linked", false).apply { parentFile!!.mkdirs() }
        Files.createSymbolicLink(linked.toPath(), other.toPath())
        assertFalse(hasExistingIsolatedPrefix(root, "linked"))
    }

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
        assertEquals("disable\n", File(template, ".wine/.update-timestamp").readText())
    }

    @Test
    fun bothTemplatesAndExistingGameHomesDisableWinebootUpdatesWithoutRewritingSavesOrHives() {
        for (arm in listOf(true, false)) files.seedStack(arm)
        manager.ensurePrefixBootstrappedBlocking()
        for (arm in listOf(true, false)) {
            val templateMarker = File(files.template(arm), ".wine/.update-timestamp")
            assertEquals("disable\n", templateMarker.readText())
            val home = manager.ensurePrefixBootstrappedBlocking("sample", arm)
            val marker = File(home, ".wine/.update-timestamp")
            assertEquals("disable\n", marker.readText())
            assertFalse(Files.isSameFile(marker.toPath(), templateMarker.toPath()))
            val hive = File(home, ".wine/user.reg").apply { appendText("\n[Custom]\n\"slot\"=\"kept\"\n") }
            val before = hive.readText()
            val save = File(home, ".wine/drive_c/users/xuser/Documents/slot.dat").writeFixture("saved")
            assertTrue(marker.delete())
            templateMarker.writeText("123456")
            manager.ensurePrefixBootstrappedBlocking("sample", arm, false)
            for (file in listOf(templateMarker, marker)) {
                assertEquals("disable\n", file.readText())
                assertTrue(file.setLastModified(1_600_000_000_000L))
            }
            manager.ensurePrefixBootstrappedBlocking("sample", arm, false)
            assertEquals(1_600_000_000_000L, marker.lastModified())
            assertEquals(1_600_000_000_000L, templateMarker.lastModified())
            assertEquals(before, hive.readText())
            assertEquals("saved", save.readText())
        }
    }

    @Test
    fun existingTemplatesAndGamesHealFontSettingsWithoutReplacingPrivateData() {
        files.seedStack(false)
        val home = manager.ensurePrefixBootstrappedBlocking("sample", false)
        val template = files.template(false)
        val meta = File(template, ".wine/.shiori_template_meta.json")
        val old = files.json.decodeFromString<TemplateMeta>(meta.readText()).copy(fontConfigVersion = 0)
        meta.writeText(Json.encodeToString(old))
        assertFalse("fontConfigVersion" in meta.readText())
        val user = File(template, ".wine/user.reg")
        val system = File(template, ".wine/system.reg")
        val config = File(manager.getImageFsRoot(), "usr/etc/fonts/fonts.conf")
        val custom = "\n[Custom]\n\"slot\"=\"kept\"\n"
        val legacy = "WINE REGISTRY Version 2\n$custom"
        val stale = "\n[Software\\\\Wine\\\\Fonts\\\\External Fonts]\n\"Old\"=\"Z:\\\\system\\\\fonts\\\\old.ttf\"\n"
        val gameUser = File(home, ".wine/user.reg")
        gameUser.appendText(custom)
        val save = File(home, ".wine/drive_c/users/xuser/Documents/slot.dat").writeFixture("chapter 3")
        // First upgrade without stale template paths, then a reintroduced path with current metadata.
        for (extra in listOf("", stale)) {
            gameUser.appendText(stale)
            user.writeText(legacy + extra)
            system.writeText(legacy)
            config.writeText("old config")
            manager.ensurePrefixBootstrappedBlocking("sample", false, false)
            assertTrue("\"MenuFont\"=hex:" in user.readText())
            assertTrue("\"Segoe UI,134\"=\"Noto Sans CJK SC,134\"" in system.readText())
            assertTrue("<family>Tahoma</family>" in config.readText())
            for (hive in listOf(user, system, gameUser)) {
                assertTrue(custom in hive.readText())
                assertFalse("old.ttf" in hive.readText())
            }
            assertEquals("chapter 3", save.readText())
        }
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

    // The test server publishes the COM keys only on -k15, never on prestart or regsvr32 exit.
    private fun flushLavKeys(count: Int = 3): String {
        val ids = listOf(
            "{171252a0-8820-4afe-9df8-5c92b2d66b04}",
            "{ee30215d-164f-4a92-a4eb-9d4c13390f9f}",
            "{e8e73b6b-4cb3-44a4-be99-4f7bcb96e491}",
        )
        val keys = ids.take(count).joinToString(" ") { "'[Software\\\\Classes\\\\Wow6432Node\\\\CLSID\\\\$it]'" }
        return "if [ \"\$1\" = -k15 ]; then printf '%s\\n' $keys >> \"\$WINEPREFIX/system.reg\"; fi\n"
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
                val script = "#!/bin/sh\nread marker < \"\$WINEPREFIX/.update-timestamp\"\n" +
                    "[ \"\$marker\" = disable ] || exit 1\n" +
                    "printf '%s %s\\n' \"\$WINEPREFIX\" \"\$*\" >> '${invocations.path}'\n" + flushLavKeys()
                assertTrue(File(files.getWineRoot(arm), "bin/$bin").writeFixture(script).setExecutable(true))
            }
        }
        prefixes.initializeTemplates({})
        assertEquals(setOf("arm64ec", "wow64"), manager.getStatus().lavRegisteredArchs)
        val calls = invocations.readLines()
        assertEquals(9, calls.size)
        assertEquals("${files.template(false)}/.wine -p", calls[4])
        for (group in listOf(calls.take(4), calls.takeLast(4))) {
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
        assertEquals(9, invocations.readLines().size)
        File(files.lav, "LAVVideo.ax").writeText("fixed")
        prefixes.initializeTemplates({})
        assertEquals(18, invocations.readLines().size)
        assertEquals("fixed", dest.readText())
    }

    @Test
    fun wow64HeadlessRegistrationUsesDistinctServerAndClientProfilesEvenWhenPrestartFails() {
        files.seedBase()
        files.seedStack(false)
        val proc = temp.newFolder("proc")
        val invocations = temp.newFile("env")
        val registration = LavFilterRegistration(files, 2000L) {
            WineProcessScope(it, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
        }
        val shm = File(files.getImageFsRoot(), "usr/lib/libandroid-sysvshm.so").writeFixture()
        val trace = "printf '%s\\n' \"\$1|\$DISPLAY|\$BOX64_MMAP32|\$BOX64_AVX|\$BOX64_DYNAREC|" +
            "\$BOX64_DYNAREC_STRONGMEM|\$BOX64_DYNAREC_BIGBLOCK|\$BOX64_DYNAREC_CALLRET|" +
            "\$BOX64_DYNAREC_FASTNAN|\$LD_PRELOAD|\$WINEDLLOVERRIDES\" >> '${invocations.path}'\n"
        assertTrue(files.box64.writeFixture("#!/bin/sh\nexec \"\$@\"\n").setExecutable(true))
        val wineRoot = files.getWineRoot(false)
        assertTrue(File(wineRoot, "bin/wineserver")
            .writeFixture("#!/bin/sh\n$trace\nif [ \"\$1\" = -p ]; then exit 2; fi\n" + flushLavKeys()).setExecutable(true))
        assertTrue(File(wineRoot, "bin/wine").writeFixture("#!/bin/sh\n$trace\nexit 0\n").setExecutable(true))

        WinePrefixManager(files, registration).initializeTemplates({})
        val calls = invocations.readLines()
        val suffix = "|${shm.absolutePath}|winemenubuilder.exe=d;winedbg.exe=d;mscoree=d;mshtml=d;tabtip.exe=d"
        assertEquals("-p||0|0|1|2|0|0|0$suffix", calls.first())
        assertEquals(List(3) { "C:\\windows\\syswow64\\regsvr32.exe||0|0|1|1|1|1|1$suffix" }, calls.subList(1, 4))
        assertTrue(calls.last().startsWith("-k15|"))
        assertTrue(File(files.getLogsDir(), LauncherLogger.LOG_FILENAME).readText().contains("wineserver -p exit=2"))
        assertEquals(setOf("wow64"), manager.getStatus().lavRegisteredArchs)
    }

    private fun registerWow64WithSignalExits(keyCount: Int): String {
        files.seedBase()
        files.seedStack(false)
        val proc = temp.newFolder("proc")
        val registration = LavFilterRegistration(files, 2000) {
            WineProcessScope(it, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
        }
        val log = File(files.getLogsDir(), "lav-register-wow64.log")
        log.writeText("previous attempt\n")
        val root = files.getWineRoot(false)
        files.box64.writeFixture("#!/bin/sh\nexec \"\$@\"\n").setExecutable(true)
        File(root, "bin/wineserver").writeFixture("#!/bin/sh\n" + flushLavKeys(keyCount)).setExecutable(true)
        File(root, "bin/wine").writeFixture(
            "#!/bin/sh\nprintf 'regsvr32: Successfully REGISTERED DLL %s\\n' \"\$3\"\nexit 137\n",
        ).setExecutable(true)
        WinePrefixManager(files, registration).initializeTemplates({})
        assertEquals(RuntimeInstallState.LAV_FILTERS, log.readLines().map { it.substringAfterLast('\\') })
        assertEquals(null, files.pendingContainer())
        val report = File(files.getLogsDir(), LauncherLogger.LOG_FILENAME).readText()
        assertEquals(3, report.lineSequence().count { "exit=137 confirmed" in it })
        return report
    }

    @Test
    fun wow64AcceptsThreeSignalExitsOnlyAfterAllClsidsAreFlushed() {
        val report = registerWow64WithSignalExits(3)
        assertEquals(setOf("wow64"), manager.getStatus().lavRegisteredArchs)
        assertTrue("system.reg CLSIDs found=[LAVSplitter=" in report && "missing=[]" in report)
    }

    @Test
    fun wow64RejectsSuccessMessagesWhenAudioClsidWasNotPersisted() {
        val report = registerWow64WithSignalExits(2)
        assertTrue(manager.getStatus().lavRegisteredArchs.isEmpty())
        assertTrue("missing=[LAVAudio={E8E73B6B-4CB3-44A4-BE99-4F7BCB96E491}]" in report)
    }

    @Test
    fun failedRegistrationBacksOffUntilTheAppOrRuntimeChangesOrTheUserRetries() {
        files.seedStack(true)
        for (name in RuntimeInstallState.LAV_FILTERS) File(files.lav, name).writeFixture("codec")
        val wine = File(files.getWineRoot(true), "bin/wine")
        val server = File(files.getWineRoot(true), "bin/wineserver")
        val log = temp.newFile("commands")
        val allow = File(temp.root, "retry")
        val lavLog = File(files.getLogsDir(), "lav-register-arm64ec.log")
        lavLog.writeText("outside-tail\n" + " ".repeat(5000))
        wine.writeFixture("#!/bin/sh\n[ -f '${allow.path}' ] && exit 0\n" +
            "case \"\$3\" in *LAVSplitter.ax) echo 'Successfully registered DLL LAVSplitter.ax; next LAVVideo.ax'; exit 137;; esac\n" +
            "printf 'failed to register\\n\\nBearer hiddenValue\\n/storage/example/private.sav\\n'\nexit 137\n").setExecutable(true)
        server.writeFixture("#!/bin/sh\nprintf '%s\\n' \"\$*\" >> '${log.path}'\n" +
            "[ -f '${allow.path}' ] || exit 0\n" + flushLavKeys()).setExecutable(true)
        val proc = temp.newFolder("proc")
        val loader = LavFilterRegistration(files, 2000) {
            WineProcessScope(it, proc = proc, myPid = 10, myUid = 100, uidOf = { 100 })
        }
        val prefixes = WinePrefixManager(files, loader)
        prefixes.initializeTemplates({})
        assertEquals(listOf("-k15"), log.readLines())
        assertTrue(manager.getStatus().lavRegisteredArchs.isEmpty())
        assertEquals(null, files.pendingContainer())
        val launcher = File(files.getLogsDir(), LauncherLogger.LOG_FILENAME)
        val report = launcher.readLines().single { "[E/LAV]" in it && "exit=137" in it }
        assertTrue("LAVVideo.ax" in report && "failed to register" in report)
        assertFalse("Successfully registered DLL" in report || "outside-tail" in lavLog.readText())
        assertFalse("outside-tail" in report || "hiddenValue" in report || "private.sav" in report || "|  |" in report)
        val meta = File(files.template(true), ".wine/.shiori_template_meta.json")
        fun saved() = files.json.decodeFromString<TemplateMeta>(meta.readText())
        assertEquals(0, files.appVersionCode())
        val failed = saved()
        assertEquals("${failed.protonVersion}|${failed.protonRevision}|${failed.lavDigest}|app0", failed.lavFailedAttemptKey)
        prefixes.prepareGame("a", true, false) {}
        prefixes.prepareGame("b", true, false) {}
        assertEquals(1, log.readLines().size)
        assertEquals(2, launcher.readLines().count { "Skipping failed arm64ec registration" in it })
        meta.writeText(Json.encodeToString(failed.copy(lavFailedAttemptKey = "")))
        assertFalse("lavFailedAttemptKey" in meta.readText())
        prefixes.initializeTemplates({})
        assertEquals(2, log.readLines().size)
        meta.writeText(meta.readText().replace("|app0", "|app26"))
        prefixes.initializeTemplates({})
        assertEquals(3, log.readLines().size)
        File(files.lav, "LAVVideo.ax").writeText("new codec")
        prefixes.initializeTemplates({})
        assertEquals(4, log.readLines().size)
        wine.appendText("\n# new runtime\n")
        prefixes.initializeTemplates({})
        assertEquals(5, log.readLines().size)
        File(files.template(true), ".wine/userdef.reg").delete()
        prefixes.initializeTemplates({})
        assertEquals(6, log.readLines().size)
        allow.writeText("ok")
        prefixes.initializeTemplates({}, forceRetryLav = true)
        assertEquals(setOf("arm64ec"), manager.getStatus().lavRegisteredArchs)
        assertEquals("", saved().lavFailedAttemptKey)
        assertEquals(List(7) { "-k15" }, log.readLines())
    }

    @Test
    fun timeoutAlsoReportsTheFilterLogBeforeFlushing() {
        files.seedBase()
        files.seedStack(true)
        val proc = temp.newFolder("proc")
        val wine = File(files.getWineRoot(true), "bin/wine")
        val server = File(files.getWineRoot(true), "bin/wineserver")
        val calls = temp.newFile("calls")
        wine.writeFixture("#!/bin/sh\necho pending-filter\necho 'Successfully registered DLL LAVSplitter.ax'\n/bin/sleep 0.4\n").setExecutable(true)
        server.writeFixture("#!/bin/sh\necho \"\$1\" >> '${calls.path}'\n" + flushLavKeys()).setExecutable(true)
        val registration = LavFilterRegistration(files, 100) {
            WineProcessScope(it, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
        }
        WinePrefixManager(files, registration).initializeTemplates({})
        assertTrue(File(files.getLogsDir(), LauncherLogger.LOG_FILENAME).readLines().any {
            "[E/LAV]" in it && "exit=timeout" in it && "pending-filter" in it
        })
        assertEquals(listOf("-k15"), calls.readLines())
        assertTrue(manager.getStatus().lavRegisteredArchs.isEmpty())
        assertEquals(null, files.pendingContainer())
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
