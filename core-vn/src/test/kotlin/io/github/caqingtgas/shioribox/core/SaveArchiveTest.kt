package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.saves.*
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SaveArchiveTest {
    @TempDir lateinit var temp: Path
    private val manifestJson = Json { encodeDefaults = true }

    @Test
    fun discoversFiveRootsAndDoesNotCollectOtherGames() {
        val game = temp.resolve("VN Title")
        val driveC = temp.resolve("drive_c")
        val user = driveC.resolve("Users/XUSER")
        val paths = listOf(
            game.resolve("SaveData/slot1.sav"),
            game.resolve("SaveData/slot2.sav"),
            user.resolve("AppData/Roaming/Studio/VendorGame/global.dat"),
            user.resolve("AppData/Local/VN Title/local.sav"),
            user.resolve("Documents/VN Title/docs.sav"),
            user.resolve("Saved Games/VN Title/slot.sav")
        )
        for ((i, path) in paths.withIndex()) {
            path.toFile().apply { parentFile.mkdirs(); writeBytes(ByteArray(i + 1)); setLastModified((i + 1L) * 10_000) }
        }
        user.resolve("AppData/Roaming/Unrelated/game.sav").toFile().apply { parentFile.mkdirs(); writeText("unrelated") }
        val found = SaveLocator.locateSaves(game.toFile(), driveC.toFile(), extraHints = listOf("Studio/VendorGame"))
        assertEquals(setOf(SaveRootType.GAME_DIR, SaveRootType.APPDATA_LOCAL, SaveRootType.APPDATA_ROAMING,
            SaveRootType.DOCUMENTS, SaveRootType.SAVED_GAMES), found.map { it.rootType }.toSet())
        assertEquals(6, found.sumOf { it.fileCount })
        assertEquals(21L, found.sumOf { it.totalBytes })
        assertEquals(60_000L, found.maxOf { it.lastModifiedMs })
        assertEquals("Studio/VendorGame", found.single { it.rootType == SaveRootType.APPDATA_ROAMING }.relativePath)
        assertEquals(2, found.single { it.rootType == SaveRootType.GAME_DIR }.fileCount)
    }

    @Test
    fun titleAliasCannotCollectGameDataAndTypedHintsStayInTheirRoot() {
        val game = temp.resolve("data").toFile()
        val drive = temp.resolve("drive_c").toFile()
        File(game, "Data/scene.pack").writeCreatingParents("resources")
        File(game, "Data/Save/slot.sav").writeCreatingParents("progress")
        File(game, "Data/Save/.shiori_fast_meta.json").writeCreatingParents("private")
        File(game, "chs/custom/progress.bin").writeCreatingParents("progress")
        File(game, "Sample_Data/globalgamemanagers").writeCreatingParents("unity")
        File(drive, "Users/xuser/AppData/LocalLow/Studio/Sample/state.bin").writeCreatingParents("progress")
        File(drive, "Users/xuser/AppData/Local/Unrelated/custom/file").writeCreatingParents("unrelated")
        val saves = SaveLocator.locateSaves(game, drive, extraHints = listOf("data", "GAME_DIR:chs/custom"))
        assertEquals(setOf("Data/Save", "chs/custom"), saves.filter { it.rootType == SaveRootType.GAME_DIR }
            .map { it.relativePath }.toSet())
        assertEquals("Studio/Sample", saves.single { it.rootType == SaveRootType.APPDATA_LOCALLOW }.relativePath)
        assertEquals(3, saves.sumOf { it.fileCount })
    }

    @Test
    fun isolatedUnityFindsUnrelatedVendorAndProductForGenericExeAcrossUsers() {
        val game = temp.resolve("Translation").toFile()
        File(game, "Game.exe").writeCreatingParents("MZ")
        val drive = temp.resolve("drive_c").toFile()
        fun low(profile: String, name: String) = File(drive, "Users/$profile/AppData/LocalLow/$name")
        low("xuser", "Studio/My Story/progress.bin").writeCreatingParents("save")
        low("user2", "同人社/星空/slot1.dat").writeCreatingParents("slot")
        low("public", "Other/Product/file.sav").writeCreatingParents("skip")
        low("xuser", "Microsoft/Windows/Config").writeCreatingParents("skip")
        low("xuser", "Studio/Empty").mkdirs()
        low("xuser", "Studio/Dead/Crashes/2026/error.txt").writeCreatingParents("skip")
        low("xuser", "Studio/Dead/Player.log").writeCreatingParents("skip")
        low("xuser", "Studio/TempOnly/a.dmp").writeCreatingParents("skip")
        Files.createSymbolicLink(low("xuser", "Studio/Linked").toPath(), game.toPath())
        assertTrue(SaveLocator.locateSaves(game, drive).isEmpty())
        val found = SaveLocator.locateSaves(game, drive, isIsolatedWorkPrefix = true)
        assertEquals(setOf("Studio/My Story", "同人社/星空"), found.map { it.relativePath }.toSet())
        assertTrue(found.all { it.rootType == SaveRootType.APPDATA_LOCALLOW })
    }

    @Test
    fun webViewFilesRoundTripOnlyUnderTheSpecifiedWorkRoot() {
        val web = temp.resolve("web-source").toFile()
        File(web, "localStorage.json").writeCreatingParents("progress")
        File(web, ".progress.json").writeCreatingParents("hidden save")
        File(web, "save/slot.rpgsave").writeCreatingParents("slot")
        val locations = SaveLocator.locateSaves(temp.resolve("game").toFile(), temp.resolve("drive").toFile(),
            webViewDataDir = web)
        assertEquals(3, locations.size)
        assertTrue(locations.all { it.rootType == SaveRootType.WEBVIEW_DATA })
        val archive = temp.resolve("web.zip").toFile()
        SaveArchiveManager.exportZip(archive, "title", "Sample", "source", locations, mapOf(SaveRootType.WEBVIEW_DATA to web))
        val target = temp.resolve("web-target").toFile()
        SaveArchiveManager.importZip(archive, mapOf(SaveRootType.WEBVIEW_DATA to target), temp.resolve("backups").toFile())
        assertEquals("slot", File(target, "save/slot.rpgsave").readText())
        assertEquals("progress", File(target, "localStorage.json").readText())
        assertEquals("hidden save", File(target, ".progress.json").readText())
    }

    @Test
    fun refusesProgramAndMetadataEvenWithValidChecksumsBeforeAnyBackupOrWrite() {
        val game = temp.resolve("game").toFile()
        val slot = File(game, "save/slot.sav").writeCreatingParents("original")
        val backup = temp.resolve("backup").toFile()
        for (path in listOf("Game.EXE", "bin/Version.Dll", "save/kernel.sys", "x.ocx", "audio.AX",
            ".shiori_fast_meta.json", "save/.SHIORI_template_meta.json", ".manifest", "save/.control.json")) {
            val target = File(game, path).writeCreatingParents("keep")
            val input = payloadArchive("save/slot.sav", path)
            assertThrows(IllegalArgumentException::class.java) {
                SaveArchiveManager.importZip(input, mapOf(SaveRootType.GAME_DIR to game), backup)
            }
            assertEquals("original", slot.readText())
            assertEquals("keep", target.readText())
            assertFalse(backup.exists())
        }
    }

    @Test
    fun rejectsPortableConflictsAndUpdatesAnExistingDecomposedFileInPlace() {
        val root = temp.resolve("target").toFile()
        val backup = temp.resolve("backup").toFile()
        val roots = mapOf(SaveRootType.GAME_DIR to root)
        for ((a, b) in listOf("Save/Slot.sav" to "save/SLOT.SAV", "é.sav" to "E\u0301.sav",
            "café/slot1" to "cafe\u0301/slot2", "File" to "file/child")) {
            assertThrows(IllegalArgumentException::class.java) { SaveArchiveManager.importZip(payloadArchive(a, b), roots, backup) }
            assertFalse(root.exists())
        }
        val slot = File(root, "Save/E\u0301.SAV").writeCreatingParents("old")
        SaveArchiveManager.importZip(payloadArchive("save/é.sav"), roots, backup)
        assertEquals("new", slot.readText())
        assertEquals(1, slot.parentFile.list()!!.size)
        File(root, "Save/é.sav").writeText("conflict")
        assertThrows(IllegalArgumentException::class.java) { SaveArchiveManager.importZip(payloadArchive("Save/é.sav"), roots, backup) }
    }

    private fun payloadArchive(vararg paths: String): File {
        val data = "new".toByteArray()
        val entries = paths.map { SaveArchiveEntry(SaveRootType.GAME_DIR, it, data.size.toLong(), Sha256Verifier.sha256Hex(data)) }
        val manifest = SaveArchiveManifest(1, "id", "Title", 1, "source", entries)
        val json = manifestJson.encodeToString(SaveArchiveManifest.serializer(), manifest)
        return zip(temp.resolve("payload.zip").toFile(),
            paths.associate { "saves/GAME_DIR/$it" to data } + ("manifest.json" to json.toByteArray()))
    }

    @Test
    fun exportsHashedManifestAndImportsWithOriginalBytesInTimestampedBackup() {
        val source = temp.resolve("source").toFile()
        val slot = File(source, "save/slot1.sav").writeCreatingParents("progress on phone")
        val appData = temp.resolve("source-profile").toFile()
        val global = File(appData, "Vendor/global.dat").writeCreatingParents("global on phone")
        val selected = listOf(location(SaveRootType.GAME_DIR, source, "save", slot),
            location(SaveRootType.APPDATA_ROAMING, appData, "Vendor", global))
        val archive = temp.resolve("export.vnsave.zip").toFile()
        val manifest = SaveArchiveManager.exportZip(archive, "gameId", "Game", "phone", selected,
            mapOf(SaveRootType.GAME_DIR to source, SaveRootType.APPDATA_ROAMING to appData))
        assertEquals(1, manifest.schemaVersion)
        assertEquals("gameId", manifest.gameId)
        assertEquals(Sha256Verifier.sha256Hex(slot), manifest.entries.single { it.rootType == SaveRootType.GAME_DIR }.sha256)
        ZipFile(archive).use { zip ->
            val data = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText()
            assertTrue("\"format\":\"shioribox-save-v1\"" in data)
            assertTrue("\"schemaVersion\":1" in data)
            assertEquals(3, zip.size())
        }
        val target = temp.resolve("target").toFile()
        val targetSlot = File(target, "SAVE/SLOT1.SAV").writeCreatingParents("older progress on tablet")
        val targetProfile = temp.resolve("target-profile").toFile()
        val backup = temp.resolve("backup").toFile()
        val imported = SaveArchiveManager.importZip(archive, mapOf(
            SaveRootType.GAME_DIR to target, SaveRootType.APPDATA_ROAMING to targetProfile
        ), backup)
        assertEquals(manifest, imported)
        assertEquals(slot.readText(), targetSlot.readText())
        assertFalse(File(target, "save/slot1.sav").exists())
        assertEquals(global.readText(), File(targetProfile, "Vendor/global.dat").readText())
        assertEquals("older progress on tablet", backup.walkTopDown().single { it.isFile }.readText())
        assertTrue(backup.listFiles()!!.single().name.startsWith("save-backup-"))
    }

    @Test
    fun rejectsNonRelativeZipNamesAndTamperedHashesBeforeTouchingDestination() {
        val game = temp.resolve("game").toFile()
        val slot = File(game, "save/slot.sav").writeCreatingParents("baseline")
        val sentinel = temp.resolve("outside.txt").toFile().apply { writeText("untouched") }
        val roots = mapOf(SaveRootType.GAME_DIR to game)
        val baseline = temp.resolve("clean.zip").toFile()
        SaveArchiveManager.exportZip(baseline, "id", "Game", "source",
            listOf(location(SaveRootType.GAME_DIR, game, "save", slot)), roots)
        val originalEntries = ZipFile(baseline).use { zip ->
            zip.entries().toList().associate { it.name to zip.getInputStream(it).use { stream -> stream.readBytes() } }
        }
        val variants = listOf(
            originalEntries + ("../outside.txt" to "not allowed".toByteArray()),
            originalEntries + ("saves\\GAME_DIR\\outside.txt" to "not portable".toByteArray()),
            originalEntries + ("/absolute.txt" to "not relative".toByteArray()),
            originalEntries + ("saves/GAME_DIR/save/slot.sav" to "modified payload".toByteArray())
        )
        for ((i, bad) in variants.withIndex()) {
            val archive = zip(temp.resolve("invalid-$i.zip").toFile(), bad)
            val backup = temp.resolve("backup-$i").toFile()
            assertThrows(IllegalArgumentException::class.java) { SaveArchiveManager.importZip(archive, roots, backup) }
            assertEquals("baseline", slot.readText())
            assertEquals("untouched", sentinel.readText())
            assertFalse(backup.exists())
        }
    }

    @Test
    fun refusesChildSymlinkInASelectedDestination() {
        val game = temp.resolve("source").toFile()
        val slot = File(game, "save/slot.sav").writeCreatingParents("new progress")
        val sourceRoots = mapOf(SaveRootType.GAME_DIR to game)
        val baseline = temp.resolve("source.zip").toFile()
        SaveArchiveManager.exportZip(baseline, "g", "Game", "source", listOf(location(SaveRootType.GAME_DIR, game, "save", slot)), sourceRoots)
        val target = Files.createDirectory(temp.resolve("target"))
        val unrelated = Files.createDirectory(temp.resolve("unrelated"))
        Files.createSymbolicLink(target.resolve("save"), unrelated)
        assertThrows(IllegalArgumentException::class.java) {
            SaveArchiveManager.importZip(baseline, mapOf(SaveRootType.GAME_DIR to target.toFile()), temp.resolve("backup").toFile())
        }
        assertFalse(Files.exists(unrelated.resolve("slot.sav")))
    }

    private fun location(type: SaveRootType, root: File, relative: String, sample: File) =
        SaveLocationSummary(type, relative, File(root, relative).absolutePath, 1, sample.length(), sample.lastModified())

    private fun File.writeCreatingParents(text: String) = apply { parentFile.mkdirs(); writeText(text) }

    private fun zip(file: File, entries: Map<String, ByteArray>): File = file.also {
        ZipOutputStream(it.outputStream()).use { stream ->
            entries.forEach { (name, bytes) ->
                stream.putNextEntry(ZipEntry(name))
                stream.write(bytes)
                stream.closeEntry()
            }
        }
    }
}
