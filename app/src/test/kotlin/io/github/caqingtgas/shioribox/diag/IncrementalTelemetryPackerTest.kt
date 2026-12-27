package io.github.caqingtgas.shioribox.diag

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.zip.ZipFile

class IncrementalTelemetryPackerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun packsOnlyCurrentSessionLogsAndPreservesBinaryCanvasAndSha256() {
        val logsDir = tempFolder.newFolder("logs")
        val outDir = tempFolder.newFolder("out")

        // Create current session logs AND an unrelated older session log in the same folder.
        val curSessionLog = File(logsDir, "session_cur12345.log").apply { writeText("current session output\n") }
        val curWineserverLog = File(logsDir, "session_cur12345_wineserver.log").apply { writeText("wineserver ok\n") }
        val curXserverLog = File(logsDir, "xserver_cur12345.log").apply { writeText("xserver mapped\n") }
        val curVulkanLog = File(logsDir, "vulkan_wrapper_cur12345.log").apply { writeText("vk swapchain ok\n") }
        val launcherLog = File(logsDir, "launcher.log").apply { writeText("launcher ready\n") }
        File(logsDir, "session_old99999.log").writeText("OLD_SESSION_MUST_NOT_BE_PACKED\n")

        // Binary JPEG-like byte sequence including non-UTF8 bytes (0xFF, 0xD8, 0x00, 0x80, 0xFE, 0xD9).
        val fakeJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x80.toByte(),
            0xFE.toByte(), 0xA5.toByte(), 0xFF.toByte(), 0xD9.toByte(),
        )

        val outZip = File(outDir, "bundle_cur12345.zip")
        val packed = IncrementalTelemetryPacker.pack(
            input = TelemetryBundleInput(
                bundleId = "exit_1700000000_cur12345_ab12",
                sessionId = "cur12345-uuid",
                trigger = "session_exit",
                metadataJson = """{"app":"ShioriBox","trigger":"session_exit"}""",
                sessionLogFile = curSessionLog,
                wineserverLogFile = curWineserverLog,
                xserverLogFile = curXserverLog,
                vulkanWrapperLogFile = curVulkanLog,
                launcherLogFile = launcherLog,
                logcatText = "logcat line\n",
                x11WindowsText = "root 1280x720\n",
                hangXrayText = "pid=1234 state=S\n",
                regDiffText = "=== user.reg ===\n",
                gameDirManifestText = "Game.exe (1024 B)\n",
                envSnapshotText = "ready=true\n",
                engineLogs = mapOf(
                    "unity/Vendor_Title/Player.log" to "unity init\n",
                    "../traversal/evil.log" to "sanitized path\n",
                ),
                canvasSnapshotJpeg = fakeJpeg,
                crashReportText = "stack trace\n",
                exitReasonsText = "REASON_CRASH\n",
            ),
            outputZip = outZip,
        )

        assertTrue(outZip.isFile)
        assertEquals(outZip.length(), packed.sizeBytes)
        // Verify no leftover temp files.
        assertEquals(listOf(outZip.name), outDir.listFiles()?.map { it.name })

        // Verify SHA-256 matches actual file bytes.
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(outZip.readBytes())
            .joinToString("") { "%02x".format(it) }
        assertEquals(expectedSha, packed.sha256Hex)

        ZipFile(outZip).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            assertTrue("metadata.json" in names)
            assertTrue("session.log" in names)
            assertTrue("wineserver.log" in names)
            assertTrue("xserver.log" in names)
            assertTrue("vulkan_wrapper.log" in names)
            assertTrue("launcher_tail.log" in names)
            assertTrue("logcat.log" in names)
            assertTrue("x11_windows.txt" in names)
            assertTrue("hang_xray.txt" in names)
            assertTrue("reg_diff.txt" in names)
            assertTrue("game_dir_manifest.txt" in names)
            assertTrue("env_snapshot.txt" in names)
            assertTrue("canvas_snapshot.jpg" in names)
            assertTrue("crash_report.txt" in names)
            assertTrue("exit_reasons.txt" in names)
            assertTrue("engine_logs/unity/Vendor_Title/Player.log" in names)
            assertTrue("engine_logs/traversal/evil.log" in names)
            assertFalse(names.any { it.contains("..") })
            assertFalse(names.any { it.contains("old99999") })

            // Binary canvas JPEG must round-trip bit-for-bit.
            val readCanvas = zip.getInputStream(zip.getEntry("canvas_snapshot.jpg")).readBytes()
            assertArrayEquals(fakeJpeg, readCanvas)
        }
    }

    @Test
    fun enforcesHardMaxZipBytesEvenWithIncompressibleContent() {
        val outDir = tempFolder.newFolder("cap_out")
        val outZip = File(outDir, "capped.zip")
        val rng = Random(42L)
        val noisyText = buildString(120_000) {
            repeat(120_000) { append((33 + rng.nextInt(90)).toChar()) }
        }
        val limitBytes = 16L * 1024L

        val packed = IncrementalTelemetryPacker.pack(
            input = TelemetryBundleInput(
                bundleId = "cap_1700000000_test_0001",
                sessionId = "cap-test",
                trigger = "manual_capsule",
                metadataJson = """{"trigger":"manual_capsule"}""",
                sessionLogFallbackText = noisyText,
                logcatText = noisyText,
                envSnapshotText = noisyText,
                engineLogs = mapOf("kirikiri/krkr.console.log" to noisyText),
            ),
            outputZip = outZip,
            maxZipBytes = limitBytes,
        )

        assertTrue("ZIP size ${packed.sizeBytes} exceeded limit $limitBytes", packed.sizeBytes <= limitBytes)
        assertTrue(outZip.length() <= limitBytes)
        assertTrue("metadata.json" in packed.entryNames)
    }

    @Test
    fun appStatusIncludesIndependentBoundedLavTailsAndNoSyntheticSessionLog() {
        val id = IncrementalTelemetryPacker.generateBundleId("app_status", "status", 123L)
        assertTrue(id.startsWith("status_123_"))
        fun log(arch: String) = tempFolder.newFile("$arch.log").apply {
            writeText("outside-tail\n" + "注册中".repeat(9000) + "\n$arch end\n")
        }
        val archive = tempFolder.newFile("status.zip")
        IncrementalTelemetryPacker.pack(
            TelemetryBundleInput(
                bundleId = id, sessionId = "status", trigger = "app_status", metadataJson = """{"trigger":"app_status"}""",
                lavRegisterWow64LogFile = log("wow64"), lavRegisterArm64EcLogFile = log("arm64ec"),
            ),
            archive,
        )
        ZipFile(archive).use { zip ->
            assertEquals(3, zip.size())
            for (arch in listOf("wow64", "arm64ec")) {
                val entry = checkNotNull(zip.getEntry("lav-register-$arch.log"))
                assertTrue(entry.size in 65_530L..65_536L)
                val text = zip.getInputStream(entry).reader().use { it.readText() }
                assertFalse("outside-tail" in text || '\uFFFD' in text)
                assertTrue(text.endsWith("$arch end\n"))
            }
        }
    }

    @Test
    fun generatedBundleIdMatchesServerProtocolRegex() {
        val regex = Regex("^[A-Za-z0-9._-]{4,80}$")
        for (trigger in listOf("session_exit", "manual_capsule", "app_crash", "app_status", "smoke_test")) {
            val id = IncrementalTelemetryPacker.generateBundleId(trigger, "1234abcd-ef56-7890")
            assertTrue("Invalid bundleId=$id for trigger=$trigger", regex.matches(id))
        }
    }
}
