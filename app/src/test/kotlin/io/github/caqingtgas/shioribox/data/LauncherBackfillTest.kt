package io.github.caqingtgas.shioribox.data

import android.app.Application
import androidx.room.Room
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.diag.TelemetryCoordinator
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LauncherBackfillTest {
    @get:Rule val temp = TemporaryFolder()

    private val pe32 = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
        .putShort(0, 0x5a4d).putInt(0x3c, 0x80).putInt(0x80, 0x4550)
        .putShort(0x84, 0x014c).putShort(0x86, 1).putShort(0x94, 224)
        .putShort(0x98, 0x010b).putInt(0x98 + 60, 512).array()
    private val arm = WineRuntimeMode.ARM64EC_FEX
    private val wow = WineRuntimeMode.WOW64_BOX64

    private fun withLibrary(test: suspend (GameEntryDao, GameLibraryRepository) -> Unit) = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, ShioriDatabase::class.java).build()
        try {
            val repo = GameLibraryRepository(app.filesDir, temp.newFolder("lib").path, db.gameDao(), ShioriRuntimeManager(app))
            test(db.gameDao(), repo)
        } finally {
            db.close()
        }
    }

    @Test
    fun startupAndRescanRespectTheLatestRuntimeSourceInRoom() = withLibrary { dao, _ ->
        val inspector = GameInspector(temp.root, dao, { "" }, { temp.root }, preferArm64EcForNew32Bit = { false })
        val dir = temp.newFolder("work")
        val exe = File(dir, "novel_cn.exe").apply { writeBytes(pe32) }
        File(dir, "support.dll").writeText("fixture")
        val original = inspector.importEntries(dir, listOf(exe), true, true).single()
        assertEquals(wow, original.parsedWineRuntime())
        File(dir, "novel.exe").writeBytes(pe32.copyOf(2048))
        inspector.refreshOnStartup()
        val updated = checkNotNull(dao.getById(original.id))
        assertEquals(arm, updated.parsedWineRuntime())
        assertEquals(ConfigValueSource.AUTO, updated.parsedWineRuntimeSource())

        // A stale AUTO row from before the manual change must not overwrite it on rescan.
        dao.updateWineRuntime(original.id, wow.name)
        val manual = checkNotNull(inspector.rescan(original))
        assertEquals(wow, manual.parsedWineRuntime())
        assertEquals(ConfigValueSource.MANUAL, manual.parsedWineRuntimeSource())
    }

    @Test
    fun systemNnnStartupAndRescanOnlyReverseAutomaticCncSelections() = withLibrary { dao, repo ->
        val dir = temp.newFolder("systemnnn")
        File(dir, "spt/sys.spt").apply { parentFile!!.mkdirs(); writeText("fixture") }
        val entries = listOf("AUTO", "MANUAL", null).mapIndexed { i, source ->
            val exe = File(dir, "game$i.exe").apply { writeBytes(pe32) }
            GameEntryEntity(
                "id$i", dir.name, dir.canonicalPath, exe.name, "systemnnn", "SystemNNN",
                rendererBackend = RendererBackend.CNC_DDRAW.name, rendererSource = source,
                wineRuntimeMode = wow.name, wineRuntimeSource = source,
            ).also { dao.insert(it) }
        }
        fun checkEntry(before: GameEntryEntity, after: GameEntryEntity) {
            val auto = before.rendererSource == "AUTO"
            assertEquals(if (auto) RendererBackend.WINED3D else RendererBackend.CNC_DDRAW, after.parsedRenderer())
            assertEquals(before.rendererSource ?: "MANUAL", after.rendererSource)
            assertEquals(if (auto) arm else wow, after.parsedWineRuntime())
            assertEquals(before.wineRuntimeSource ?: "MANUAL", after.wineRuntimeSource)
        }
        repo.refreshLegacyEntriesOnStartup()
        for (entry in entries) {
            checkEntry(entry, checkNotNull(dao.getById(entry.id)))
            dao.updateRendererIfAuto(entry.id, RendererBackend.CNC_DDRAW.name)
            checkEntry(entry, checkNotNull(repo.rescanGame(entry)))
        }
    }

    @Test
    fun legacyRuntimeDisagreementPinsOnlyTheScannedRowEvenWithAnExistingPrefix() = withLibrary { dao, _ ->
        val dir = temp.newFolder("legacy").canonicalPath
        val legacy = GameEntryEntity(
            "legacy", "work", dir, "game.exe", "cmvs", "CMVS",
            wineRuntimeMode = wow.name, wineRuntimeSource = null, rendererSource = null,
        )
        val tool = legacy.copy(id = "tool", executableName = "config.exe", wineRuntimeMode = arm.name, wineRuntimeSource = "AUTO")
        dao.insert(legacy)
        dao.insert(tool)
        dao.mergeScan(legacy, legacy, hasWow64Prefix = true)
        assertEquals(legacy, dao.getById(legacy.id))
        dao.mergeScan(legacy, legacy.copy(wineRuntimeMode = arm.name), hasWow64Prefix = true)
        assertEquals(legacy.copy(wineRuntimeSource = "MANUAL"), dao.getById(legacy.id))
        assertEquals(tool, dao.getById(tool.id))
    }

    @Test
    fun newPe32ImportsUseCurrentStackAvailability() = withLibrary { _, repo ->
        val files = RuntimeEnvironment.getApplication().filesDir
        val ids = RuntimeCatalog.WOW64_STACK_IDS + RuntimeCatalog.ARM64EC_STACK_IDS
        File(files, "runtime_state.json").writeText(Json.encodeToString(mapOf("unverifiedCustomIds" to ids)))
        fun component(name: String) = File(files, "runtimes/$name").apply { parentFile!!.mkdirs(); writeText("fixture") }
        suspend fun checkImport(expected: WineRuntimeMode) {
            val dir = temp.newFolder()
            val game = repo.importGame(dir, File(dir, "game.exe").apply { writeBytes(pe32) })
            assertEquals(expected, game.parsedWineRuntime())
            assertFalse(game.virtualDesktop)
        }
        checkImport(arm)
        component("proton-x86_64/bin/wine")
        val box64 = component("box64/box64")
        checkImport(wow)
        component("proton-arm64ec/bin/wine")
        component("fexcore/libarm64ecfex.dll")
        component("fexcore/libwow64fex.dll")
        checkImport(arm)
        assertTrue(box64.delete())
        checkImport(arm)
    }

    @Test
    fun usedWow64WorkKeepsItsPrefixOnStartupRescanAndReimportWhileUnplayedWorkCanMove() = withLibrary { dao, repo ->
        val initial = GameInspector(temp.root, dao, { "" }, { temp.root }, preferArm64EcForNew32Bit = { false })
        var statusReads = 0
        val inspector = GameInspector(temp.root, dao, { "" }, { temp.root }) {
            statusReads++
            true
        }
        suspend fun addWork(name: String): List<GameEntryEntity> {
            val dir = temp.newFolder(name)
            val files = listOf("game.exe", "regfix.exe", "config.exe").map { File(dir, it).apply { writeBytes(pe32) } }
            val entries = initial.importEntries(dir, files, true, true)
            assertTrue(entries.all { it.parsedWineRuntime() == wow })
            // Force the tools ahead of their main program in listAll().
            dao.recordSessionResult(entries.last().id, 1L, 42L, 0, null)
            return entries
        }
        val used = addWork("used")
        val unplayed = addWork("unplayed")
        val main = used.first()
        val hive = File(temp.root, "prefix/games/${main.workKey()}/wow64/.wine/user.reg")
        hive.parentFile!!.mkdirs()
        hive.writeText("saved")
        suspend fun checkWork(entry: GameEntryEntity, expected: WineRuntimeMode) {
            val rows = dao.findByDirPath(entry.gameDirPath)
            assertEquals(3, rows.size)
            for (row in rows) {
                assertEquals(row.executableName, expected, row.parsedWineRuntime())
                assertEquals("AUTO", row.wineRuntimeSource)
                assertFalse(row.virtualDesktop)
            }
        }
        inspector.refreshOnStartup()
        assertEquals(1, statusReads)
        checkWork(main, wow)
        checkWork(unplayed.first(), arm)
        val stale = main.copy(wineRuntimeMode = arm.name)
        assertEquals(wow, checkNotNull(inspector.rescan(stale)).parsedWineRuntime())
        val dir = File(main.gameDirPath)
        inspector.importEntries(dir, used.reversed().map { File(dir, it.executableName) }, false, true)
        checkWork(main, wow)
        assertEquals("saved", hive.readText())
        repo.updateWineRuntime(main.id, arm)
        assertEquals(arm, checkNotNull(inspector.rescan(main)).parsedWineRuntime())
        assertEquals("MANUAL", dao.getById(main.id)?.wineRuntimeSource)
    }

    @Test
    fun newPrimaryVariantsAndToolsReuseTheOnlyWow64PrefixUntilBothPrefixesExist() = withLibrary { dao, repo ->
        val dir = temp.newFolder("variants")
        val runtime = ShioriRuntimeManager(RuntimeEnvironment.getApplication())
        val key = ShioriRuntimeManager.workKeyForDirectory(dir.canonicalFile)
        fun hive(useArm64Ec: Boolean) = File(runtime.getPrefixDir(key, useArm64Ec), ".wine/user.reg")
        val wowHive = hive(false).apply { parentFile!!.mkdirs(); writeText("saved") }
        fun exe(name: String, bytes: ByteArray = pe32) = File(dir, name).apply { writeBytes(bytes) }
        val original = repo.importAllExecutables(dir, listOf(exe("game.exe"), exe("regfix.exe"), exe("config.exe")))
        assertEquals(3, original.size)
        assertTrue(original.all { it.parsedWineRuntime() == wow && it.wineRuntimeSource == "AUTO" })

        suspend fun importPrimary(file: File, expected: WineRuntimeMode): GameEntryEntity {
            val variant = repo.importGame(File(dir, "."), file, makePrimary = true)
            assertTrue(variant.isPrimaryLaunch)
            assertEquals(variant, dao.getById(variant.id))
            val tools = original.drop(1).map { checkNotNull(dao.getById(it.id)) }
            for (entry in tools + variant) {
                assertEquals(expected, entry.parsedWineRuntime())
                assertEquals("AUTO", entry.wineRuntimeSource)
                assertEquals(runtime.getPrefixDir(key, expected == arm), runtime.prefixFor(entry))
            }
            return variant
        }
        assertEquals("X86_32", importPrimary(exe("alternate.exe"), wow).peArchitecture)
        val pe64 = ByteBuffer.wrap(pe32.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0x84, 0x8664.toShort()).putShort(0x94, 240).putShort(0x98, 0x020b).array()
        assertEquals("X86_64", importPrimary(exe("alternate64.exe", pe64), wow).peArchitecture)
        assertFalse(runtime.getPrefixDir(key, true).exists())
        hive(true).apply { parentFile!!.mkdirs(); writeText("other") }
        importPrimary(exe("another.exe"), arm)
        assertEquals(wow, dao.getById(original.first().id)?.parsedWineRuntime())
        assertEquals("saved", wowHive.readText())
    }

    @Test
    fun usedArm64EcPrefixSurvivesRefreshAndReimportWhenTheStackIsTemporarilyUnavailable() = withLibrary { dao, repo ->
        val files = RuntimeEnvironment.getApplication().filesDir
        val dir = temp.newFolder("used")
        val main = File(dir, "game.exe").apply { writeBytes(pe32) }
        val game = repo.importGame(dir, main)
        val other = temp.newFolder("unplayed")
        val unplayed = repo.importGame(other, File(other, "game.exe").apply { writeBytes(pe32) })
        assertTrue(listOf(game, unplayed).all { it.parsedWineRuntime() == arm && it.wineRuntimeSource == "AUTO" })
        val hive = File(files, "prefix/games/${game.workKey()}/arm64ec/.wine/user.reg")
        hive.parentFile!!.mkdirs()
        hive.writeText("saved")

        val inspector = GameInspector(files, dao, { "" }, { temp.root }, preferArm64EcForNew32Bit = { false })
        inspector.refreshOnStartup()
        assertEquals(wow, dao.getById(unplayed.id)?.parsedWineRuntime())
        val refreshed = checkNotNull(dao.getById(game.id))
        assertEquals(arm, refreshed.parsedWineRuntime())
        assertEquals("AUTO", refreshed.wineRuntimeSource)
        val reimported = inspector.importEntries(dir, listOf(main), true, true).single()
        assertEquals(game.id, reimported.id)
        assertEquals(arm, reimported.parsedWineRuntime())
        assertEquals("AUTO", reimported.wineRuntimeSource)
        assertEquals("saved", hive.readText())
    }

    @Test
    fun batchAndIncrementalToolsFollowTheMergedMainEvenWhenScannedFirst() = withLibrary { dao, repo ->
        val dir = temp.newFolder("variants")
        val main = File(dir, "game.exe").apply { writeBytes(pe32) }
        // The tools' own directory recommends WoW64, so matching the main requires a real override.
        val bin = File(dir, "bin").apply { mkdir() }
        File(bin, "nw.dll").writeText("fixture")
        val reg = File(bin, "reg_restore.exe").apply { writeBytes(pe32) }
        val config = File(bin, "config.exe").apply { writeBytes(pe32) }
        for (tool in listOf(reg, config)) {
            assertEquals(wow, GameDirectoryScanner.inspectGame(dir, tool).recommendedPreset.wineRuntime)
        }
        val batch = repo.importAllExecutables(dir, listOf(reg, config, main))
        assertEquals(listOf("bin/${reg.name}", "bin/${config.name}", main.name), batch.map { it.executableName })
        assertTrue(batch.all { it.parsedWineRuntime() == arm && it.wineRuntimeSource == "AUTO" && !it.virtualDesktop })
        val game = batch.last()
        repo.updateWineRuntime(game.id, wow)
        val extra = File(dir, "環境設定.exe").apply { writeBytes(pe32) }
        val added = repo.importGame(dir, extra, makePrimary = false)
        assertEquals(wow, added.parsedWineRuntime())
        assertEquals("AUTO", added.wineRuntimeSource)
        repo.updateWineRuntime(batch.first().id, arm)
        val legacy = batch[1].copy(id = "legacy", executableName = "regfix.exe", wineRuntimeSource = null)
        File(dir, legacy.executableName).writeBytes(pe32)
        dao.insert(legacy)
        val again = repo.importAllExecutables(dir, listOf(extra, main, config, reg, File(dir, legacy.executableName)))
        assertEquals(listOf(wow, wow, wow, arm, arm), again.map { it.parsedWineRuntime() })
        assertEquals(listOf("AUTO", "MANUAL", "AUTO", "MANUAL", null), again.map { it.wineRuntimeSource })
        assertEquals(wow, checkNotNull(repo.rescanGame(added)).parsedWineRuntime())
    }

    @Test
    fun manualRuntimeDoctorPrimarySwitchAndLaunchAlignOnlyAutomaticTools() = withLibrary { dao, repo ->
        val dir = temp.newFolder("work")
        fun entry(name: String) = GameEntryEntity(name, dir.name, dir.canonicalPath, name, "generic-win32", "Windows")
        val game = entry("game.exe").copy(isPrimaryLaunch = true)
        val alternate = entry("other.exe").copy(wineRuntimeMode = arm.name, virtualDesktop = true)
        val tools = listOf(entry("regfix.exe"), entry("config.EXE"))
        val manual = entry("regrestore.exe").copy(wineRuntimeSource = "MANUAL")
        val legacy = entry("setup.exe").copy(wineRuntimeSource = null, wineRuntimeMode = arm.name)
        val unrelated = entry("off-config.exe").copy(gameDirPath = temp.newFolder("other").canonicalPath)
        for (row in tools + listOf(game, alternate, manual, legacy, unrelated)) dao.insert(row)
        suspend fun checkTools(mode: WineRuntimeMode) {
            for (tool in tools) assertEquals(tool.copy(wineRuntimeMode = mode.name), dao.getById(tool.id))
            for (row in listOf(manual, legacy, unrelated)) assertEquals(row, dao.getById(row.id))
        }
        repo.updateWineRuntime(game.id, arm)
        checkTools(arm)
        assertEquals(wow, repo.applyRepairAction(game.id, RepairActionType.SWITCH_WINE_WOW64_BOX64)?.parsedWineRuntime())
        checkTools(wow)
        repo.setPrimaryVariant(dir.canonicalPath, alternate.id)
        checkTools(arm)
        // A manual edit on another Windows variant propagates immediately. Launch follows the active variant.
        repo.updateWineRuntime(game.id, wow)
        checkTools(wow)
        val app = RuntimeEnvironment.getApplication()
        val runtime = ShioriRuntimeManager(app)
        val prefs = AppPreferences(app).apply { pairTelemetry("https://example.test", "test-value") }
        val telemetry = TelemetryCoordinator(app, prefs, runtime, repo)
        for (tool in tools) {
            val request = repo.buildLaunchRequest(tool, siblings = dao.findByDirPath(tool.gameDirPath))
            assertEquals(arm, request.wineRuntime)
            assertFalse(request.virtualDesktop)
            val resolved = repo.resolveLaunchEntry(tool)
            assertEquals(arm, resolved.parsedWineRuntime())
            assertEquals(resolved, dao.getById(tool.id))
            val anchor = telemetry.captureSessionAnchor(resolved)
            val launch = repo.buildLaunchRequest(resolved)
            assertEquals(resolved.parsedWineRuntime(), launch.wineRuntime)
            assertEquals(runtime.prefixFor(alternate), anchor.prefixDir)
            assertEquals(runtime.getPrefixDir(launch.workKey, launch.wineRuntime == arm), anchor.prefixDir)
            assertEquals(resolved, repo.lastWindowsLaunch)
        }
        checkTools(arm)
        assertEquals(manual, repo.resolveLaunchEntry(manual))
        assertEquals(legacy, repo.resolveLaunchEntry(legacy))
        repo.updateWineRuntime(tools.first().id, wow)
        val latest = repo.resolveLaunchEntry(tools.first())
        assertEquals("MANUAL", latest.wineRuntimeSource)
        assertEquals(wow, latest.parsedWineRuntime())
        assertEquals(arm, dao.getById(tools.last().id)?.parsedWineRuntime())
    }

    @Test
    fun explicitSourceSupersedesTheOldMigrationMarker() {
        fun target(source: String?, migrated: Set<String>) =
            GameLibraryRepository.resolveCrossProcessLauncherArm64EcBackfillTarget(
                WineRuntimeMode.WOW64_BOX64.name, isCrossProcessLauncher = true, isRegistryHelper = false,
                arm64EcReady = true, alreadyMigratedIds = migrated, entryId = "entry", wineRuntimeSource = source,
            )
        assertEquals(WineRuntimeMode.ARM64EC_FEX, target("AUTO", setOf("entry")))
        assertNull(target("MANUAL", emptySet()))
        assertNull(target(null, emptySet()))
    }
}
