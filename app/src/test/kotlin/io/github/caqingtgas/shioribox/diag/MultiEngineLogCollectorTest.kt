package io.github.caqingtgas.shioribox.diag

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class MultiEngineLogCollectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun collectsUnityKirikiriRenpyWebDxvkAndBepInExLogsAndFiltersStaleUnity() {
        val prefixDir = tempFolder.newFolder("prefix")
        val gameDir = tempFolder.newFolder("sample_game")
        val now = System.currentTimeMillis()
        val sessionStart = now - 5_000L

        // Fresh Unity product (matches current session)
        val freshUnity = File(prefixDir, ".wine/drive_c/users/xuser/AppData/LocalLow/DemoVendor/DemoTitle").apply {
            mkdirs()
        }
        File(freshUnity, "Player.log").apply {
            writeText("Unity player log current session\n", Charsets.UTF_8)
            setLastModified(now)
        }
        File(freshUnity, "Player-prev.log").apply {
            writeText("Unity player prev log\n", Charsets.UTF_8)
            setLastModified(now - 60_000L)
        }

        // Old unrelated Unity product (must be skipped when sessionStartEpochMs > 0)
        val oldUnity = File(prefixDir, ".wine/drive_c/users/xuser/AppData/LocalLow/OldVendor/OldTitle").apply {
            mkdirs()
        }
        File(oldUnity, "Player.log").apply {
            writeText("Old unrelated unity game\n", Charsets.UTF_8)
            setLastModified(now - 3_600_000L)
        }

        // KiriKiri, Ren'Py, NW.js, DXVK/hooks, BepInEx
        File(gameDir, "krkr.console.log").writeText("krkr init ok\n", Charsets.UTF_8)
        File(gameDir, "savedata").apply { mkdirs() }
        File(gameDir, "savedata/engine.log").writeText("savedata log\n", Charsets.UTF_8)
        File(gameDir, "traceback.txt").writeText("RenPy traceback\n", Charsets.UTF_8)
        File(gameDir, "debug.log").writeText("nwjs debug line\n", Charsets.UTF_8)
        File(gameDir, "game_d3d11.log").writeText("dxvk d3d11 line\n", Charsets.UTF_8)
        File(gameDir, "hook_chs.log").writeText("hook patch loaded\n", Charsets.UTF_8)
        File(gameDir, "universal_patch.log").writeText("universal patch ok\n", Charsets.UTF_8)
        File(gameDir, "BepInEx").apply { mkdirs() }
        File(gameDir, "BepInEx/LogOutput.log").writeText("bepinex loaded\n", Charsets.UTF_8)

        val logs = MultiEngineLogCollector.collectEngineLogs(gameDir, prefixDir, sessionStart)

        assertTrue(logs.keys.any { it.contains("DemoVendor_DemoTitle/Player.log") })
        assertTrue(logs.keys.any { it.contains("DemoVendor_DemoTitle/Player-prev.log") })
        assertFalse(logs.keys.any { it.contains("OldVendor_OldTitle") })
        assertTrue(logs.keys.any { it.endsWith("krkr.console.log") })
        assertTrue(logs.keys.any { it.endsWith("savedata_engine.log") })
        assertTrue(logs.keys.any { it.endsWith("traceback.txt") })
        assertTrue(logs.keys.any { it.endsWith("debug.log") })
        assertTrue(logs.keys.any { it.endsWith("game_d3d11.log") })
        assertTrue(logs.keys.any { it.endsWith("hook_chs.log") })
        assertTrue(logs.keys.any { it.endsWith("universal_patch.log") })
        assertTrue(logs.keys.any { it == "bepinex/LogOutput.log" })
    }

    @Test
    fun neverFollowsSymlinksAndTruncatesOversizedSingleFile() {
        val prefixDir = tempFolder.newFolder("prefix_sym")
        val gameDir = tempFolder.newFolder("game_sym")
        val outsideSecret = tempFolder.newFile("outside_secret.txt").apply {
            writeText("DO_NOT_READ_OUTSIDE_SECRET\n", Charsets.UTF_8)
        }
        val outsideDir = tempFolder.newFolder("outside_savedata")
        File(outsideDir, "secret.log").writeText("OUTSIDE_DIR_SECRET\n", Charsets.UTF_8)

        val symlinkCreated = runCatching {
            Files.createSymbolicLink(File(gameDir, "traceback.txt").toPath(), outsideSecret.toPath())
            Files.createSymbolicLink(File(gameDir, "savedata").toPath(), outsideDir.toPath())
            true
        }.getOrDefault(false)

        // Create an oversized 400 KiB file (> 256 KiB single file limit) with distinct tail marker.
        val oversized = File(gameDir, "krkr.console.log")
        val body = "A".repeat(380 * 1024) + "\nTAIL_SENTINEL_MARKER_2026\n"
        oversized.writeText(body, Charsets.UTF_8)

        val logs = MultiEngineLogCollector.collectEngineLogs(gameDir, prefixDir, 0L)
        if (symlinkCreated) {
            assertFalse(logs.values.any { it.contains("DO_NOT_READ_OUTSIDE_SECRET") })
            assertFalse(logs.values.any { it.contains("OUTSIDE_DIR_SECRET") })
        }

        val krkrKey = logs.keys.first { it.endsWith("krkr.console.log") }
        val krkrText = logs.getValue(krkrKey)
        assertTrue(krkrText.contains("TAIL_SENTINEL_MARKER_2026"))
        assertTrue(krkrText.contains("truncated"))
        assertTrue(krkrText.toByteArray(Charsets.UTF_8).size <= MultiEngineLogCollector.MAX_SINGLE_FILE_BYTES)
    }

    @Test
    fun enforcesTotalBudgetAcrossManyLargeEngineLogs() {
        val prefixDir = tempFolder.newFolder("prefix_budget")
        val gameDir = tempFolder.newFolder("game_budget")
        val bigPayload = "X".repeat(300 * 1024)

        for (i in 1..12) {
            File(gameDir, "dxvk_$i.log").writeText("$bigPayload\nEND_$i\n", Charsets.UTF_8)
        }

        val logs = MultiEngineLogCollector.collectEngineLogs(gameDir, prefixDir, 0L)
        val totalBytes = logs.values.sumOf { it.toByteArray(Charsets.UTF_8).size }
        assertTrue("Total bytes $totalBytes exceeded 2 MiB budget", totalBytes <= MultiEngineLogCollector.MAX_TOTAL_BYTES)
        assertTrue(logs.isNotEmpty())
    }

    @Test
    fun shallowDirectoryManifestIsSortedBoundedAndSkipsDeepAssets() {
        val gameDir = tempFolder.newFolder("manifest_game")
        File(gameDir, "Game.exe").writeBytes(ByteArray(128))
        File(gameDir, "alpha.dll").writeBytes(ByteArray(64))
        val dataDir = File(gameDir, "data").apply { mkdirs() }
        File(dataDir, "script.xp3").writeBytes(ByteArray(32))
        val deepDir = File(dataDir, "deep_assets").apply { mkdirs() }
        File(deepDir, "cg_0001.png").writeBytes(ByteArray(16))

        val manifest = MultiEngineLogCollector.collectShallowDirectoryManifest(gameDir, maxEntries = 50)
        assertTrue(manifest.contains("Game.exe (128 B)"))
        assertTrue(manifest.contains("alpha.dll (64 B)"))
        assertTrue(manifest.contains("data/"))
        assertTrue(manifest.contains("  data/script.xp3 (32 B)"))
        assertTrue(manifest.contains("  data/deep_assets/"))
        // Must NOT descend into depth=2 asset files.
        assertFalse(manifest.contains("cg_0001.png"))
    }
}
