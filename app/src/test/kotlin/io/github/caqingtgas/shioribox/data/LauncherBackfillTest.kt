package io.github.caqingtgas.shioribox.data

import android.app.Application
import androidx.room.Room
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun startupAndRescanRespectTheLatestRuntimeSourceInRoom() = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShioriDatabase::class.java).build()
        try {
            val dao = db.gameDao()
            val inspector = GameInspector(temp.root, dao, { "" }, { temp.root })
            val dir = temp.newFolder("work")
            val pe = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(0, 0x5a4d).putInt(0x3c, 0x80).putInt(0x80, 0x4550)
                .putShort(0x84, 0x014c).putShort(0x86, 1).putShort(0x94, 224)
                .putShort(0x98, 0x010b).putInt(0x98 + 60, 512).array()
            val exe = File(dir, "novel_cn.exe").apply { writeBytes(pe) }
            File(dir, "support.dll").writeText("fixture")
            val original = inspector.importEntries(dir, listOf(exe), true, true).single()
            assertEquals(WineRuntimeMode.WOW64_BOX64, original.parsedWineRuntime())
            File(dir, "novel.exe").writeBytes(pe.copyOf(2048))
            inspector.refreshOnStartup()
            val updated = checkNotNull(dao.getById(original.id))
            assertEquals(WineRuntimeMode.ARM64EC_FEX, updated.parsedWineRuntime())
            assertEquals(ConfigValueSource.AUTO, updated.parsedWineRuntimeSource())

            // A stale AUTO row from before the manual change must not overwrite it on rescan.
            dao.updateWineRuntime(original.id, WineRuntimeMode.WOW64_BOX64.name)
            val manual = checkNotNull(inspector.rescan(original))
            assertEquals(WineRuntimeMode.WOW64_BOX64, manual.parsedWineRuntime())
            assertEquals(ConfigValueSource.MANUAL, manual.parsedWineRuntimeSource())
        } finally {
            db.close()
        }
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
