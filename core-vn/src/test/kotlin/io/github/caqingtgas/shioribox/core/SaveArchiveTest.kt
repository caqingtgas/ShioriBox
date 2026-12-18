package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.saves.*
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SaveArchiveTest {
    @TempDir lateinit var temp: Path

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
        assertEquals(SaveRootType.entries.toSet(), found.map { it.rootType }.toSet())
        assertEquals(6, found.sumOf { it.fileCount })
        assertEquals(21L, found.sumOf { it.totalBytes })
        assertEquals(60_000L, found.maxOf { it.lastModifiedMs })
        assertEquals("Studio/VendorGame", found.single { it.rootType == SaveRootType.APPDATA_ROAMING }.relativePath)
        assertEquals(2, found.single { it.rootType == SaveRootType.GAME_DIR }.fileCount)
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
