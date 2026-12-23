package io.github.caqingtgas.shioribox.diag

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RegistrySectionDiffTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun ignoresTimeLinesAndHeaderTimestampsWhenContentUnchanged() {
        val prefix = tempFolder.newFolder("prefix_unchanged")
        val wineDir = File(prefix, ".wine").apply { mkdirs() }
        val userReg = File(wineDir, "user.reg")
        val systemReg = File(wineDir, "system.reg")

        userReg.writeText(
            """
            WINE REGISTRY Version 2

            [Software\\Wine\\Drivers] 1700000001
            #time=1da000000000001
            "Audio"="alsa"

            [Software\\SampleVendor\\Story] 1700000002
            #time=1da000000000002
              "Volume"=dword:00000064
            """.trimIndent(),
            Charsets.UTF_8,
        )
        systemReg.writeText(
            """
            WINE REGISTRY Version 2

            [Software\\Wine\\Drives] 1700000001
            #time=1da000000000001
            "c:"="hd"
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val baseline = RegistrySectionDiff.captureBaseline(prefix)
        assertTrue(baseline.userRegSections.containsKey(RegistrySectionDiff.META_KEY))
        assertTrue(baseline.systemRegSections.containsKey(RegistrySectionDiff.META_KEY))

        // Rewrite with different section header unix timestamps, #time= values, and whitespace only.
        userReg.writeText(
            """
            WINE REGISTRY Version 2

            [Software\\Wine\\Drivers] 1799999999
            #time=1db999999999999
            "Audio"="alsa"

            [Software\\SampleVendor\\Story] 1799999998
            #time=1db999999999998
            "Volume"=dword:00000064
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val diff = RegistrySectionDiff.computeDiff(baseline, prefix)
        assertTrue(diff.contains("=== user.reg ==="))
        assertTrue(diff.contains("sections: added=0, removed=0, changed=0"))
        assertTrue(diff.contains("(no section content changes)"))
    }

    @Test
    fun detectsAddedRemovedAndModifiedSectionsWithKeyValueChanges() {
        val wineDir = tempFolder.newFolder("direct_wine_dir")
        val userReg = File(wineDir, "user.reg")
        userReg.writeText(
            """
            WINE REGISTRY Version 2

            [Software\\Sample\\RemovedKey] 100
            #time=1
            "OldFlag"="1"

            [Software\\Sample\\Config] 100
            #time=1
            "Fullscreen"="0"
            "Lang"="ja"
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val baseline = RegistrySectionDiff.captureBaseline(wineDir)

        userReg.writeText(
            """
            WINE REGISTRY Version 2

            [Software\\Sample\\Config] 200
            #time=2
            "Fullscreen"="1"
            "Lang"="ja"

            [Software\\Sample\\AddedKey] 200
            #time=2
            "InstallPath"="D:\\Games\\Sample"
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val diff = RegistrySectionDiff.computeDiff(baseline, wineDir)
        assertTrue(diff.contains("sections: added=1, removed=1, changed=1"))
        assertTrue(diff.contains("+ [Software\\\\Sample\\\\AddedKey]"))
        assertTrue(diff.contains("\"InstallPath\"=\"D:\\\\Games\\\\Sample\""))
        assertTrue(diff.contains("- [Software\\\\Sample\\\\RemovedKey]"))
        assertTrue(diff.contains("~ [Software\\\\Sample\\\\Config]"))
        assertTrue(diff.contains("- \"Fullscreen\"=\"0\""))
        assertTrue(diff.contains("+ \"Fullscreen\"=\"1\""))
        assertFalse(diff.contains("- \"Lang\"=\"ja\""))
    }

    @Test
    fun enforcesMaxOutputCharsLimitCleanly() {
        val wineDir = tempFolder.newFolder("truncate_wine_dir")
        val userReg = File(wineDir, "user.reg")
        userReg.writeText("WINE REGISTRY Version 2\n", Charsets.UTF_8)
        val baseline = RegistrySectionDiff.captureBaseline(wineDir)

        val largeContent = buildString {
            appendLine("WINE REGISTRY Version 2")
            for (i in 1..200) {
                appendLine("[Software\\\\Sample\\\\Section_$i] 100")
                appendLine("\"Value$i\"=\"${"x".repeat(60)}\"")
            }
        }
        userReg.writeText(largeContent, Charsets.UTF_8)

        val diff = RegistrySectionDiff.computeDiff(baseline, wineDir, maxOutputChars = 600)
        assertTrue(diff.length <= 650)
        assertTrue(diff.contains("reg_diff truncated at 600 chars"))
    }

    @Test
    fun handlesMissingRegistryFilesGracefully() {
        val emptyDir = tempFolder.newFolder("empty_prefix")
        val baseline = RegistrySectionDiff.captureBaseline(emptyDir)
        val diff = RegistrySectionDiff.computeDiff(baseline, emptyDir)
        assertTrue(diff.contains("exists=false"))
        assertTrue(diff.contains("(no section content changes)"))
    }
}
