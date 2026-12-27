package io.github.caqingtgas.shioribox.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// The v0.3 compatibility suite lives in src/test/kotlin in this same package.
class FastGameStorageV4Test {
    @get:Rule val temp = TemporaryFolder()
    private val external by lazy { temp.newFolder("external").also { File(it, "game.exe").writeText("MZ-test") } }
    private val root by lazy { temp.newFolder("fast_games") }
    private val manager by lazy { manager() }
    private val path get() = external.canonicalPath
    private val key get() = FastGameStorageManager.computeDirKey(external)
    private val internal get() = File(root, key)
    private val control get() = File(temp.root, "fast_game_meta/$key.json")
    private val slot = "save/slot.dat"
    private val inside get() = File(internal, slot)
    private val outside get() = File(external, slot)

    private fun manager() = FastGameStorageManager(root) { Long.MAX_VALUE }
    private fun meta() = Json.decodeFromString<FastGameMeta>(control.readText())
    private fun sha(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private suspend fun import() {
        outside.parentFile!!.mkdirs()
        outside.writeText("zero")
        manager.importToFastStorage(path, { false }).getOrThrow()
    }

    private fun File.change(text: String) {
        val before = lastModified()
        writeText(text)
        assertTrue(setLastModified(before))
    }

    private suspend fun sync() = manager.syncModifiedFilesBackToExternal(path).getOrThrow()

    private fun restoreLegacyManifest(sourcePath: String = path): File {
        val legacy = meta().copy(schemaVersion = 1, sourceDirPath = sourcePath, generation = "")
        assertTrue(control.delete())
        assertTrue(File(internal, FastGameStorageManager.META_FILENAME).delete())
        return File(internal, FastGameStorageManager.LEGACY_META_FILENAME).apply {
            writeText(Json.encodeToString(legacy))
        }
    }

    @Test fun importPreservesMillisecondsAndDetectsARealChangeWithinTheSameSecond() = runBlocking {
        outside.parentFile!!.mkdirs()
        outside.writeText("zero")
        val time = 1_700_000_000_123L
        Files.setLastModifiedTime(outside.toPath(), FileTime.fromMillis(time))
        assertEquals(FastGameCopyPhase.READY, manager.importToFastStorage(path, { false }).getOrThrow().phase)
        assertEquals(time, meta().baselineFiles.getValue(slot).mtimeMs)
        assertEquals(0, sync().syncedFileCount)
        val changed = manager.importToFastStorage(path, { false }) {
            if (it.copiedFiles == it.totalFiles) Files.setLastModifiedTime(outside.toPath(), FileTime.fromMillis(time + 1))
        }
        assertTrue(changed.exceptionOrNull()?.message.orEmpty().contains("原文件发生变化"))
    }

    @Test fun legacyMigrationKeepsDistinctMillisecondStampsForTheSameSave() = runBlocking {
        import()
        val legacy = restoreLegacyManifest()
        Files.setLastModifiedTime(inside.toPath(), FileTime.fromMillis(1_700_000_000_123L))
        Files.setLastModifiedTime(outside.toPath(), FileTime.fromMillis(1_700_000_000_456L))
        val restarted = manager()
        restarted.refreshKnownExternalDirs(listOf(path))
        assertEquals(FastGameCopyPhase.READY, restarted.getStateForDir(path)?.phase)
        assertFalse(legacy.exists())
        val entry = meta().baselineFiles.getValue(slot)
        assertEquals(1_700_000_000_123L, entry.mtimeMs)
        assertEquals(1_700_000_000_456L, entry.externalMtimeMs)
        assertEquals(sha("zero"), entry.commonSha256)
    }

    @Test fun compactPrivateMetadataAndEmptyDirectories() = runBlocking {
        File(external, "empty/savedata").mkdirs()
        File(external, ".shiori_fast_meta.json").writeText("spoof")
        File(external, "Config.ini").writeText("v=1")
        File(external, "game_dxgi.log").writeText("trace")
        RandomAccessFile(File(external, "graphics.xp3"), "rw").use { it.setLength(2_000_000) }
        import()
        assertTrue(File(internal, "empty/savedata").isDirectory)
        assertFalse(File(internal, ".shiori_fast_meta.json").exists())
        assertFalse(control.readText().contains('\n'))
        val files = meta().baselineFiles
        assertEquals(sha("zero"), files.getValue(slot).commonSha256)
        assertEquals(sha("v=1"), files.getValue("Config.ini").commonSha256)
        for (name in listOf("game.exe", "graphics.xp3", "game_dxgi.log")) assertNull(files.getValue(name).commonSha256)
        File(internal, ".shiori_fast_meta.json").writeText("""{"sourceDirPath":"other"}""")
        inside.change("play")
        assertEquals(1, sync().syncedFileCount)
        assertEquals("play", outside.readText())
        assertEquals(path, meta().sourceDirPath)
        assertEquals("spoof", File(external, ".shiori_fast_meta.json").readText())
    }

    @Test fun identicalLengthAndTimestampCannotHideSaveOrConfigEdits() = runBlocking {
        val file = File(external, "options.bin").apply { writeText("012") }
        import()
        inside.change("play")
        File(internal, file.name).change("123")
        val result = sync()
        assertEquals(2, result.syncedFileCount)
        assertEquals(7L, result.syncedBytes)
        assertEquals("play", outside.readText())
        assertEquals("123", file.readText())
        assertEquals(sha("play"), meta().baselineFiles.getValue(slot).commonSha256)
        assertEquals(0, sync().syncedFileCount)
        assertFalse(meta().sessionDirty)
    }

    @Test fun externalOnlyAndNewSlotsArePulledBeforeEntryEvenAcrossRestart() = runBlocking {
        import()
        outside.change("sync")
        val newer = File(external, "save/two.dat").apply { writeText("other") }
        val result = sync()
        assertEquals(setOf(slot, "save/two.dat"), result.pendingRefreshFiles.toSet())
        assertEquals(0, result.syncedFileCount)
        assertFalse(result.hasPendingIssues)
        assertEquals("zero", inside.readText())
        assertEquals("sync", outside.readText())
        assertEquals(sha("zero"), meta().baselineFiles.getValue(slot).commonSha256)
        val next = manager()
        next.cleanupOrphanStagingAndRefresh()
        assertNull(next.resolveReadyFastDir(path))
        newer.change("later")
        assertTrue(next.acquireSessionOccupancy(path, "second"))
        assertEquals("sync", inside.readText())
        assertEquals("later", File(internal, "save/two.dat").readText())
        assertTrue(meta().sessionDirty)
        assertTrue(meta().pendingRefreshFiles.isEmpty())
        assertNotNull(next.resolveReadyExecutable(path, "GAME.EXE"))
        assertTrue(next.markSessionPendingSync(path, "second"))
        assertEquals(0, next.syncModifiedFilesBackToExternal(path, sessionId = "second").getOrThrow().syncedFileCount)
        assertTrue(next.releaseSessionOccupancy(path, "second"))
        assertFalse(meta().sessionDirty)
    }

    @Test fun externalEditBetweenCleanExitAndLaunchIsDetected() = runBlocking {
        import()
        outside.change("next")
        assertTrue(manager.acquireSessionOccupancy(path, "one"))
        assertEquals("next", inside.readText())
        assertTrue(manager.releaseSessionOccupancy(path, "one"))
        assertTrue(meta().sessionDirty)
    }

    @Test fun sameChangeBothSidesOnlyUpdatesAncestor() = runBlocking {
        import()
        inside.change("both")
        outside.change("both")
        val result = sync()
        assertEquals(FastSyncOutcome.ALL_SYNCED, result.outcome)
        assertEquals(0, result.syncedFileCount)
        assertEquals(sha("both"), meta().baselineFiles.getValue(slot).commonSha256)
    }

    @Test fun conflictPersistsAcrossRestartAndBlocksDeletionAndImportUntilResolved() = runBlocking {
        import()
        inside.change("here")
        outside.change("away")
        val result = sync()
        val expected = FastSaveConflict(slot, 4, inside.lastModified(), sha("here"), 4, outside.lastModified(), sha("away"))
        assertEquals(listOf(expected), result.conflicts)
        assertTrue(result.hasPendingIssues)
        assertEquals(FastSyncOutcome.CONFLICTS_PENDING, result.outcome)
        assertEquals(sha("zero"), meta().baselineFiles.getValue(slot).commonSha256)
        val next = manager()
        next.cleanupOrphanStagingAndRefresh()
        assertEquals(result.conflicts, next.getStateForDir(path)!!.conflicts)
        assertFalse(next.acquireSessionOccupancy(path, "new"))
        assertTrue(next.importToFastStorage(path, { false }).isFailure)
        assertTrue(next.releaseFastCopy(path, { false }).isFailure)
        assertTrue(next.discardCorruptCopy(path).isFailure)
        assertEquals("here", inside.readText())
        assertEquals("away", outside.readText())
        assertFalse(next.resolveConflict(path, slot, true).getOrThrow().hasPendingIssues)
        assertEquals("here", outside.readText())
        assertEquals(sha("here"), meta().baselineFiles.getValue(slot).commonSha256)
        assertFalse(meta().sessionDirty)
        assertFalse(control.readText().contains("away"))
        next.releaseFastCopy(path, { false }).getOrThrow()
        assertFalse(control.exists())
    }

    @Test fun independentlyCreatedSlotAndStaleDialogPreserveBothVersions() = runBlocking {
        import()
        val rel = "new.sav"
        val local = File(internal, rel).apply { writeText("here") }
        val remote = File(external, rel).apply { writeText("away") }
        assertEquals(rel, sync().conflicts.single().relPath)
        remote.change("next")
        assertTrue(manager.resolveConflict(path, rel, true).isFailure)
        assertEquals("next", remote.readText())
        assertEquals("here", local.readText())
        assertEquals(sha("next"), sync().conflicts.single().externalSha256)
        assertTrue(manager.resolveConflict(path, "../new.sav", false).isFailure)
        assertTrue(manager.resolveConflict(path, "game.exe", false).isFailure)
        assertEquals(FastSyncOutcome.ALL_SYNCED, manager.resolveConflict(path, rel, false).getOrThrow().outcome)
        assertEquals("next", local.readText())
        assertEquals(sha("next"), meta().baselineFiles.getValue(rel).commonSha256)
    }

    @Test fun ownershipSpansExitQueueAndSyncAndCannotBeStolen() = runBlocking {
        import()
        assertTrue(manager.acquireSessionOccupancy(path, "A"))
        assertTrue(meta().sessionDirty)
        assertTrue(manager.isBusyForDir(path))
        assertFalse(manager.releaseSessionOccupancy(path, "B"))
        assertFalse(manager.acquireSessionOccupancy(path, "B"))
        assertTrue(manager.importToFastStorage(path, { false }).isFailure)
        assertTrue(manager.releaseFastCopy(path, { false }).isFailure)
        assertTrue(runCatching { manager.withDirLockAndOptionalSync(path) { fail("must be locked") } }.isFailure)
        assertTrue(manager.markSessionPendingSync(path, "A"))
        assertEquals(FastSessionPhase.PENDING_SYNC, manager.getStateForDir(path)?.sessionPhase)
        assertNull(manager.resolveReadyFastDir(path))
        assertNull(manager.resolveReadyExecutable(path, "game.exe"))
        assertTrue(manager.syncModifiedFilesBackToExternal(path).isFailure)
        assertTrue(manager.syncModifiedFilesBackToExternal(path, sessionId = "B").isFailure)
        inside.change("done")
        assertEquals(1, manager.syncModifiedFilesBackToExternal(path, sessionId = "A").getOrThrow().syncedFileCount)
        assertFalse(meta().sessionDirty)
        assertFalse(manager.acquireSessionOccupancy(path, "B"))
        assertTrue(manager.releaseSessionOccupancy(path, "A"))
        assertFalse(manager.isBusyForDir(path))
        assertEquals("done", outside.readText())
    }

    @Test fun abortOnlyClearsTheOwnersUnmodifiedPreparationAcrossRestart() = runBlocking {
        assertTrue(manager.acquireSessionOccupancy(path, "external"))
        assertTrue(manager.abortSessionOccupancy(path, "external"))
        assertFalse(manager.isBusyForDir(path))
        import()
        outside.change("next")
        assertTrue(manager.acquireSessionOccupancy(path, "cancel"))
        assertTrue(meta().sessionDirty)
        assertFalse(manager.abortSessionOccupancy(path, "someone-else"))
        assertTrue(manager.isBusyForDir(path))
        assertTrue(manager.abortSessionOccupancy(path, "cancel"))
        assertFalse(manager.isBusyForDir(path))
        assertFalse(meta().sessionDirty)
        assertEquals("next", inside.readText())
        val restarted = manager()
        assertTrue(restarted.acquireSessionOccupancy(path, "launched"))
        assertTrue(restarted.markSessionPendingSync(path, "launched"))
        assertFalse(restarted.abortSessionOccupancy(path, "launched"))
        assertTrue(restarted.isBusyForDir(path))
        assertTrue(meta().sessionDirty)
        restarted.syncModifiedFilesBackToExternal(path, sessionId = "launched").getOrThrow()
        assertTrue(restarted.releaseSessionOccupancy(path, "launched"))
        assertFalse(meta().sessionDirty)
    }

    @Test fun lateAbortCannotClearAnActualSaveWriteOrCopyItBack() = runBlocking {
        import()
        assertTrue(manager.acquireSessionOccupancy(path, "late"))
        inside.change("save")
        assertFalse(manager.abortSessionOccupancy(path, "late"))
        assertFalse(manager.isBusyForDir(path))
        assertTrue(meta().sessionDirty)
        assertEquals("zero", outside.readText())
        assertEquals("save", inside.readText())
    }

    @Test fun dirtyColdStartRequiresExplicitRecoveryAndKeepsBothCopies() = runBlocking {
        import()
        assertTrue(manager.acquireSessionOccupancy(path, "crash"))
        inside.change("work")
        val cold = manager()
        cold.cleanupOrphanStagingAndRefresh()
        assertTrue(cold.getStateForDir(path)!!.hasPendingIssues)
        assertNull(cold.resolveReadyFastDir(path))
        assertTrue(cold.releaseFastCopy(path, { false }).isFailure)
        assertTrue(cold.importToFastStorage(path, { false }).isFailure)
        assertFalse(cold.acquireSessionOccupancy(path, "other"))
        assertEquals("work", inside.readText())
        assertEquals("zero", outside.readText())
        assertEquals(1, cold.syncModifiedFilesBackToExternal(path).getOrThrow().syncedFileCount)
        assertFalse(meta().sessionDirty)
        assertEquals("work", outside.readText())
    }

    @Test fun orphanBackupIsKeptAndCanBeRescuedWithPrimary() = runBlocking {
        import()
        val backup = File(root, ".$key.bak_deadbeef").apply { mkdirs() }
        File(backup, "orphan.sav").writeText("only copy")
        manager.cleanupOrphanStagingAndRefresh()
        assertTrue(backup.isDirectory)
        assertEquals(FastGameCopyPhase.CORRUPT, manager.getStateForDir(path)?.phase)
        assertTrue(manager.releaseFastCopy(path, { false }).isFailure)
        assertTrue(manager.importToFastStorage(path, { false }).isFailure)
        val output = File(temp.root, "rescued.zip")
        assertEquals(2, manager.recoverFastSaves(path, output).getOrThrow())
        ZipFile(output).use { archive ->
            assertNotNull(archive.getEntry("current/$slot"))
            assertNotNull(archive.getEntry("backup/${backup.name}/orphan.sav"))
        }
        assertTrue(backup.isDirectory)
        assertTrue(manager.discardCorruptCopy(path).isSuccess)
        assertFalse(backup.exists())
        assertFalse(internal.exists())
        assertTrue(output.isFile)
    }

    @Test fun legacyMigrationDoesNotTrustInventedHashOrFileList() = runBlocking {
        import()
        val old = meta().copy(schemaVersion = 1, generation = "", baselineFiles = emptyMap(), fileCount = 0)
        inside.change("here")
        outside.change("away")
        control.delete()
        File(internal, FastGameStorageManager.META_FILENAME).delete()
        val legacy = File(internal, ".shiori_fast_meta.json")
        legacy.writeText(Json.encodeToString(old))
        val cold = manager()
        // A read-only rescue may run before the library has discovered or migrated this copy.
        assertTrue(cold.recoverFastSaves(path, File(external, "bad.zip")).isFailure)
        assertEquals(1, cold.recoverFastSaves(path, File(temp.root, "legacy.zip")).getOrThrow())
        assertTrue(cold.discardCorruptCopy(path).isFailure)
        assertTrue(legacy.exists())
        assertFalse(control.exists())
        cold.cleanupOrphanStagingAndRefresh()
        assertFalse(legacy.exists())
        assertTrue(control.isFile)
        assertEquals(2, meta().schemaVersion)
        assertEquals(slot, meta().conflicts.single().relPath)
        assertEquals("here", inside.readText())
        assertEquals("away", outside.readText())
    }

    @Test fun startupNormalizesLegacySourceAndChecksNamesSeparatelyAcrossVolumes() = runBlocking {
        import()
        val legacy = restoreLegacyManifest("$path/./")
        val externalSlot = File(external, "SAVE/SLOT.dat")
        assertTrue(externalSlot.parentFile!!.mkdir())
        assertTrue(outside.renameTo(externalSlot))
        assertTrue(outside.parentFile!!.delete())
        File(internal, "old?.dxvk-cache").writeText("transient")
        val next = manager()
        next.cleanupOrphanStagingAndRefresh()
        assertFalse(legacy.exists())
        assertEquals(path, meta().sourceDirPath)
        assertEquals(2, meta().schemaVersion)
        assertEquals(FastGameCopyPhase.READY, next.getStateForDir(path)?.phase)
        assertNotNull(next.resolveReadyExecutable(path, "game.exe"))
        assertTrue(next.discardCorruptCopy(path).isFailure)
        assertTrue(next.acquireSessionOccupancy(path, "legacy"))
        inside.change("play")
        assertTrue(next.markSessionPendingSync(path, "legacy"))
        assertEquals(1, next.syncModifiedFilesBackToExternal(path, sessionId = "legacy").getOrThrow().syncedFileCount)
        assertTrue(next.releaseSessionOccupancy(path, "legacy"))
        assertEquals("play", externalSlot.readText())
        assertFalse(outside.exists())
        manager().releaseFastCopy(path, { false }).getOrThrow()
        assertFalse(internal.exists())
        assertEquals("play", externalSlot.readText())
    }

    @Test fun inaccessibleLegacySourceKeepsRescueAndUnblocksDiscardAfterFailedRefresh() = runBlocking {
        import()
        val legacy = restoreLegacyManifest()
        val moved = File(temp.root, "offline")
        assertTrue(external.renameTo(moved))
        val logs = temp.newFolder("events")
        val next = FastGameStorageManager(root, { Long.MAX_VALUE }, logsDir = logs)
        next.refreshKnownExternalDirs(listOf(path))
        val state = checkNotNull(next.getStateForDir(path))
        assertEquals(FastGameCopyPhase.CORRUPT, state.phase)
        assertEquals("原游戏目录不存在或无法访问，高速副本已保留；可导出救援存档或直接丢弃高速副本", state.lastSyncErrorZh)
        assertTrue(legacy.isFile)
        assertTrue(File(logs, LauncherLogger.LOG_FILENAME).readLines().any {
            "[E/FastStorage]" in it && "Refresh/migrate failed for dirKey=$key" in it && "原游戏目录" in it
        })
        val rescue = File(temp.root, "rescue.zip")
        assertEquals(1, next.recoverFastSaves(path, rescue).getOrThrow())
        next.discardCorruptCopy(path).getOrThrow()
        assertNull(next.getStateForDir(path))
        assertFalse(internal.exists())
        assertFalse(control.exists())
        assertEquals("zero", File(moved, slot).readText())
        assertTrue(rescue.isFile)
    }

    @Test fun failedLegacyMigrationWithReadableSourceCanStillBeDiscarded() = runBlocking {
        import()
        restoreLegacyManifest()
        File(internal, "save/SLOT.dat").writeText("ambiguous")
        val next = manager()
        next.refreshKnownExternalDirs(listOf(path))
        assertEquals(FastGameCopyPhase.CORRUPT, next.getStateForDir(path)?.phase)
        assertTrue(next.getStateForDir(path)?.lastSyncErrorZh.orEmpty().contains("重名"))
        next.discardCorruptCopy(path).getOrThrow()
        assertFalse(internal.exists())
        assertEquals("zero", outside.readText())
    }

    @Test fun forceDiscardClearsOnlyThisCopyAndAllBackupSuffixesWithoutSyncOrLinkTraversal() = runBlocking {
        import()
        inside.change("here")
        outside.change("away")
        assertEquals(FastSyncOutcome.CONFLICTS_PENDING, sync().outcome)
        val backups = listOf(".$key.bak_old", "$key.bak", "$key.bak.2").map { name ->
            File(root, name).apply { mkdirs() }
        }
        val other = File(root, ".0000000000000000.bak_other").apply { mkdirs() }
        Files.createSymbolicLink(File(backups.first(), "linked").toPath(), external.toPath())
        Files.createSymbolicLink(File(internal, "linked").toPath(), outside.toPath())
        var called = false
        manager.forceDiscardFastCopy(path, { false }) { action ->
            called = true
            assertTrue(manager.isBusyForDir(path))
            assertTrue(manager.forceDiscardFastCopy(path, { false }).isFailure)
            assertTrue(internal.isDirectory)
            action()
            assertFalse(internal.exists())
        }.getOrThrow()
        assertTrue(called)
        assertNull(manager.getStateForDir(path))
        assertFalse(control.exists())
        assertTrue(backups.none(File::exists))
        assertTrue(other.isDirectory)
        assertEquals("away", outside.readText())
        assertEquals("MZ-test", File(external, "game.exe").readText())
        assertTrue(File(temp.root, "logs/launcher.log").readText().contains("Force-discarded fast copy dirKey=$key"))
    }

    @Test fun forceDiscardRequiresBothLocksAndAStillInactiveSession() = runBlocking {
        import()
        assertTrue(manager.acquireSessionOccupancy(path, "session"))
        assertTrue(manager.forceDiscardFastCopy(path, { false }).isFailure)
        assertTrue(manager.abortSessionOccupancy(path, "session"))
        assertTrue(manager.forceDiscardFastCopy(path, { true }).isFailure)
        assertTrue(manager.forceDiscardFastCopy(path, { false }) {}.isFailure)
        var active = false
        assertTrue(manager.forceDiscardFastCopy(path, { active }) { action ->
            active = true
            action()
        }.isFailure)
        assertTrue(inside.isFile && control.isFile)
        assertEquals("zero", outside.readText())
        manager.forceDiscardFastCopy(path, { false }).getOrThrow()
        assertFalse(internal.exists())
    }

    @Test fun forceDiscardRejectsSymlinkedRootsAndUnlinksOnlyTheControlLink() = runBlocking {
        import()
        val metaRoot = control.parentFile!!
        val savedMeta = File(temp.root, "saved-meta")
        assertTrue(metaRoot.renameTo(savedMeta))
        Files.createSymbolicLink(metaRoot.toPath(), external.toPath())
        assertTrue(manager.forceDiscardFastCopy(path, { false }).isFailure)
        assertTrue(inside.isFile)
        Files.delete(metaRoot.toPath())
        assertTrue(savedMeta.renameTo(metaRoot))
        val savedRoot = File(temp.root, "saved-root")
        assertTrue(root.renameTo(savedRoot))
        Files.createSymbolicLink(root.toPath(), external.toPath())
        assertTrue(manager.forceDiscardFastCopy(path, { false }).isFailure)
        assertTrue(control.isFile)
        Files.delete(root.toPath())
        assertTrue(savedRoot.renameTo(root))
        assertTrue(control.delete())
        Files.createSymbolicLink(control.toPath(), outside.toPath())
        manager.forceDiscardFastCopy(path, { false }).getOrThrow()
        assertFalse(Files.isSymbolicLink(control.toPath()))
        assertEquals("zero", outside.readText())
    }

    @Test fun corruptMetaAndTruncatedExecutableHaveReadOnlySalvageExit() = runBlocking {
        import()
        File(internal, "game.exe").writeText("")
        assertNull(manager.resolveReadyExecutable(path, "game.exe"))
        assertEquals(FastGameCopyPhase.CORRUPT, manager.getStateForDir(path)?.phase)
        assertEquals(1, manager.recoverFastSaves(path, File(temp.root, "exe.zip")).getOrThrow())
        control.writeText("bad")
        inside.change("held")
        listOf("game_d3d9.log", "Game_DXGI.log", "d3d11.log", "test.dxvk-cache", "alias.dll", "file.sys",
            "lib.ocx", "filter.ax", ".shiori_fast_meta.json").forEach { File(internal, it).writeText("ignore") }
        val secret = temp.newFile("nope")
        Files.createSymbolicLink(File(internal, "link").toPath(), secret.toPath())
        val zip = File(temp.root, "rescue.zip")
        assertTrue(manager.recoverFastSaves(path, File(external, "unsafe.zip")).isFailure)
        assertEquals(1, manager.recoverFastSaves(path, zip).getOrThrow())
        ZipFile(zip).use { z ->
            assertEquals(1, z.size())
            assertEquals("held", z.getInputStream(z.getEntry(slot)).bufferedReader().use { it.readText() })
        }
        assertEquals("zero", outside.readText())
        assertEquals("held", inside.readText())
        assertEquals("bad", control.readText())
        assertTrue(manager.discardCorruptCopy(path).isSuccess)
        assertFalse(internal.exists())
    }

    @Test fun normalizedNamesAndParentLinksFailBeforeAnyWrite() = runBlocking {
        import()
        inside.change("play")
        val local = File(internal, "Café.SAV").apply { writeText("local") }
        val remote = File(external, "cafe\u0301.sav").apply { writeText("other") }
        assertTrue(manager.syncModifiedFilesBackToExternal(path).isFailure)
        assertEquals("zero", outside.readText())
        assertEquals("local", local.readText())
        assertEquals("other", remote.readText())
        local.delete()
        remote.delete()
        val escape = temp.newFolder("escape")
        Files.createSymbolicLink(File(external, "link").toPath(), escape.toPath())
        File(internal, "link").mkdir()
        File(internal, "link/config.ini").writeText("hidden")
        assertTrue(manager.syncModifiedFilesBackToExternal(path).isFailure)
        assertFalse(File(escape, "config.ini").exists())
    }

    @Test fun refusesSourceMutationAndAmbiguousImportNames() = runBlocking {
        val file = File(external, "A.dat").apply { writeText("first") }
        val alias = File(external, "a.DAT").apply { writeText("second") }
        assertTrue(manager.importToFastStorage(path, { false }).isFailure)
        alias.delete()
        val result = manager.importToFastStorage(path, { false }) {
            if (it.copiedFiles == it.totalFiles) file.writeText("changed at completion")
        }
        assertTrue(result.isFailure)
        assertFalse(internal.exists())
        assertFalse(control.exists())
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun skippedLargeSaveRequiresExplicitStreamedWriteback() = runBlocking {
        import()
        val huge = File(internal, "save/large.sav")
        val size = FastGameStorageManager.MAX_SYNC_FILE_BYTES + 1
        RandomAccessFile(huge, "rw").use { it.setLength(size) }
        val result = sync()
        assertEquals(FastSyncOutcome.PARTIAL_LARGE_FILES, result.outcome)
        assertTrue(result.hasPendingIssues)
        assertEquals(listOf("save/large.sav"), result.skippedLargeFiles)
        assertEquals(internal, manager().resolveSaveSourceDir(path))
        assertTrue(manager.releaseFastCopy(path, { false }).isFailure)
        val streamed = manager.syncModifiedFilesBackToExternal(path, includeLargeFiles = true).getOrThrow()
        assertFalse(streamed.hasPendingIssues)
        assertEquals(size, streamed.syncedBytes)
        assertEquals(size, File(external, "save/large.sav").length())
        assertFalse(meta().sessionDirty)
        assertNotNull(meta().baselineFiles.getValue("save/large.sav").commonSha256)
    }

    @Test fun verifiedLargeExportReleasesCopyAndFailedExportKeepsIt() = runBlocking {
        import()
        val zip = File(temp.root, "big.zip")
        assertTrue(manager.exportLargeSavesAndRelease(path, zip, { false }).isFailure)
        assertTrue(internal.isDirectory)
        assertFalse(zip.exists())
        val huge = File(internal, "huge.bin")
        val size = FastGameStorageManager.MAX_SYNC_FILE_BYTES + 1
        RandomAccessFile(huge, "rw").use { it.setLength(size) }
        assertTrue(sync().hasPendingIssues)
        assertTrue(manager.exportLargeSavesAndRelease(path, File(internal, "bad.zip"), { false }).isFailure)
        assertTrue(huge.isFile)
        val result = manager.exportLargeSavesAndRelease(path, zip, { false }).getOrThrow()
        assertEquals(listOf("huge.bin"), result.exportedLargeFiles)
        assertFalse(result.hasPendingIssues)
        ZipFile(zip).use { assertEquals(size, it.getEntry("huge.bin").size) }
        assertFalse(internal.exists())
        assertFalse(File(external, "huge.bin").exists())
    }

    private suspend fun largeSave(name: String = "save/large.sav"): File {
        val large = File(internal, name)
        RandomAccessFile(large, "rw").use { it.setLength(FastGameStorageManager.MAX_SYNC_FILE_BYTES + 1) }
        assertTrue(name in sync().skippedLargeFiles)
        return large
    }

    @Test fun zipOnlyExportDoesNotReleaseOrWriteBackAndCannotAuthorizeChangedBytes() = runBlocking {
        import()
        val file = largeSave()
        inside.writeText("after sync")
        val zip = File(temp.root, "external.zip")
        val receipt = manager.exportLargeSavesToZip(path, zip) { false }.getOrThrow()
        assertTrue(receipt.verified)
        assertEquals(listOf("save/large.sav"), receipt.exportedLargeFiles)
        assertEquals("zero", outside.readText())
        assertTrue(meta().sessionDirty)
        assertTrue(file.isFile)
        val oldTime = file.lastModified()
        RandomAccessFile(file, "rw").use { it.write(7) }
        assertTrue(file.setLastModified(oldTime))
        assertTrue(manager.releaseFastCopy(path, receipt, { false }).isFailure)
        assertTrue(file.isFile)
        ZipFile(zip).use { assertEquals(file.length(), it.getEntry("save/large.sav").size) }
    }

    @Test fun streamExportVerifiesEveryEntryAndCentralDirectoryBeforeSeparateRelease() = runBlocking {
        import()
        val file = largeSave()
        largeSave("save/second.sav")
        val document = ByteArrayOutputStream()
        val output = { document.apply { reset() } }
        var opened = false
        assertTrue(manager.exportLargeSavesToStream(path, { opened = true; output() }) { true }.isFailure)
        assertFalse(opened)
        val unverified = manager.exportLargeSavesToStream(path, output) { false }.getOrThrow()
        assertFalse(unverified.verified)
        assertTrue(manager.releaseFastCopy(path, unverified, { false }).isFailure)
        for (cut in listOf(1, document.size() / 2)) {
            val broken = manager.exportLargeSavesToStream(path, output, {
                document.toByteArray().copyOf(document.size() - cut).inputStream()
            }) { false }
            assertTrue(broken.isFailure)
            assertTrue(file.isFile)
        }
        val receipt = manager.exportLargeSavesToStream(path, output, { document.toByteArray().inputStream() }) {
            false
        }.getOrThrow()
        assertTrue(receipt.verified)
        assertEquals(setOf("save/large.sav", "save/second.sav"), receipt.exportedLargeFiles.toSet())
        assertTrue(file.isFile)
        assertTrue(manager.releaseFastCopy(path, { false }).isFailure)
        assertTrue(manager.releaseFastCopy(path, receipt, { true }).isFailure)
        assertTrue(manager.releaseFastCopy(path, receipt, { false }).isSuccess)
        assertFalse(internal.exists())
    }

    @Test fun legacyDeleteFailureAfterUnlinkNeverTriggersCallerCleanupOfVerifiedZip() = runBlocking {
        import()
        val size = largeSave().length()
        val zip = File(temp.root, "only-copy.zip")
        val result = manager.exportLargeSavesAndRelease(path, zip, { false }) { unlink ->
            assertTrue(zip.isFile)
            unlink()
            error("maintenance release failed")
        }.onFailure { zip.delete() }.getOrThrow()
        assertEquals(FastSyncOutcome.FAILED, result.outcome)
        assertTrue(result.errorZh.orEmpty().contains("maintenance release failed"))
        assertEquals(listOf("save/large.sav"), result.exportedLargeFiles)
        assertFalse(internal.exists())
        ZipFile(zip).use { assertEquals(size, it.getEntry("save/large.sav").size) }
    }

    @Test fun importBlockSurfacesConcurrentConflictAndNeverReportsFalseSuccess() = runBlocking {
        import()
        val failure = runCatching {
            manager.withDirLockAndOptionalSync(path) { game ->
                assertEquals(internal, game)
                assertTrue(meta().sessionDirty)
                outside.change("sync")
                inside.change("play")
            }
        }.exceptionOrNull()
        assertTrue(failure is FastSavePendingException)
        assertEquals(slot, (failure as FastSavePendingException).syncResult.conflicts.single().relPath)
        assertEquals("sync", outside.readText())
        assertEquals("play", inside.readText())
    }

    @Test fun transientAndControlFilesNeverSyncAcrossDirectories() = runBlocking {
        import()
        val filter = listOf("game_D3D9.log", "game_dxgi.LOG", "unit_d3d11.log", "xx.exe", "xx.AX", "xx.dll",
            "test.ocx", "test.sys", ".SHIORI_control", ".manifest", "current.dxvk-cache")
        for (name in filter) File(inside.parentFile, name).writeText("ignored")
        assertEquals(0, sync().syncedFileCount)
        for (name in filter) assertFalse(File(outside.parentFile, name).exists())
    }

    @Test fun resourceRefreshKeepsStatFilterAndSaveChangesStillUseHashes() = runBlocking {
        val pack = File(external, "story.xp3")
        RandomAccessFile(pack, "rw").use { it.setLength(2_000_000) }
        import()
        RandomAccessFile(pack, "rw").use { it.setLength(2_000_001) }
        assertTrue(manager.acquireSessionOccupancy(path, "player"))
        assertEquals(pack.length(), File(internal, pack.name).length())
        assertNull(meta().baselineFiles.getValue(pack.name).commonSha256)
        inside.change("play")
        assertTrue(manager.markSessionPendingSync(path, "player"))
        assertEquals(1, manager.syncModifiedFilesBackToExternal(path, sessionId = "player").getOrThrow().syncedFileCount)
        assertTrue(manager.releaseSessionOccupancy(path, "player"))
        assertEquals("play", outside.readText())
        assertNull(meta().baselineFiles.getValue(pack.name).commonSha256)
    }

    @Test fun importAndLaunchStayExcludedThroughActualUnlink() = runBlocking {
        import()
        val result = manager.releaseFastCopy(path, { false }) { unlink ->
            assertFalse(manager.acquireSessionOccupancy(path, "before-unlink"))
            assertTrue(manager.importToFastStorage(path, { false }).isFailure)
            unlink()
            assertFalse(manager.acquireSessionOccupancy(path, "after-unlink"))
        }
        assertTrue(result.isSuccess)
        assertTrue(manager.acquireSessionOccupancy(path, "external"))
        assertTrue(manager.importToFastStorage(path, { false }).isFailure)
        assertTrue(manager.releaseSessionOccupancy(path, "external"))
    }

    @Test fun recoveryNeverReplacesExistingBackupOrFollowsControlLink() = runBlocking {
        import()
        val other = temp.newFile("earlier.zip").apply { writeText("earlier") }
        assertTrue(manager.recoverFastSaves(path, other).isFailure)
        assertEquals("earlier", other.readText())
        control.delete()
        Files.createSymbolicLink(control.toPath(), other.toPath())
        inside.change("play")
        assertTrue(manager.syncModifiedFilesBackToExternal(path).isFailure)
        assertEquals(FastGameCopyPhase.CORRUPT, manager.getStateForDir(path)?.phase)
        assertEquals("zero", outside.readText())
        assertEquals(1, manager.recoverFastSaves(path, File(temp.root, "latest.zip")).getOrThrow())
        assertTrue(manager.discardCorruptCopy(path).isSuccess)
        assertEquals("earlier", other.readText())
    }
}
