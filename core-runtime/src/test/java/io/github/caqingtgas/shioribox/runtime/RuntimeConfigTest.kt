package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.core.XServerTelemetry
import com.winlator.cmod.renderer.GLRenderer
import com.winlator.cmod.renderer.Texture
import com.winlator.cmod.xconnector.XOutputStream
import com.winlator.cmod.xserver.Drawable
import com.winlator.cmod.xserver.PixmapManager
import com.winlator.cmod.xserver.ScreenInfo
import com.winlator.cmod.xserver.Visual
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.errors.BadMatch
import com.winlator.cmod.xserver.events.ShmCompletion
import com.winlator.cmod.xserver.extensions.MITSHMExtension
import com.winlator.cmod.xserver.extensions.PresentExtension
import com.winlator.cmod.xserver.extensions.SyncExtension
import com.winlator.cmod.xserver.requests.DrawRequests
import io.github.caqingtgas.shioribox.core.locale.RegValueType
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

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
        assertTrue(config.autoFitActiveWindow)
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
    fun wineBinaryValidationAcceptsRegularFileAndInTreeRelativeLink() {
        val root = Files.createTempDirectory("shiori-wine-root").toFile()
        try {
            val wineBin = File(root, "bin/wine").apply {
                parentFile!!.mkdirs()
                writeText("regular Wine")
            }
            assertEquals(wineBin.canonicalFile, validateWineBinaryInRoot(root))
            Files.delete(wineBin.toPath())
            val target = File(root, "lib/wine/aarch64-unix/wine").apply {
                parentFile!!.mkdirs()
                writeText("ARM64EC Wine")
            }
            Files.createSymbolicLink(wineBin.toPath(), java.nio.file.Paths.get("../lib/wine/aarch64-unix/wine"))
            assertEquals(target.canonicalFile, validateWineBinaryInRoot(root))
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(root)
        }
    }

    @Test
    fun wineBinaryValidationRejectsMissingBrokenAndEscapingLinks() {
        val parent = Files.createTempDirectory("shiori-wine-jvm").toFile()
        try {
            val root = File(parent, "proton")
            val wineBin = File(root, "bin/wine").apply { parentFile!!.mkdirs() }
            fun assertInvalid() {
                val failure = runCatching { validateWineBinaryInRoot(root) }.exceptionOrNull()
                assertTrue(failure is IllegalArgumentException)
                assertEquals("Wine/Proton 包校验失败：未找到 bin/wine 可执行文件", failure?.message)
            }
            assertInvalid()
            Files.createSymbolicLink(wineBin.toPath(), java.nio.file.Paths.get("../lib/missing"))
            assertInvalid()
            Files.delete(wineBin.toPath())
            val outside = File(parent, "proton-other/wine").apply {
                parentFile!!.mkdirs()
                writeText("not part of this Proton")
            }
            Files.createSymbolicLink(wineBin.toPath(), outside.toPath())
            assertInvalid()
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(parent)
        }
    }

    @Test
    fun protonRelinkRemovesOnlyLinksUnderImageFsOpt() {
        val root = Files.createTempDirectory("shiori-proton-relink").toFile()
        try {
            val prefix = File(root, "prefix")
            val system32 = File(prefix, ".wine/drive_c/windows/system32").apply { mkdirs() }
            val opt = File(root, "imagefs/opt")
            val present = File(opt, "proton-x86_64/kernel32.dll").apply {
                parentFile!!.mkdirs()
                writeText("old builtin")
            }
            val builtin = Files.createSymbolicLink(File(system32, "kernel32.dll").toPath(), present.toPath())
            val missingTarget = File(opt, "proton-x86_64/removed.dll").toPath()
            val stale = Files.createSymbolicLink(
                File(system32, "removed.dll").toPath(),
                system32.toPath().relativize(missingTarget),
            )
            val foreign = Files.createSymbolicLink(
                File(system32, "third-party.dll").toPath(),
                File(root, "imagefs/opt-extra/third-party.dll").toPath(),
            )
            val regular = File(system32, "libarm64ecfex.dll").apply { writeText("staged FEXCore") }

            removeWineBuiltinLinks(prefix, system32, opt)

            assertFalse(Files.exists(builtin, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(stale, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.isSymbolicLink(foreign))
            assertEquals("old builtin", present.readText())
            assertEquals("staged FEXCore", regular.readText())
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(root)
        }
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
            "D:\\Games\\星辰物语\\Game Start.exe",
            ShioriLaunchOrchestrator.toWindowsDosPath(
                File("/storage/emulated/0/Games/星辰物语/Game Start.exe"),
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
    fun dxvkCachePathIsCreatedAndExposedAsADosPath() {
        val external = tempFolder.newFolder("external")
        val imageFs = File(external, "imagefs").apply { mkdir() }
        val logs = tempFolder.newFolder("logs")
        val cacheDir = File(imageFs, "usr/var/cache/dxvk")
        assertEquals("D:\\imagefs\\usr\\var\\cache\\dxvk",
            ShioriLaunchOrchestrator.prepareDxvkStateCachePath(imageFs, external, logs))
        assertTrue(cacheDir.isDirectory)
        assertEquals("Z:" + cacheDir.absolutePath.replace('/', '\\'),
            ShioriLaunchOrchestrator.prepareDxvkStateCachePath(imageFs, null, logs))
    }

    @Test
    fun dxvkCacheRejectsSymlinksWithoutWritingOutsideTheImageFs() {
        val imageFs = tempFolder.newFolder("imagefs")
        val outside = tempFolder.newFolder("outside")
        val logs = tempFolder.newFolder("logs")
        val usr = File(imageFs, "usr").apply { mkdir() }
        val varDir = File(usr, "var")
        Files.createSymbolicLink(varDir.toPath(), outside.toPath())

        assertNull(ShioriLaunchOrchestrator.prepareDxvkStateCachePath(imageFs, null, logs))
        assertFalse(File(outside, "cache").exists())
        Files.delete(varDir.toPath())

        val parent = File(varDir, "cache").apply { mkdirs() }
        val cacheDir = File(parent, "dxvk")
        Files.createSymbolicLink(cacheDir.toPath(), outside.toPath())
        assertNull(ShioriLaunchOrchestrator.prepareDxvkStateCachePath(imageFs, null, logs))
        assertTrue(Files.isSymbolicLink(cacheDir.toPath()))
        assertTrue("Skipping DXVK_STATE_CACHE_PATH" in File(logs, LauncherLogger.LOG_FILENAME).readText())
    }

    @Test
    fun findRegularFileDoesNotTraverseDirectorySymlinks() {
        val component = tempFolder.newFolder("component")
        val outside = tempFolder.newFolder("outside")
        val externalDll = File(outside, "ddraw.dll").apply { writeText("outside") }
        Files.createSymbolicLink(File(component, "linked-directory").toPath(), outside.toPath())
        Files.createSymbolicLink(File(component, "ddraw.dll").toPath(), externalDll.toPath())

        assertNull(ShioriLaunchOrchestrator.findRegularFile(component, "ddraw.dll"))
        val realDir = File(component, "real-directory").apply { mkdir() }
        val localDll = File(realDir, "DDRAW.DLL").apply { writeText("local") }
        assertEquals(localDll, ShioriLaunchOrchestrator.findRegularFile(component, "ddraw.dll"))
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

    @Test
    fun activeViewportCentersLegacyGameAndMapsBothEdgesAndCenter() {
        val region = GLRenderer.computeActiveRegion(
            listOf(GLRenderer.WindowRect(4, 23, 640, 480, "KiriKiri")),
            1280, 720, true,
        )
        assertRegion(region, listOf(4, 23, 640, 480), true)
        val snap = GLRenderer.computeViewportSnapshot(2400, 1080, 1280, 720, region, false)
        assertEquals(listOf(480, 0, 1440, 1080), listOf(snap.viewOffsetX, snap.viewOffsetY, snap.viewWidth, snap.viewHeight))
        assertTrue(snap.autoFitActive)
        assertArrayEquals(intArrayOf(324, 263), GLRenderer.mapViewPointToX(snap, 1200f, 540f))
        assertArrayEquals(intArrayOf(4, 23), GLRenderer.mapViewPointToX(snap, 480f, 0f))
        assertArrayEquals(intArrayOf(643, 23), GLRenderer.mapViewPointToX(snap, 1920f, 0f))
        assertArrayEquals(intArrayOf(4, 502), GLRenderer.mapViewPointToX(snap, 480f, 1080f))
        assertArrayEquals(intArrayOf(643, 502), GLRenderer.mapViewPointToX(snap, 1920f, 1080f))
        assertNull(GLRenderer.mapViewPointToX(snap, 100f, 540f))
        assertNull(GLRenderer.mapViewPointToX(snap, 1921f, 540f))

        val full = GLRenderer.computeViewportSnapshot(2400, 1080, 1280, 720, region, true)
        assertTrue(full.fullscreen)
        assertEquals(listOf(0, 0, 2400, 1080), listOf(full.viewOffsetX, full.viewOffsetY, full.viewWidth, full.viewHeight))
        assertArrayEquals(intArrayOf(324, 263), GLRenderer.mapViewPointToX(full, 1200f, 540f))
    }

    @Test
    fun activeRegionIgnoresProbesAndDesktopAndClampsTheGameUnion() {
        val game = GLRenderer.WindowRect(37, 21, 806, 625, "game.exe")
        val windows = listOf(
            GLRenderer.WindowRect(0, 0, 1280, 720, "EXPLORER.EXE"),
            GLRenderer.WindowRect(0, 0, 1280, 720, "Wine Desktop"),
            GLRenderer.WindowRect(1270, 710, 1, 1, "probe"),
            GLRenderer.WindowRect(900, 700, 104, 1, null),
            GLRenderer.WindowRect(1000, 690, 112, 27, "IME"),
            game,
        )
        assertRegion(GLRenderer.computeActiveRegion(windows, 1280, 720, true), listOf(37, 21, 806, 625), true)
        val clipped = GLRenderer.computeActiveRegion(
            windows + GLRenderer.WindowRect(-80, 550, 320, 300, "dialog"), 1280, 720, true,
        )
        assertRegion(clipped, listOf(0, 21, 843, 699), true)
    }

    @Test
    fun activeRegionIncludesVisibleModalButNotOffscreenWindowsOrTheWineProbe() {
        val game = GLRenderer.WindowRect(20, 30, 640, 480, "game.exe")
        val desktop = GLRenderer.WindowRect(0, 0, 1280, 720, "explorer.exe")
        val extras = listOf(
            desktop,
            GLRenderer.WindowRect(1280, 0, 480, 300, "off right"),
            GLRenderer.WindowRect(0, -300, 480, 300, "off top"),
            GLRenderer.WindowRect(-480, 420, 480, 300, "off left"),
            GLRenderer.WindowRect(700, 720, 480, 300, "off bottom"),
            GLRenderer.WindowRect(900, 680, 104, 1, "probe"),
        )
        assertRegion(GLRenderer.computeActiveRegion(extras + game, 1280, 720, true), listOf(20, 30, 640, 480), true)
        val popup = GLRenderer.WindowRect(680, 520, 116, 63, "settings")
        assertRegion(GLRenderer.computeActiveRegion(extras + game + popup, 1280, 720, true), listOf(20, 30, 776, 553), true)
        val clippedDesktop = GLRenderer.WindowRect(2, 3, 900, 680, "Wine Desktop")
        val offscreenGame = GLRenderer.WindowRect(1280, 0, 480, 300, "game.exe")
        assertRegion(
            GLRenderer.computeActiveRegion(listOf(offscreenGame, clippedDesktop), 1280, 720, true),
            listOf(2, 3, 900, 680), true,
        )
    }

    @Test
    fun activeRegionFallsBackForDisabledFitAndUnusableWindows() {
        val game = GLRenderer.WindowRect(4, 23, 640, 480, "game.exe")
        val onlyProbes = listOf(
            GLRenderer.WindowRect(0, 0, 1, 1, null),
            GLRenderer.WindowRect(0, 0, 104, 1, null),
            GLRenderer.WindowRect(0, 0, 112, 27, null),
        )
        val offscreen = GLRenderer.WindowRect(1270, 700, 640, 480, "game.exe")
        val full = listOf(0, 0, 1280, 720)
        assertRegion(GLRenderer.computeActiveRegion(listOf(game), 1280, 720, false), full, false)
        assertRegion(GLRenderer.computeActiveRegion(emptyList(), 1280, 720, true), full, false)
        assertRegion(GLRenderer.computeActiveRegion(onlyProbes, 1280, 720, true), full, false)
        assertRegion(GLRenderer.computeActiveRegion(listOf(offscreen), 1280, 720, true), full, false)
        assertRegion(GLRenderer.computeActiveRegion(listOf(game), 0, 720, true), listOf(0, 0, 0, 720), false)
    }

    @Test
    fun stagesAllDxvkDllsFromX64AndX32() {
        assertStagesDxvkLayout("X64", "x32")
    }

    @Test
    fun stagesAllDxvkDllsFromSystem32AndSyswow64() {
        assertStagesDxvkLayout("system32", "SysWoW64")
    }

    @Test
    fun dxvkStageSummaryDoesNotAcceptMissingDxgiInOneArchitecture() {
        val packageDir = tempFolder.newFolder("dxvk-incomplete")
        File(packageDir, "x64").apply { mkdirs() }.let { dir ->
            File(dir, "d3d11.dll").writeText("64-bit d3d11")
            File(dir, "dxgi.dll").writeText("64-bit dxgi")
        }
        File(packageDir, "x32").apply { mkdirs() }.let { dir ->
            File(dir, "d3d11.dll").writeText("32-bit d3d11")
        }
        val prefix = tempFolder.newFolder("prefix")
        val staged = ShioriLaunchOrchestrator.stageDxvkFromDirectory(
            packageDir, prefix, File(prefix, ".wine/drive_c/windows/syswow64"), File(prefix, ".wine/drive_c/windows/system32"),
        )
        assertEquals(setOf("d3d11.dll", "dxgi.dll"), staged.stagedX64Dlls)
        assertEquals(setOf("d3d11.dll"), staged.stagedX32Dlls)
        assertFalse(staged.hasCompleteDxgiPair)
    }

    @Test
    fun rendererOverridesSynchronizeStrictDxvkAndWineD3dResetWhileKeepingAHook() {
        val userReg = File(tempFolder.newFolder("prefix"), "user.reg")
        val hookDir = tempFolder.newFolder("game")
        File(hookDir, "d3d9.dll").writeText("local hook")
        val hooks = listOf(HookDllCandidate("d3d9.dll", "d3d9", true, reasonZh = "proxy"))
        val managed = dxvkDlls.map { it.removeSuffix(".dll") }.toSet()
        for (backend in listOf(RendererBackend.DXVK_MODERN, RendererBackend.DXVK_SAREK)) {
            val dxvk = ShioriLaunchOrchestrator.buildRendererDllOverrides(backend, DxvkStageSummary(dxvkDlls, dxvkDlls), hooks, setOf("D3D8.DLL"))
            WineRegistryPatcher.patchFile(userReg, dxvk.registryPatches)
            val nativeReg = userReg.readText()
            val nativeEnv = parseDllOverrides(dxvk.wineDllOverrides)
            assertTrue("[Software\\\\Wine\\\\DllOverrides]" in nativeReg)
            for (name in managed - "d3d8") {
                assertEquals("n", nativeEnv[name])
                assertEquals("n", nativeEnv["*$name"])
                assertTrue("\"$name\"=\"native\"" in nativeReg)
                assertTrue("\"*$name\"=\"native\"" in nativeReg)
            }
            assertEquals("b", nativeEnv["d3d8"])
            assertFalse("*d3d8" in nativeEnv)
            assertTrue("\"d3d8\"=\"builtin\"" in nativeReg)
        }

        val wine = ShioriLaunchOrchestrator.buildRendererDllOverrides(RendererBackend.WINED3D, DxvkStageSummary(), hooks, emptySet())
        WineRegistryPatcher.patchFile(userReg, wine.registryPatches)
        val resetReg = userReg.readText()
        val resetEnv = parseDllOverrides(wine.wineDllOverrides)
        for (name in managed + "ddraw") {
            val expected = if (name == "d3d9") "n,b" else "b"
            val value = if (name == "d3d9") "n,b" else "builtin"
            assertEquals(expected, resetEnv[name])
            assertTrue("\"$name\"=\"$value\"" in resetReg)
            assertFalse("*$name" in resetEnv)
            assertFalse("\"*$name\"=" in resetReg)
        }
        assertEquals("local hook", File(hookDir, "d3d9.dll").readText())
    }

    @Test
    fun asymmetricDxvkDllsKeepBuiltinFallbackInBothOverrideChannels() {
        val requiredPair = setOf("d3d11.dll", "dxgi.dll")
        val staged = DxvkStageSummary(requiredPair + "d3d9.dll", requiredPair + "d3d10core.dll")
        assertEquals(requiredPair, staged.commonStagedDlls)
        assertEquals(setOf("d3d9.dll", "d3d10core.dll"), staged.asymmetricStagedDlls)
        assertTrue(staged.hasCompleteDxgiPair)

        val overrides = ShioriLaunchOrchestrator.buildRendererDllOverrides(
            RendererBackend.DXVK_MODERN, staged, emptyList(), emptySet(),
        )
        val env = parseDllOverrides(overrides.wineDllOverrides)
        val userReg = File(tempFolder.newFolder("prefix"), "user.reg")
        WineRegistryPatcher.patchFile(userReg, overrides.registryPatches)
        val registry = userReg.readText()
        for (name in listOf("d3d11", "*d3d11", "dxgi", "*dxgi")) {
            assertEquals("n", env[name])
            assertTrue("\"$name\"=\"native\"" in registry)
        }
        for (name in listOf("d3d9", "*d3d9", "d3d10core", "*d3d10core")) {
            assertEquals("n,b", env[name])
            assertTrue("\"$name\"=\"n,b\"" in registry)
        }
        assertEquals("b", env["d3d8"])
    }

    @Test
    fun cncDdrawUsesNativeThenBuiltinAndClearsOldDxvkOverrides() {
        val userReg = File(tempFolder.newFolder("prefix"), "user.reg")
        val dxvk = ShioriLaunchOrchestrator.buildRendererDllOverrides(RendererBackend.DXVK_MODERN, DxvkStageSummary(dxvkDlls, dxvkDlls), emptyList(), emptySet())
        WineRegistryPatcher.patchFile(userReg, dxvk.registryPatches)
        val cnc = ShioriLaunchOrchestrator.buildRendererDllOverrides(RendererBackend.CNC_DDRAW, DxvkStageSummary(), emptyList(), emptySet())
        WineRegistryPatcher.patchFile(userReg, cnc.registryPatches)
        val env = parseDllOverrides(cnc.wineDllOverrides)
        assertEquals("n,b", env["ddraw"])
        assertEquals("b", env["dxgi"])
        assertEquals("b", env["d3d11"])
        assertFalse("*dxgi" in env)
        val registry = userReg.readText()
        assertTrue("\"ddraw\"=\"n,b\"" in registry)
        assertTrue("\"dxgi\"=\"builtin\"" in registry)
        assertFalse("\"*dxgi\"=" in registry)
    }

    @Test
    fun chromiumSoftwareArgumentsUseTheActualWorkingDirectoryRegardlessOfRenderer() {
        val dir = tempFolder.newFolder("win32")
        val bin = File(dir, "bin").apply { mkdir() }
        val other = File(dir, "classic").apply { mkdir() }
        val request = VnLaunchRequest(
            gameId = "demo", gameTitle = "Demo", gameDir = dir, executableFile = File(bin, "game.exe"),
            locale = GameLocale.JA_JP, wineRuntime = WineRuntimeMode.WOW64_BOX64, renderer = RendererBackend.DXVK_MODERN,
            vulkanDriver = VulkanDriverMode.SYSTEM, translatorPreset = TranslatorPreset.COMPATIBILITY,
            hookDllCandidates = emptyList(), disabledHookDlls = emptySet(), videoSafeMode = false,
        )
        val expected = listOf("--no-sandbox", "--disable-gpu", "--disable-gpu-compositing", "--disable-gpu-sandbox")
        fun args(r: VnLaunchRequest) =
            ShioriLaunchOrchestrator.chromiumSoftwareLaunchArgs(r, r.executableFile.parentFile!!)

        assertTrue(request.chromiumSoftwareMode)
        assertTrue(args(request).isEmpty())
        assertEquals(expected, args(request.copy(engineId = "tyrano")))
        assertTrue(args(request.copy(engineId = "tyrano", chromiumSoftwareMode = false)).isEmpty())

        File(bin, "chrome_elf.dll").writeText("runtime marker")
        assertEquals(expected, args(request))
        val fromRoot = request.copy(executableFile = File(dir, "game.exe"), renderer = RendererBackend.WINED3D)
        assertTrue(args(fromRoot).isEmpty())
        File(dir, "resources").mkdir()
        File(dir, "resources/app.asar").writeText("Electron marker")
        assertEquals(expected, args(fromRoot))
        assertTrue(args(request.copy(executableFile = File(other, "game.exe"))).isEmpty())
    }

    @Test
    fun copyAreaClippingKeepsSourceAndDestinationAligned() {
        assertArrayEquals(intArrayOf(0, 6, 8, 0, 7, 6),
            Drawable.clipCopyArea(-3, 4, 5, -2, 10, 8, 40, 40, 40, 40))
        assertArrayEquals(intArrayOf(0, 3, 3, 0, 6, 5),
            Drawable.clipCopyArea(-4, -2, -1, -5, 10, 10, 20, 20, 20, 20))
        assertArrayEquals(intArrayOf(7, 3, 2, 8, 3, 3),
            Drawable.clipCopyArea(7, 3, 2, 8, 10, 10, 10, 20, 20, 11))
        assertNull(Drawable.clipCopyArea(-5, 0, 0, 0, 4, 4, 10, 10, 10, 10))
        assertNull(Drawable.clipCopyArea(0, 0, 0, 10, 4, 4, 10, 10, 10, 10))
        assertNull(Drawable.clipCopyArea(Int.MIN_VALUE, 0, 0, 0, Int.MAX_VALUE, 4, 10, 10, 10, 10))
    }

    @Test
    fun copyAreaValidatesTwentyFourAndThirtyTwoBitVisualsBothWays() {
        fun visual(depth: Int) = Visual(depth, true, depth, 8, 0xff0000, 0xff00, 0xff)
        val rgb = visual(24)
        val argb = visual(32)
        DrawRequests.validateCopyAreaDepths(argb, rgb)
        DrawRequests.validateCopyAreaDepths(rgb, argb)
        DrawRequests.validateCopyAreaDepths(argb, argb)
        DrawRequests.validateCopyAreaDepths(null, rgb)
        DrawRequests.validateCopyAreaDepths(argb, null)
        try {
            DrawRequests.validateCopyAreaDepths(visual(8), rgb)
            fail("An unrelated depth mismatch must still raise BadMatch")
        } catch (_: BadMatch) {
            // The same gate is called by CopyArea before entering Android's native pixel copy.
        }
    }

    @Test
    fun syncAwaitReleasesTheFenceMonitorAndWakesOnTriggerOrDestroy() {
        val sync = SyncExtension()
        for (destroy in listOf(false, true)) {
            val id = if (destroy) 12 else 11
            addUnsignaledFence(sync, id)
            val task = FutureTask { awaitFence(sync, id) }
            val worker = Thread(task, "sync-await-test").apply { isDaemon = true; start() }
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                while (worker.state != Thread.State.TIMED_WAITING && !task.isDone && System.nanoTime() < deadline) {
                    Thread.sleep(2)
                }
                assertEquals(Thread.State.TIMED_WAITING, worker.state)
                if (destroy) {
                    SyncExtension::class.java.getDeclaredMethod("destroyFence", Int::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(sync, id)
                } else {
                    sync.setTriggered(id)
                }
                task.get(1, TimeUnit.SECONDS)
            } finally {
                worker.interrupt()
            }
        }
    }

    @Test
    fun syncAwaitUnsignaledFenceHasABoundedTimeout() {
        val sync = SyncExtension()
        addUnsignaledFence(sync, 13)
        val task = FutureTask {
            val started = System.nanoTime()
            awaitFence(sync, 13)
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        }
        val worker = Thread(task, "sync-timeout-test").apply { isDaemon = true; start() }
        try {
            val elapsed = task.get(4, TimeUnit.SECONDS)
            assertTrue("unexpected fence timeout: $elapsed ms", elapsed in 1_800L..3_500L)
        } finally {
            worker.interrupt()
        }
    }

    private fun addUnsignaledFence(sync: SyncExtension, id: Int) {
        SyncExtension::class.java.getDeclaredMethod("createFence", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(sync, id, false)
    }

    private fun awaitFence(sync: SyncExtension, id: Int) {
        SyncExtension::class.java.getDeclaredMethod("awaitFence", IntArray::class.java)
            .apply { isAccessible = true }.invoke(sync, intArrayOf(id))
    }

    @Test
    fun presentQueryCapabilitiesOpcode4Writes32BytesInBothClientByteOrders() {
        val opcodes = PresentExtension::class.java.declaredClasses.single { it.simpleName == "ClientOpcodes" }
        val opcode = opcodes.getDeclaredField("QUERY_CAPABILITIES").apply { isAccessible = true }.getByte(null)
        assertEquals(4.toByte(), opcode)
        val reply = PresentExtension::class.java
            .getDeclaredMethod("writeCapabilitiesReply", Short::class.javaPrimitiveType, XOutputStream::class.java)
            .apply { isAccessible = true }
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val out = XOutputStream(64)
            out.setByteOrder(order)
            reply.invoke(null, 0x1234.toShort(), out)
            assertEquals(32, out.buffer.remaining())
            assertEquals(1.toByte(), out.buffer.get())
            assertEquals(0.toByte(), out.buffer.get())
            assertEquals(0x1234.toShort(), out.buffer.short)
            assertEquals(0, out.buffer.int)
            assertEquals(0, out.buffer.int)
            repeat(20) { assertEquals(0.toByte(), out.buffer.get()) }
        }
    }

    @Test
    fun warmServerRequiresALiveServerAndAnUnchangedSignature() {
        val sig = WarmServerSignature(false, GameLocale.JA_JP, RendererBackend.DXVK_SAREK, false,
            null, false, null)
        assertTrue(sig.canReuse(sig.copy(), true))
        assertFalse(sig.canReuse(sig, false))
        assertFalse(sig.canReuse(null, true))
        val mounted = sig.copy(mountVirtualCdRom = true, cdRomDirPath = "/games/a")
        assertTrue(mounted.canReuse(mounted, true))
        for (changed in listOf(
            sig.copy(useArm64Ec = true), sig.copy(locale = GameLocale.ZH_CN),
            sig.copy(effectiveRenderer = RendererBackend.WINED3D),
            sig.copy(virtualDesktop = true, virtualDesktopResolution = "1920x1080"), mounted,
            sig.copy(runtimeRevision = listOf("new component")),
        )) assertFalse(changed.canReuse(sig, true))
        assertFalse(mounted.copy(cdRomDirPath = "/games/b").canReuse(mounted, true))
        assertEquals(listOf("mountVirtualCdRom", "cdRomDirPath"), mounted.changedFields(sig))
    }

    @Test
    fun warmServerIgnoresPerGameSettingsButKeepsTheNonDesktopScreenSize() {
        val gameDir = tempFolder.newFolder("warm-signature")
        val original = VnLaunchRequest(
            "warm", "Warm", gameDir, File(gameDir, "game.exe"), GameLocale.JA_JP, WineRuntimeMode.WOW64_BOX64,
            RendererBackend.DXVK_MODERN, VulkanDriverMode.SYSTEM, TranslatorPreset.COMPATIBILITY,
            emptyList(), emptySet(), false,
        ).copy(virtualDesktop = false, resolution = "1280x720")
        val staged = setOf("d3d11.dll", "dxgi.dll")
        fun signature(request: VnLaunchRequest): WarmServerSignature {
            val overrides = ShioriLaunchOrchestrator.buildRendererDllOverrides(
                request.renderer, DxvkStageSummary(staged, staged), request.hookDllCandidates,
                request.disabledHookDlls, request.videoSafeMode,
            )
            return ShioriLaunchOrchestrator.buildWarmServerSignature(
                request, false, request.locale, request.renderer,
                ShioriLaunchOrchestrator.safeLaunchResolution(request.resolution), null, overrides.registryPatches, emptyList(),
            )
        }
        val originalSignature = signature(original)
        val smaller = original.copy(resolution = "800x600")
        assertNull(originalSignature.virtualDesktopResolution)
        for (request in listOf(
            smaller, original.copy(videoSafeMode = !original.videoSafeMode),
            original.copy(translatorPreset = TranslatorPreset.PERFORMANCE),
        )) assertTrue(signature(request).canReuse(originalSignature, true))

        val safeResolution = ShioriLaunchOrchestrator.safeLaunchResolution(smaller.resolution)
        assertEquals("800x600", safeResolution)
        val screen = ScreenInfo(safeResolution)
        assertEquals(800, screen.width.toInt())
        assertEquals(600, screen.height.toInt())
        val desktop = signature(original.copy(virtualDesktop = true))
        val smallerDesktop = signature(smaller.copy(virtualDesktop = true))
        assertEquals("800x600", smallerDesktop.virtualDesktopResolution)
        assertFalse(smallerDesktop.canReuse(desktop, true))
        assertEquals(listOf("virtualDesktopResolution"), smallerDesktop.changedFields(desktop))
    }

    @Test
    fun fexCorePresetsSetTranslatorFlagsWithoutAddingBox64Flags() {
        val request = VnLaunchRequest(
            gameId = "fixture", gameTitle = "Test", gameDir = File("/game"), executableFile = File("/game/play.exe"),
            locale = GameLocale.JA_JP, wineRuntime = WineRuntimeMode.ARM64EC_FEX, renderer = RendererBackend.WINED3D,
            vulkanDriver = VulkanDriverMode.SYSTEM, translatorPreset = TranslatorPreset.COMPATIBILITY,
            hookDllCandidates = emptyList(), disabledHookDlls = emptySet(), videoSafeMode = false,
        )
        val presets = mapOf(
            TranslatorPreset.CONSERVATIVE to Triple("1", "0", "0"),
            TranslatorPreset.COMPATIBILITY to Triple("1", "0", "1"),
            TranslatorPreset.PERFORMANCE to Triple("0", "1", "1"),
        )
        for ((preset, flags) in presets) {
            val (tso, reducedX87, multiblock) = flags
            val env = mutableMapOf("WINEPREFIX" to "/prefix")
            ShioriLaunchOrchestrator.applyFexCoreEnv(env, request.copy(translatorPreset = preset))
            assertEquals(
                mapOf(
                    "WINEPREFIX" to "/prefix",
                    "HODLL" to "libwow64fex.dll",
                    "FEX_MONOHACKS" to "1",
                    "FEX_SMC_CHECKS" to "mtrack",
                    "FEX_VOLATILEMETADATA" to "1",
                    "FEX_SMALLTSCSCALE" to "1",
                    "FEX_TSOENABLED" to tso,
                    "FEX_VECTORTSOENABLED" to tso,
                    "FEX_MEMCPYSETTSOENABLED" to tso,
                    "FEX_HALFBARRIERTSOENABLED" to tso,
                    "FEX_X87REDUCEDPRECISION" to reducedX87,
                    "FEX_MULTIBLOCK" to multiblock,
                ),
                env,
            )
            assertEquals(env, ShioriLaunchOrchestrator.wineServerPrestartEnvironment(env, useArm64Ec = true))
        }
    }

    @Test
    fun explorerDuplicateGuardOnlyEnabledInVirtualDesktopMode() {
        val env = mutableMapOf("DISPLAY" to ":0")
        ShioriLaunchOrchestrator.applyExplorerDesktopEnv(env, virtualDesktop = true)
        assertEquals("1", env["WINE_NO_DUPLICATE_EXPLORER"])
        ShioriLaunchOrchestrator.applyExplorerDesktopEnv(env, virtualDesktop = false)
        assertFalse("WINE_NO_DUPLICATE_EXPLORER" in env)

        val inherited = mutableMapOf("PATH" to "/bin", "WINE_NO_DUPLICATE_EXPLORER" to "1")
        ShioriLaunchOrchestrator.applyProcessEnvironment(inherited, env)
        assertFalse("WINE_NO_DUPLICATE_EXPLORER" in inherited)
        assertEquals(":0", inherited["DISPLAY"])
    }

    @Test
    fun linkWineBuiltinDriversReplacesPrefixPackCopiesAndPreservesEtcFiles() {
        val prefixRoot = tempFolder.newFolder("driver-prefix")
        val driversDir = File(prefixRoot, ".wine/drive_c/windows/system32/drivers").apply { mkdirs() }
        val etcHosts = File(driversDir, "etc/hosts").apply { parentFile!!.mkdirs(); writeText("127.0.0.1 localhost") }
        val thirdParty = File(driversDir, "custom_pad.sys").apply { writeText("user driver") }
        File(driversDir, "mountmgr.sys").writeText("old x86_64 mountmgr")
        File(driversDir, "sharedgpures.sys").writeText("old x86_64 sharedgpures")

        val optDir = tempFolder.newFolder("imagefs-opt")
        val oldSrc = File(optDir, "proton-x86_64/lib/wine/x86_64-windows").apply { mkdirs() }
        val oldOnly = File(oldSrc, "legacyonly.sys").apply { writeText("old only") }
        Files.createSymbolicLink(File(driversDir, "legacyonly.sys").toPath(), oldOnly.toPath())

        val newSrc = File(optDir, "proton-arm64ec/lib/wine/aarch64-windows").apply { mkdirs() }
        val newMountMgr = File(newSrc, "mountmgr.sys").apply { writeText("arm64ec mountmgr") }
        val newSharedGpu = File(newSrc, "sharedgpures.sys").apply { writeText("arm64ec sharedgpures") }
        File(newSrc, "kernel32.dll").writeText("not a sys driver")

        val symlink: (File, String) -> Unit = { dst, target ->
            Files.deleteIfExists(dst.toPath())
            Files.createSymbolicLink(dst.toPath(), Path.of(target))
        }
        val count = linkWineBuiltinDrivers(prefixRoot, newSrc, driversDir, optDir, symlink)
        assertEquals(2, count)
        assertTrue(Files.isSymbolicLink(File(driversDir, "mountmgr.sys").toPath()))
        assertEquals(newMountMgr.absolutePath, Files.readSymbolicLink(File(driversDir, "mountmgr.sys").toPath()).toString())
        assertEquals(newSharedGpu.absolutePath, Files.readSymbolicLink(File(driversDir, "sharedgpures.sys").toPath()).toString())
        assertFalse(Files.exists(File(driversDir, "legacyonly.sys").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertFalse(File(driversDir, "kernel32.dll").exists())
        assertEquals("127.0.0.1 localhost", etcHosts.readText())
        assertEquals("user driver", thirdParty.readText())

        val outside = tempFolder.newFolder("outside-drivers")
        val linkedPrefix = tempFolder.newFolder("linked-driver-prefix")
        val linkedSys32 = File(linkedPrefix, ".wine/drive_c/windows/system32").apply { mkdirs() }
        val symlinkedDrivers = File(linkedSys32, "drivers")
        Files.createSymbolicLink(symlinkedDrivers.toPath(), outside.toPath())
        try {
            linkWineBuiltinDrivers(linkedPrefix, newSrc, symlinkedDrivers, optDir, symlink)
            fail("Must reject symlinked drivers directory before writing links")
        } catch (_: SecurityException) {
            assertFalse(File(outside, "mountmgr.sys").exists())
        }
    }

    @Test
    fun prestartedWineServerUsesFixedBox64SettingsWithoutChangingTheGameEnvironment() {
        val gameEnv = mapOf("WINEPREFIX" to "/prefix", "BOX64_DYNAREC_STRONGMEM" to "0", "BOX64_DYNAREC_FASTROUND" to "1")
        assertEquals(
            mapOf(
                "WINEPREFIX" to "/prefix", "BOX64_DYNAREC_SAFEFLAGS" to "2", "BOX64_DYNAREC_STRONGMEM" to "2",
                "BOX64_DYNAREC_BIGBLOCK" to "0", "BOX64_DYNAREC_FASTNAN" to "0", "BOX64_DYNAREC_FASTROUND" to "0",
                "BOX64_DYNAREC_X87DOUBLE" to "1", "BOX64_DYNAREC_CALLRET" to "0", "BOX64_DYNAREC_WAIT" to "0",
            ),
            ShioriLaunchOrchestrator.wineServerPrestartEnvironment(gameEnv),
        )
        assertEquals("0", gameEnv["BOX64_DYNAREC_STRONGMEM"])
        assertEquals("1", gameEnv["BOX64_DYNAREC_FASTROUND"])
    }

    @Test
    fun textWritePreservesMtimeAndDoesNotFollowSymlinks() {
        val root = tempFolder.newFolder("textRoot")
        val target = File(root, "etc/fonts.conf")
        assertTrue(ArchiveExtractor.writeTextIfChangedNoFollow(root, target, "字體\n"))
        val stamp = FileTime.fromMillis(1_700_000_000_000)
        Files.setLastModifiedTime(target.toPath(), stamp)
        assertFalse(ArchiveExtractor.writeTextIfChangedNoFollow(root, target, "字體\n"))
        assertEquals(stamp, Files.getLastModifiedTime(target.toPath()))
        assertTrue(ArchiveExtractor.writeTextIfChangedNoFollow(root, target, "字体\n"))
        assertEquals("字体\n", target.readText())
        assertFalse(stamp == Files.getLastModifiedTime(target.toPath()))

        val outside = tempFolder.newFile("outside.conf").apply { writeText("字体\n") }
        Files.delete(target.toPath())
        Files.createSymbolicLink(target.toPath(), outside.toPath())
        assertTrue(ArchiveExtractor.writeTextIfChangedNoFollow(root, target, "字体\n"))
        assertFalse(Files.isSymbolicLink(target.toPath()))
        assertEquals("字体\n", outside.readText())

        val outsideDir = tempFolder.newFolder("outsideDir")
        Files.createSymbolicLink(File(root, "redirect").toPath(), outsideDir.toPath())
        try {
            ArchiveExtractor.writeTextIfChangedNoFollow(root, File(root, "redirect/fonts.conf"), "outside")
            fail("Should reject a symbolic-link parent")
        } catch (_: SecurityException) {
            assertFalse(File(outsideDir, "fonts.conf").exists())
        }
    }

    @Test
    fun virtualCdRomTracksOwnedLinkAndPreservesExternalEntriesAndRegistry() {
        val prefixRoot = tempFolder.newFolder("prefix")
        val prefix = File(prefixRoot, ".wine")
        val marker = File(prefix, ".shiori_virtual_cdrom_e")
        val first = tempFolder.newFolder("gameA").canonicalFile
        val second = tempFolder.newFolder("gameB").canonicalFile
        val drive = File(prefix, "dosdevices/e:").toPath()
        val patches = mutableListOf<Boolean?>()
        var external = 0
        fun map(game: File?) = ShioriLaunchOrchestrator.setVirtualCdRom(
            prefixRoot, prefix, game, onExternalMapping = { external++ }, patchDrive = { patches.add(it) },
        )

        map(first)
        assertEquals(first.toPath(), Files.readSymbolicLink(drive))
        assertEquals(first.path, marker.readText())
        map(second)
        assertEquals(second.toPath(), Files.readSymbolicLink(drive))
        assertEquals(second.path, marker.readText())
        map(null)
        assertFalse(Files.exists(drive))
        assertFalse(marker.exists())
        assertEquals(listOf(true, true, false), patches)

        Files.createSymbolicLink(drive, first.toPath())
        map(null)
        map(second)
        assertEquals(first.toPath(), Files.readSymbolicLink(drive))
        assertEquals(listOf(true, true, false, null, null), patches)
        assertEquals(1, external)
        assertFalse(marker.exists())

        Files.delete(drive)
        drive.toFile().writeText("keep")
        map(null)
        map(first)
        assertEquals("keep", drive.toFile().readText())
        assertEquals(2, external)
        assertTrue(patches.takeLast(2).all { it == null })
    }

    @Test
    fun virtualCdRomRetainsMarkerUntilOfflineRegistryRemovalSucceeds() {
        val prefixRoot = tempFolder.newFolder("prefix")
        val prefix = File(prefixRoot, ".wine")
        val marker = File(prefix, ".shiori_virtual_cdrom_e")
        val game = tempFolder.newFolder("game").canonicalFile
        ShioriLaunchOrchestrator.setVirtualCdRom(prefixRoot, prefix, game)
        try {
            ShioriLaunchOrchestrator.setVirtualCdRom(prefixRoot, prefix, null, patchDrive = { error("disk") })
            fail("Registry failure must be reported")
        } catch (e: IllegalStateException) {
            assertEquals("disk", e.message)
        }
        assertTrue(marker.exists())
        ShioriLaunchOrchestrator.setVirtualCdRom(prefixRoot, prefix, null, patchDrive = { assertEquals(false, it) })
        assertFalse(marker.exists())
    }

    @Test
    fun unityAndDxvkLaunchSettingsPreserveExistingOverrides() {
        val gameDir = tempFolder.newFolder("unity")
        val request = VnLaunchRequest(
            "unity", "Unity", gameDir, File(gameDir, "game.exe"), GameLocale.JA_JP, WineRuntimeMode.WOW64_BOX64,
            RendererBackend.DXVK_MODERN, VulkanDriverMode.SYSTEM, TranslatorPreset.COMPATIBILITY, emptyList(), emptySet(), false,
            engineId = "Unity",
        )
        assertFalse(request.mountVirtualCdRom)
        assertEquals(
            listOf("-force-gfx-direct", "-force-d3d11-singlethread", "-popupwindow", "-screen-fullscreen", "0"),
            ShioriLaunchOrchestrator.unityWindowSafeLaunchArgs(request),
        )
        assertEquals(
            listOf("-force-gfx-direct", "-force-d3d11-singlethread"),
            ShioriLaunchOrchestrator.unityWindowSafeLaunchArgs(request.copy(virtualDesktop = true)),
        )
        assertTrue(ShioriLaunchOrchestrator.unityWindowSafeLaunchArgs(request.copy(engineId = "kirikiri")).isEmpty())

        val unityBoxEnv = mutableMapOf("BOX64_DYNAREC_BIGBLOCK" to "1", "BOX64_DYNAREC_CALLRET" to "1")
        assertTrue(ShioriLaunchOrchestrator.applyUnityBox64Overrides(unityBoxEnv, request))
        assertEquals("0", unityBoxEnv["BOX64_DYNAREC_BIGBLOCK"])
        assertEquals("0", unityBoxEnv["BOX64_DYNAREC_CALLRET"])
        assertEquals("1", unityBoxEnv["BOX64_DYNAREC_STRONGMEM"])
        assertEquals("1", unityBoxEnv["BOX64_DYNAREC_WEAKBARRIER"])
        assertEquals("0", unityBoxEnv["BOX64_DYNAREC_WAIT"])

        val perfBoxEnv = mutableMapOf("BOX64_DYNAREC_BIGBLOCK" to "2")
        assertFalse(ShioriLaunchOrchestrator.applyUnityBox64Overrides(perfBoxEnv, request.copy(translatorPreset = TranslatorPreset.PERFORMANCE)))
        assertEquals("2", perfBoxEnv["BOX64_DYNAREC_BIGBLOCK"])
        assertFalse(ShioriLaunchOrchestrator.applyUnityBox64Overrides(perfBoxEnv, request.copy(engineId = "kirikiri")))

        val overrides = "version=n,b;d3d11=n"
        assertEquals("$overrides;winemenubuilder.exe=d", ShioriLaunchOrchestrator.withMenuBuilderDisabled(overrides))
        val explicit = "$overrides;winemenubuilder.exe=b"
        assertEquals(explicit, ShioriLaunchOrchestrator.withMenuBuilderDisabled(explicit))

        val expectedDxvkEnv = mapOf(
            "KEEP" to "1", "DXVK_ASYNC" to "1", "DXVK_GPLASYNCCACHE" to "1",
            "WRAPPER_EXTENSION_BLACKLIST" to "VK_EXT_swapchain_maintenance1;VK_KHR_present_id",
        )
        for (renderer in listOf(RendererBackend.DXVK_MODERN, RendererBackend.DXVK_SAREK)) {
            val env = mutableMapOf("KEEP" to "1")
            ShioriLaunchOrchestrator.applyGraphicsDiagnosticsEnv(env, renderer, false)
            assertEquals(expectedDxvkEnv, env)
            ShioriLaunchOrchestrator.applyGraphicsDiagnosticsEnv(env, renderer, true)
            assertEquals(expectedDxvkEnv + ("WRAPPER_LOG_LEVEL" to "info,error"), env)
        }
        val nativeEnv = mutableMapOf<String, String>()
        ShioriLaunchOrchestrator.applyGraphicsDiagnosticsEnv(nativeEnv, RendererBackend.WINED3D, false)
        assertTrue(nativeEnv.isEmpty())
        ShioriLaunchOrchestrator.applyGraphicsDiagnosticsEnv(nativeEnv, RendererBackend.WINED3D, true)
        assertEquals(mapOf("WRAPPER_LOG_LEVEL" to "info,error"), nativeEnv)

        val rootlessReg = ShioriLaunchOrchestrator.buildRuntimeUserRegPatches(GameLocale.ZH_CN, false, "1280x720")
        assertTrue(rootlessReg.any { it.section == "Software\\Wine\\X11 Driver" && it.name == "UseTakeFocus" && it.value == "N" })
        assertTrue(rootlessReg.any { it.section == "Software\\Wine\\Explorer" && it.name == "Desktop" && it.type == RegValueType.DELETE })
        val vdReg = ShioriLaunchOrchestrator.buildRuntimeUserRegPatches(GameLocale.JA_JP, true, "1280x720")
        assertTrue(vdReg.any { it.section == "Software\\Wine\\X11 Driver" && it.name == "UseTakeFocus" && it.value == "N" })
        assertTrue(vdReg.any { it.section == "Software\\Wine\\Explorer\\Desktops" && it.name == "Default" && it.value == "1280x720" })

        assertTrue(ShioriLaunchOrchestrator.shouldRetainWarmServer(forceCold = false, isRegistryHelper = false, userStopped = false, exitCode = 0))
        assertTrue(ShioriLaunchOrchestrator.shouldRetainWarmServer(forceCold = false, isRegistryHelper = false, userStopped = true, exitCode = 143))
        assertFalse(ShioriLaunchOrchestrator.shouldRetainWarmServer(forceCold = false, isRegistryHelper = true, userStopped = false, exitCode = 0))
        assertFalse(ShioriLaunchOrchestrator.shouldRetainWarmServer(forceCold = false, isRegistryHelper = true, userStopped = true, exitCode = 0))
        assertFalse(ShioriLaunchOrchestrator.shouldRetainWarmServer(forceCold = true, isRegistryHelper = false, userStopped = false, exitCode = 0))
    }

    @Test
    fun wrapperDisablePlacedFollowsBox64Mmap32MutualExclusion() {
        assertEquals("0", ShioriLaunchOrchestrator.resolveWrapperDisablePlaced(box64Mmap32 = "0", useArm64Ec = false))
        assertEquals("0", ShioriLaunchOrchestrator.resolveWrapperDisablePlaced(box64Mmap32 = null, useArm64Ec = false))
        assertEquals("1", ShioriLaunchOrchestrator.resolveWrapperDisablePlaced(box64Mmap32 = "1", useArm64Ec = false))
        assertEquals("0", ShioriLaunchOrchestrator.resolveWrapperDisablePlaced(box64Mmap32 = "1", useArm64Ec = true))
        assertEquals("0", ShioriLaunchOrchestrator.resolveWrapperDisablePlaced(box64Mmap32 = null, useArm64Ec = true))
    }

    @Test
    fun cncDdrawIniEnforcesGdiDefaultsAndRewritesPerGameRenderersWhilePreservingCompatKeys() {
        val generated = ShioriLaunchOrchestrator.buildShioriCncDdrawIni(null)
        assertTrue("[ddraw]" in generated)
        for (expected in listOf(
            "renderer=gdi",
            "savesettings=0",
            "devmode=true",
            "fullscreen=false",
            "windowed=true",
            "border=false",
            "width=0",
            "height=0",
            "maintas=true",
            "adjmouse=true",
            "center_window=1",
            "noactivateapp=true",
        )) {
            assertTrue("Missing $expected in generated INI", expected in generated)
        }

        val upstream = "\uFEFF; upstream comment\r\n" +
            "[ddraw]\r\n" +
            "renderer=auto\r\n" +
            "savesettings=1\r\n" +
            "windowed=false\r\n" +
            "fullscreen=true\r\n" +
            "maxfps=60\r\n" +
            "renderer=opengl\r\n" +
            "\r\n" +
            "[SampleStrategy]\r\n" +
            "renderer = opengl\r\n" +
            "fixchilds=2\r\n" +
            "hook=4\r\n" +
            "\r\n" +
            "[SampleRpg]\r\n" +
            "Renderer=direct3d9\r\n" +
            "singlecpu=true\r\n"
        val patched = ShioriLaunchOrchestrator.buildShioriCncDdrawIni(upstream)
        assertFalse("BOM must be stripped", patched.startsWith("\uFEFF"))
        assertFalse("renderer=auto" in patched)
        assertFalse("renderer=opengl" in patched)
        assertFalse("renderer = opengl" in patched)
        assertFalse("Renderer=direct3d9" in patched)
        assertTrue("maxfps=60" in patched)
        assertTrue("fixchilds=2" in patched)
        assertTrue("hook=4" in patched)
        assertTrue("singlecpu=true" in patched)
        assertEquals(3, patched.lines().count { it == "renderer=gdi" })
        assertEquals(1, patched.lines().count { it == "savesettings=0" })
        assertTrue("devmode=true" in patched)
        assertTrue("noactivateapp=true" in patched)

        // Upstream INI without [ddraw] still gets a prepended [ddraw] block and rewrites per-game renderer.
        val noMainSection = "[LegacyTitle]\nrenderer=opengl\nfixchilds=1\n"
        val withPrepended = ShioriLaunchOrchestrator.buildShioriCncDdrawIni(noMainSection)
        assertTrue(withPrepended.indexOf("[ddraw]") < withPrepended.indexOf("[LegacyTitle]"))
        assertFalse("renderer=opengl" in withPrepended)
        assertTrue("fixchilds=1" in withPrepended)
        assertEquals(2, withPrepended.lines().count { it == "renderer=gdi" })

        // Without a component template (e.g. ddraw.dll-only custom import), preserve existing prefix INI compat keys.
        val prefixRoot = tempFolder.newFolder("cnc-prefix")
        val syswow64 = File(prefixRoot, ".wine/drive_c/windows/syswow64").apply { mkdirs() }
        val existingPrefixIni = File(syswow64, "ddraw.ini").apply {
            writeText(
                "[ddraw]\nrenderer=opengl\nsavesettings=1\n\n[ClassicTitle]\nfixchilds=2\nmaxgameticks=60\nrenderer=opengl\n",
                Charsets.UTF_8,
            )
        }
        val fallbackTemplate = ShioriLaunchOrchestrator.resolveCncDdrawIniTemplate(null, prefixRoot, existingPrefixIni)
        assertNotNull(fallbackTemplate)
        val preserved = ShioriLaunchOrchestrator.buildShioriCncDdrawIni(fallbackTemplate)
        assertTrue("fixchilds=2" in preserved)
        assertTrue("maxgameticks=60" in preserved)
        assertFalse("renderer=opengl" in preserved)
        assertEquals(2, preserved.lines().count { it == "renderer=gdi" })

        // Component template takes precedence when present.
        val componentIni = tempFolder.newFile("component-ddraw.ini").apply {
            writeText("[ddraw]\nrenderer=auto\n\n[ComponentGame]\nhook=4\n", Charsets.UTF_8)
        }
        val fromComponent = ShioriLaunchOrchestrator.resolveCncDdrawIniTemplate(componentIni, prefixRoot, existingPrefixIni)
        assertTrue(fromComponent != null && "[ComponentGame]" in fromComponent)

        // Symlinked prefix INI must be rejected without reading outside prefixRoot.
        val outsideIni = tempFolder.newFile("outside-ddraw.ini").apply { writeText("[Outside]\nsecret=1\n") }
        Files.delete(existingPrefixIni.toPath())
        Files.createSymbolicLink(existingPrefixIni.toPath(), outsideIni.toPath())
        assertNull(ShioriLaunchOrchestrator.resolveCncDdrawIniTemplate(null, prefixRoot, existingPrefixIni))
    }

    @Test
    fun zinkAndWineD3dEnvSetsCompactDescriptorsAndOnlyInjectsWineD3dConfigForWineD3d() {
        val imageFs = tempFolder.newFolder("zink-imagefs")
        val logs = tempFolder.newFolder("zink-logs")
        val cacheDir = ShioriLaunchOrchestrator.prepareMesaShaderCacheDir(imageFs, logs)
        assertNotNull(cacheDir)
        assertTrue(cacheDir!!.isDirectory)

        val wineD3dEnv = mutableMapOf<String, String>()
        ShioriLaunchOrchestrator.applyZinkAndWineD3dEnv(wineD3dEnv, RendererBackend.WINED3D, cacheDir)
        assertEquals("lazy", wineD3dEnv["ZINK_DESCRIPTORS"])
        assertEquals("compact", wineD3dEnv["ZINK_DEBUG"])
        assertEquals("false", wineD3dEnv["MESA_SHADER_CACHE_DISABLE"])
        assertEquals("512MB", wineD3dEnv["MESA_SHADER_CACHE_MAX_SIZE"])
        assertEquals(cacheDir.absolutePath, wineD3dEnv["MESA_SHADER_CACHE_DIR"])
        assertEquals(ShioriLaunchOrchestrator.WINED3D_GL_CONFIG, wineD3dEnv["WINE_D3D_CONFIG"])

        for (other in listOf(RendererBackend.DXVK_MODERN, RendererBackend.DXVK_SAREK, RendererBackend.CNC_DDRAW)) {
            val env = mutableMapOf("WINE_D3D_CONFIG" to "stale")
            ShioriLaunchOrchestrator.applyZinkAndWineD3dEnv(env, other, cacheDir)
            assertEquals("lazy", env["ZINK_DESCRIPTORS"])
            assertEquals("compact", env["ZINK_DEBUG"])
            assertFalse("WINE_D3D_CONFIG must not leak into $other", "WINE_D3D_CONFIG" in env)
            val inherited = mutableMapOf("PATH" to "/bin", "WINE_D3D_CONFIG" to "stale-parent")
            ShioriLaunchOrchestrator.applyProcessEnvironment(inherited, env)
            assertFalse("WINE_D3D_CONFIG must be stripped from inherited parent env for $other", "WINE_D3D_CONFIG" in inherited)
        }

        // Symlinked cache parent must be rejected cleanly without writing outside imageFs.
        val symlinkedImageFs = tempFolder.newFolder("zink-sym-imagefs")
        val outside = tempFolder.newFolder("zink-outside")
        val usr = File(symlinkedImageFs, "usr").apply { mkdir() }
        Files.createSymbolicLink(File(usr, "var").toPath(), outside.toPath())
        assertNull(ShioriLaunchOrchestrator.prepareMesaShaderCacheDir(symlinkedImageFs, logs))
        assertFalse(File(outside, "cache").exists())
    }

    private fun assertRegion(region: GLRenderer.ActiveRegion, rect: List<Int>, fitted: Boolean) {
        assertEquals(rect, listOf(region.x, region.y, region.width, region.height))
        assertEquals(fitted, region.fitted)
    }

    private val dxvkDlls = setOf("d3d8.dll", "d3d9.dll", "d3d10.dll", "d3d10_1.dll", "d3d10core.dll", "d3d11.dll", "dxgi.dll")

    private fun assertStagesDxvkLayout(x64Name: String, x32Name: String) {
        val component = tempFolder.newFolder("component")
        val x64 = File(component, "release/$x64Name").apply { mkdirs() }
        val x32 = File(component, "release/$x32Name").apply { mkdirs() }
        val prefix = tempFolder.newFolder("prefix")
        val sys32 = File(prefix, ".wine/drive_c/windows/system32").apply { mkdirs() }
        val syswow = File(prefix, ".wine/drive_c/windows/syswow64").apply { mkdirs() }
        val builtin = File(tempFolder.root, "builtin.dll").apply { writeText("original builtin") }
        for (dll in dxvkDlls) {
            File(x64, dll).writeText("x64:$dll")
            File(x32, if (dll == "dxgi.dll") "DXGI.DLL" else dll).writeText("x32:$dll")
            Files.createSymbolicLink(File(sys32, dll).toPath(), builtin.toPath())
            val dangling = File(tempFolder.root, "missing.dll")
            Files.createSymbolicLink(File(syswow, dll).toPath(), dangling.toPath())
        }

        val staged = ShioriLaunchOrchestrator.stageDxvkFromDirectory(component, prefix, syswow, sys32)
        assertEquals(dxvkDlls, staged.stagedX64Dlls)
        assertEquals(dxvkDlls, staged.stagedX32Dlls)
        assertTrue(staged.hasCompleteDxgiPair)
        for (dll in dxvkDlls) {
            val dest64 = File(sys32, dll)
            val dest32 = File(syswow, dll)
            assertFalse(Files.isSymbolicLink(dest64.toPath()))
            assertFalse(Files.isSymbolicLink(dest32.toPath()))
            assertEquals("x64:$dll", dest64.readText())
            assertEquals("x32:$dll", dest32.readText())
        }
        assertEquals("original builtin", builtin.readText())
    }

    private fun parseDllOverrides(raw: String): Map<String, String> =
        raw.split(';').filter { it.isNotBlank() }.associate { it.substringBefore('=') to it.substringAfter('=') }

}
