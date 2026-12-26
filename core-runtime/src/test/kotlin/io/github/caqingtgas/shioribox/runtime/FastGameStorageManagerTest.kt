package io.github.caqingtgas.shioribox.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class FastGameStorageManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun computeDirKey_isDeterministic16LowercaseHex() {
        val dir = tempFolder.newFolder("sample_game")
        val k1 = FastGameStorageManager.computeDirKey(dir)
        val k2 = FastGameStorageManager.computeDirKey(File(dir, "./"))
        assertEquals(16, k1.length)
        assertTrue(k1.matches(Regex("^[0-9a-f]{16}$")))
        assertEquals(k1, k2)
    }

    @Test
    fun importToFastStorage_enforcesSpacePrecheckWithSafetyMargin() = runBlocking {
        val extDir = tempFolder.newFolder("ext_space")
        File(extDir, "game.exe").writeBytes(ByteArray(4096) { 1 })
        val fastRoot = tempFolder.newFolder("fast_root_space")

        val manager = FastGameStorageManager(
            fastGamesRoot = fastRoot,
            availableBytesProvider = { FastGameStorageManager.MIN_SAFETY_MARGIN_BYTES },
        )
        val res = manager.importToFastStorage(extDir.absolutePath, sessionActiveCheck = { false })
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()?.message.orEmpty().contains("可用空间不足"))
        assertNull(manager.resolveReadyFastDir(extDir.absolutePath))
        assertFalse(manager.isBusyForDir(extDir.absolutePath))
        assertTrue(fastRoot.listFiles().orEmpty().isEmpty())

        val tenGb = 10L * 1024 * 1024 * 1024
        assertEquals(tenGb / 10L, FastGameStorageManager.computeRequiredSafetyMarginBytes(tenGb))
    }

    @Test
    fun importSyncAndRelease_fullLifecycleAndZeroFalsePositiveDiff() = runBlocking {
        val extDir = tempFolder.newFolder("ext_lifecycle")
        File(extDir, "main.exe").writeBytes("MZ-main".toByteArray())
        File(extDir, "data").mkdirs()
        File(extDir, "data/pack.arc").writeBytes(ByteArray(2048) { 7 })
        File(extDir, "save").mkdirs()
        File(extDir, "save/slot01.dat").writeText("initial-save")
        val outsideSecret = tempFolder.newFile("outside_secret.txt").apply { writeText("secret") }
        Files.createSymbolicLink(File(extDir, "link_out.txt").toPath(), outsideSecret.toPath())

        val fastRoot = tempFolder.newFolder("fast_root_lifecycle")
        val manager = FastGameStorageManager(
            fastGamesRoot = fastRoot,
            availableBytesProvider = { 4L * 1024 * 1024 * 1024 },
        )

        val imported = manager.importToFastStorage(extDir.absolutePath, sessionActiveCheck = { false }).getOrThrow()
        assertEquals(FastGameCopyPhase.READY, imported.phase)
        assertEquals(3, imported.fileCount)
        val fastDir = manager.resolveReadyFastDir(extDir.absolutePath)
        assertNotNull(fastDir)
        assertFalse(File(fastDir!!, "link_out.txt").exists())
        assertTrue(File(fastDir, FastGameStorageManager.META_FILENAME).isFile)

        // Immediate sync after import must see 0 dirty files (post-copy baseline match)
        val idleSync = manager.syncModifiedFilesBackToExternal(extDir.absolutePath).getOrThrow()
        assertEquals(0, idleSync.syncedFileCount)

        // Simulate in-game save modification, new save slot, and transient renderer log
        val save1 = File(fastDir, "save/slot01.dat")
        save1.writeText("chapter-03-progress")
        save1.setLastModified(System.currentTimeMillis() + 5_000L)
        File(fastDir, "save/slot02.dat").writeText("new-slot")
        File(fastDir, "d3d9.log").writeText("transient-dxvk-log")
        File(fastDir, "game.dxvk-cache").writeText("transient-cache")

        val exitSync = manager.syncModifiedFilesBackToExternal(extDir.absolutePath).getOrThrow()
        assertEquals(2, exitSync.syncedFileCount)
        assertEquals("chapter-03-progress", File(extDir, "save/slot01.dat").readText())
        assertEquals("new-slot", File(extDir, "save/slot02.dat").readText())
        assertFalse(File(extDir, "d3d9.log").exists())
        assertFalse(File(extDir, "game.dxvk-cache").exists())
        assertEquals(0, manager.syncModifiedFilesBackToExternal(extDir.absolutePath).getOrThrow().syncedFileCount)

        // Release must execute unlink INSIDE deleteRunner after forced writeback
        File(fastDir, "save/slot03.dat").writeText("final-before-release")
        var existedBeforeRunnerAction = false
        var existedAfterRunnerAction = true
        val releaseRes = manager.releaseFastCopy(
            externalDirPath = extDir.absolutePath,
            sessionActiveCheck = { false },
            deleteRunner = { deleteAction ->
                existedBeforeRunnerAction = fastDir.exists()
                deleteAction()
                existedAfterRunnerAction = fastDir.exists()
            },
        ).getOrThrow()
        assertTrue(existedBeforeRunnerAction)
        assertFalse(existedAfterRunnerAction)
        assertEquals(1, releaseRes.syncedFileCount)
        assertEquals("final-before-release", File(extDir, "save/slot03.dat").readText())
        assertFalse(fastDir.exists())
        assertNull(manager.resolveReadyFastDir(extDir.absolutePath))
        assertTrue(File(extDir, "data/pack.arc").isFile)
    }

    @Test
    fun releaseAbortsWhenModifiedFileExceeds32MiBOrMetaMissingOrCorrupt() = runBlocking {
        val extDir = tempFolder.newFolder("ext_large_skip")
        File(extDir, "game.exe").writeText("exe-bytes")
        val fastRoot = tempFolder.newFolder("fast_root_large_skip")
        val manager = FastGameStorageManager(
            fastGamesRoot = fastRoot,
            availableBytesProvider = { 4L * 1024 * 1024 * 1024 },
        )
        manager.importToFastStorage(extDir.absolutePath, sessionActiveCheck = { false }).getOrThrow()
        val fastDir = manager.resolveReadyFastDir(extDir.absolutePath)!!

        // 1) A newly modified file > 32 MiB must NOT be silently deleted on release,
        //    AND retrying sync must keep lastSyncErrorZh (never falsely clear the warning!)
        val hugeSave = File(fastDir, "huge_state.bin")
        RandomAccessFile(hugeSave, "rw").use { raf ->
            raf.setLength(FastGameStorageManager.MAX_SYNC_FILE_BYTES + 4096L)
        }
        val releaseLarge = manager.releaseFastCopy(extDir.absolutePath, sessionActiveCheck = { false })
        assertTrue(releaseLarge.isFailure)
        assertTrue(releaseLarge.exceptionOrNull()?.message.orEmpty().contains("32 MiB"))
        assertTrue(fastDir.isDirectory)
        assertTrue(hugeSave.isFile)
        assertFalse(manager.isBusyForDir(extDir.absolutePath))
        assertNotNull(manager.getStateForDir(extDir.absolutePath)?.lastSyncErrorZh)

        val retryWhileHugeRemains = manager.syncModifiedFilesBackToExternal(extDir.absolutePath).getOrThrow()
        assertEquals(listOf("huge_state.bin"), retryWhileHugeRemains.skippedLargeFiles)
        assertNotNull(
            "Warning must remain persisted while >32 MiB modified file is still unsynced",
            manager.getStateForDir(extDir.absolutePath)?.lastSyncErrorZh,
        )
        assertTrue(hugeSave.delete())

        // 2) Corrupt or missing manifest must REFUSE deletion, surface CORRUPT across restarts,
        //    and keep internal copy intact without rewriting the bad manifest
        val metaFile = File(fastDir, FastGameStorageManager.META_FILENAME)
        metaFile.writeText("{not-valid-json")
        val releaseCorrupt = manager.releaseFastCopy(extDir.absolutePath, sessionActiveCheck = { false })
        assertTrue(releaseCorrupt.isFailure)
        assertTrue(fastDir.isDirectory)
        assertTrue(File(fastDir, "game.exe").isFile)
        assertEquals(FastGameCopyPhase.CORRUPT, manager.getStateForDir(extDir.absolutePath)?.phase)
        assertEquals("{not-valid-json", metaFile.readText())

        val reloadedCorrupt = FastGameStorageManager(fastRoot) { 4L * 1024 * 1024 * 1024 }
        reloadedCorrupt.cleanupOrphanStagingAndRefresh()
        reloadedCorrupt.refreshKnownExternalDirs(listOf(extDir.absolutePath))
        assertEquals(FastGameCopyPhase.CORRUPT, reloadedCorrupt.getStateForDir(extDir.absolutePath)?.phase)
        assertNotNull(reloadedCorrupt.getStateForDir(extDir.absolutePath)?.lastSyncErrorZh)

        assertTrue(metaFile.delete())
        val releaseMissing = reloadedCorrupt.releaseFastCopy(extDir.absolutePath, sessionActiveCheck = { false })
        assertTrue(releaseMissing.isFailure)
        assertTrue(fastDir.isDirectory)
        assertEquals(FastGameCopyPhase.CORRUPT, reloadedCorrupt.getStateForDir(extDir.absolutePath)?.phase)
    }

    @Test
    fun syncAndReleaseRejectMismatchedSourceDirPathInManifest() = runBlocking {
        val extA = tempFolder.newFolder("ext_game_a")
        val extB = tempFolder.newFolder("ext_game_b")
        File(extA, "a.exe").writeText("game-a")
        File(extB, "b.exe").writeText("game-b")
        val fastRoot = tempFolder.newFolder("fast_root_mismatch")
        val manager = FastGameStorageManager(
            fastGamesRoot = fastRoot,
            availableBytesProvider = { 4L * 1024 * 1024 * 1024 },
        )
        manager.importToFastStorage(extA.absolutePath, sessionActiveCheck = { false }).getOrThrow()
        val fastDirA = manager.resolveReadyFastDir(extA.absolutePath)!!
        File(fastDirA, "save_a.dat").writeText("from-a")

        // Tamper manifest sourceDirPath to point to extB
        val metaFile = File(fastDirA, FastGameStorageManager.META_FILENAME)
        metaFile.writeText(metaFile.readText().replace(extA.canonicalPath, extB.canonicalPath))

        val syncRes = manager.syncModifiedFilesBackToExternal(extA.absolutePath)
        assertTrue(syncRes.isFailure)
        assertFalse("Must never write into mismatched external directory B", File(extB, "save_a.dat").exists())
        assertFalse(File(extA, "save_a.dat").exists())

        val releaseRes = manager.releaseFastCopy(extA.absolutePath, sessionActiveCheck = { false })
        assertTrue(releaseRes.isFailure)
        assertTrue(fastDirA.isDirectory)
    }

    @Test
    fun coldStartRecoversBakDirectoryWhenPrimaryWasLostMidSwap() = runBlocking {
        val extDir = tempFolder.newFolder("ext_bak_recovery")
        File(extDir, "game.exe").writeText("exe")
        val fastRoot = tempFolder.newFolder("fast_root_bak_recovery")
        val manager = FastGameStorageManager(
            fastGamesRoot = fastRoot,
            availableBytesProvider = { 4L * 1024 * 1024 * 1024 },
        )
        manager.importToFastStorage(extDir.absolutePath, sessionActiveCheck = { false }).getOrThrow()
        val dirKey = FastGameStorageManager.computeDirKey(extDir)
        val primary = File(fastRoot, dirKey)
        File(primary, "unsynced_save.dat").writeText("precious-save")

        // Simulate crash right after primary -> .bak rename and before staging -> primary rename
        val bakDir = File(fastRoot, ".$dirKey.bak_1234abcd")
        assertTrue(primary.renameTo(bakDir))
        val stagingDir = File(fastRoot, ".$dirKey.staging_deadbeef").apply { mkdirs() }
        File(stagingDir, "partial.bin").writeText("incomplete")

        val reloaded = FastGameStorageManager(fastRoot) { 4L * 1024 * 1024 * 1024 }
        reloaded.cleanupOrphanStagingAndRefresh()

        assertFalse("Staging should be cleaned", stagingDir.exists())
        assertTrue("Backup must be restored to primary dirKey", primary.isDirectory)
        assertEquals("precious-save", File(primary, "unsynced_save.dat").readText())
        assertNotNull(reloaded.resolveReadyFastDir(extDir.absolutePath))
    }

    @Test
    fun syncFailure_persistsErrorNeverSticksInSyncingAndAbortsRelease() = runBlocking {
        val extDir = tempFolder.newFolder("ext_unwritable")
        File(extDir, "game.exe").writeText("exe")
        val fastRoot = tempFolder.newFolder("fast_root_unwritable")
        val manager = FastGameStorageManager(
            fastGamesRoot = fastRoot,
            availableBytesProvider = { 4L * 1024 * 1024 * 1024 },
        )
        manager.importToFastStorage(extDir.absolutePath, sessionActiveCheck = { false }).getOrThrow()
        val fastDir = manager.resolveReadyFastDir(extDir.absolutePath)!!
        File(fastDir, "new_save.sav").writeText("important-progress")

        assertTrue(extDir.deleteRecursively())

        val releaseFail = manager.releaseFastCopy(extDir.absolutePath, sessionActiveCheck = { false })
        assertTrue(releaseFail.isFailure)
        assertTrue(fastDir.isDirectory)
        assertEquals("important-progress", File(fastDir, "new_save.sav").readText())
        val afterFail = manager.getStateForDir(extDir.absolutePath)
        assertEquals(FastGameCopyPhase.READY, afterFail?.phase)
        assertFalse(manager.isBusyForDir(extDir.absolutePath))
        assertNotNull(afterFail?.lastSyncErrorZh)

        val reloaded = FastGameStorageManager(fastRoot) { 4L * 1024 * 1024 * 1024 }
        reloaded.cleanupOrphanStagingAndRefresh()
        assertNotNull(reloaded.getStateForDir(extDir.absolutePath)?.lastSyncErrorZh)

        assertTrue(extDir.mkdirs())
        val retry = reloaded.syncModifiedFilesBackToExternal(extDir.absolutePath).getOrThrow()
        assertEquals(1, retry.syncedFileCount)
        assertEquals("important-progress", File(extDir, "new_save.sav").readText())
        assertNull(reloaded.getStateForDir(extDir.absolutePath)?.lastSyncErrorZh)
        assertEquals(FastGameCopyPhase.READY, reloaded.getStateForDir(extDir.absolutePath)?.phase)
    }

    @Test
    fun resolveReadyExecutable_rejectsZeroByteTruncatedOrUnbaselinedExeAndNeverOverwritesExternalExeOnRelease() = runBlocking {
        val extDir = tempFolder.newFolder("ext_exe_check")
        val originalExeBytes = "MZ-full-executable-payload".toByteArray()
        File(extDir, "game.exe").writeBytes(originalExeBytes)
        val fastRoot = tempFolder.newFolder("fast_root_exe_check")
        val manager = FastGameStorageManager(
            fastGamesRoot = fastRoot,
            availableBytesProvider = { 4L * 1024 * 1024 * 1024 },
        )
        manager.importToFastStorage(extDir.absolutePath, sessionActiveCheck = { false }).getOrThrow()
        assertNotNull(manager.resolveReadyExecutable(extDir.absolutePath, "game.exe"))

        val fastDir = manager.resolveReadyFastDir(extDir.absolutePath)!!
        File(fastDir, "save.dat").writeText("keep-me")

        // Unbaselined exe dropped in fastDir must NOT pass baseline verification
        File(fastDir, "untracked.exe").writeBytes("MZ-new".toByteArray())
        assertNull(manager.resolveReadyExecutable(extDir.absolutePath, "untracked.exe"))

        // Truncate fast exe -> resolveReadyExecutable returns null (falls back to external),
        // AND subsequent sync/release must NEVER overwrite the pristine external game.exe,
        // while still writing back save.dat cleanly!
        File(fastDir, "game.exe").writeBytes(ByteArray(0))
        assertNull(manager.resolveReadyExecutable(extDir.absolutePath, "game.exe"))
        assertTrue(fastDir.isDirectory)
        assertEquals("keep-me", File(fastDir, "save.dat").readText())

        File(fastDir, "game.exe").writeBytes("MZ-short".toByteArray())
        assertNull(manager.resolveReadyExecutable(extDir.absolutePath, "game.exe"))

        val releaseRes = manager.releaseFastCopy(extDir.absolutePath, sessionActiveCheck = { false }).getOrThrow()
        assertEquals(1, releaseRes.syncedFileCount)
        assertEquals("keep-me", File(extDir, "save.dat").readText())
        assertTrue(
            "Original external game.exe must NEVER be overwritten by corrupted internal binary",
            File(extDir, "game.exe").readBytes().contentEquals(originalExeBytes),
        )
        assertFalse("Untracked .exe must never be written back to external dir", File(extDir, "untracked.exe").exists())
    }

    @Test
    fun importMidCopySessionActiveAndCancel_restoreStateAndCleanStaging() = runBlocking {
        val extDir = tempFolder.newFolder("ext_cancel")
        for (i in 0 until 6) {
            File(extDir, "part_$i.bin").writeBytes(ByteArray(1_500_000) { i.toByte() })
        }
        val fastRoot = tempFolder.newFolder("fast_root_cancel")
        val orphan = File(fastRoot, ".deadbeef01234567.staging_abcd1234").apply { mkdirs() }
        File(orphan, "partial.bin").writeText("junk")

        val manager = FastGameStorageManager(
            fastGamesRoot = fastRoot,
            availableBytesProvider = { 4L * 1024 * 1024 * 1024 },
        )
        assertEquals(1, manager.cleanupOrphanStagingAndRefresh())
        assertFalse(orphan.exists())

        // Session becomes active during copy -> must abort cleanly and NEVER stay stuck in COPYING
        val sessionStarted = AtomicBoolean(false)
        val raceRes = manager.importToFastStorage(
            externalDirPath = extDir.absolutePath,
            sessionActiveCheck = { sessionStarted.get() },
            onProgress = { p ->
                if (p.copiedBytes > 0L) sessionStarted.set(true)
            },
        )
        assertTrue(raceRes.isFailure)
        assertFalse(manager.isBusyForDir(extDir.absolutePath))
        assertNull(manager.getStateForDir(extDir.absolutePath))
        assertTrue(fastRoot.listFiles().orEmpty().none { it.name.contains(".staging") })

        // Cooperative cancellation mid-copy -> cleans staging and restores idle state
        var cancelled = false
        val job = launch {
            try {
                manager.importToFastStorage(
                    externalDirPath = extDir.absolutePath,
                    sessionActiveCheck = { false },
                    onProgress = { p ->
                        if (p.copiedBytes > 0L) {
                            cancel(CancellationException("user cancelled"))
                        }
                    },
                )
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        job.join()
        assertTrue(cancelled)
        assertFalse(manager.isBusyForDir(extDir.absolutePath))
        assertNull(manager.resolveReadyFastDir(extDir.absolutePath))
        assertTrue(fastRoot.listFiles().orEmpty().none { it.name.contains(".staging") })
    }

    @Test
    fun fullPrefixInitAndOrchestrator_preserveUnmanagedExternalFDrive() = runBlocking {
        val filesDir = tempFolder.newFolder("files_dir_prefix_f")
        val cacheDir = tempFolder.newFolder("cache_dir_prefix_f")
        val manager = ShioriRuntimeManager(filesDir = filesDir, cacheDir = cacheDir)

        // Minimal Wine root & existing prefix files so initializePrefixIfNeeded runs through step 3 cleanly
        val imageFs = manager.getImageFsRoot().apply { mkdirs() }
        val wineRoot = manager.getWineRoot(isArm64Ec = false)
        File(wineRoot, "bin").mkdirs()
        File(wineRoot, "bin/wine").apply { writeText("fake-wine"); setExecutable(true) }
        File(wineRoot, "lib/wine/x86_64-windows").mkdirs()
        File(wineRoot, "lib/wine/i386-windows").mkdirs()
        val winePrefix = File(manager.getPrefixDir(), ".wine")
        File(winePrefix, "drive_c/windows/system32").mkdirs()
        File(winePrefix, "drive_c/windows/syswow64").mkdirs()
        File(winePrefix, "drive_c/windows/Fonts").mkdirs()
        File(winePrefix, "drive_c/windows/system32/locale.nls").writeBytes(ByteArray(32))
        File(winePrefix, ".update-timestamp").writeText("1")
        File(winePrefix, "system.reg").writeText("WINE REGISTRY Version 2\n" + "a".repeat(110_000))
        File(winePrefix, "user.reg").writeText("WINE REGISTRY Version 2\n")

        // Pre-create an unmanaged external dosdevices/f: symlink pointing elsewhere
        val dosdevices = File(winePrefix, "dosdevices").apply { mkdirs() }
        val customTarget = tempFolder.newFolder("user_custom_f").canonicalFile
        val fLink = File(dosdevices, "f:").toPath()
        Files.createSymbolicLink(fLink, customTarget.toPath())

        val initRes = manager.initializePrefixIfNeeded {}
        assertTrue("Prefix init should succeed: ${initRes.exceptionOrNull()}", initRes.isSuccess)
        assertTrue(Files.isSymbolicLink(fLink))
        assertEquals(
            "initializePrefixIfNeeded must NOT overwrite unmanaged external dosdevices/f:",
            customTarget.path,
            Files.readSymbolicLink(fLink).toString(),
        )
        assertFalse(
            "Launch helper must also preserve unmanaged external dosdevices/f: and return false",
            ShioriLaunchOrchestrator.ensureFastGamesDriveLink(
                manager.getPrefixDir(),
                winePrefix,
                manager.getFastGamesDir(),
            ),
        )
        assertEquals(customTarget.path, Files.readSymbolicLink(fLink).toString())
    }

    @Test
    fun windowsDosPathAndManagedFastDriveLink_mapShortFDrive() {
        val extRoot = tempFolder.newFolder("ext_root").canonicalFile
        val fastRoot = tempFolder.newFolder("fast_root_dos").canonicalFile
        val fastExe = File(fastRoot, "0123456789abcdef/game.exe")
        val extExe = File(extRoot, "Novel/game.exe")
        val otherExe = File("/tmp/other/game.exe")

        assertEquals(
            "F:\\0123456789abcdef\\game.exe",
            ShioriLaunchOrchestrator.toWindowsDosPath(fastExe, extRoot, fastRoot),
        )
        assertEquals(
            "D:\\Novel\\game.exe",
            ShioriLaunchOrchestrator.toWindowsDosPath(extExe, extRoot, fastRoot),
        )
        assertEquals(
            "Z:\\tmp\\other\\game.exe",
            ShioriLaunchOrchestrator.toWindowsDosPath(otherExe, extRoot, fastRoot),
        )
        assertEquals("FAST_INTERNAL(F:)", ShioriLaunchOrchestrator.storageModeLabelForDosPath("F:\\0123456789abcdef\\game.exe"))
        assertEquals("EXTERNAL_FUSE(D:)", ShioriLaunchOrchestrator.storageModeLabelForDosPath("D:\\Novel\\game.exe"))
        assertEquals("OTHER(Z:)", ShioriLaunchOrchestrator.storageModeLabelForDosPath("Z:\\data\\user\\0\\game.exe"))

        val prefixRoot = tempFolder.newFolder("prefix_root")
        val winePrefix = File(prefixRoot, ".wine").apply { mkdirs() }
        assertTrue(ShioriLaunchOrchestrator.ensureFastGamesDriveLink(prefixRoot, winePrefix, fastRoot))
        val fLink = File(winePrefix, "dosdevices/f:").toPath()
        assertTrue(Files.isSymbolicLink(fLink))
        assertEquals(fastRoot.path, Files.readSymbolicLink(fLink).toString())
        assertTrue(ShioriLaunchOrchestrator.ensureFastGamesDriveLink(prefixRoot, winePrefix, fastRoot))
    }
}
