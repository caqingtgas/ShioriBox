package io.github.caqingtgas.shioribox.diag

import io.github.caqingtgas.shioribox.data.GameLibraryRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.StringReader

class DiagnosticsV0210Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun extractThirdPartySoftwareSections_filtersBuiltinsAndNeverEmitsValues() {
        val regFile = tempFolder.newFile("user.reg")
        regFile.writeText(
            """
            WINE REGISTRY Version 2

            [Control Panel\\Desktop] 1798000000
            "WallPaper"=""

            [Software\\Microsoft\\Windows] 1798000000
            "CurrentVersion"="10.0"

            [Software\\Wine\\DllOverrides] 1798000000
            "d3d11"="native,builtin"

            [Software\\Wow6432Node\\Microsoft\\DirectX] 1798000000
            "Version"="4.09.00.0904"

            [Software\\Wow6432Node\\Wine\\Drivers] 1798000000
            "Audio"="alsa"

            [Software\\Classes\\.txt] 1798000000
            @="txtfile"

            [Software\\Khronos\\Vulkan\\ExplicitLayers] 1798000000
            "layer"=dword:00000000

            [Software\\Borland\\Database Engine\\Settings] 1798000000
            "CONFIGFILE01"="C:\\Secret\\Idapi.cfg"

            [Software\\Wow6432Node\\SampleStudio\\VisualNovel\\Config] 1798000000
            "InstallDir"="C:\\Secret\\Path"

            [Software\\SampleVendor\\GameTitle] 1798000000
            "InstallDir"="C:\\Secret\\Path"
            "SecretToken"="never-emit-value"
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val sections = GameLibraryRepository.extractThirdPartySoftwareSections(regFile)

        assertEquals(
            listOf(
                "Borland\\Database Engine",
                "SampleVendor\\GameTitle",
                "Wow6432Node\\SampleStudio\\VisualNovel",
            ),
            sections,
        )
        val joined = sections.joinToString("\n")
        assertFalse(joined.contains("Microsoft", ignoreCase = true))
        assertFalse(joined.contains("Wine", ignoreCase = true))
        assertFalse(joined.contains("InstallDir", ignoreCase = true))
        assertFalse(joined.contains("Secret", ignoreCase = true))
        assertFalse(joined.contains("never-emit-value", ignoreCase = true))
        assertFalse(joined.contains("Config", ignoreCase = true))
    }

    @Test
    fun extractThirdPartySoftwareSections_enforcesMaxSectionsAndSanitizesControlsAndLength() {
        val regFile = tempFolder.newFile("many.reg")
        val longTitle = "LongTitle_" + "A".repeat(150)
        regFile.writeText(
            buildString {
                appendLine("WINE REGISTRY Version 2")
                for (i in 1..20) {
                    val idx = i.toString().padStart(2, '0')
                    appendLine("[Software\\\\Vendor$idx\\\\App$idx\\\\DeepSub] 1798000000")
                    appendLine("\"Value\"=\"ignored\"")
                }
                appendLine("[Software\\\\AA_ControlVendor\\\\Line1\\x000aLine2] 1798000000")
                appendLine("[Software\\\\AA_LongVendor\\\\$longTitle] 1798000000")
            },
            Charsets.UTF_8,
        )

        val capped = GameLibraryRepository.extractThirdPartySoftwareSections(regFile, maxSections = 5)
        assertEquals(5, capped.size)
        assertEquals("AA_ControlVendor\\Line1Line2", capped[0])
        assertTrue(capped[1].startsWith("AA_LongVendor\\LongTitle_"))
        assertTrue(capped[1].length <= 120)
        assertEquals("Vendor01\\App01", capped[2])
        assertEquals("Vendor02\\App02", capped[3])
        assertEquals("Vendor03\\App03", capped[4])
        assertTrue(capped.none { it.contains('\n') || it.contains('\r') })

        val missing = File(tempFolder.root, "does-not-exist.reg")
        assertEquals(emptyList<String>(), GameLibraryRepository.extractThirdPartySoftwareSections(missing))
    }

    @Test
    fun readBoundedTail_enforcesMaxLinesAndKeepsNewestOrder() {
        val input = (1..50).joinToString("\n") { i -> "line-${i.toString().padStart(2, '0')}" }
        val result = GameLibraryRepository.readBoundedTail(
            reader = BufferedReader(StringReader(input)),
            maxLines = 5,
            maxBytes = 4096,
        )
        assertEquals(
            "line-46\nline-47\nline-48\nline-49\nline-50",
            result,
        )
    }

    @Test
    fun readBoundedTail_enforcesMaxBytesAndEvictsOldestLines() {
        val input = (1..20).joinToString("\n") { i ->
            i.toString().padStart(10, '0')
        }
        // Each line is 10 bytes; 3 lines + 2 newlines = 32 bytes; 4 lines would be 43 bytes.
        val result = GameLibraryRepository.readBoundedTail(
            reader = BufferedReader(StringReader(input)),
            maxLines = 100,
            maxBytes = 32,
        )
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 32)
        assertEquals(
            "0000000018\n0000000019\n0000000020",
            result,
        )
    }

    @Test
    fun readBoundedTail_clipsOversizedSingleLineWithoutOomAndPreservesUtf8() {
        val hugeLine = "X".repeat(128 * 1024)
        val clippedAscii = GameLibraryRepository.readBoundedTail(
            reader = BufferedReader(StringReader(hugeLine)),
            maxLines = 10,
            maxBytes = 128,
        )
        assertEquals(128, clippedAscii.toByteArray(Charsets.UTF_8).size)
        assertEquals("X".repeat(128), clippedAscii)

        // Each CJK character is 3 UTF-8 bytes; 10-byte budget fits exactly 3 characters (9 bytes).
        val cjkLine = "栞".repeat(20)
        val clippedCjk = GameLibraryRepository.readBoundedTail(
            reader = BufferedReader(StringReader(cjkLine)),
            maxLines = 10,
            maxBytes = 10,
        )
        assertTrue(clippedCjk.toByteArray(Charsets.UTF_8).size <= 10)
        assertEquals("栞栞栞", clippedCjk)

        val hugeThenShort = "$hugeLine\nfinal-line"
        val afterHuge = GameLibraryRepository.readBoundedTail(
            reader = BufferedReader(StringReader(hugeThenShort)),
            maxLines = 10,
            maxBytes = 32,
        )
        assertTrue(afterHuge.toByteArray(Charsets.UTF_8).size <= 32)
        assertEquals("final-line", afterHuge)
    }

    @Test
    fun formatLogcatCapture_runsCrashFallbackWhenMainCommandFailsWithErrorText() {
        var crashCalled = false
        val ok = GameLibraryRepository.formatLogcatCapture(
            pid = "1234",
            main = GameLibraryRepository.LogcatCaptureResult("12-23 10:00:00.000 1234 1234 I Tag: ok", 0, false),
            fallbackCrash = {
                crashCalled = true
                GameLibraryRepository.LogcatCaptureResult("crash-line", 0, false)
            },
        )
        assertFalse(crashCalled)
        assertEquals("12-23 10:00:00.000 1234 1234 I Tag: ok", ok)

        val errOutput = GameLibraryRepository.formatLogcatCapture(
            pid = "1234",
            main = GameLibraryRepository.LogcatCaptureResult("logcat: failed to open /dev/log", 1, false),
            fallbackCrash = {
                crashCalled = true
                GameLibraryRepository.LogcatCaptureResult("12-23 10:00:01.000 1234 1234 F libc: fatal", 0, false)
            },
        )
        assertTrue(crashCalled)
        assertTrue(errOutput.contains("logcat error/incomplete for pid=1234, exit=1"))
        assertTrue(errOutput.contains("logcat: failed to open /dev/log"))
        assertTrue(errOutput.contains("--- crash buffer (tail 80) ---"))
        assertTrue(errOutput.contains("F libc: fatal"))
    }

    @Test
    fun capturePrefixBoundExitArtifacts_detectsCrossSessionPrefixMutationBeforeAndDuringReads() = runBlocking {
        // Same generation: keeps full reg_diff and full env_snapshot.
        var currentGen = 7L
        val (sameReg, sameEnv) = TelemetryCoordinator.capturePrefixBoundExitArtifacts(
            expectedPrefixGen = 7L,
            readCurrentPrefixGen = { currentGen },
            computeRegDiff = { "full-reg-diff" },
            buildFullEnvSnapshot = { "full-env-snapshot" },
            buildStaleEnvSnapshot = { note -> "stale-env:$note" },
        )
        assertEquals("full-reg-diff", sameReg)
        assertEquals("full-env-snapshot", sameEnv)

        // Delayed Session A packing after Session B switched architecture (gen 7 -> 8) before reads.
        currentGen = 8L
        var regReadCalled = false
        var fullEnvCalled = false
        val (preMutatedReg, preMutatedEnv) = TelemetryCoordinator.capturePrefixBoundExitArtifacts(
            expectedPrefixGen = 7L,
            readCurrentPrefixGen = { currentGen },
            computeRegDiff = {
                regReadCalled = true
                "contaminated-b-reg-diff"
            },
            buildFullEnvSnapshot = {
                fullEnvCalled = true
                "contaminated-b-env"
            },
            buildStaleEnvSnapshot = { note -> "status-only:$note" },
        )
        assertFalse(regReadCalled)
        assertFalse(fullEnvCalled)
        assertTrue(preMutatedReg!!.contains("reg_diff skipped"))
        assertTrue(preMutatedReg.contains("exitGen=7, currentGen=8"))
        assertTrue(preMutatedEnv!!.startsWith("status-only:"))
        assertTrue(preMutatedEnv.contains("exitGen=7, currentGen=8"))

        // Mid-read mutation: Session B mutates prefix while Session A is reading reg/env.
        currentGen = 9L
        val (midMutatedReg, midMutatedEnv) = TelemetryCoordinator.capturePrefixBoundExitArtifacts(
            expectedPrefixGen = 9L,
            readCurrentPrefixGen = { currentGen },
            computeRegDiff = {
                currentGen = 10L
                "torn-reg-diff"
            },
            buildFullEnvSnapshot = { "should-not-run" },
            buildStaleEnvSnapshot = { note -> "rebuilt-status-only:$note" },
        )
        assertTrue(midMutatedReg!!.contains("reg_diff skipped"))
        assertTrue(midMutatedReg.contains("exitGen=9, currentGen=10"))
        assertTrue(midMutatedEnv!!.startsWith("rebuilt-status-only:"))
        assertTrue(midMutatedEnv.contains("exitGen=9, currentGen=10"))
    }
}
