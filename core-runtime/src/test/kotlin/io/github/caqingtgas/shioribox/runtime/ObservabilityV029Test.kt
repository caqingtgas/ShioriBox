package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.renderer.GLRenderer
import com.winlator.cmod.xserver.Atom
import com.winlator.cmod.xserver.Drawable
import com.winlator.cmod.xserver.DrawableManager
import com.winlator.cmod.xserver.InputDeviceManager
import com.winlator.cmod.xserver.PixmapManager
import com.winlator.cmod.xserver.Pointer
import com.winlator.cmod.xserver.Property
import com.winlator.cmod.xserver.ScreenInfo
import com.winlator.cmod.xserver.Visual
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.WindowManager
import com.winlator.cmod.xserver.XServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.util.EnumMap
import java.util.concurrent.locks.ReentrantLock

class ObservabilityV029Test {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun computeScaledSizeHandlesLandscapePortraitSmallerAndInvalidDimensions() {
        assertArrayEquals(intArrayOf(640, 360), GLRenderer.computeScaledSize(1280, 720, 640))
        assertArrayEquals(intArrayOf(640, 360), GLRenderer.computeScaledSize(1920, 1080, 640))
        assertArrayEquals(intArrayOf(360, 640), GLRenderer.computeScaledSize(1080, 1920, 640))
        assertArrayEquals(intArrayOf(180, 320), GLRenderer.computeScaledSize(720, 1280, 320))
        assertArrayEquals(intArrayOf(320, 240), GLRenderer.computeScaledSize(320, 240, 640))
        assertArrayEquals(intArrayOf(640, 480), GLRenderer.computeScaledSize(640, 480, 640))
        assertArrayEquals(intArrayOf(640, 1), GLRenderer.computeScaledSize(10_000, 1, 640))

        assertArrayEquals(intArrayOf(0, 0), GLRenderer.computeScaledSize(0, 720, 640))
        assertArrayEquals(intArrayOf(0, 0), GLRenderer.computeScaledSize(1280, 0, 640))
        assertArrayEquals(intArrayOf(0, 0), GLRenderer.computeScaledSize(-10, 720, 640))
        assertArrayEquals(intArrayOf(0, 0), GLRenderer.computeScaledSize(1280, 720, 0))
    }

    @Test
    fun computePixelLumaStatsMeasuresBlackWhiteHalfAndEmpty() {
        val allBlack = GLRenderer.computePixelLumaStats(intArrayOf(0xFF000000.toInt(), 0xFF000000.toInt()))
        assertEquals(1.0f, allBlack[0], 0.0001f)
        assertEquals(0.0f, allBlack[1], 0.0001f)

        val allWhite = GLRenderer.computePixelLumaStats(intArrayOf(0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt()))
        assertEquals(0.0f, allWhite[0], 0.0001f)
        assertEquals(255.0f, allWhite[1], 0.0001f)

        val halfAndHalf = GLRenderer.computePixelLumaStats(
            intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFFFFFFF.toInt()),
        )
        assertEquals(0.5f, halfAndHalf[0], 0.0001f)
        assertEquals(127.5f, halfAndHalf[1], 0.0001f)

        val belowThreshold = GLRenderer.computePixelLumaStats(intArrayOf(0xFF0B0B0B.toInt()))
        assertEquals(1.0f, belowThreshold[0], 0.0001f)
        assertEquals(11.0f, belowThreshold[1], 0.0001f)

        val atThreshold = GLRenderer.computePixelLumaStats(intArrayOf(0xFF0C0C0C.toInt()))
        assertEquals(0.0f, atThreshold[0], 0.0001f)
        assertEquals(12.0f, atThreshold[1], 0.0001f)

        val empty = GLRenderer.computePixelLumaStats(IntArray(0))
        assertEquals(-1.0f, empty[0], 0.0001f)
        assertEquals(-1.0f, empty[1], 0.0001f)

        val nullStats = GLRenderer.computePixelLumaStats(null)
        assertEquals(-1.0f, nullStats[0], 0.0001f)
        assertEquals(-1.0f, nullStats[1], 0.0001f)
    }

    @Test
    fun dumpWindowTreeAndFocusReportsFocusMetadataAndCapsAt128Windows() {
        val fixture = createJvmXServerFixture(1280, 720)
        val root = fixture.server.windowManager.rootWindow

        val mainWin = JvmTestWindow(id = 0x200001, x = 10, y = 20, width = 1280, height = 720, io = true).apply {
            attributes.isMapped = true
            addProperty(Property(Atom.getId("WM_CLASS"), Atom.getId("STRING"), Property.Format.BYTE_ARRAY, "sample.exe".toByteArray(XServer.LATIN1_CHARSET)))
            addProperty(Property(Atom.getId("WM_NAME"), Atom.getId("STRING"), Property.Format.BYTE_ARRAY, "Main \"Window\"\nLine2".toByteArray(XServer.LATIN1_CHARSET)))
            val netNameAtom = Atom.internAtom("_NET_WM_NAME")
            val utf8Atom = Atom.internAtom("UTF8_STRING")
            addProperty(Property(netNameAtom, utf8Atom, Property.Format.BYTE_ARRAY, "MainNetTitle".toByteArray(Charsets.UTF_8)))
            val pidAtom = Atom.internAtom("_NET_WM_PID")
            addProperty(Property(pidAtom, Atom.getId("CARDINAL"), Property.Format.INT_ARRAY, intLeBytes(4321)))
            val hwndAtom = Atom.internAtom("_NET_WM_HWND")
            addProperty(Property(hwndAtom, Atom.getId("CARDINAL"), Property.Format.INT_ARRAY, longLeBytes(0x10020L)))
        }
        val dialog = JvmTestWindow(id = 0x200002, x = 100, y = 80, width = 400, height = 240, io = false).apply {
            attributes.isMapped = false
            addProperty(Property(Atom.getId("WM_TRANSIENT_FOR"), Atom.getId("WINDOW"), Property.Format.INT_ARRAY, intLeBytes(mainWin.id)))
        }
        root.addChild(mainWin)
        mainWin.addChild(dialog)

        fixture.server.windowManager.setFocus(mainWin, WindowManager.FocusRevertTo.PARENT)
        fixture.server.pointer.setPosition(320, 240)
        fixture.setPointWindow(mainWin)
        fixture.server.setGrabbed(true, null)

        val dump = fixture.server.dumpWindowTreeAndFocus()
        assertTrue(dump.contains("screen=1280x720"))
        assertTrue(dump.contains("focusWinId=${mainWin.id}"))
        assertTrue(dump.contains("focusRevertTo=PARENT"))
        assertTrue(dump.contains("grabbed=true"))
        assertTrue(dump.contains("pointer=(320,240)"))
        assertTrue(dump.contains("pointWindowId=${mainWin.id}"))
        assertTrue(
            dump.contains(
                "  win id=${mainWin.id} mapped=true mapState=VIEWABLE io=true geom=(10,20,1280x720) " +
                    "pid=4321 hwnd=0x10020 transientFor=0 class=\"sample.exe\" " +
                    "name=\"Main 'Window' Line2\" netName=\"MainNetTitle\" drawable=null",
            ),
        )
        assertTrue(
            dump.contains(
                "    win id=${dialog.id} mapped=false mapState=UNMAPPED io=false geom=(100,80,400x240) " +
                    "pid=0 hwnd=0x0 transientFor=${mainWin.id}",
            ),
        )
        // Verify read-only guarantee: server state untouched
        assertEquals(mainWin.id, fixture.server.windowManager.focusWindowId)
        assertEquals(320, fixture.server.pointer.x.toInt())
        assertEquals(240, fixture.server.pointer.y.toInt())

        // Verify 128-window cap
        for (i in 0 until 140) {
            val extra = JvmTestWindow(id = 0x300000 + i, x = 0, y = 0, width = 64, height = 64, io = true)
            extra.attributes.isMapped = true
            root.addChild(extra)
        }
        val cappedDump = fixture.server.dumpWindowTreeAndFocus()
        val emittedWindows = cappedDump.lineSequence().count { it.trimStart().startsWith("win id=") }
        assertEquals(128, emittedWindows)
        assertTrue(cappedDump.contains("... (truncated at 128 windows)"))
    }

    @Test
    fun formatProcReadErrorClassifiesSelinuxPermissionAndMissingPaths() {
        assertEquals("EACCES", formatProcReadError(AccessDeniedException("/proc/20/maps")))
        assertEquals(
            "EACCES",
            formatProcReadError(FileNotFoundException("/proc/20/maps: open failed: EACCES (Permission denied)")),
        )
        assertEquals(
            "ENOENT",
            formatProcReadError(FileNotFoundException("/proc/20/task/21/syscall: open failed: ENOENT (No such file or directory)")),
        )
        assertEquals("ENOENT", formatProcReadError(NoSuchFileException("/proc/20/task/21/status")))
        assertEquals("EPERM", formatProcReadError(IOException("Operation not permitted")))
        assertEquals("ESRCH", formatProcReadError(IOException("No such process")))
        assertEquals("EISDIR", formatProcReadError(FileNotFoundException("/proc/20/maps (Is a directory)")))

        val formattedSecurity = formatProcReadError(SecurityException("selinux denied\nextra detail"))
        assertTrue(formattedSecurity.startsWith("SecurityException:"))
        assertFalse(formattedSecurity.contains('\n'))
        assertFalse(formattedSecurity.contains(' '))
        assertTrue(formattedSecurity.length <= 48)
    }

    @Test
    fun captureLiveThreadSnapshotRecordsExplicitMapsAndSyscallReadErrors() {
        val base = temp.newFolder("container")
        val proc = temp.newFolder("proc")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)

        // Process 20: hot thread, missing maps/syscall/status -> explicit ENOENT tags
        val gameMissing = File(proc, "20").apply {
            mkdir()
            File(this, "stat").writeText("20 (sample.exe) S " + (List(18) { "0" } + 105L).joinToString(" "))
            File(this, "cmdline").writeText("D:\\game\\sample.exe\u0000")
            File(this, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
            val td = File(this, "task/21").apply { mkdirs() }
            File(td, "comm").writeText("MainThread\n")
            File(td, "stat").writeText("21 (MainThread) R 0 0 0 0 0 0 0 0 0 0 120 80 0 0 0 0 0 0 105\n")
            File(td, "wchan").writeText("futex_wait\n")
        }
        assertFalse(File(gameMissing, "maps").exists())

        // Process 25: hot thread, unreadable directories masquerading as maps/syscall -> explicit EISDIR tags (even under root)
        val serverUnreadable = File(proc, "25").apply {
            mkdir()
            File(this, "stat").writeText("25 (wineserver) S " + (List(18) { "0" } + 101L).joinToString(" "))
            File(this, "cmdline").writeText("${container.wineServerBin.absolutePath}\u0000")
            File(this, "maps").mkdir()
            val td = File(this, "task/25").apply { mkdirs() }
            File(td, "comm").writeText("wineserver\n")
            File(td, "stat").writeText("25 (wineserver) S 0 0 0 0 0 0 0 0 0 0 60 40 0 0 0 0 0 0 101\n")
            File(td, "wchan").writeText("do_epoll_wait\n")
            File(td, "syscall").mkdir()
            File(td, "status").writeText("voluntary_ctxt_switches:\t55\nnonvoluntary_ctxt_switches:\t3\n")
        }
        assertTrue(File(serverUnreadable, "maps").isDirectory)

        val scope = WineProcessScope(container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
        val snapshot = scope.captureLiveThreadSnapshot(maxProcesses = 4, maxThreadsPerProcess = 8, sampleDeltaMs = 0L)

        assertTrue("Expected mapsErr=ENOENT on missing maps:\n$snapshot", snapshot.contains("PID=20 role=game cmd=sample.exe threads=1 mapsErr=ENOENT"))
        assertTrue("Expected sys=err(ENOENT) on missing syscall:\n$snapshot", snapshot.contains("sys=err(ENOENT)"))
        assertTrue("Expected cs=err(ENOENT) on missing status:\n$snapshot", snapshot.contains("cs=err(ENOENT)"))
        assertTrue("Expected mapsErr=EISDIR on unreadable maps:\n$snapshot", snapshot.contains("PID=25 role=server cmd=wineserver threads=1 mapsErr=EISDIR"))
        assertTrue("Expected sys=err(EISDIR) on unreadable syscall:\n$snapshot", snapshot.contains("sys=err(EISDIR) cs=55/3"))
    }

    @Test
    fun runtimeModelsSupportV029DefaultsAndSnapshotEquality() {
        val snapA = CanvasFrameSnapshot(
            jpegBytes = byteArrayOf(1, 2, 3),
            width = 640,
            height = 360,
            source = "gl",
            blackRatio = 0.05f,
            meanLuma = 128.0f,
            captureMs = 14L,
            error = null,
        )
        val snapB = CanvasFrameSnapshot(
            jpegBytes = byteArrayOf(1, 2, 3),
            width = 640,
            height = 360,
            source = "gl",
            blackRatio = 0.05f,
            meanLuma = 128.0f,
            captureMs = 14L,
            error = null,
        )
        val snapC = snapA.copy(jpegBytes = byteArrayOf(1, 2, 4))
        assertEquals(snapA, snapB)
        assertEquals(snapA.hashCode(), snapB.hashCode())
        assertNotEquals(snapA, snapC)

        val outcome = VnSessionOutcome(
            sessionId = "sess-1",
            exitCode = 0,
            durationMs = 1234L,
            logFile = null,
            rawLogSnippet = "",
            findings = emptyList(),
        )
        assertEquals("PROCESS_EXITED", outcome.stopReason)
        assertNull(outcome.lastCanvasSnapshot)
        assertNull(outcome.lastX11WindowTree)
        assertNull(outcome.lastThreadSnapshot)

        val stubHost = object : VnDisplaySurfaceHost {
            override fun attachXServer(xServer: XServer?) = Unit
        }
        assertNull(stubHost.captureCanvasSnapshot())

        val stubSession = object : ActiveVnSession {
            override val sessionId: String = "sess-1"
            override fun sendMouseClick(x: Int, y: Int, rightButton: Boolean) = Unit
            override fun sendMouseScroll(up: Boolean) = Unit
            override fun setCtrlHeld(held: Boolean) = Unit
            override fun sendKeyTap(xKeySym: Int) = Unit
            override fun stopGracefully(reason: String) = Unit
        }
        assertNull(stubSession.captureLiveSnapshotReadOnly())
    }

    @Test
    fun boundedXServerLockAndCanvasCaptureNeverBlockWhenWindowLockIsHeld() {
        val fixture = createJvmXServerFixture(1280, 720)
        val server = fixture.server
        val lockAcquired = java.util.concurrent.CountDownLatch(1)
        val releaseLock = java.util.concurrent.CountDownLatch(1)
        val blocker = Thread {
            server.lock(XServer.Lockable.WINDOW_MANAGER).use {
                lockAcquired.countDown()
                releaseLock.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        blocker.start()
        try {
            assertTrue(lockAcquired.await(2, java.util.concurrent.TimeUnit.SECONDS))

            val t0 = System.nanoTime()
            assertNull(server.tryLock(60L, XServer.Lockable.WINDOW_MANAGER))
            val dump = server.dumpWindowTreeAndFocusBounded(60L)
            assertTrue("Expected timeout marker, got: $dump", dump.startsWith("# x11_window_tree_timeout"))

            // Allocate a GLRenderer with surfaceActive=false and this blocked XServer to verify
            // fallback capture respects the overall deadline instead of hanging on XLock.
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val renderer = unsafeClass.getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, GLRenderer::class.java) as GLRenderer
            setField(GLRenderer::class.java, renderer, "xServer", server)
            setField(GLRenderer::class.java, renderer, "surfaceActive", false)
            val capture = renderer.captureFrameThumbnail(640, 100L)
            val elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)

            assertEquals("timeout", capture.source)
            assertNull(capture.jpegBytes)
            assertTrue("Expected xserver_lock_timeout, got: ${capture.error}", capture.error?.contains("lock_timeout") == true)
            assertTrue("Expected bounded return under 1200ms, was ${elapsedMs}ms", elapsedMs < 1_200L)
        } finally {
            releaseLock.countDown()
            blocker.join(2_000L)
        }
    }

    @Test
    fun callerBoundedCanvasCaptureReturnsPromptlyEvenIfRenderLockStallsUninterruptibly() {
        val monitor = Any()
        val monitorHeld = java.util.concurrent.CountDownLatch(1)
        val releaseMonitor = java.util.concurrent.CountDownLatch(1)
        val stalledRender = Thread {
            synchronized(monitor) {
                monitorHeld.countDown()
                releaseMonitor.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        stalledRender.start()
        try {
            assertTrue(monitorHeld.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            val result = ShioriLaunchOrchestrator.runBoundedCanvasCapture(80L) {
                // Simulates an uninterruptible synchronized(content.renderLock) stall.
                synchronized(monitor) {
                    CanvasFrameSnapshot(byteArrayOf(1, 2, 3), 10, 10, "drawable", 0f, 128f, 10L)
                }
            }
            val elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertEquals("timeout", result?.source)
            assertEquals("capture_caller_timeout", result?.error)
            assertNull(result?.jpegBytes)
            assertTrue("Expected caller return < 400ms, was ${elapsedMs}ms", elapsedMs < 400L)
        } finally {
            releaseMonitor.countDown()
            stalledRender.join(2_000L)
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

    private inner class JvmXServerFixture(
        val server: XServer,
        private val inputDeviceManager: InputDeviceManager,
    ) {
        fun setPointWindow(window: Window?) {
            setField(InputDeviceManager::class.java, inputDeviceManager, "pointWindow", window)
        }
    }

    private fun createJvmXServerFixture(width: Int, height: Int): JvmXServerFixture {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)

        val server = allocate.invoke(unsafe, XServer::class.java) as XServer
        val screen = ScreenInfo(width, height)
        val pixmaps = PixmapManager()
        setField(XServer::class.java, server, "screenInfo", screen)
        setField(XServer::class.java, server, "pixmapManager", pixmaps)
        val drawables = object : DrawableManager(server) {
            override fun createDrawable(id: Int, w: Short, h: Short, visual: Visual?): Drawable? = null
        }
        val wm = WindowManager(screen, drawables)
        setField(XServer::class.java, server, "windowManager", wm)
        setField(XServer::class.java, server, "pointer", Pointer(server))
        val locks = EnumMap<XServer.Lockable, ReentrantLock>(XServer.Lockable::class.java)
        for (lockable in XServer.Lockable.values()) {
            locks[lockable] = ReentrantLock()
        }
        setField(XServer::class.java, server, "locks", locks)

        val idm = allocate.invoke(unsafe, InputDeviceManager::class.java) as InputDeviceManager
        setField(InputDeviceManager::class.java, idm, "xServer", server)
        setField(InputDeviceManager::class.java, idm, "pointWindow", wm.rootWindow)
        setField(XServer::class.java, server, "inputDeviceManager", idm)

        return JvmXServerFixture(server, idm)
    }

    private fun setField(owner: Class<*>, target: Any, name: String, value: Any?) {
        val field = owner.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private fun intLeBytes(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun longLeBytes(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
}
