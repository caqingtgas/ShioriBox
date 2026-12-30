package io.github.caqingtgas.shioribox.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GameLibraryV5Test {
    private val app get() = RuntimeEnvironment.getApplication()
    private val work = GameEntryEntity("main", "Work", "work", "game.exe", "generic-win32", "Windows")
    private val web = work.copy(id = "web", executableName = "index.html")
    private val other = work.copy(id = "other", gameDirPath = "other")

    private fun repository(dao: GameEntryDao) = GameLibraryRepository(
        app.filesDir, app.getDir("lib", Context.MODE_PRIVATE).path, dao, ShioriRuntimeManager(app),
    )

    @Test fun migratesAnExistingV4DatabaseAndPreservesTheWholeRow() = runBlocking(Dispatchers.IO) {
        val name = "library-v4.db"
        app.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
            // The v4 table is deliberately independent of the current Room schema.
            old.execSQL(
                """
                CREATE TABLE games (
                  id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, gameDirPath TEXT NOT NULL,
                  executableName TEXT NOT NULL, engineId TEXT NOT NULL, engineDisplayName TEXT NOT NULL,
                  peArchitecture TEXT NOT NULL, requiresVcRedist INTEGER NOT NULL, selectedLocale TEXT NOT NULL,
                  recommendedLocale TEXT NOT NULL, wineRuntimeMode TEXT NOT NULL, rendererBackend TEXT NOT NULL,
                  vulkanDriverMode TEXT NOT NULL, translatorPreset TEXT NOT NULL, videoSafeMode INTEGER NOT NULL,
                  virtualDesktop INTEGER NOT NULL, resolution TEXT NOT NULL, detectedHookDllsJson TEXT NOT NULL,
                  disabledHookDllsJson TEXT NOT NULL, coverRelativePath TEXT, playTimeSeconds INTEGER NOT NULL,
                  lastPlayedEpochMs INTEGER NOT NULL, addedAtEpochMs INTEGER NOT NULL, lastExitCode INTEGER,
                  lastDiagnosisTitle TEXT, autoFitWindow INTEGER NOT NULL, extractedIconPath TEXT,
                  variantLabel TEXT NOT NULL, isPrimaryLaunch INTEGER NOT NULL, mountVirtualCdRom INTEGER NOT NULL DEFAULT 0,
                  rendererSource TEXT, wineRuntimeSource TEXT, virtualDesktopSource TEXT,
                  launchTrack TEXT NOT NULL DEFAULT 'AUTO', launchTrackSource TEXT NOT NULL DEFAULT 'AUTO', customCoverPath TEXT
                )
                """.trimIndent(),
            )
            old.execSQL(
                """
                INSERT INTO games VALUES (
                  'main','Work','work','game.exe','generic-win32','Windows','X86_32',0,'AUTO','JA_JP','WOW64_BOX64',
                  'WINED3D','AUTO','COMPATIBILITY',0,0,'1280x720','[]','[]',NULL,1234,5678,111,0,NULL,0,NULL,'',1,0,
                  'AUTO','AUTO','AUTO','AUTO','AUTO','covers/work.jpg'
                )
                """.trimIndent(),
            )
            old.version = 4
        }
        val db = Room.databaseBuilder(app, ShioriDatabase::class.java, name)
            .addMigrations(ShioriDatabase.MIGRATION_4_5).build()
        try {
            val migrated = checkNotNull(db.gameDao().getById(work.id))
            assertEquals(5, db.openHelper.readableDatabase.version)
            assertEquals("CTRL", migrated.fastForwardMode)
            assertEquals(
                work.copy(
                    playTimeSeconds = 1234, lastPlayedEpochMs = 5678, addedAtEpochMs = 111, lastExitCode = 0,
                    autoFitWindow = false, isPrimaryLaunch = true, customCoverPath = "covers/work.jpg",
                ),
                migrated,
            )
            db.gameDao().updateFastForwardMode(work.id, "unknown")
            assertEquals(FastForwardMode.CTRL, db.gameDao().getById(work.id)?.parsedFastForwardMode())
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }

    @Test fun perWorkModeSurvivesRescanReimportAndNewVariantsWithoutChangingOtherDirectories() =
        runBlocking(Dispatchers.IO) {
            val db = Room.inMemoryDatabaseBuilder(app, ShioriDatabase::class.java).build()
            try {
                val dao = db.gameDao()
                val repo = repository(dao)
                dao.importScans(listOf(work, web), makePrimary = true)
                dao.insert(other)
                repo.updateFastForwardMode(work.gameDirPath, FastForwardMode.SHIFT)
                val stale = work.copy(engineDisplayName = "Rescanned")
                val refreshed = checkNotNull(dao.refreshScan(stale))
                assertEquals("Rescanned", refreshed.engineDisplayName)
                assertEquals(FastForwardMode.SHIFT, refreshed.parsedFastForwardMode())
                val extra = work.copy(id = "extra", executableName = "extra.exe")
                dao.importScans(listOf(web, extra), makePrimary = true)
                val variants = dao.findByDirPath(work.gameDirPath)
                assertEquals(3, variants.size)
                assertTrue(variants.all { it.fastForwardMode == "SHIFT" })
                dao.updateFastForwardMode(web.id, "tab")
                assertEquals(FastForwardMode.TAB, dao.getById(web.id)?.parsedFastForwardMode())
                assertEquals(FastForwardMode.SHIFT, dao.getById(work.id)?.parsedFastForwardMode())
                assertEquals(FastForwardMode.CTRL, dao.getById(other.id)?.parsedFastForwardMode())
            } finally {
                db.close()
            }
        }

    @Test fun latestAsyncChoiceSurvivesCallerCancellationAndAnEarlierSlowWrite() = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, ShioriDatabase::class.java).build()
        val started = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        try {
            val dao = db.gameDao()
            dao.importScans(listOf(work, web), makePrimary = true)
            dao.insert(other)
            val slow = object : GameEntryDao by dao {
                override suspend fun updateFastForwardModeByDir(gameDirPath: String, mode: String) {
                    if (mode == "TAB") {
                        started.complete(Unit)
                        unblock.await()
                    }
                    dao.updateFastForwardModeByDir(gameDirPath, mode)
                    if (mode == "RAPID_TAP") saved.complete(Unit)
                }
            }
            val repo = repository(slow)
            withTimeout(5000L) {
                repo.persistFastForwardModeAsync(work.gameDirPath, FastForwardMode.TAB)
                started.await()
                launch {
                    repo.persistFastForwardModeAsync(work.gameDirPath, FastForwardMode.ENTER)
                    repo.persistFastForwardModeAsync(work.gameDirPath, FastForwardMode.RAPID_TAP)
                    cancel() // The Activity can be destroyed while the database writer is suspended.
                }.join()
                unblock.complete(Unit)
                saved.await()
            }
            assertEquals(listOf("RAPID_TAP", "RAPID_TAP"), dao.findByDirPath("work").map { it.fastForwardMode })
            assertEquals("CTRL", dao.getById(other.id)?.fastForwardMode)
        } finally {
            unblock.complete(Unit)
            db.close()
        }
    }
}
