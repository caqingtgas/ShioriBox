package io.github.caqingtgas.shioribox.ui.game

import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import com.winlator.cmod.renderer.GLRenderer
import com.winlator.cmod.renderer.ViewTransformation
import com.winlator.cmod.widget.XServerView
import com.winlator.cmod.xserver.Keyboard
import com.winlator.cmod.xserver.Pointer
import com.winlator.cmod.xserver.ScreenInfo
import com.winlator.cmod.xserver.XKeycode
import com.winlator.cmod.xserver.XServer
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.ViewportBounds
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.runtime.VnDirectTouchView
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.EnumMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Replay Android View callbacks into the real input queue without creating a native GL surface. */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], application = Application::class)
class VnDirectTouchBridgeTest {
    private lateinit var view: VnDirectTouchView
    private lateinit var server: XServer

    // Like the core-runtime protocol fixture, omit native drawables, the GL thread and timers.
    private fun <T> allocate(type: Class<T>): T {
        val allocator = Class.forName("sun.misc.Unsafe")
        val field = allocator.getDeclaredField("theUnsafe").apply { isAccessible = true }
        return type.cast(allocator.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), type))
    }

    private fun Any.wire(name: String, value: Any) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    @Before fun setup() {
        server = allocate(XServer::class.java)
        server.wire("screenInfo", ScreenInfo(800, 600))
        server.wire("pointer", Pointer(server))
        server.wire("keyboard", Keyboard.createKeyboard(server))
        server.wire("locks", EnumMap<XServer.Lockable, ReentrantLock>(XServer.Lockable::class.java).apply {
            XServer.Lockable.entries.forEach { put(it, ReentrantLock()) }
        })
        view = VnDirectTouchView(RuntimeEnvironment.getApplication())
        view.layout(0, 0, 800, 600)
        view.wire("xServer", server)
    }

    @After fun close() {
        view.releaseAllVirtualInputs()
        server.shutdownInputDispatcher()
    }

    private fun assertHeld(vararg codes: XKeycode) {
        assertTrue(server.awaitInputIdleForTest(2000))
        val expected = ByteArray(32)
        for (key in codes) {
            val code = key.id.toInt()
            expected[code / 8] = (expected[code / 8].toInt() or (1 shl (code % 8))).toByte()
        }
        server.lock(XServer.Lockable.INPUT_DEVICE).use {
            assertArrayEquals(expected, server.keyboard.keymap)
        }
    }

    private fun touch(action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        try {
            assertTrue(view.onTouchEvent(event))
        } finally {
            event.recycle()
        }
    }

    @Test fun keyboardAndGestureUseTheSameHoldsAndReleaseOnLift() {
        view.updateGestureConfig(TouchGestureConfig(longPressCtrlSkip = true))
        view.setFastForwardMode(FastForwardMode.SHIFT)
        touch(MotionEvent.ACTION_DOWN, 90f, 90f)
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS)
        assertHeld(XKeycode.KEY_SHIFT_L)
        val key = KeyEvent.KEYCODE_F1
        assertTrue(view.onKeyDown(key, KeyEvent(KeyEvent.ACTION_DOWN, key)))
        view.sendVirtualKeyTap(VirtualPcKey.F1)
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertHeld(XKeycode.KEY_SHIFT_L, XKeycode.KEY_F1)
        assertTrue(view.onKeyUp(key, KeyEvent(KeyEvent.ACTION_UP, key)))
        assertHeld(XKeycode.KEY_SHIFT_L)
        view.setFastForwardMode(FastForwardMode.TAB)
        assertHeld(XKeycode.KEY_TAB)
        touch(MotionEvent.ACTION_UP, 90f, 90f)
        assertHeld()
        assertTrue(server.pointer.buttonMask.isEmpty)
    }

    @Test fun trackpadHoverDoesNotClickAndTapDoesNotWarpToFinger() {
        val events = mutableListOf<Pointer.Button>()
        server.pointer.addOnPointerMotionListener(object : Pointer.OnPointerMotionListener {
            override fun onPointerButtonPress(button: Pointer.Button) { events += button }
        })
        view.updateGestureConfig(TouchGestureConfig(directTouchEnabled = false, precisionTrackpadMode = true))
        server.injectPointerMove(110, 180)
        touch(MotionEvent.ACTION_DOWN, 600f, 550f)
        touch(MotionEvent.ACTION_MOVE, 600f, 50f)
        touch(MotionEvent.ACTION_MOVE, 600f, 51f)
        touch(MotionEvent.ACTION_UP, 600f, 51f)
        assertHeld()
        assertTrue(events.isEmpty())
        assertEquals(1, server.pointer.y.toInt())
        touch(MotionEvent.ACTION_DOWN, 700f, 500f)
        touch(MotionEvent.ACTION_UP, 700f, 500f)
        assertHeld()
        assertEquals(listOf(Pointer.Button.BUTTON_LEFT), events)
        assertEquals(110, server.pointer.x.toInt())
        assertEquals(1, server.pointer.y.toInt())
    }

    @Test fun movingAFittedWindowConfinesTheCursorAndRecentersRepeatWithoutRedrawingIdenticalBars() {
        val renderer = allocate(GLRenderer::class.java)
        renderer.wire("xServer", server)
        renderer.wire("viewTransformation", ViewTransformation())
        renderer.surfaceWidth = 1600
        renderer.surfaceHeight = 900
        val surface = allocate(XServerView::class.java)
        surface.wire("renderer", renderer)
        view.wire("xServerView", surface)
        var changes = 0
        renderer.setViewportChangeListener { changes++ }
        // Resolve this one signature directly. Enumerating all methods loads GL10 outside Robolectric.
        val update = MethodHandles.privateLookupIn(GLRenderer::class.java, MethodHandles.lookup())
            .findVirtual(GLRenderer::class.java, "updateActiveViewportSnapshot", MethodType.methodType(Void.TYPE))
        fun moveWindow(x: Int, y: Int) {
            renderer.wire("activeRegion", GLRenderer.ActiveRegion(x, y, 640, 480, true))
            update.invokeWithArguments(renderer)
            assertTrue(server.awaitInputIdleForTest(2000))
        }
        moveWindow(40, 55)
        renderer.setCursorVisible(true)
        assertHeld()
        assertEquals(40, server.pointer.x.toInt())
        assertEquals(55, server.pointer.y.toInt())
        val bounds = mutableListOf<ViewportBounds>()
        view.setOnViewportBoundsChangedListener { bounds += it }
        assertEquals(listOf(ViewportBounds(1600, 900, 200, 0, 1200, 900)), bounds)
        moveWindow(90, 65)
        assertEquals(90, server.pointer.x.toInt())
        assertEquals(65, server.pointer.y.toInt())
        view.setFastForwardMode(FastForwardMode.RAPID_TAP)
        view.setFastForwardActive(true)
        assertHeld()
        assertEquals(410, server.pointer.x.toInt())
        assertEquals(305, server.pointer.y.toInt())
        shadowOf(Looper.getMainLooper()).idleFor(75, TimeUnit.MILLISECONDS)
        moveWindow(120, 100)
        shadowOf(Looper.getMainLooper()).idleFor(55, TimeUnit.MILLISECONDS)
        assertHeld()
        assertEquals(440, server.pointer.x.toInt())
        assertEquals(340, server.pointer.y.toInt())
        assertEquals(1, changes)
        renderer.surfaceWidth = 1700
        moveWindow(120, 100)
        assertEquals(2, changes)
    }

    @Test fun allLifecycleExitsCancelActiveAndPendingInputBeforeDetachingTheServer() {
        fun callback(name: String, vararg args: Class<*>) =
            VnDirectTouchView::class.java.getDeclaredMethod(name, *args).apply { isAccessible = true }
        val focus = callback("onFocusChanged", Boolean::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Rect::class.java)
        val detach = callback("onDetachedFromWindow")
        val exits = listOf<() -> Unit>(
            { view.releaseAllVirtualInputs() }, { view.onHostPause() }, { view.onWindowFocusChanged(false) },
            { focus.invoke(view, false, 0, null) }, { detach.invoke(view) }, { view.attachXServer(null) },
        )
        var active = false
        var locked = emptySet<VirtualPcKey>()
        view.setOnCtrlStateChangedListener { active = it }
        view.setOnLockedModifiersChangedListener { locked = it }
        for (exit in exits) {
            view.setFastForwardMode(FastForwardMode.ENTER)
            view.setCtrlSkipLocked(true)
            view.toggleVirtualModifier(VirtualPcKey.CTRL)
            view.sendVirtualKeyTap(VirtualPcKey.SPACE)
            view.sendVirtualMouseAction(VirtualMouseAction.LEFT_CLICK)
            view.onKeyDown(KeyEvent.KEYCODE_TAB, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB))
            assertHeld(XKeycode.KEY_CTRL_L, XKeycode.KEY_TAB, XKeycode.KEY_ENTER, XKeycode.KEY_SPACE)
            assertTrue(server.pointer.isButtonPressed(Pointer.Button.BUTTON_LEFT))
            assertTrue(active)
            assertEquals(setOf(VirtualPcKey.CTRL), locked)
            exit()
            assertHeld()
            assertTrue(server.pointer.buttonMask.isEmpty)
            assertFalse(active)
            assertTrue(locked.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)
            assertHeld()
        }
    }
}
