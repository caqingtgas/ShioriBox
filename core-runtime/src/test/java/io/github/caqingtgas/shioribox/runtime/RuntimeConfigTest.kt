package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.core.XServerTelemetry
import com.winlator.cmod.renderer.Texture
import com.winlator.cmod.xconnector.XOutputStream
import com.winlator.cmod.xserver.PixmapManager
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.events.ShmCompletion
import com.winlator.cmod.xserver.extensions.MITSHMExtension
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

class RuntimeConfigTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun defaultTouchGestureConfigEnablesVisualNovelGestures() {
        val config = TouchGestureConfig()
        assertTrue(config.directTouchEnabled)
        assertTrue(config.twoFingerTapRightClick)
        assertTrue(config.twoFingerVerticalScroll)
        assertTrue(config.longPressCtrlSkip)
        assertFalse(config.precisionTrackpadMode)
        assertEquals(450L, config.longPressThresholdMs)
    }

    @Test
    fun runtimeInstallStatusReportsMissingRequiredAccurately() {
        val status = RuntimeInstallStatus(
            isReadyToLaunch = false,
            installedIds = setOf("noto-sans-cjk"),
            missingRequiredIds = listOf("bionic-imagefs", "proton-10.0-4-x86_64", "box64-0.4.4"),
            imageFsVersion = null,
            wineBinaryPath = null,
            box64BinaryPath = null,
            notoFontInstalled = true,
            lavFiltersInstalled = false,
        )
        assertFalse(status.isReadyToLaunch)
        assertTrue(status.notoFontInstalled)
        assertEquals(3, status.missingRequiredIds.size)
    }

    @Test
    fun sanitizeDisplayNameStripsPathSeparators() {
        assertEquals("evil.bin", ArchiveExtractor.sanitizeDisplayName("../../data/data/evil.bin"))
        assertEquals("runtime_package.bin", ArchiveExtractor.sanitizeDisplayName(".."))
        assertEquals("pack.shioripack", ArchiveExtractor.sanitizeDisplayName("C:\\tmp\\pack.shioripack"))
    }

    @Test
    fun validateFlatFileNameRejectsSubpathsAndTraversal() {
        assertEquals("imagefs.tar.zst", ArchiveExtractor.validateFlatFileName("imagefs.tar.zst"))
        val badNames = listOf("../secret", "sub/file.tar", "a\\b", "..", ".", "")
        for (bad in badNames) {
            try {
                ArchiveExtractor.validateFlatFileName(bad)
                fail("Expected SecurityException for $bad")
            } catch (_: SecurityException) {
                // expected
            }
        }
    }

    @Test
    fun extractTarSafelyAllowsInternalAndAndroidSysLibSymlinks() {
        val tarFile = tempFolder.newFile("valid.tar")
        val destDir = tempFolder.newFolder("dest_valid")
        TarArchiveOutputStream(FileOutputStream(tarFile)).use { tos ->
            val targetEntry = TarArchiveEntry("usr/lib/libfoo.so.1")
            val content = "hello".toByteArray()
            targetEntry.size = content.size.toLong()
            tos.putArchiveEntry(targetEntry)
            tos.write(content)
            tos.closeArchiveEntry()

            val relLink = TarArchiveEntry("usr/lib/libfoo.so", TarArchiveEntry.LF_SYMLINK)
            relLink.linkName = "libfoo.so.1"
            tos.putArchiveEntry(relLink)
            tos.closeArchiveEntry()

            val sysLink = TarArchiveEntry("usr/lib/libc.so", TarArchiveEntry.LF_SYMLINK)
            sysLink.linkName = "/system/lib64/libc.so"
            tos.putArchiveEntry(sysLink)
            tos.closeArchiveEntry()

            val hardLink = TarArchiveEntry("usr/lib/libfoo_hard.so", TarArchiveEntry.LF_LINK)
            hardLink.linkName = "usr/lib/libfoo.so.1"
            tos.putArchiveEntry(hardLink)
            tos.closeArchiveEntry()
        }

        ArchiveExtractor.extractTarSafely(tarFile, destDir)

        assertTrue(Files.isSymbolicLink(File(destDir, "usr/lib/libfoo.so").toPath()))
        assertTrue(Files.isSymbolicLink(File(destDir, "usr/lib/libc.so").toPath()))
        assertEquals("hello", File(destDir, "usr/lib/libfoo_hard.so").readText())
    }

    @Test
    fun extractTarSafelyRejectsEscapingSymlinkAndArbitraryAbsoluteSymlink() {
        val escapeTar = tempFolder.newFile("escape_rel.tar")
        TarArchiveOutputStream(FileOutputStream(escapeTar)).use { tos ->
            val bad = TarArchiveEntry("usr/bad", TarArchiveEntry.LF_SYMLINK)
            bad.linkName = "../../outside.txt"
            tos.putArchiveEntry(bad)
            tos.closeArchiveEntry()
        }
        try {
            ArchiveExtractor.extractTarSafely(escapeTar, tempFolder.newFolder("dest_escape_rel"))
            fail("Expected SecurityException for escaping relative symlink")
        } catch (_: SecurityException) {
            // expected
        }

        val absTar = tempFolder.newFile("escape_abs.tar")
        TarArchiveOutputStream(FileOutputStream(absTar)).use { tos ->
            val bad = TarArchiveEntry("usr/etc/passwd", TarArchiveEntry.LF_SYMLINK)
            bad.linkName = "/etc/passwd"
            tos.putArchiveEntry(bad)
            tos.closeArchiveEntry()
        }
        try {
            ArchiveExtractor.extractTarSafely(absTar, tempFolder.newFolder("dest_escape_abs"))
            fail("Expected SecurityException for arbitrary absolute symlink")
        } catch (_: SecurityException) {
            // expected
        }
    }

    @Test
    fun safeWriteTextNoFollowRejectsSymlinkParentDir() {
        val root = tempFolder.newFolder("nofollow_root")
        val outside = tempFolder.newFolder("nofollow_outside")
        val linkDir = File(root, "etc")
        Files.createSymbolicLink(linkDir.toPath(), outside.toPath())

        try {
            ArchiveExtractor.safeWriteTextNoFollow(root, File(linkDir, "fonts.conf"), "test")
            fail("Expected SecurityException when parent is a symlink")
        } catch (_: SecurityException) {
            // expected
        }
        assertFalse(File(outside, "fonts.conf").exists())
    }

    @Test
    fun extractTarSafelyRejectsChainedMultiHopSymlinkEscapeAndHardlinkThroughSymlinkParent() {
        val chainedTar = tempFolder.newFile("chained_escape.tar")
        TarArchiveOutputStream(FileOutputStream(chainedTar)).use { tos ->
            // usr/sub/up -> ../.. (lands on root)
            val hop1 = TarArchiveEntry("usr/sub/up", TarArchiveEntry.LF_SYMLINK)
            hop1.linkName = "../.."
            tos.putArchiveEntry(hop1)
            tos.closeArchiveEntry()

            // usr/sub/escape -> up/.. (lexically resolves to usr/sub/.. == usr, but via hop1 resolves to root/.. == OUTSIDE!)
            val hop2 = TarArchiveEntry("usr/sub/escape", TarArchiveEntry.LF_SYMLINK)
            hop2.linkName = "up/.."
            tos.putArchiveEntry(hop2)
            tos.closeArchiveEntry()
        }
        try {
            ArchiveExtractor.extractTarSafely(chainedTar, tempFolder.newFolder("dest_chained"))
            fail("Expected SecurityException for multi-hop symlink chain escape")
        } catch (_: SecurityException) {
            // expected
        }

        val hardlinkThroughSymTar = tempFolder.newFile("hardlink_sym_parent.tar")
        TarArchiveOutputStream(FileOutputStream(hardlinkThroughSymTar)).use { tos ->
            val realFile = TarArchiveEntry("real/a.txt")
            val data = "secret".toByteArray()
            realFile.size = data.size.toLong()
            tos.putArchiveEntry(realFile)
            tos.write(data)
            tos.closeArchiveEntry()

            val dirSym = TarArchiveEntry("alias", TarArchiveEntry.LF_SYMLINK)
            dirSym.linkName = "real"
            tos.putArchiveEntry(dirSym)
            tos.closeArchiveEntry()

            val hardLink = TarArchiveEntry("copy.txt", TarArchiveEntry.LF_LINK)
            hardLink.linkName = "alias/a.txt"
            tos.putArchiveEntry(hardLink)
            tos.closeArchiveEntry()
        }
        try {
            ArchiveExtractor.extractTarSafely(hardlinkThroughSymTar, tempFolder.newFolder("dest_hl_sym"))
            fail("Expected SecurityException when hardlink target traverses symlink parent")
        } catch (_: SecurityException) {
            // expected
        }
    }

    @Test
    fun deleteRecursivelyNoFollowDoesNotDeleteTargetOutsideSymlink() {
        val staging = tempFolder.newFolder("staging_del")
        val external = tempFolder.newFolder("external_keep")
        val sentinel = File(external, "keep_me.txt").apply { writeText("intact") }
        Files.createSymbolicLink(File(staging, "ext_link").toPath(), external.toPath())

        ArchiveExtractor.deleteRecursivelyNoFollow(staging)

        assertFalse(staging.exists())
        assertTrue(sentinel.isFile)
        assertEquals("intact", sentinel.readText())
    }

    @Test
    fun prefixPackExtractionSkipsDosdevicesAndPreservesExistingUserSaves() {
        val tarFile = tempFolder.newFile("prefixPack.tar")
        TarArchiveOutputStream(FileOutputStream(tarFile)).use { tos ->
            val zLink = TarArchiveEntry(".wine/dosdevices/z:", TarArchiveEntry.LF_SYMLINK)
            zLink.linkName = "/"
            tos.putArchiveEntry(zLink)
            tos.closeArchiveEntry()

            val sysReg = TarArchiveEntry(".wine/system.reg")
            val regData = "WINE REGISTRY Version 2\n#real\n".toByteArray()
            sysReg.size = regData.size.toLong()
            tos.putArchiveEntry(sysReg)
            tos.write(regData)
            tos.closeArchiveEntry()

            val userSave = TarArchiveEntry(".wine/drive_c/users/xuser/Documents/save.dat")
            val defaultSave = "empty".toByteArray()
            userSave.size = defaultSave.size.toLong()
            tos.putArchiveEntry(userSave)
            tos.write(defaultSave)
            tos.closeArchiveEntry()
        }

        val staging = tempFolder.newFolder("prefix_stage")
        val prefixRoot = tempFolder.newFolder("prefix_live")
        val existingSave = File(prefixRoot, ".wine/drive_c/users/xuser/Documents/save.dat").apply {
            parentFile?.mkdirs()
            writeText("player-progress-chapter-9")
        }
        val oldStubReg = File(prefixRoot, ".wine/system.reg").apply {
            parentFile?.mkdirs()
            writeText("stub")
        }
        // Simulate pre-existing live prefix dosdevices symlinks from an earlier app version (v0.1.0 -> v0.1.2 upgrade)
        val dosdevices = File(prefixRoot, ".wine/dosdevices").apply { mkdirs() }
        Files.createSymbolicLink(File(dosdevices, "c:").toPath(), Path.of("../drive_c"))
        Files.createSymbolicLink(File(dosdevices, "z:").toPath(), Path.of("/"))
        Files.createSymbolicLink(File(dosdevices, "d:").toPath(), Path.of("/tmp"))

        ArchiveExtractor.extractTarSafely(
            archiveFile = tarFile,
            destDir = staging,
            skipEntry = { it == ".wine/dosdevices" || it.startsWith(".wine/dosdevices/") },
        )
        ArchiveExtractor.copyTreeSafelyNoFollow(
            srcDir = staging,
            destRootDir = prefixRoot,
            destDir = prefixRoot,
            overwriteExisting = true,
            preserveExistingPredicate = { rel -> rel.startsWith(".wine/drive_c/users/") },
        )

        assertTrue(oldStubReg.readText().contains("#real"))
        assertEquals("player-progress-chapter-9", existingSave.readText())
        assertTrue(Files.isSymbolicLink(File(prefixRoot, ".wine/dosdevices/z:").toPath()))
    }

    @Test
    fun copyTreeSafelyNoFollowStillRejectsEscapingSymlinkInSourceTree() {
        val src = tempFolder.newFolder("bad_src")
        val dst = tempFolder.newFolder("bad_dst")
        Files.createSymbolicLink(File(src, "escape").toPath(), Path.of("/etc/passwd"))
        try {
            ArchiveExtractor.copyTreeSafelyNoFollow(src, dst, dst, overwriteExisting = true)
            fail("Expected SecurityException for escaping symlink in source tree")
        } catch (_: SecurityException) {
            // expected
        }
    }

    @Test
    fun toWindowsDosPathMapsExternalStorageToDriveDAndOthersToDriveZ() {
        val extRoot = File("/storage/emulated/0")
        assertEquals(
            "D:\\Games\\白昼梦的青椒\\Game Start.exe",
            ShioriLaunchOrchestrator.toWindowsDosPath(
                File("/storage/emulated/0/Games/白昼梦的青椒/Game Start.exe"),
                extRoot,
            ),
        )
        assertEquals(
            "Z:\\storage\\ABCD-1234\\VN\\game.exe",
            ShioriLaunchOrchestrator.toWindowsDosPath(
                File("/storage/ABCD-1234/VN/game.exe"),
                extRoot,
            ),
        )
    }

    @Test
    fun launcherLoggerPersistsAndBoundsLogEntries() {
        val logsDir = tempFolder.newFolder("launcher_logs")
        LauncherLogger.info(logsDir, "Test", "prefix initialized")
        LauncherLogger.error(logsDir, "Test", "launch failed", IllegalStateException("boom"))
        val logFile = File(logsDir, LauncherLogger.LOG_FILENAME)
        assertTrue(logFile.isFile)
        val text = logFile.readText()
        assertTrue("prefix initialized" in text)
        assertTrue("IllegalStateException: boom" in text)
    }

    @Test
    fun xServerTelemetryBuildsSanitizedPerSessionFileNames() {
        assertEquals("xserver_26942a1e.log", XServerTelemetry.fileNameForSession("26942a1e"))
        assertEquals("xserver_ab_cd_1.log", XServerTelemetry.fileNameForSession("ab/cd-1"))
        assertEquals(XServerTelemetry.LOG_FILENAME, XServerTelemetry.fileNameForSession(""))
        assertEquals(XServerTelemetry.LOG_FILENAME, XServerTelemetry.fileNameForSession(null))
    }

    @Test
    fun pixmapManagerResolvesDepth24ToRoot32BitVisual() {
        val pm = PixmapManager()
        val v24 = pm.getVisualForDepth(24.toByte())
        val v32 = pm.getVisualForDepth(32.toByte())
        assertNotNull(v24)
        assertNotNull(v32)
        assertEquals(v32!!.id, v24!!.id)
    }

    @Test
    fun windowColormapInheritsDefaultAndChildCanOverrideIt() {
        val root = Window(1, null, 0, 0, 640, 480, null)
        val child = Window(2, null, 0, 0, 320, 240, null)
        val defaultColormap = 3
        root.attributes.colormap = defaultColormap
        root.addChild(child)

        assertEquals(defaultColormap, child.attributes.colormap)

        child.attributes.colormap = 4
        assertEquals(4, child.attributes.colormap)
        assertEquals(defaultColormap, root.attributes.colormap)

        child.attributes.colormap = 0
        assertEquals(defaultColormap, child.attributes.colormap)
    }

    @Test
    fun textureDestroyWithoutCurrentEglContextClearsIdWithoutDeleting() {
        val texture = object : Texture() {
            init {
                textureId = 42
            }

            override fun deleteTexture(id: Int) {
                fail("Attempted to delete GL texture $id without a current EGL context")
            }
        }

        assertTrue(texture.isAllocated)
        texture.destroy()

        assertEquals(0, texture.textureId)
        assertFalse(texture.isAllocated)
    }

    @Test
    fun shmCompletionEventWritesExact32ByteX11WirePacket() {
        val out = XOutputStream(64)
        out.setByteOrder(ByteOrder.LITTLE_ENDIAN)
        val event = ShmCompletion(64, 0x00400001, 3.toShort(), MITSHMExtension.MAJOR_OPCODE, 0x00400002, 4096)
        event.send(42.toShort(), out)
        assertEquals(32, out.buffer.remaining())
        assertEquals(64.toByte(), out.buffer.get())
        assertEquals(0.toByte(), out.buffer.get())
        assertEquals(42.toShort(), out.buffer.short)
        assertEquals(0x00400001, out.buffer.int)
        assertEquals(3.toShort(), out.buffer.short)
        assertEquals(MITSHMExtension.MAJOR_OPCODE, out.buffer.get())
        assertEquals(0.toByte(), out.buffer.get())
        assertEquals(0x00400002, out.buffer.int)
        assertEquals(4096, out.buffer.int)
        repeat(12) { assertEquals(0.toByte(), out.buffer.get()) }
    }

    @Test
    fun mitShmQueryVersionWritesExact32ByteX11Reply() {
        val out = XOutputStream(64)
        out.setByteOrder(ByteOrder.LITTLE_ENDIAN)
        MITSHMExtension.writeQueryVersionReply(7.toShort(), out)
        assertEquals(32, out.buffer.remaining())
        assertEquals(1.toByte(), out.buffer.get()) // RESPONSE_CODE_SUCCESS
        assertEquals(0.toByte(), out.buffer.get()) // sharedPixmaps = false
        assertEquals(7.toShort(), out.buffer.short) // sequenceNumber
        assertEquals(0, out.buffer.int) // reply length
        assertEquals(1.toShort(), out.buffer.short) // majorVersion
        assertEquals(1.toShort(), out.buffer.short) // minorVersion
        assertEquals(0.toShort(), out.buffer.short) // uid
        assertEquals(0.toShort(), out.buffer.short) // gid
        assertEquals(0.toByte(), out.buffer.get()) // pixmapFormat
        repeat(15) { assertEquals(0.toByte(), out.buffer.get()) }
    }
}
