package io.github.caqingtgas.shioribox.data

import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.saves.SaveRootType
import io.github.caqingtgas.shioribox.diag.SessionTelemetryAnchor
import io.github.caqingtgas.shioribox.diag.TelemetryCollector
import io.github.caqingtgas.shioribox.diag.TelemetryQueueStore
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.runtime.FastSessionPhase
import io.github.caqingtgas.shioribox.runtime.LauncherLogger
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import io.github.caqingtgas.shioribox.runtime.web.WebVnAssetServer
import io.github.caqingtgas.shioribox.runtime.web.WebVnSaveBridge
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GameLibraryV4Test {
    @get:Rule val temp = TemporaryFolder()
    private val files by lazy { temp.newFolder("files") }
    private val dir by lazy { temp.newFolder("work") }

    // Use core-runtime's file-backed JVM constructors without Android Context or an emulator.
    private val runtime by lazy {
        ShioriRuntimeManager::class.java.getConstructor(File::class.java, File::class.java)
            .newInstance(files, temp.newFolder("cache"))
    }
    private val storage by lazy {
        FastGameStorageManager::class.java.getConstructor(File::class.java, Function0::class.java)
            .newInstance(runtime.getFastGamesDir(), { Long.MAX_VALUE })
    }

    private var rows = emptyList<GameEntryEntity>()
    private val writes = mutableListOf<Pair<String, Any?>>()
    // Capture the boundary between disk inspection and Room. No fake SQL engine.
    private val dao = Proxy.newProxyInstance(
        GameEntryDao::class.java.classLoader, arrayOf(GameEntryDao::class.java),
    ) { _, method, args ->
        when (method.name) {
            "listAll" -> rows
            "findByDirPath" -> rows.filter { it.gameDirPath == args[0] }
            "getById" -> rows.find { it.id == args[0] }
            "importScans" -> (args[0] as List<*>).filterIsInstance<GameEntryEntity>().also { rows = it }
            "refreshScan" -> args[0]
            "updateCustomCoverPathByDir" -> {
                rows = rows.map { if (it.gameDirPath == args[0]) it.copy(customCoverPath = args[1] as String?) else it }
                Unit
            }
            else -> {
                check(method.name.startsWith("update")) { method.name }
                writes += method.name to args[1]
                Unit
            }
        }
    } as GameEntryDao
    private val repo by lazy {
        GameLibraryRepository(files, "lib", dao, runtime, fastGameStorageManager = storage)
    }

    @Test
    fun migrationAddsOnlyTheSixColumnsAndPreservesNullProvenance() {
        val sql = mutableListOf<String>()
        val db = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader, arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            assertEquals("execSQL", method.name)
            sql += args.single() as String
        } as SupportSQLiteDatabase
        ShioriDatabase.MIGRATION_3_4.migrate(db)
        val prefix = "ALTER TABLE games ADD COLUMN "
        assertEquals(
            listOf(
                "rendererSource TEXT", "wineRuntimeSource TEXT", "virtualDesktopSource TEXT",
                "launchTrack TEXT NOT NULL DEFAULT 'AUTO'", "launchTrackSource TEXT NOT NULL DEFAULT 'AUTO'",
                "customCoverPath TEXT",
            ).map { prefix + it }, sql,
        )
    }

    @Test
    fun referenceProgramPrefersPrimaryThenPlayTimeAndNameSkippingToolsAndWebEntries() {
        fun entry(name: String) = GameEntryEntity(name, "work", "work", name, "generic-win32", "Windows")
        val tool = entry("regfix.exe").copy(isPrimaryLaunch = true)
        val web = entry("www/index.html").copy(lastPlayedEpochMs = 200)
        val webExe = entry("browser.exe").copy(launchTrack = LaunchTrack.NATIVE_WEBVIEW.name, lastPlayedEpochMs = 150)
        val others = listOf(tool, entry("config.exe"), web, webExe)
        assertNull(findReferencePrimaryWindowsEntry(others))
        assertEquals(tool, resolveEffectiveLaunchEntry(tool, others))
        val primary = entry("bin/game.EXE").copy(isPrimaryLaunch = true, wineRuntimeMode = "ARM64EC_FEX")
        val a = entry("A.exe").copy(lastPlayedEpochMs = 100)
        val b = entry("B.exe").copy(lastPlayedEpochMs = 100)
        val recent = entry("other.exe").copy(lastPlayedEpochMs = 101)
        assertEquals(a, findReferencePrimaryWindowsEntry(others + b + a))
        assertEquals(recent, findReferencePrimaryWindowsEntry(others + recent + a))
        assertEquals(primary, findReferencePrimaryWindowsEntry(others + recent + primary))
        assertEquals(tool, resolveEffectiveLaunchEntry(tool, listOf(primary.copy(gameDirPath = "other"))))
        assertEquals(tool.copy(wineRuntimeMode = "ARM64EC_FEX"), resolveEffectiveLaunchEntry(tool, listOf(primary)))
        for (entry in listOf(a, web, tool.copy(wineRuntimeSource = null), tool.copy(wineRuntimeSource = "MANUAL"))) {
            assertEquals(entry, resolveEffectiveLaunchEntry(entry, listOf(primary)))
        }
    }

    @Test
    fun resolvingAnAutomaticToolKeepsDaoReadsAndWritesOffTheCallerThread() = runBlocking {
        val caller = Thread.currentThread()
        val tool = GameEntryEntity("tool", "work", dir.path, "config.exe", "generic-win32", "Windows")
        val primary = tool.copy(id = "game", executableName = "game.exe", wineRuntimeMode = "ARM64EC_FEX")
        rows = listOf(primary, tool)
        val checkedDao = Proxy.newProxyInstance(
            GameEntryDao::class.java.classLoader, arrayOf(GameEntryDao::class.java),
        ) { _, method, args ->
            assertFalse(method.name, Thread.currentThread() === caller)
            if (method.name == "updateWineRuntimeIfAuto") {
                rows = rows.map { if (it.id == args[0]) it.copy(wineRuntimeMode = args[1] as String) else it }
            }
            method.invoke(dao, *args)
        } as GameEntryDao
        val library = GameLibraryRepository(files, "lib", checkedDao, runtime)
        assertEquals(tool.copy(wineRuntimeMode = primary.wineRuntimeMode), library.resolveLaunchEntry(tool))
        assertEquals(listOf("updateWineRuntimeIfAuto" to primary.wineRuntimeMode), writes)
    }

    @Test
    fun scanOnlyWritesChangedMetadataAndAutomaticChoices() = runBlocking {
        File(dir, "index.html").writeText("start")
        val old = repo.importGame(dir).copy(
            playTimeSeconds = 15L, lastPlayedEpochMs = 100L, lastExitCode = 90,
            selectedLocale = "JA_JP", customCoverPath = "covers/manual.jpg", isPrimaryLaunch = true,
            rendererBackend = "WINED3D", wineRuntimeMode = "WOW64_BOX64", virtualDesktop = false,
        )
        val scan = old.copy(
            engineId = "changed", rendererBackend = "DXVK_MODERN", wineRuntimeMode = "ARM64EC_FEX",
            virtualDesktop = true, launchTrack = LaunchTrack.WINDOWS_WINE.name,
            selectedLocale = "AUTO", playTimeSeconds = 0L, lastPlayedEpochMs = 0L,
            customCoverPath = null, isPrimaryLaunch = false, lastExitCode = null,
        )
        dao.mergeScan(old, old)
        assertTrue(writes.isEmpty())
        dao.mergeScan(old, scan)
        assertEquals(
            listOf("updateScanMetadata", "updateRendererIfAuto", "updateWineRuntimeIfAuto",
                "updateVirtualDesktopIfAuto", "updateLaunchTrackIfAuto"),
            writes.map { it.first },
        )
        writes.clear()
        val manual = old.copy(
            rendererSource = "MANUAL", wineRuntimeSource = "MANUAL",
            virtualDesktopSource = "MANUAL", launchTrackSource = "MANUAL",
        )
        dao.mergeScan(manual, scan)
        assertEquals(listOf("updateScanMetadata"), writes.map { it.first })
        writes.clear()
        val migrated = old.copy(rendererSource = null, wineRuntimeSource = null, virtualDesktopSource = null)
        dao.mergeScan(migrated, scan)
        assertEquals(listOf("changed", "WINED3D", "WOW64_BOX64", false, "WINDOWS_WINE"), writes.map { it.second })
    }

    @Test
    fun matchingFirstRecommendationNeverOptsLegacyValuesIntoAutomaticUpdates() = runBlocking {
        val game = repo.importGame(dir, File(dir, "Game.exe").apply { writeText("MZ") })
        val first = game.copy(rendererBackend = "WINED3D", wineRuntimeMode = "WOW64_BOX64", virtualDesktop = false)
        val legacy = first.copy(rendererSource = null, wineRuntimeSource = null, virtualDesktopSource = null)
        assertEquals(ConfigValueSource.MANUAL, legacy.parsedRendererSource())
        assertEquals(ConfigValueSource.MANUAL, legacy.parsedWineRuntimeSource())
        assertEquals(ConfigValueSource.MANUAL, legacy.parsedVirtualDesktopSource())
        dao.mergeScan(legacy, first)
        assertTrue(writes.isEmpty())
        val changed = first.copy(rendererBackend = "DXVK_MODERN", wineRuntimeMode = "ARM64EC_FEX", virtualDesktop = true)
        dao.mergeScan(legacy, changed)
        assertEquals(
            listOf("updateRenderer" to "WINED3D", "updateWineRuntime" to "WOW64_BOX64", "updateVirtualDesktop" to false),
            writes,
        )
        writes.clear()
        dao.mergeScan(first, changed)
        assertEquals(listOf("updateRendererIfAuto", "updateWineRuntimeIfAuto", "updateVirtualDesktopIfAuto"),
            writes.map { it.first })
    }

    @Test
    fun webOnlyEntriesImportRescanAndServeWithoutWine() = runBlocking {
        for (entry in listOf("index.html", "www/index.html", "resources/app.asar", "jp/www/index.html")) {
            val root = temp.newFolder()
            val file = File(root, entry).apply { parentFile!!.mkdirs() }
            val html = "<html>test</html>"
            if (file.extension == "asar") {
                val header = """{"files":{"index.html":{"size":${html.length},"offset":"0"}}}""".toByteArray()
                val padded = (header.size + 3) and -4
                val bytes = ByteBuffer.allocate(16 + padded + html.length).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(4).putInt(8 + padded).putInt(4 + padded).putInt(header.size).put(header)
                bytes.position(16 + padded)
                file.writeBytes(bytes.put(html.toByteArray()).array())
            } else file.writeText(html)

            assertEquals(listOf(file), repo.discoverExecutables(root))
            val imported = repo.importAllExecutables(root).single()
            assertEquals(entry, imported.executableName)
            assertTrue(imported.isWebEntry())
            assertEquals(LaunchTrack.NATIVE_WEBVIEW, imported.parsedLaunchTrack())
            assertEquals(ConfigValueSource.AUTO, imported.parsedLaunchTrackSource())
            assertEquals(PeArchitecture.UNKNOWN, imported.parsedArchitecture())
            assertTrue(repo.probeWebGame(imported).canRunInNativeWebView)
            val rescanned = checkNotNull(repo.rescanGame(imported))
            assertEquals(imported.id, rescanned.id)
            assertEquals(imported.launchTrack, rescanned.launchTrack)
            val config = repo.buildWebLaunchConfig(rescanned)
            val server = WebVnAssetServer(config)
            server.resolveRequest(server.entryUrl).use { response ->
                assertEquals(200, response.statusCode)
                assertEquals(html, response.inputStream.reader().readText())
            }
            assertEquals(File(files, "web_saves/${imported.workKey()}"), config.saveDataDir)
            assertFalse(runCatching { repo.buildLaunchRequest(imported) }.isSuccess)
        }
    }

    @Test
    fun nodeDependenciesFallBackAndNewImportsKeepTheRecommendedDriver() = runBlocking {
        File(dir, "index.html").writeText("<html></html>")
        File(dir, "plugin.node").writeText("native")
        val exe = File(dir, "start.exe").apply { writeText("MZ") }
        val inspector = GameInspector(files, dao, { "Adreno 740" }, runtime::getLogsDir)
        val scanned = inspector.importEntries(dir, listOf(exe), true, true).single()
        assertEquals(LaunchTrack.WINDOWS_WINE, scanned.parsedLaunchTrack())
        assertEquals(VulkanDriverMode.TURNIP, scanned.parsedVulkanDriver())
        assertTrue(repo.probeWebGame(scanned).requiresWindowsFallback)
        assertTrue(runCatching { repo.buildWebLaunchConfig(scanned) }.isFailure)
        File(dir, "plugin.node").delete()
        assertTrue(repo.probeWebGame(scanned).canRunInNativeWebView)
        assertTrue(checkNotNull(repo.rescanGame(scanned)).isWebEntry())
    }

    @Test
    fun ownerCanLaunchFromFastStorageAndUsesTheOriginalWorkKey() = runBlocking {
        val exe = File(dir, "start.exe").apply { writeText("MZ") }
        val game = repo.importGame(dir, exe).copy(peArchitecture = PeArchitecture.X86_64.name)
        storage.importToFastStorage(game.gameDirPath, { false }).getOrThrow()
        val owner = "owner"
        assertTrue(repo.acquireSessionOccupancy(dir.path, owner))
        try {
            assertFalse(repo.acquireSessionOccupancy(dir.path, "other"))
            assertTrue(runCatching { repo.buildLaunchRequest(game) }.isFailure)
            assertTrue(runCatching { repo.buildLaunchRequest(game, activeSessionId = "other") }.isFailure)
            val request = repo.buildLaunchRequest(game, verboseDiagnostics = true, activeSessionId = owner)
            assertEquals(PeArchitecture.X86_64, request.peArchitecture)
            assertEquals(ShioriRuntimeManager.workKeyForDirectory(dir), request.workKey)
            assertEquals(File(runtime.getFastGamesDir(), request.workKey), request.gameDir)
            assertTrue(request.executableFile.isFile)
            assertTrue(storage.markSessionPendingSync(dir.path, owner))
            assertTrue(runCatching { repo.buildLaunchRequest(game, activeSessionId = owner) }.isFailure)
            storage.syncModifiedFilesBackToExternal(dir.path, sessionId = owner).getOrThrow()
        } finally {
            assertTrue(repo.releaseSessionOccupancy(dir.path, owner))
        }
        assertFalse(storage.isBusyForDir(dir.path))
    }

    @Test
    fun pendingAndConflictingSavesExportFromFastStorageWhileCorruptionRequiresRescue() = runBlocking {
        val game = repo.importGame(dir, File(dir, "Game.exe").apply { writeText("MZ") })
        val slot = File(dir, "save/slot.sav").apply { parentFile!!.mkdirs(); writeText("old") }
        val copy = storage.importToFastStorage(dir.path, { false }).getOrThrow()
        val newest = File(copy.fastDirPath, "save/slot.sav")
        assertTrue(repo.acquireSessionOccupancy(dir.path, "aborted"))
        assertTrue(repo.abortSessionOccupancy(dir.path, "aborted"))
        assertTrue(repo.acquireSessionOccupancy(dir.path, "interrupted"))
        newest.writeText("new progress")
        assertTrue(repo.releaseSessionOccupancy(dir.path, "interrupted"))
        suspend fun checkArchive() {
            assertEquals(newest.parent, repo.locateSaves(game).single().absolutePath)
            val (zip, manifest) = repo.exportSaves(game).getOrThrow()
            assertTrue(manifest.sourceDevice.contains("高速副本"))
            ZipFile(zip).use { archive ->
                val entry = archive.getEntry("saves/GAME_DIR/save/slot.sav")
                assertEquals("new progress", archive.getInputStream(entry).reader().use { it.readText() })
            }
        }
        checkArchive()
        slot.writeText("other device")
        assertEquals(1, storage.syncModifiedFilesBackToExternal(dir.path).getOrThrow().conflicts.size)
        checkArchive()
        assertEquals("other device", slot.readText())
        File(copy.fastDirPath, "Game.exe").writeText("")
        assertTrue(repo.exportSaves(game).exceptionOrNull()?.message.orEmpty().contains("救援"))
        assertTrue(runCatching { repo.locateSaves(game) }.isFailure)
        assertEquals("new progress", newest.readText())
    }

    @Test
    fun corruptCopyNotifiesTheListOnlyDialogAndStillFailsArchiveExport() = runBlocking {
        val game = repo.importGame(dir, File(dir, "Game.exe").apply { writeText("MZ") })
        File(dir, "slot.sav").writeText("stale")
        val copy = storage.importToFastStorage(dir.path, { false }).getOrThrow()
        File(copy.fastDirPath, "slot.sav").writeText("latest")
        File(copy.fastDirPath, FastGameStorageManager.META_FILENAME).delete()
        val notices = mutableListOf<String>()
        val withNotice = GameLibraryRepository(files, "lib", dao, runtime,
            fastGameStorageManager = storage, onSaveLookupError = { notices.add(it) })
        assertTrue(withNotice.locateSaves(game).isEmpty())
        assertTrue(notices.single().contains("救援导出"))
        assertTrue(withNotice.exportSaves(game).isFailure)
        assertEquals("latest", File(copy.fastDirPath, "slot.sav").readText())
        assertEquals("stale", File(dir, "slot.sav").readText())
    }

    @Test
    fun webAndUnitySaveArchiveRoundTripUsesOnlyTheChosenWork() = runBlocking {
        File(dir, "index.html").writeText("<html></html>")
        val entry = repo.importGame(dir).copy(wineRuntimeMode = "WOW64_BOX64")
        val config = repo.buildWebLaunchConfig(entry)
        WebVnSaveBridge(config).use { assertTrue(it.setItem("slot", "first")) }
        fun profile(key: String) = File(
            runtime.getPrefixDir(key, false), ".wine/drive_c/users/xuser/AppData/LocalLow/vendor/${dir.name}/slot.sav",
        ).apply { parentFile!!.mkdirs() }
        val save = profile(entry.workKey()).apply { writeText("first") }
        val other = profile(ShioriRuntimeManager.workKeyForDirectory(temp.newFolder())).apply { writeText("other") }
        val (zip, manifest) = repo.exportSaves(entry).getOrThrow()
        assertEquals(setOf(SaveRootType.APPDATA_LOCALLOW, SaveRootType.WEBVIEW_DATA), manifest.entries.map { it.rootType }.toSet())
        save.writeText("changed")
        WebVnSaveBridge(config).use { assertTrue(it.setItem("slot", "changed")) }
        repo.importSaves(entry, zip).getOrThrow()
        assertEquals("first", save.readText())
        assertEquals("other", other.readText())
        WebVnSaveBridge(config).use { assertEquals("""{"slot":"first"}""", it.snapshot()) }
    }

    @Test
    fun dualArchitectureArchivesMergeSlotsAndRestoreIntoTheCurrentTarget() = runBlocking {
        val game = repo.importGame(dir, File(dir, "Game.exe").apply { writeText("MZ") })
            .copy(wineRuntimeMode = "ARM64EC_FEX")
        val wow = runtime.getPrefixDir(game.workKey(), false)
        val arm = runtime.getPrefixDir(game.workKey(), true)
        fun slots(prefix: File, user: String = "xuser") =
            File(prefix, ".wine/drive_c/users/$user/AppData/LocalLow/Studio/Novel")
        val old = slots(wow).apply { mkdirs() }
        File(old, "one.sav").writeText("wow")
        File(old, "shared.sav").writeText("last session")
        repo.recordLastWindowsSession(game.id, wow, false)
        assertEquals(old.path, repo.locateSaves(game).single().absolutePath)
        val current = slots(arm).apply { mkdirs() }
        File(current, "two.sav").writeText("arm")
        File(current, "shared.sav").writeText("old arm")
        val extraProfile = slots(arm, "user2").apply { mkdirs() }
        File(extraProfile, "three.sav").writeText("other profile")
        val locations = repo.locateSaves(game)
        assertEquals(3, locations.size)
        assertEquals(old.path, locations.first().absolutePath)
        val (archive, manifest) = repo.exportSaves(game).getOrThrow()
        assertEquals(5, manifest.entries.size)
        assertTrue(manifest.entries.all { it.rootType == SaveRootType.APPDATA_LOCALLOW })
        File(old, "one.sav").writeText("keep wow")
        File(current, "two.sav").delete()
        repo.importSaves(game, archive).getOrThrow()
        assertEquals("wow", File(current, "one.sav").readText())
        assertEquals("arm", File(current, "two.sav").readText())
        assertEquals("other profile", File(current, "three.sav").readText())
        assertEquals("last session", File(current, "shared.sav").readText())
        assertEquals("old arm", File(current, "shared.sav.alt-arch").readText())
        assertEquals("keep wow", File(old, "one.sav").readText())
        val restarted = GameLibraryRepository(files, "lib", dao, runtime)
        assertEquals(current.path, restarted.locateSaves(game).first().absolutePath)
        assertFalse(File(files, "exports").listFiles().orEmpty().any { it.name.startsWith(".profiles-") })
    }

    @Test
    fun diagnosticExportUsesThePickedWorkEvenWhenAnotherPlayerLogIsNewer() = runBlocking {
        val exe = File(dir, "start.exe").apply { writeText("MZ") }
        val entry = repo.importGame(dir, exe)
        fun player(key: String) = File(
            runtime.getPrefixDir(key, false), ".wine/drive_c/users/xuser/AppData/LocalLow/vendor/product/Player.log",
        ).apply { parentFile!!.mkdirs() }
        player(entry.workKey()).apply { writeText("current work"); setLastModified(1000L) }
        player(ShioriRuntimeManager.workKeyForDirectory(temp.newFolder())).writeText("different work")
        File(runtime.getPrefixDir(entry.workKey(), false), ".wine/.update-timestamp").writeText("disable\n")
        for (arch in listOf("wow64", "arm64ec")) {
            File(runtime.getLogsDir(), "lav-register-$arch.log").writeText("$arch registration")
        }
        val zip = repo.exportDiagnosticBundle("selected", entry, rawDebugMode = true).getOrThrow()
        ZipFile(zip).use { archive ->
            fun log(name: String) = archive.getInputStream(archive.getEntry("logs/$name")).reader().use { it.readText() }
            assertTrue(log("unity_player.log").contains("current work"))
            assertFalse(log("unity_player.log").contains("different work"))
            val snapshot = log("env_snapshot.txt")
            assertTrue(".update-timestamp: exists=true len=8 content=disable\n" in snapshot)
            assertTrue("wow64 registration" in log("lav-register-wow64.log"))
            assertTrue("arm64ec registration" in log("lav-register-arm64ec.log"))
            assertTrue(snapshot.contains("isolatedPrefix=${runtime.getPrefixDir(entry.workKey(), false)}"))
            assertTrue(snapshot.contains(runtime.getTemplateDir(true).path))
            assertTrue(snapshot.contains(runtime.getTemplateDir(false).path))
            assertTrue(snapshot.contains(runtime.getRuntimesDir().path))
            assertTrue(snapshot.contains("Turnip HAL"))
        }
    }

    @Test
    fun settingsRawExportAfterRestartUsesTheActualWindowsSessionAndItsArchitecture() = runBlocking {
        val game = repo.importGame(dir, File(dir, "Game.exe").apply { writeText("MZ") })
            .copy(engineId = "unity", wineRuntimeMode = "WOW64_BOX64", lastPlayedEpochMs = 1)
        val later = game.copy(id = "later", gameDirPath = temp.newFolder().path, lastPlayedEpochMs = 5)
        rows = listOf(game, later)
        fun player(home: File, message: String) {
            File(home, ".wine/drive_c/users/xuser/AppData/LocalLow/Studio/Story/Player.log").apply {
                parentFile!!.mkdirs()
                writeText(message)
            }
        }
        val home = runtime.getPrefixDir(game.workKey(), true)
        player(home, "actual game")
        player(runtime.getPrefixDir(game.workKey(), false), "wrong architecture")
        player(runtime.getPrefixDir(later.workKey(), false), "wrong game")
        val wine = File(home, ".wine")
        val drives = File(wine, "dosdevices").apply { mkdirs() }
        Files.createSymbolicLink(File(drives, "d:").toPath(), dir.toPath())
        val fonts = File(wine, "drive_c/windows/Fonts").apply { mkdirs() }
        val face = temp.newFile("open.ttf")
        Files.createSymbolicLink(File(fonts, "open.ttf").toPath(), face.toPath())
        Files.createSymbolicLink(File(fonts, "missing.ttf").toPath(), File("gone.ttf").toPath())
        File(wine, "user.reg").writeText("[Software\\\\Wine\\\\Drivers]\n\"Graphics\"=\"x11\"\n" +
            "[Software\\\\Wine\\\\Fonts\\\\Replacements]\n\"Tahoma\"=\"Noto Sans CJK SC\"\n")
        File(wine, "system.reg").writeText("[Software\\\\Wine\\\\Drives]\n\"d:\"=\"cdrom\"\n")
        val template = runtime.getTemplateDir(true)
        File(template, ".wine/.shiori_template_meta.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        repo.recordLastWindowsSession(game.id, home, useArm64Ec = true)
        repo.buildLaunchRequest(later) // A request alone must not replace a launched session.
        val restarted = GameLibraryRepository(files, "lib", dao, runtime)
        val zip = restarted.exportDiagnosticBundle("settings", game = null, rawDebugMode = true).getOrThrow()
        ZipFile(zip).use { archive ->
            fun read(name: String) = archive.getInputStream(archive.getEntry(name)).reader().use { it.readText() }
            assertTrue(read("metadata.json").contains("unity"))
            assertTrue(read("logs/unity_player.log").contains("actual game"))
            val snapshot = read("logs/env_snapshot.txt")
            for (expected in listOf("isolatedPrefix=$home", "template=$template meta=true", "d: -> $dir",
                "open.ttf -> $face exists=true", "missing.ttf -> gone.ttf exists=false", "\"Tahoma\"=\"Noto Sans CJK SC\"",
                "\"Graphics\"=\"x11\"", "\"d:\"=\"cdrom\"")) {
                assertTrue(expected, snapshot.contains(expected))
            }
        }
        val basic = restarted.exportDiagnosticBundle("basic", null, rawDebugMode = false).getOrThrow()
        ZipFile(basic).use { archive ->
            assertEquals(null, archive.getEntry("logs/env_snapshot.txt"))
            assertEquals(null, archive.getEntry("logs/unity_player.log"))
        }
    }

    @Test
    fun settingsWithoutHistoryFindsLastPlayedWindowsWorkAndOnlyExistingArchitecture() = runBlocking {
        val game = repo.importGame(dir, File(dir, "Game.exe").apply { writeText("MZ") })
            .copy(lastPlayedEpochMs = 10, launchTrack = "WINDOWS_WINE", wineRuntimeMode = "WOW64_BOX64")
        rows = listOf(game.copy(id = "never", lastPlayedEpochMs = 0, gameDirPath = temp.newFolder().path),
            game, game.copy(id = "web", launchTrack = "NATIVE_WEBVIEW", lastPlayedEpochMs = 20,
                gameDirPath = temp.newFolder().path))
        val home = runtime.getPrefixDir(game.workKey(), true)
        File(home, ".wine/drive_c/users/xuser/AppData/LocalLow/A/B/Player.log").apply {
            parentFile!!.mkdirs()
            writeText("Windows fallback")
        }
        val archive = repo.exportDiagnosticBundle("fallback", null, rawDebugMode = true).getOrThrow()
        ZipFile(archive).use { zip ->
            val log = zip.getInputStream(zip.getEntry("logs/unity_player.log")).reader().use { it.readText() }
            assertTrue(log.contains("Windows fallback"))
        }
    }

    @Test
    fun storageLabelsRespectResolutionSessionAndPendingIssuePrecedence() {
        val ready = FastGameStorageState("key", "external", "internal", FastGameCopyPhase.READY)
        fun label(state: FastGameStorageState?) = DiagnosticExporter.formatGameStorageLabel(false, state)
        val corrupt = ready.copy(phase = FastGameCopyPhase.CORRUPT, sessionPhase = FastSessionPhase.SYNCING)
        assertEquals("FAST_INTERNAL", DiagnosticExporter.formatGameStorageLabel(true, corrupt))
        assertEquals("FAST_INTERNAL", label(ready.copy(sessionPhase = FastSessionPhase.RUNNING)))
        assertEquals("EXTERNAL", label(null))
        assertEquals("EXTERNAL", label(ready.copy(phase = FastGameCopyPhase.NOT_IMPORTED)))
        assertEquals("CORRUPT_FAST(FALLBACK_EXT)", label(corrupt))
        assertEquals("FAST_SYNCING", label(ready.copy(phase = FastGameCopyPhase.SYNCING)))
        val refresh = ready.copy(pendingRefreshFiles = listOf("slot.sav"))
        for (phase in listOf(FastSessionPhase.SYNCING, FastSessionPhase.PENDING_SYNC)) {
            assertEquals("FAST_SYNCING", label(refresh.copy(sessionPhase = phase)))
        }
        assertEquals("FAST_REFRESH_ON_LAUNCH", label(refresh))
        for (state in listOf(
            ready, ready.copy(phase = FastGameCopyPhase.COPYING), ready.copy(phase = FastGameCopyPhase.RELEASING),
            refresh.copy(lastSyncErrorZh = "error"), refresh.copy(sessionDirty = true),
            refresh.copy(skippedLargeFiles = listOf("large.sav")),
        )) assertEquals("FAST_PENDING(FALLBACK_EXT)", label(state))
    }

    @Test
    fun snapshotReportsRefreshAndLargeFileCountsFromTheSameFastCopy() = runBlocking {
        val entry = repo.importGame(dir, File(dir, "start.exe").apply { writeText("MZ") })
        val copy = storage.importToFastStorage(entry.gameDirPath, { false }).getOrThrow()
        File(dir, "slot.sav").writeText("external")
        storage.syncModifiedFilesBackToExternal(entry.gameDirPath).getOrThrow()
        val pending = repo.buildEnvironmentSnapshotForTelemetry()
        assertTrue("storage=FAST_REFRESH_ON_LAUNCH" in pending)
        assertTrue("pendingRefresh=1 skippedLarge=0" in pending.substringAfter("=== Fast Internal Storage ==="))
        RandomAccessFile(File(copy.fastDirPath, "large.sav"), "rw").use {
            it.setLength(FastGameStorageManager.MAX_SYNC_FILE_BYTES + 1)
        }
        storage.syncModifiedFilesBackToExternal(entry.gameDirPath).getOrThrow()
        val skipped = repo.buildEnvironmentSnapshotForTelemetry()
        assertTrue("storage=FAST_PENDING(FALLBACK_EXT)" in skipped)
        assertTrue("pendingRefresh=1 skippedLarge=1" in skipped.substringAfter("=== Fast Internal Storage ==="))
    }

    @Test
    fun gamesSnapshotDistinguishesExternalStorageFromPendingAndCorruptFallback() = runBlocking {
        val entry = repo.importGame(dir, File(dir, "start.exe").apply { writeText("MZ") })
        suspend fun location(): String = repo.buildEnvironmentSnapshotForTelemetry().lineSequence()
            .single { it.startsWith("- title=") }.substringAfter("storage=").substringBefore(" |")
        assertEquals("EXTERNAL", location())
        val slot = File(dir, "slot.sav").apply { writeText("one") }
        val copy = storage.importToFastStorage(entry.gameDirPath, { false }).getOrThrow()
        assertEquals("FAST_INTERNAL", location())
        slot.writeText("outside")
        File(copy.fastDirPath, "slot.sav").writeText("inside")
        assertEquals(1, storage.syncModifiedFilesBackToExternal(entry.gameDirPath).getOrThrow().conflicts.size)
        assertEquals("FAST_PENDING(FALLBACK_EXT)", location())
        assertTrue(File(copy.fastDirPath, FastGameStorageManager.META_FILENAME).delete())
        assertEquals("CORRUPT_FAST(FALLBACK_EXT)", location())
    }

    @Test
    fun appStatusWithoutASessionUsesOnlyTheSelectedPrefixAndCurrentPairing() = runBlocking {
        val prefs = AppPreferences(AppPreferencesV4Test.Preferences().store, AppPreferencesV4Test.Preferences().store) {}
        val config = prefs.pairTelemetry("https://example.test", "test-value", enabled = false)
        val queue = TelemetryQueueStore(temp.newFolder("queue"))
        val collector = TelemetryCollector(prefs, runtime, repo, queue)
        val entry = repo.importGame(dir, File(dir, "start.exe").apply { writeText("MZ") })
        val home = runtime.prefixFor(entry)
        val wine = File(home, ".wine").apply { mkdirs() }
        File(wine, ".update-timestamp").writeText("1234567890123456extra\n")
        val logs = runtime.getLogsDir()
        LauncherLogger.error(logs, "Library", "Delete blocked")
        File(logs, "lav-register-wow64.log").writeText("wow64 registration")
        File(logs, "lav-register-arm64ec.log").writeText("arm64ec registration")
        File(logs, "session_previous.log").writeText("previous launch")
        File(dir, "Player.log").writeText("previous engine")
        val anchor = SessionTelemetryAnchor.captureAppStatus(config)
        assertEquals(null, collector.collectManual(entry, null, emptySet(), "", anchor))
        for (target in listOf(null, entry)) {
            val id = checkNotNull(collector.collectAppStatus(target, "  test report  ", anchor))
            assertTrue(id.startsWith("status_"))
            val pending = checkNotNull(queue.findPendingById(id))
            assertEquals("app_status", pending.trigger)
            assertEquals(anchor.targetOrigin, pending.targetOrigin)
            assertEquals(anchor.pairingGeneration, pending.pairingGeneration)
            ZipFile(queue.resolveZipFile(pending)).use { zip ->
                assertEquals(setOf(
                    "metadata.json", "env_snapshot.txt", "launcher_tail.log", "logcat.log",
                    "lav-register-wow64.log", "lav-register-arm64ec.log",
                ), zip.entries().asSequence().map { it.name }.toSet())
                fun read(name: String) = zip.getInputStream(zip.getEntry(name)).reader().use { it.readText() }
                val meta = read("metadata.json")
                assertTrue("\"trigger\":\"app_status\"" in meta && "\"note\":\"test report\"" in meta)
                assertFalse("test-value" in meta)
                assertEquals(target != null, "\"game\":" in meta)
                val env = read("env_snapshot.txt")
                assertEquals(target != null, "isolatedPrefix=$home" in env)
                assertEquals(target != null, "content=1234567890123456\n" in env)
                assertTrue("Delete blocked" in read("launcher_tail.log"))
                assertEquals("wow64 registration", read("lav-register-wow64.log"))
                assertEquals("arm64ec registration", read("lav-register-arm64ec.log"))
            }
        }
        prefs.pairTelemetry(config.endpointUrl, "changed-value", enabled = false)
        assertEquals(null, collector.collectAppStatus(entry, "", anchor))
        val current = SessionTelemetryAnchor.captureAppStatus(prefs.telemetryConfig.value)
        prefs.unpairTelemetry()
        assertEquals(null, collector.collectAppStatus(null, "", current))
        assertEquals(2, queue.snapshotStatus().pendingCount)
    }

    @Test
    fun exitPackUsesTheSessionPrefixAndRejectsBothTriggersAfterRePairing() = runBlocking {
        val prefs = AppPreferences(AppPreferencesV4Test.Preferences().store, AppPreferencesV4Test.Preferences().store) {}
        val config = prefs.pairTelemetry("https://first.example.test", "first-test-value")
        val queue = TelemetryQueueStore(temp.newFolder("queue"))
        val collector = TelemetryCollector(prefs, runtime, repo, queue)
        val entry = repo.importGame(dir, File(dir, "start.exe").apply { writeText("MZ") })
        val home = runtime.getPrefixDir(entry.workKey(), true)
        val wine = File(home, ".wine").apply { mkdirs() }
        val anchor = SessionTelemetryAnchor.capture(config, home, dir)
        File(runtime.getLogsDir(), "lav-register-wow64.log").writeText("wow64")
        File(runtime.getLogsDir(), "lav-register-arm64ec.log").writeText("arm64ec")
        File(wine, "user.reg").writeText("[Software\\\\NewKey] 1\n\"x\"=\"y\"\n")
        File(wine, "drive_c/users/xuser/AppData/LocalLow/vendor/product/Player.log").apply {
            parentFile!!.mkdirs()
            writeText("session log")
        }
        val outcome = VnSessionOutcome(
            sessionId = "test-exit", exitCode = 0, durationMs = 1000, logFile = null, rawLogSnippet = "tail",
            findings = emptyList(), launcherExitCode = 13, effectivePrefixDir = home,
            presentationMetricsSummary = "frames=60", audioMetricsSummary = "writes=12",
        )
        val id = checkNotNull(collector.collectExit(entry, outcome, anchor))
        val pending = checkNotNull(queue.findPendingById(id))
        assertEquals(anchor.targetOrigin, pending.targetOrigin)
        assertEquals(anchor.pairingGeneration, pending.pairingGeneration)
        ZipFile(queue.resolveZipFile(pending)).use { zip ->
            fun text(name: String) = zip.getInputStream(zip.getEntry(name)).reader().use { it.readText() }
            val metadata = text("metadata.json")
            assertTrue(metadata.contains("frames=60"))
            assertTrue(metadata.contains("writes=12"))
            assertTrue(metadata.contains("\"launcherExitCode\":13"))
            assertTrue(text("reg_diff.txt").contains("NewKey"))
            assertTrue(text("env_snapshot.txt").contains(home.path))
            assertEquals("wow64", text("lav-register-wow64.log"))
            assertEquals("arm64ec", text("lav-register-arm64ec.log"))
            val log = zip.entries().asSequence().single { it.name.endsWith("Player.log", true) }
            assertEquals("session log", text(log.name))
        }
        val manual = checkNotNull(collector.collectManual(entry, null, emptySet(), "", anchor))
        ZipFile(queue.resolveZipFile(checkNotNull(queue.findPendingById(manual)))).use { zip ->
            assertNotNull(zip.getEntry("lav-register-wow64.log"))
            assertNotNull(zip.getEntry("lav-register-arm64ec.log"))
        }
        prefs.pairTelemetry("https://second.example.test", "second-test-value")
        assertEquals(null, collector.collectExit(entry, outcome, anchor))
        assertEquals(null, collector.collectManual(entry, null, emptySet(), "", anchor))
        assertEquals(2, queue.snapshotStatus().pendingCount)
    }

    @Test
    fun manualCoverWinsAcrossVariantsAndSurvivesLaterExit() = runBlocking {
        File(dir, "index.html").writeText("start")
        val scanned = File(dir, "cover.jpg").apply { writeText("cover") }
        val entry = repo.importGame(dir)
        rows = listOf(entry, entry.copy(id = "second", isPrimaryLaunch = true))
        fun cover() = GameWorkGroup.groupEntries(rows).single().coverFile(files)
        assertEquals(scanned, cover())
        assertTrue(repo.saveAutoExitCover(dir.path, "auto".toByteArray()))
        assertEquals(File(files, "covers/${entry.workKey()}.jpg"), cover())
        assertTrue(repo.saveAutoExitCover(dir.path, "next".toByteArray()))
        assertEquals("next", cover()?.readText())
        assertTrue(repo.saveCustomCover(dir.path, "manual".toByteArray()))
        assertFalse(repo.saveAutoExitCover(dir.path, "late".toByteArray()))
        assertEquals("manual", cover()?.readText())
        assertTrue(rows.all { it.customCoverPath == rows.first().customCoverPath })
        assertFalse(File(files, "covers").listFiles().orEmpty().any { it.extension == "tmp" })
    }

    @Test
    fun repairsWriteOnlyTheirTargetAndNavigationHasNoDatabaseSideEffects() = runBlocking {
        File(dir, "index.html").writeText("start")
        val entry = repo.importGame(dir)
        val expected = mapOf(
            RepairActionType.DISABLE_VIDEO_SAFE_MODE to ("updateVideoSafeMode" to false),
            RepairActionType.ENABLE_VIRTUAL_CDROM to ("updateMountVirtualCdRom" to true),
            RepairActionType.SWITCH_TRACK_WINDOWS to ("updateLaunchTrack" to LaunchTrack.WINDOWS_WINE.name),
            RepairActionType.SWITCH_TRACK_WEBVIEW to ("updateLaunchTrack" to LaunchTrack.NATIVE_WEBVIEW.name),
        )
        for ((type, call) in expected) {
            writes.clear()
            assertNotNull(repo.applyRepairAction(entry.id, type))
            assertEquals(listOf(call), writes)
        }
        writes.clear()
        for (type in listOf(RepairActionType.OPEN_RUNTIME_DX9, RepairActionType.OPEN_RUNTIME_PREFIX)) {
            assertEquals(entry, repo.applyRepairAction(entry.id, type))
            assertTrue(writes.isEmpty())
        }
    }
}
