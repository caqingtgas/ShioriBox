package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.renderer.GLRenderer
import com.winlator.cmod.xserver.Atom
import com.winlator.cmod.xserver.Property
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.XServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

class ObservabilityV0210Test {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun compositeDrawableLayersExcludesDesktopAndCompositesGameFrameChildAndModalInZOrder() {
        val blueArgb = 0xFF0000FF.toInt()
        val whiteArgb = 0xFFFFFFFF.toInt()
        val greenArgb = 0xFF00FF00.toInt()
        val redArgb = 0xFFFF0000.toInt()
        val yellowArgb = 0xFFFFFF00.toInt()

        val desktopLayer = GLRenderer.DrawableLayer(
            0, 0, 1280, 720, 1280,
            0, 0, 1280, 720,
            "explorer.exe\u0000desktop",
            "Default - Wine desktop",
            solidBgraBuffer(1280, 720, 1280, b = 0xFF, g = 0x00, r = 0x00),
        )
        val gameFrameLayer = GLRenderer.DrawableLayer(
            237, 38, 806, 644, 806,
            237, 38, 1043, 682,
            "sample_vn.exe",
            "Sample VN",
            solidBgraBuffer(806, 644, 806, b = 0xFF, g = 0xFF, r = 0xFF),
        )
        val childCanvasLayer = GLRenderer.DrawableLayer(
            240, 79, 800, 600, 800,
            240, 79, 1040, 679,
            "sample_vn.exe",
            "",
            solidBgraBuffer(800, 600, 800, b = 0x00, g = 0xFF, r = 0x00),
        )
        val modalDialogLayer = GLRenderer.DrawableLayer(
            500, 320, 279, 82, 279,
            500, 320, 779, 402,
            "sample_vn.exe",
            "Confirm",
            solidBgraBuffer(279, 82, 279, b = 0x00, g = 0x00, r = 0xFF),
        )
        val offscreenProbeLayer = GLRenderer.DrawableLayer(
            -1, -1, 1, 1, 1,
            0, 0, 0, 0,
            "",
            "",
            solidBgraBuffer(1, 1, 1, b = 0x00, g = 0xFF, r = 0xFF),
        )
        val tinyOnscreenProbeLayer = GLRenderer.DrawableLayer(
            0, 0, 1, 1, 1,
            0, 0, 1, 1,
            "",
            "",
            solidBgraBuffer(1, 1, 1, b = 0x00, g = 0xFF, r = 0xFF),
        )

        val frame = GLRenderer.compositeDrawableLayers(
            listOf(
                desktopLayer,
                gameFrameLayer,
                childCanvasLayer,
                modalDialogLayer,
                offscreenProbeLayer,
                tinyOnscreenProbeLayer,
            ),
            1280,
            720,
            640,
        )
        assertNotNull(frame)
        val expectedSize = GLRenderer.computeScaledSize(806, 644, 640)
        assertEquals(expectedSize[0], frame!!.width)
        assertEquals(expectedSize[1], frame.height)
        assertEquals(640, frame.width)
        assertEquals(511, frame.height)

        // Top menu strip belongs solely to parent game frame -> white.
        assertEquals(whiteArgb, frame.argbPixels[10 * frame.width + 320])
        // Main client area is covered by child D3D9 canvas -> green.
        assertEquals(greenArgb, frame.argbPixels[250 * frame.width + 100])
        // Center modal dialog overlays child canvas -> red.
        assertEquals(redArgb, frame.argbPixels[250 * frame.width + 320])
        // Desktop blue and tiny probe yellow must never appear in the composited output.
        assertFalse(frame.argbPixels.any { it == blueArgb })
        assertFalse(frame.argbPixels.any { it == yellowArgb })
    }

    @Test
    fun compositeDrawableLayersFallsBackToDesktopWhenNoGameWindowExists() {
        val blueArgb = 0xFF0000FF.toInt()
        val desktopLayer = GLRenderer.DrawableLayer(
            0, 0, 1280, 720, 1280,
            0, 0, 1280, 720,
            "explorer.exe\u0000desktop",
            "Default - Wine desktop",
            solidBgraBuffer(1280, 720, 1280, b = 0xFF, g = 0x00, r = 0x00),
        )

        val frame = GLRenderer.compositeDrawableLayers(listOf(desktopLayer), 1280, 720, 640)
        assertNotNull(frame)
        assertEquals(640, frame!!.width)
        assertEquals(360, frame.height)
        assertTrue(frame.argbPixels.all { it == blueArgb })

        assertTrue(GLRenderer.isDesktopShellWindow("explorer.exe\u0000desktop", "", ""))
        assertTrue(GLRenderer.isDesktopShellWindow("Progman", "", ""))
        assertTrue(GLRenderer.isDesktopShellWindow("WorkerW", "", ""))
        assertTrue(GLRenderer.isDesktopShellWindow("Shell_TrayWnd", "", ""))
        assertTrue(GLRenderer.isDesktopShellWindow("Shell_SecondaryTrayWnd", "", ""))
        assertTrue(GLRenderer.isDesktopShellWindow("other.exe", "Default - Wine Desktop ", ""))
        assertTrue(GLRenderer.isDesktopShellWindow("", "", "Default - Wine desktop"))
        assertFalse(GLRenderer.isDesktopShellWindow("sample_vn.exe", "Sample VN", "Sample VN"))
    }

    @Test
    fun compositeDrawableLayersHonorsNonTightGpuImageStride() {
        val width = 100
        val height = 60
        val stride = 128
        val buf = ByteBuffer.allocateDirect(stride * height * 4)
        for (y in 0 until height) {
            for (x in 0 until stride) {
                val idx = (y * stride + x) * 4
                when {
                    x < 50 -> {
                        // Green (BGRA)
                        buf.put(idx, 0x00)
                        buf.put(idx + 1, 0xFF.toByte())
                        buf.put(idx + 2, 0x00)
                        buf.put(idx + 3, 0xFF.toByte())
                    }
                    x < width -> {
                        // Red (BGRA)
                        buf.put(idx, 0x00)
                        buf.put(idx + 1, 0x00)
                        buf.put(idx + 2, 0xFF.toByte())
                        buf.put(idx + 3, 0xFF.toByte())
                    }
                    else -> {
                        // Padding columns: Blue (BGRA) - must never bleed into sampled rows
                        buf.put(idx, 0xFF.toByte())
                        buf.put(idx + 1, 0x00)
                        buf.put(idx + 2, 0x00)
                        buf.put(idx + 3, 0xFF.toByte())
                    }
                }
            }
        }
        val layer = GLRenderer.DrawableLayer(
            0, 0, width, height, stride,
            0, 0, width, height,
            "sample_vn.exe",
            "StrideTest",
            buf,
        )

        val frame = GLRenderer.compositeDrawableLayers(listOf(layer), width, height, width)
        assertNotNull(frame)
        assertEquals(width, frame!!.width)
        assertEquals(height, frame.height)
        val greenArgb = 0xFF00FF00.toInt()
        val redArgb = 0xFFFF0000.toInt()
        val blueArgb = 0xFF0000FF.toInt()
        for (y in 0 until height) {
            assertEquals("Row $y left half should be green", greenArgb, frame.argbPixels[y * width + 10])
            assertEquals("Row $y seam-1 should be green", greenArgb, frame.argbPixels[y * width + 49])
            assertEquals("Row $y seam should be red", redArgb, frame.argbPixels[y * width + 50])
            assertEquals("Row $y right edge should be red", redArgb, frame.argbPixels[y * width + 99])
        }
        assertFalse(frame.argbPixels.any { it == blueArgb })
    }

    @Test
    fun isEligibleFirstWindowRejectsShellAndProbesAndAcceptsGameAndChildCanvases() {
        val root = testWindow(id = 1, width = 1280, height = 720, io = true)
        val tinyProbe = testWindow(id = 2, width = 1, height = 1, io = true).also(root::addChild)
        val inputOnly = testWindow(id = 3, width = 800, height = 600, io = false, className = "sample_vn.exe", name = "Main").also(root::addChild)
        val explorerBar = testWindow(id = 4, width = 160, height = 20, io = true, className = "explorer.exe", name = "").also(root::addChild)
        val wineDesktop = testWindow(
            id = 5, width = 1280, height = 720, io = true,
            className = "explorer.exe\u0000desktop", netName = "Default - Wine Desktop",
        ).also(root::addChild)
        val wineDesktopByTitle = testWindow(
            id = 6, width = 1280, height = 720, io = true,
            className = "shell_host.exe", name = "Default - Wine desktop",
        ).also(root::addChild)
        val gameWindow = testWindow(
            id = 7, width = 800, height = 619, io = true,
            className = "sample_vn.exe", netName = "Sample VN",
        ).also(root::addChild)
        val childRenderCanvas = testWindow(
            id = 8, width = 1280, height = 720, io = true,
            className = "", name = "",
        ).also(gameWindow::addChild)
        val unmappedParent = testWindow(
            id = 9, width = 800, height = 600, io = true,
            className = "sample_vn.exe", netName = "Hidden Parent",
        ).apply { attributes.isMapped = false }.also(root::addChild)
        val mappedChildUnderHiddenParent = testWindow(
            id = 10, width = 800, height = 600, io = true,
            className = "sample_vn.exe", netName = "Hidden Child",
        ).also(unmappedParent::addChild)
        val offscreenWindow = testWindow(
            id = 11, x = 1400, y = 0, width = 800, height = 600, io = true,
            className = "sample_vn.exe", netName = "Offscreen",
        ).also(root::addChild)

        assertFalse(ShioriLaunchOrchestrator.isEligibleFirstWindow(root, root, 1280, 720))
        assertFalse(ShioriLaunchOrchestrator.isEligibleFirstWindow(tinyProbe, root, 1280, 720))
        assertFalse(ShioriLaunchOrchestrator.isEligibleFirstWindow(inputOnly, root, 1280, 720))
        assertFalse(ShioriLaunchOrchestrator.isEligibleFirstWindow(explorerBar, root, 1280, 720))
        assertFalse(ShioriLaunchOrchestrator.isEligibleFirstWindow(wineDesktop, root, 1280, 720))
        assertFalse(ShioriLaunchOrchestrator.isEligibleFirstWindow(wineDesktopByTitle, root, 1280, 720))
        assertFalse(ShioriLaunchOrchestrator.isEligibleFirstWindow(mappedChildUnderHiddenParent, root, 1280, 720))
        assertFalse(ShioriLaunchOrchestrator.isEligibleFirstWindow(offscreenWindow, root, 1280, 720))
        assertTrue(ShioriLaunchOrchestrator.isEligibleFirstWindow(gameWindow, root, 1280, 720))
        assertTrue(ShioriLaunchOrchestrator.isEligibleFirstWindow(childRenderCanvas, root, 1280, 720))
    }

    @Test
    fun heartbeatMilestonesRecentGlReuseAndRuntimeModelAdditionsMatchContract() {
        assertArrayEquals(
            longArrayOf(5_000L, 15_000L, 30_000L, 60_000L),
            ShioriLaunchOrchestrator.HEARTBEAT_MILESTONES_MS,
        )

        val validGl = CanvasFrameSnapshot(
            jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01),
            width = 640,
            height = 360,
            source = "gl",
            blackRatio = 0.1f,
            meanLuma = 96f,
            captureMs = 12L,
        )
        val drawableSnap = validGl.copy(source = "drawable")
        val emptyGl = validGl.copy(jpegBytes = ByteArray(0))
        val nullBytesGl = validGl.copy(jpegBytes = null)

        val baseNanos = 10_000_000_000L
        assertTrue(ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(validGl, baseNanos, baseNanos))
        assertTrue(
            ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(
                validGl,
                baseNanos,
                baseNanos + TimeUnit.MILLISECONDS.toNanos(1_500L),
            ),
        )
        assertTrue(
            ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(
                validGl,
                baseNanos,
                baseNanos + TimeUnit.MILLISECONDS.toNanos(3_000L),
            ),
        )
        assertFalse(
            ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(
                validGl,
                baseNanos,
                baseNanos + TimeUnit.MILLISECONDS.toNanos(3_001L),
            ),
        )
        assertFalse(ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(validGl, baseNanos, baseNanos - 1_000_000L))
        assertFalse(ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(validGl, 0L, baseNanos))
        assertFalse(ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(drawableSnap, baseNanos, baseNanos + 1_000_000L))
        assertFalse(ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(emptyGl, baseNanos, baseNanos + 1_000_000L))
        assertFalse(ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(nullBytesGl, baseNanos, baseNanos + 1_000_000L))
        assertFalse(ShioriLaunchOrchestrator.shouldReuseRecentGlCanvas(null, baseNanos, baseNanos + 1_000_000L))

        val outcomeDefault = VnSessionOutcome(
            sessionId = "sess-v0210",
            exitCode = 0,
            durationMs = 500L,
            logFile = null,
            rawLogSnippet = "",
            findings = emptyList(),
        )
        assertNull(outcomeDefault.runtimeStatusAtExit)
        assertEquals(-1L, outcomeDefault.prefixGenerationAtExit)
        val genBefore = ShioriLaunchOrchestrator.currentPrefixGeneration()
        val genAfter = ShioriLaunchOrchestrator.recordPrefixMutation()
        assertEquals(genBefore + 1L, genAfter)
        assertEquals(genAfter, ShioriLaunchOrchestrator.currentPrefixGeneration())

        val status = RuntimeInstallStatus(
            isReadyToLaunch = true,
            installedIds = setOf("bionic-imagefs"),
            missingRequiredIds = emptyList(),
            imageFsVersion = "1.0",
            wineBinaryPath = "/opt/wine",
            box64BinaryPath = "/usr/bin/box64",
            notoFontInstalled = true,
            lavFiltersInstalled = true,
        )
        assertEquals(status, outcomeDefault.copy(runtimeStatusAtExit = status).runtimeStatusAtExit)

        val stubSession = object : ActiveVnSession {
            override val sessionId: String = "sess-v0210"
            override fun sendMouseClick(x: Int, y: Int, rightButton: Boolean) = Unit
            override fun sendMouseScroll(up: Boolean) = Unit
            override fun setCtrlHeld(held: Boolean) = Unit
            override fun sendKeyTap(xKeySym: Int) = Unit
            override fun stopGracefully(reason: String) = Unit
        }
        stubSession.prepareExitCanvasBeforeSurfaceDetach()
        stubSession.prepareExitCanvasBeforeSurfaceDetach(90L)
    }

    @Test
    fun parseProcIoAndSummarizeActiveStorageFdsFilterAndSortLargestEight() {
        val parsed = parseProcIo(
            "rchar: 987654321\nwchar: 1234\nsyscr: 4567\nsyscw: 89\nread_bytes: 4096\n",
        )
        assertEquals(987_654_321L, parsed.rchar)
        assertEquals(4_567L, parsed.syscr)
        assertNull(parsed.error)

        val missingFields = parseProcIo("wchar: 123\n")
        assertNull(missingFields.rchar)
        assertNull(missingFields.syscr)
        assertEquals("missing_fields", missingFields.error)

        val base = temp.newFolder("container-fds")
        val proc = temp.newFolder("proc-fds")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)
        val scope = WineProcessScope(container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })

        val gameDir = temp.newFolder("SampleGame")
        val runtimeAsset = File(container.imageFsRoot, "usr/share/internal.dat").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(4096))
        }
        val wineAsset = File(container.wineRoot, "lib/wine_internal.bin").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(4096))
        }

        val procDir = File(proc, "30").apply { mkdir() }
        val fdDir = File(procDir, "fd").apply { mkdir() }

        // 10 synthetic game assets of distinct sizes -> top 8 largest reported, total count = 10.
        val assetSpecs = listOf(
            10 to ("chunk01.resS" to 10_000),
            11 to ("chunk02.assets" to 9_000),
            12 to ("chunk03.arc" to 8_000),
            13 to ("chunk04.xp3" to 7_000),
            14 to ("chunk05.pck" to 6_000),
            15 to ("chunk06.mp4" to 5_000),
            16 to ("chunk07.ogg" to 4_000),
            17 to ("chunk08.cpk" to 3_000),
            18 to ("chunk09.rpa" to 2_000),
            19 to ("chunk10.dat" to 1_000),
        )
        for ((fdNum, spec) in assetSpecs) {
            val (name, size) = spec
            val file = File(gameDir, name).apply { writeBytes(ByteArray(size)) }
            Files.createSymbolicLink(File(fdDir, fdNum.toString()).toPath(), file.toPath())
        }
        // Excluded targets: runtime paths, system/dev/proc paths, sockets, pipes, and directories.
        Files.createSymbolicLink(File(fdDir, "20").toPath(), runtimeAsset.toPath())
        Files.createSymbolicLink(File(fdDir, "21").toPath(), wineAsset.toPath())
        Files.createSymbolicLink(File(fdDir, "22").toPath(), gameDir.toPath())
        Files.createSymbolicLink(File(fdDir, "23").toPath(), File("/dev/null").toPath())
        Files.createSymbolicLink(File(fdDir, "24").toPath(), File("/system/lib64/libc.so").toPath())
        Files.createSymbolicLink(File(fdDir, "25").toPath(), File("/proc/self/stat").toPath())
        Files.createSymbolicLink(File(fdDir, "26").toPath(), File("socket:[12345]").toPath())
        Files.createSymbolicLink(File(fdDir, "27").toPath(), File("pipe:[67890]").toPath())

        val summary = scope.summarizeActiveStorageFds(procDir)
        assertTrue("Expected storageFds=10, got: $summary", summary.startsWith("storageFds=10 ["))
        assertTrue(summary.contains("fd10=SampleGame/chunk01.resS(10000B)"))
        assertTrue(summary.contains("fd17=SampleGame/chunk08.cpk(3000B)"))
        assertTrue(
            summary.indexOf("fd10=SampleGame/chunk01.resS(10000B)") <
                summary.indexOf("fd11=SampleGame/chunk02.assets(9000B)"),
        )
        assertFalse("9th largest should be omitted", summary.contains("chunk09.rpa"))
        assertFalse("10th largest should be omitted", summary.contains("chunk10.dat"))
        assertFalse("imageFsRoot asset must be excluded", summary.contains("internal.dat"))
        assertFalse("wineRoot asset must be excluded", summary.contains("wine_internal.bin"))
        assertFalse("Directory FD must be skipped", summary.contains("fd22="))
        assertFalse("System/dev/proc/socket FDs must be excluded", summary.contains("libc.so") || summary.contains("socket:"))

        // Storage-prefix match without asset extension (unstat'able synthetic path -> ?B)
        val storagePrefixProc = File(proc, "33").apply { mkdir() }
        val storagePrefixFdDir = File(storagePrefixProc, "fd").apply { mkdir() }
        Files.createSymbolicLink(
            File(storagePrefixFdDir, "5").toPath(),
            File("/storage/emulated/0/Games/SampleTitle/script.scn").toPath(),
        )
        assertEquals(
            "storageFds=1 [fd5=SampleTitle/script.scn(?B)]",
            scope.summarizeActiveStorageFds(storagePrefixProc),
        )

        // Missing fd directory -> fdErr=ENOENT
        val missingProcDir = File(proc, "31").apply { mkdir() }
        assertEquals("fdErr=ENOENT", scope.summarizeActiveStorageFds(missingProcDir))

        // Non-symlink entry inside fd/ triggers readSymbolicLink error -> explicitly reported as denied=1(...)
        val deniedProc = File(proc, "34").apply { mkdir() }
        val deniedFdDir = File(deniedProc, "fd").apply { mkdir() }
        File(deniedFdDir, "5").writeText("not-a-symlink")
        val deniedSummary = scope.summarizeActiveStorageFds(deniedProc)
        assertTrue(
            "Expected explicit denied count on unreadable fd link, got: $deniedSummary",
            deniedSummary.startsWith("storageFds=0 [] denied=1("),
        )

        // Regular file masquerading as fd directory -> explicit fdErr
        val notDirProc = File(proc, "32").apply {
            mkdir()
            File(this, "fd").writeText("not a directory")
        }
        val notDirErr = scope.summarizeActiveStorageFds(notDirProc)
        assertTrue("Expected fdErr=..., got: $notDirErr", notDirErr.startsWith("fdErr="))
        assertFalse(notDirErr.contains('\n'))
    }

    @Test
    fun captureLiveThreadSnapshotEmitsHotIoAndHotFdsOnContextSwitchSpikeAndHandlesProcErrors() {
        val base = temp.newFolder("container-hotio")
        val proc = temp.newFolder("proc-hotio")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)
        val gameAssets = temp.newFolder("SampleAssets")
        val resSFile = File(gameAssets, "sharedassets0.resS").apply { writeBytes(ByteArray(2048)) }
        val arcFile = File(gameAssets, "voice.arc").apply { writeBytes(ByteArray(512)) }
        val runtimeIgnored = File(container.imageFsRoot, "usr/lib/ignored.dat").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(8192))
        }

        val gameProc = File(proc, "20").apply {
            mkdir()
            File(this, "stat").writeText("20 (sample_vn.exe) R " + (List(18) { "0" } + 105L).joinToString(" "))
            File(this, "cmdline").writeText("D:\\Games\\SampleAssets\\sample_vn.exe\u0000")
            File(this, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
            File(this, "maps").writeText(
                "7000100000-7000200000 r-xp 00001000 00:00 0 /opt/proton/lib/wine/aarch64-unix/ntdll.so\n",
            )
            File(this, "io").writeText("rchar: 10000\nwchar: 0\nsyscr: 50\nsyscw: 0\n")
            val td = File(this, "task/21").apply { mkdirs() }
            File(td, "comm").writeText("MainThread\n")
            File(td, "stat").writeText("21 (MainThread) R 0 0 0 0 0 0 0 0 0 0 200 100 0 0 0 0 0 0 105\n")
            File(td, "wchan").writeText("futex_wait\n")
            File(td, "syscall").writeText("73 0x1 0x2 0x0 0x0 0x0 0x0 0x7ff000 0x7000104abc\n")
            File(td, "status").writeText("voluntary_ctxt_switches:\t1000\nnonvoluntary_ctxt_switches:\t10\n")
            val fdDir = File(this, "fd").apply { mkdir() }
            Files.createSymbolicLink(File(fdDir, "7").toPath(), resSFile.toPath())
            Files.createSymbolicLink(File(fdDir, "9").toPath(), arcFile.toPath())
            Files.createSymbolicLink(File(fdDir, "4").toPath(), runtimeIgnored.toPath())
            Files.createSymbolicLink(File(fdDir, "3").toPath(), File("socket:[777]").toPath())
        }

        val scope = WineProcessScope(container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })

        val snap = scope.captureLiveThreadSnapshot(
            maxProcesses = 4,
            maxThreadsPerProcess = 8,
            sampleDeltaMs = 100L,
            onDeltaWait = {
                atomicWriteText(
                    File(gameProc, "task/21/status"),
                    "voluntary_ctxt_switches:\t1800\nnonvoluntary_ctxt_switches:\t40\n",
                )
                atomicWriteText(
                    File(gameProc, "io"),
                    "rchar: 75536\nwchar: 0\nsyscr: 170\nsyscw: 0\n",
                )
            },
        )

        assertTrue("HotDelta line must remain intact:\n$snap", snap.contains("HotDelta(100ms) pid=20 tid=21 state=R dU=+0 dS=+0 wchan=futex_wait"))
        assertTrue(
            "Expected HotIo delta line:\n$snap",
            snap.contains("HotIo(100ms) pid=20 dCs=+830 dRchar=+65536 dSyscr=+120 rchar=75536 syscr=170"),
        )
        assertTrue(
            "Expected HotFds with sorted synthetic storage assets:\n$snap",
            snap.contains("HotFds pid=20 storageFds=2 [fd7=SampleAssets/sharedassets0.resS(2048B), fd9=SampleAssets/voice.arc(512B)]"),
        )

        // Error case: io is an unreadable directory (EISDIR) and fd directory is missing (ENOENT) while cs spikes.
        val errProcDir = temp.newFolder("proc-hotio-err")
        val errGame = File(errProcDir, "22").apply {
            mkdir()
            File(this, "stat").writeText("22 (sample_vn.exe) R " + (List(18) { "0" } + 106L).joinToString(" "))
            File(this, "cmdline").writeText("D:\\Games\\SampleAssets\\sample_vn.exe\u0000")
            File(this, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
            File(this, "io").mkdir()
            val td = File(this, "task/23").apply { mkdirs() }
            File(td, "comm").writeText("MainThread\n")
            File(td, "stat").writeText("23 (MainThread) R 0 0 0 0 0 0 0 0 0 0 200 100 0 0 0 0 0 0 106\n")
            File(td, "wchan").writeText("futex_wait\n")
            File(td, "syscall").writeText("running\n")
            File(td, "status").writeText("voluntary_ctxt_switches:\t500\nnonvoluntary_ctxt_switches:\t5\n")
        }

        val errScope = WineProcessScope(container, proc = errProcDir, myPid = 10, myUid = 111, uidOf = { 111 })
        val errSnap = errScope.captureLiveThreadSnapshot(
            maxProcesses = 4,
            maxThreadsPerProcess = 8,
            sampleDeltaMs = 100L,
            onDeltaWait = {
                atomicWriteText(
                    File(errGame, "task/23/status"),
                    "voluntary_ctxt_switches:\t1200\nnonvoluntary_ctxt_switches:\t15\n",
                )
            },
        )

        assertTrue("HotDelta must remain intact on io/fd errors:\n$errSnap", errSnap.contains("HotDelta(100ms) pid=22 tid=23"))
        assertTrue("Expected ioErr=EISDIR:\n$errSnap", errSnap.contains("HotIo(100ms) pid=22 dCs=+710 ioErr=EISDIR"))
        assertTrue("Expected fdErr=ENOENT:\n$errSnap", errSnap.contains("HotFds pid=22 fdErr=ENOENT"))

        // Below threshold (dCs == 0): must NOT emit HotIo or HotFds.
        val quietSnap = errScope.captureLiveThreadSnapshot(
            maxProcesses = 4,
            maxThreadsPerProcess = 8,
            sampleDeltaMs = 20L,
            onDeltaWait = {},
        )
        assertTrue(quietSnap.contains("HotDelta(20ms) pid=22 tid=23"))
        assertFalse(quietSnap.contains("HotIo("))
        assertFalse(quietSnap.contains("HotFds "))
    }

    @Test
    fun captureLiveThreadSnapshotDualSamplesGameAndBlockedWineserverWithLoweredThreshold() {
        assertEquals(150L, WineProcessScope.HOT_CS_DELTA_THRESHOLD)

        val base = temp.newFolder("container-dual")
        val proc = temp.newFolder("proc-dual")
        val container = WineContainer(false, File(base, "wine"), File(base, "fs"), base)
        val storageRoot = temp.newFolder("storage-dual")
        val saveSubdir = File(storageRoot, "SaveData.arc").apply { mkdirs() }
        val arcFile = File(storageRoot, "effect.arc").apply { writeBytes(ByteArray(1024)) }

        val gameProc = File(proc, "30").apply {
            mkdir()
            File(this, "stat").writeText("30 (sample_vn.exe) S " + (List(18) { "0" } + 110L).joinToString(" "))
            File(this, "cmdline").writeText("D:\\Games\\Sample\\sample_vn.exe\u0000")
            File(this, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
            File(this, "io").writeText("rchar: 1000\nwchar: 0\nsyscr: 10\nsyscw: 0\n")
            val td = File(this, "task/31").apply { mkdirs() }
            File(td, "comm").writeText("MainThread\n")
            File(td, "stat").writeText("31 (MainThread) S 0 0 0 0 0 0 0 0 0 0 120 80 0 0 0 0 0 0 110\n")
            File(td, "wchan").writeText("pipe_read\n")
            File(td, "syscall").writeText("63 0x6 0x100 0x40 0x0 0x0 0x0 0x7ff000 0x70001000\n")
            File(td, "status").writeText("voluntary_ctxt_switches:\t500\nnonvoluntary_ctxt_switches:\t10\n")
            val fdDir = File(this, "fd").apply { mkdir() }
            Files.createSymbolicLink(File(fdDir, "8").toPath(), arcFile.toPath())
        }

        val serverProc = File(proc, "40").apply {
            mkdir()
            File(this, "stat").writeText("40 (wineserver) S " + (List(18) { "0" } + 101L).joinToString(" "))
            File(this, "cmdline").writeText("${container.wineServerBin.absolutePath}\u0000")
            File(this, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
            File(this, "io").writeText("rchar: 2000\nwchar: 0\nsyscr: 20\nsyscw: 0\n")
            val td = File(this, "task/40").apply { mkdirs() }
            File(td, "comm").writeText("wineserver\n")
            File(td, "stat").writeText("40 (wineserver) S 0 0 0 0 0 0 0 0 0 0 10 15 0 0 0 0 0 0 101\n")
            File(td, "wchan").writeText("fuse_simple_request\n")
            File(td, "syscall").writeText("56 0x3 0x200 0x0 0x0 0x0 0x0 0x7ff000 0x70002000\n")
            File(td, "status").writeText("voluntary_ctxt_switches:\t300\nnonvoluntary_ctxt_switches:\t2\n")
            val fdDir = File(this, "fd").apply { mkdir() }
            Files.createSymbolicLink(File(fdDir, "11").toPath(), arcFile.toPath())
            Files.createSymbolicLink(File(fdDir, "12").toPath(), saveSubdir.toPath())
        }

        val scope = WineProcessScope(container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
        var deltaWaitCalls = 0
        val snap = scope.captureLiveThreadSnapshot(
            maxProcesses = 4,
            maxThreadsPerProcess = 8,
            sampleDeltaMs = 100L,
            onDeltaWait = {
                deltaWaitCalls++
                // Game spikes +210 cs (above new 150 threshold, below old 500 threshold).
                atomicWriteText(
                    File(gameProc, "task/31/status"),
                    "voluntary_ctxt_switches:\t700\nnonvoluntary_ctxt_switches:\t20\n",
                )
                atomicWriteText(
                    File(gameProc, "io"),
                    "rchar: 14000\nwchar: 0\nsyscr: 210\nsyscw: 0\n",
                )
                // Server stays blocked in fuse_simple_request with small cs delta (+20) and still captures IO/FDs.
                atomicWriteText(
                    File(serverProc, "task/40/status"),
                    "voluntary_ctxt_switches:\t318\nnonvoluntary_ctxt_switches:\t4\n",
                )
                atomicWriteText(
                    File(serverProc, "io"),
                    "rchar: 6000\nwchar: 0\nsyscr: 45\nsyscw: 0\n",
                )
            },
        )

        assertEquals("Dual capture must share a single delta wait window", 1, deltaWaitCalls)
        assertTrue("Expected game HotDelta:\n$snap", snap.contains("HotDelta(100ms) pid=30 tid=31"))
        assertTrue("Expected game HotIo at dCs=+210 (>150):\n$snap", snap.contains("HotIo(100ms) pid=30 dCs=+210 dRchar=+13000 dSyscr=+200"))
        assertTrue("Expected game HotFds:\n$snap", snap.contains("HotFds pid=30 storageFds=1 [fd8=storage-dual/effect.arc(1024B)]"))
        assertTrue("Expected wineserver HotDelta:\n$snap", snap.contains("HotDelta(100ms) pid=40 tid=40 state=S dU=+0 dS=+0 wchan=fuse_simple_request"))
        assertTrue("Expected wineserver HotIo:\n$snap", snap.contains("HotIo(100ms) pid=40 dCs=+20 dRchar=+4000 dSyscr=+25"))
        assertTrue(
            "Expected wineserver HotFds including file and dir:\n$snap",
            snap.contains("HotFds pid=40 storageFds=2 [fd11=storage-dual/effect.arc(1024B), fd12=storage-dual/SaveData.arc/(dir)]"),
        )
        assertTrue("Expected HotSyscalls burst line:\n$snap", snap.contains("HotSyscalls(10x2ms) pid=40 tid=40 n=10"))
    }

    @Test
    fun svchostIsClassifiedAsHeadlessServiceAndHotIoCapturesWriteStatsAndSyscallBurst() {
        val base = temp.newFolder("container-svchost")
        val proc = temp.newFolder("proc-svchost")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)

        // 1. Both full-path and bare svchost.exe must NOT keep gameClientState == RUNNING.
        File(proc, "50").apply {
            mkdir()
            File(this, "stat").writeText("50 (svchost.exe) S " + (List(18) { "0" } + 101L).joinToString(" "))
            File(this, "cmdline").writeText("C:\\windows\\system32\\svchost.exe\u0000-k\u0000LocalServiceNetworkRestricted\u0000")
            File(this, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
            val td = File(this, "task/50").apply { mkdirs() }
            File(td, "comm").writeText("svchost.exe\n")
            File(td, "stat").writeText("50 (svchost.exe) S 0 0 0 0 0 0 0 0 0 0 1 2 0 0 0 0 0 0 101\n")
            File(td, "wchan").writeText("do_sys_poll\n")
        }
        File(proc, "51").apply {
            mkdir()
            File(this, "stat").writeText("51 (svchost.exe) S " + (List(18) { "0" } + 102L).joinToString(" "))
            File(this, "cmdline").writeText("svchost.exe\u0000-k\u0000LocalServiceNetworkRestricted\u0000")
            File(this, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
            val td = File(this, "task/51").apply { mkdirs() }
            File(td, "comm").writeText("svchost.exe\n")
            File(td, "stat").writeText("51 (svchost.exe) S 0 0 0 0 0 0 0 0 0 0 0 1 0 0 0 0 0 0 102\n")
            File(td, "wchan").writeText("do_sys_poll\n")
        }
        val serverProc = File(proc, "52").apply {
            mkdir()
            File(this, "stat").writeText("52 (wineserver) R " + (List(18) { "0" } + 100L).joinToString(" "))
            File(this, "cmdline").writeText("${container.wineServerBin.absolutePath}\u0000")
            File(this, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
            File(this, "io").writeText("rchar: 1000\nwchar: 2000\nsyscr: 10\nsyscw: 20\n")
            val td = File(this, "task/52").apply { mkdirs() }
            File(td, "comm").writeText("wineserver\n")
            File(td, "stat").writeText("52 (wineserver) R 0 0 0 0 0 0 0 0 0 0 100 200 0 0 0 0 0 0 100\n")
            File(td, "wchan").writeText("0\n")
            File(td, "syscall").writeText("56 0x3 0x200 0x0 0x0 0x0 0x0 0x7ff000 0x70002000\n")
            File(td, "status").writeText("voluntary_ctxt_switches:\t100\nnonvoluntary_ctxt_switches:\t5\n")
            File(this, "fd").mkdir()
        }

        val scope = WineProcessScope(container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
        assertEquals(
            "svchost.exe alone must report STOPPED so LauncherHandoff exits cleanly",
            WineStopState.STOPPED,
            scope.gameClientState(File("sample_launcher.exe")),
        )

        var burstStep = 0
        val snap = scope.captureLiveThreadSnapshot(
            maxProcesses = 6,
            maxThreadsPerProcess = 8,
            sampleDeltaMs = 50L,
            onDeltaWait = {
                atomicWriteText(
                    File(serverProc, "task/52/status"),
                    "voluntary_ctxt_switches:\t400\nnonvoluntary_ctxt_switches:\t15\n",
                )
                atomicWriteText(
                    File(serverProc, "io"),
                    "rchar: 17000\nwchar: 26000\nsyscr: 260\nsyscw: 320\n",
                )
            },
            onBurstWait = {
                burstStep++
                if (burstStep >= 4) {
                    atomicWriteText(File(serverProc, "task/52/syscall"), "63 0x6 0x100 0x40 0x0 0x0 0x0 0x7ff000 0x70002000\n")
                    atomicWriteText(File(serverProc, "task/52/wchan"), "pipe_read\n")
                }
            },
        )
        assertTrue("Full-path svchost.exe must be role=service:\n$snap", snap.contains("PID=50 role=service cmd=svchost.exe"))
        assertTrue("Bare svchost.exe must be role=helper (not game):\n$snap", snap.contains("PID=51 role=helper cmd=svchost.exe"))
        assertFalse("svchost.exe must never be role=game:\n$snap", snap.contains("role=game cmd=svchost.exe"))
        assertTrue(
            "HotIo must include write deltas and totals:\n$snap",
            snap.contains("HotIo(50ms) pid=52 dCs=+310 dRchar=+16000 dSyscr=+250 rchar=17000 syscr=260 dWchar=+24000 dSyscw=+300 wchar=26000 syscw=320"),
        )
        assertTrue(
            "HotSyscalls burst must aggregate 10 samples cleanly:\n$snap",
            snap.contains("HotSyscalls(10x2ms) pid=52 tid=52 n=10 [sys=63(pipe_read)x6, sys=56(0)x4]"),
        )
    }

    private fun solidBgraBuffer(width: Int, height: Int, stride: Int, b: Int, g: Int, r: Int): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(stride * height * 4)
        val bb = b.toByte()
        val bg = g.toByte()
        val br = r.toByte()
        val ba = 0xFF.toByte()
        for (y in 0 until height) {
            val rowBase = y * stride * 4
            for (x in 0 until width) {
                val idx = rowBase + x * 4
                buf.put(idx, bb)
                buf.put(idx + 1, bg)
                buf.put(idx + 2, br)
                buf.put(idx + 3, ba)
            }
        }
        return buf
    }

    private fun atomicWriteText(target: File, text: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text)
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun testWindow(
        id: Int,
        x: Int = 0,
        y: Int = 0,
        width: Int,
        height: Int,
        io: Boolean,
        className: String = "",
        name: String = "",
        netName: String = "",
    ): Window = JvmTestWindow(id, x, y, width, height, io).apply {
        attributes.isMapped = true
        if (className.isNotEmpty()) {
            addProperty(
                Property(
                    Atom.getId("WM_CLASS"),
                    Atom.getId("STRING"),
                    Property.Format.BYTE_ARRAY,
                    className.toByteArray(XServer.LATIN1_CHARSET),
                ),
            )
        }
        if (name.isNotEmpty()) {
            addProperty(
                Property(
                    Atom.getId("WM_NAME"),
                    Atom.getId("STRING"),
                    Property.Format.BYTE_ARRAY,
                    name.toByteArray(XServer.LATIN1_CHARSET),
                ),
            )
        }
        if (netName.isNotEmpty()) {
            val netNameAtom = Atom.internAtom("_NET_WM_NAME")
            val utf8Atom = Atom.internAtom("UTF8_STRING")
            addProperty(
                Property(
                    netNameAtom,
                    utf8Atom,
                    Property.Format.BYTE_ARRAY,
                    netName.toByteArray(Charsets.UTF_8),
                ),
            )
        }
    }

    private class JvmTestWindow(
        id: Int,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        private val io: Boolean,
    ) : Window(id, null, x, y, width, height, null) {
        private val props = HashMap<Int, Property>()

        override fun isInputOutput(): Boolean = io

        override fun getProperty(id: Int): Property? = props[id]

        override fun addProperty(property: Property) {
            props[property.name] = property
        }
    }
}
