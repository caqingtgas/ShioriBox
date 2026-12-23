package io.github.caqingtgas.shioribox.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import com.winlator.cmod.renderer.GLRenderer
import com.winlator.cmod.widget.XServerView
import com.winlator.cmod.xserver.Pointer
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.WindowManager
import com.winlator.cmod.xserver.XKeycode
import com.winlator.cmod.xserver.XServer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 面向视觉小说重塑的双端（手机 + 正常安卓平板）直接触控与外设视图：
 * - 默认 Direct Touch（指哪点哪，黑边区域自动忽略不误触）
 * - 精准双指轻点 = 右键菜单（三指截屏手势不会误触发右键）
 * - 双指上下滑动 = 滚轮翻回想（Backlog）
 * - 单指长按画面内区域 = 按住 Ctrl 快进（松手/失焦/退出会话自动释放）
 * - 原生透传蓝牙鼠标（悬停移动/左中右键/滚轮）、触控笔与外接键盘
 */
@SuppressLint("ViewConstructor")
class VnDirectTouchView(context: Context) : FrameLayout(context), VnDisplaySurfaceHost {

    private var xServer: XServer? = null
    @Volatile
    private var xServerView: XServerView? = null
    private var session: ActiveVnSession? = null
    private var config: TouchGestureConfig = TouchGestureConfig()
    private val mainHandler = Handler(Looper.getMainLooper())
    private companion object {
        const val CLICK_HOLD_MS = 55L
        const val KEY_HOLD_MS = 55L
    }

    private val tapSlopPx: Float get() = 24f * resources.displayMetrics.density
    private val longPressSlopPx: Float get() = 20f * resources.displayMetrics.density
    private val dragSlopPx: Float get() = 12f * resources.displayMetrics.density
    private val scrollStepPx: Float get() = 14f * resources.displayMetrics.density

    private var pendingReleaseButton: Pointer.Button? = null
    private var pendingReleaseRunnable: Runnable? = null
    private var pendingKeyReleaseRunnable: Runnable? = null

    private var onCtrlStateChanged: ((Boolean) -> Unit)? = null
    private var onFirstWindowMapped: (() -> Unit)? = null
    private var windowListener: WindowManager.OnWindowModificationListener? = null
    private var firstWindowSignaled = false

    private var ctrlSkipLocked = false
    private var ctrlLongPressActive = false
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var gestureStartTimeMs = 0L
    private var maxPointerCount = 0
    private var twoFingerLastMidY = 0f
    private var twoFingerScrollAccum = 0f
    private var twoFingerDidScroll = false
    private val pressedHardwareButtons = mutableSetOf<Pointer.Button>()
    private val pressedHardwareKeyEvents = mutableMapOf<Int, KeyEvent>()

    private val longPressRunnable = Runnable {
        if (config.longPressCtrlSkip && !ctrlSkipLocked && maxPointerCount == 1 && xServer != null) {
            ctrlLongPressActive = true
            pressCapsuleCtrl()
            onCtrlStateChanged?.invoke(true)
        }
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    fun setOnCtrlStateChangedListener(listener: ((Boolean) -> Unit)?) {
        onCtrlStateChanged = listener
    }

    fun setOnFirstWindowMappedListener(listener: (() -> Unit)?) {
        onFirstWindowMapped = listener
    }

    fun onHostResume() {
        xServerView?.onResume()
        xServerView?.requestRender()
    }

    fun onHostPause() {
        releaseAllHeldInputs(clearLockedCtrl = true)
        xServerView?.renderer?.onSurfaceDetached()
        xServerView?.onPause()
    }

    override fun attachXServer(xServer: XServer?) {
        val applyBlock = {
            releaseAllHeldInputs(clearLockedCtrl = true)
            windowListener?.let { oldListener ->
                this.xServer?.windowManager?.removeOnWindowModificationListener(oldListener)
            }
            windowListener = null
            firstWindowSignaled = false
            xServerView?.renderer?.onSurfaceDetached()
            this.xServer?.setRenderer(null)
            xServerView?.onPause()
            removeAllViews()
            this.xServer = xServer
            xServerView = if (xServer != null) {
                val listener = object : WindowManager.OnWindowModificationListener {
                    private fun isRealGameWindow(window: Window): Boolean {
                        if (window == xServer.windowManager.rootWindow) return false
                        if (!window.attributes.isMapped() || window.getMapState() != Window.MapState.VIEWABLE) {
                            return false
                        }
                        if (window.width <= 16 || window.height <= 16) return false
                        val cls = window.className.orEmpty()
                        if (cls.contains("explorer.exe", ignoreCase = true)) return false
                        return true
                    }

                    override fun onMapWindow(window: Window) {
                        if (!firstWindowSignaled && isRealGameWindow(window)) {
                            firstWindowSignaled = true
                            onFirstWindowMapped?.invoke()
                        }
                    }

                    override fun onUpdateWindowContent(window: Window) {
                        if (!firstWindowSignaled && isRealGameWindow(window)) {
                            firstWindowSignaled = true
                            onFirstWindowMapped?.invoke()
                        }
                    }
                }
                windowListener = listener
                xServer.windowManager.addOnWindowModificationListener(listener)

                XServerView(context, xServer).also { view ->
                    // CRITICAL: bind GLRenderer back to XServer so Drawables trigger GLSurfaceView repaints
                    view.renderer.setCursorVisible(config.precisionTrackpadMode)
                    view.renderer.setAutoFitActiveWindow(config.autoFitActiveWindow)
                    xServer.setRenderer(view.renderer)
                    addView(
                        view,
                        LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                    )
                    view.onResume()
                    view.requestRender()
                }
            } else {
                null
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyBlock()
        } else {
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    applyBlock()
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await(2, TimeUnit.SECONDS) }
        }
    }

    override fun captureCanvasSnapshot(maxDimension: Int, timeoutMs: Long): CanvasFrameSnapshot? {
        val renderer = xServerView?.renderer ?: return null
        val effectiveTimeout = if (Looper.myLooper() == Looper.getMainLooper()) {
            minOf(timeoutMs, 150L)
        } else {
            timeoutMs
        }
        val result = runCatching {
            renderer.captureFrameThumbnail(maxDimension, effectiveTimeout)
        }.getOrNull() ?: return null
        return CanvasFrameSnapshot(
            jpegBytes = result.jpegBytes,
            width = result.width,
            height = result.height,
            source = result.source ?: "none",
            blackRatio = result.blackRatio,
            meanLuma = result.meanLuma,
            captureMs = result.captureMs,
            error = result.error,
        )
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) releaseAllHeldInputs(clearLockedCtrl = true)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            releaseAllHeldInputs(clearLockedCtrl = true)
        }
    }

    override fun onDetachedFromWindow() {
        releaseAllHeldInputs(clearLockedCtrl = true)
        super.onDetachedFromWindow()
    }

    /** View and X11 coordinates use the same viewport the renderer publishes for each scene. */
    private fun mapScreenToX(viewX: Float, viewY: Float): Pair<Int, Int>? {
        val server = xServer ?: return null
        val snap = currentViewport() ?: run {
            val screenW = server.screenInfo.width.toInt()
            val screenH = server.screenInfo.height.toInt()
            GLRenderer.computeViewportSnapshot(
                width, height, screenW, screenH,
                GLRenderer.ActiveRegion(0, 0, screenW, screenH, false),
                false,
            )
        }
        return GLRenderer.mapViewPointToX(snap, viewX, viewY)?.let { point -> point[0] to point[1] }
    }

    private fun currentViewport(): GLRenderer.ActiveViewportSnapshot? =
        xServerView?.renderer?.activeViewportSnapshot?.takeIf {
            it.surfaceWidth > 0 && it.surfaceHeight > 0 && it.viewWidth > 0 && it.viewHeight > 0 &&
                it.regionWidth > 0 && it.regionHeight > 0
        }

    fun updateGestureConfig(config: TouchGestureConfig) {
        this.config = config
        xServerView?.renderer?.setCursorVisible(config.precisionTrackpadMode)
        xServerView?.renderer?.setAutoFitActiveWindow(config.autoFitActiveWindow)
    }

    fun setAutoFitActiveWindow(enabled: Boolean) {
        config = config.copy(autoFitActiveWindow = enabled)
        xServerView?.renderer?.setAutoFitActiveWindow(enabled)
    }

    fun attachSession(session: ActiveVnSession?) {
        this.session = session
    }

    fun setCtrlSkipLocked(locked: Boolean) {
        if (ctrlSkipLocked == locked) return
        ctrlSkipLocked = locked
        if (locked) {
            if (!ctrlLongPressActive) {
                pressCapsuleCtrl()
            }
        } else {
            if (!ctrlLongPressActive) {
                releaseCapsuleCtrl()
            }
        }
        onCtrlStateChanged?.invoke(ctrlSkipLocked || ctrlLongPressActive)
    }

    fun triggerRightClickCenter() {
        val server = xServer ?: return
        flushPendingPointerTap()
        val snap = currentViewport()
        val cx = snap?.let { it.regionX + it.regionWidth / 2 } ?: (server.screenInfo.width / 2)
        val cy = snap?.let { it.regionY + it.regionHeight / 2 } ?: (server.screenInfo.height / 2)
        server.injectPointerMove(cx, cy)
        schedulePointerTap(server, Pointer.Button.BUTTON_RIGHT)
    }

    fun triggerKeyPress(keyCode: Int) {
        val server = xServer ?: return
        val mapped = when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> XKeycode.KEY_SPACE
            KeyEvent.KEYCODE_ENTER -> XKeycode.KEY_ENTER
            KeyEvent.KEYCODE_ESCAPE -> XKeycode.KEY_ESC
            else -> if (session != null) XKeycode.KEY_SPACE else return
        }

        flushPendingKeyTap()
        // An on-screen tap must not send an up for a key the physical keyboard is holding.
        if (mapped == XKeycode.KEY_SPACE && KeyEvent.KEYCODE_SPACE in pressedHardwareKeyEvents) return
        server.injectKeyPress(mapped)
        val release = Runnable {
            pendingKeyReleaseRunnable = null
            server.injectKeyRelease(mapped)
        }
        pendingKeyReleaseRunnable = release
        if (!mainHandler.postDelayed(release, KEY_HOLD_MS)) release.run()
    }

    private fun schedulePointerTap(server: XServer, button: Pointer.Button) {
        flushPendingPointerTap()
        if (button in pressedHardwareButtons) return
        server.injectPointerButtonPress(button)
        pendingReleaseButton = button
        val release = Runnable {
            val held = pendingReleaseButton
            pendingReleaseButton = null
            pendingReleaseRunnable = null
            if (held != null) server.injectPointerButtonRelease(held)
        }
        pendingReleaseRunnable = release
        if (!mainHandler.postDelayed(release, CLICK_HOLD_MS)) release.run()
    }

    private fun flushPendingPointerTap() {
        pendingReleaseRunnable?.let { release ->
            mainHandler.removeCallbacks(release)
            release.run()
        }
    }

    private fun flushPendingKeyTap() {
        pendingKeyReleaseRunnable?.let { release ->
            mainHandler.removeCallbacks(release)
            release.run()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val server = xServer ?: return true

        // Hardware mouse & stylus touch/drag handling
        if (isHardwarePointerEvent(event)) {
            return handleHardwareTouchEvent(event, server)
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                flushPendingPointerTap()
                activePointerId = event.getPointerId(0)
                gestureStartX = event.x
                gestureStartY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                gestureStartTimeMs = event.eventTime
                maxPointerCount = 1
                twoFingerDidScroll = false
                twoFingerScrollAccum = 0f

                val point = mapScreenToX(event.x, event.y)
                if (!config.precisionTrackpadMode && config.directTouchEnabled) {
                    point?.let { (x, y) -> server.injectPointerMove(x, y) }
                }

                if (config.longPressCtrlSkip && !ctrlSkipLocked && point != null) {
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, config.longPressThresholdMs)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                mainHandler.removeCallbacks(longPressRunnable)
                releaseLongPressCtrl()
                maxPointerCount = maxOf(maxPointerCount, event.pointerCount)
                if (event.pointerCount == 2) {
                    twoFingerLastMidY = (event.getY(0) + event.getY(1)) * 0.5f
                    twoFingerScrollAccum = 0f
                    twoFingerDidScroll = false
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 2 && maxPointerCount == 2 && config.twoFingerVerticalScroll) {
                    val midY = (event.getY(0) + event.getY(1)) * 0.5f
                    val dy = midY - twoFingerLastMidY
                    twoFingerLastMidY = midY
                    twoFingerScrollAccum += dy
                    val step = scrollStepPx
                    while (abs(twoFingerScrollAccum) >= step) {
                        val scrollUp = twoFingerScrollAccum > 0f
                        val btn = if (scrollUp) Pointer.Button.BUTTON_SCROLL_UP else Pointer.Button.BUTTON_SCROLL_DOWN
                        server.injectPointerButtonPress(btn)
                        server.injectPointerButtonRelease(btn)
                        twoFingerScrollAccum += if (scrollUp) -step else step
                        twoFingerDidScroll = true
                    }
                } else if (event.pointerCount == 1) {
                    val idx = event.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                    val curX = event.getX(idx)
                    val curY = event.getY(idx)
                    val dist = hypot(curX - gestureStartX, curY - gestureStartY)
                    if (dist > longPressSlopPx) {
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (config.precisionTrackpadMode) {
                        val dx = ((curX - lastTouchX) * 1.25f).toInt()
                        val dy = ((curY - lastTouchY) * 1.25f).toInt()
                        if (dx != 0 || dy != 0) {
                            server.injectPointerMoveDelta(dx, dy)
                        }
                    } else if (config.directTouchEnabled && dist > dragSlopPx && !ctrlLongPressActive) {
                        mapScreenToX(curX, curY)?.let { (x, y) ->
                            server.injectPointerMove(x, y)
                        }
                    }
                    lastTouchX = curX
                    lastTouchY = curY
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val liftedIndex = event.actionIndex
                if (event.getPointerId(liftedIndex) == activePointerId) {
                    val newIndex = if (liftedIndex == 0) 1 else 0
                    if (newIndex < event.pointerCount) {
                        activePointerId = event.getPointerId(newIndex)
                        lastTouchX = event.getX(newIndex)
                        lastTouchY = event.getY(newIndex)
                    }
                }
            }

            MotionEvent.ACTION_CANCEL -> releaseAllHeldInputs(clearLockedCtrl = false)

            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                val wasLongPress = ctrlLongPressActive
                releaseLongPressCtrl()

                val duration = event.eventTime - gestureStartTimeMs
                val idx = event.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                val endX = event.getX(idx)
                val endY = event.getY(idx)
                val travel = hypot(endX - gestureStartX, endY - gestureStartY)

                if (!wasLongPress) {
                    if (maxPointerCount == 2 && !twoFingerDidScroll && config.twoFingerTapRightClick && duration <= 420L) {
                        // The first finger already positioned the pointer on DOWN; ignore taps starting in bars.
                        if (config.precisionTrackpadMode || mapScreenToX(gestureStartX, gestureStartY) != null) {
                            schedulePointerTap(server, Pointer.Button.BUTTON_RIGHT)
                        }
                    } else if (maxPointerCount == 1 && travel < tapSlopPx && duration <= 450L) {
                        if (config.precisionTrackpadMode) {
                            schedulePointerTap(server, Pointer.Button.BUTTON_LEFT)
                        } else if (config.directTouchEnabled) {
                            mapScreenToX(endX, endY)?.let { (x, y) ->
                                server.injectPointerMove(x, y)
                                schedulePointerTap(server, Pointer.Button.BUTTON_LEFT)
                            }
                        }
                    }
                }
                activePointerId = MotionEvent.INVALID_POINTER_ID
                maxPointerCount = 0
                twoFingerDidScroll = false
            }
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val server = xServer ?: return super.onGenericMotionEvent(event)
        if (isHardwarePointerEvent(event)) {
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_ENTER -> {
                    mapScreenToX(event.x, event.y)?.let { (x, y) ->
                        server.injectPointerMove(x, y)
                    }
                    return true
                }

                MotionEvent.ACTION_BUTTON_PRESS -> {
                    flushPendingPointerTap()
                    mapScreenToX(event.x, event.y)?.let { (x, y) ->
                        server.injectPointerMove(x, y)
                    }
                    val btn = mapActionButton(event.actionButton)
                    if (pressedHardwareButtons.add(btn)) {
                        server.injectPointerButtonPress(btn)
                    }
                    return true
                }

                MotionEvent.ACTION_BUTTON_RELEASE -> {
                    mapScreenToX(event.x, event.y)?.let { (x, y) ->
                        server.injectPointerMove(x, y)
                    }
                    val btn = mapActionButton(event.actionButton)
                    if (pressedHardwareButtons.remove(btn)) {
                        server.injectPointerButtonRelease(btn)
                    }
                    return true
                }

                MotionEvent.ACTION_SCROLL -> {
                    val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    if (vScroll != 0f) {
                        val btn = if (vScroll > 0f) Pointer.Button.BUTTON_SCROLL_UP else Pointer.Button.BUTTON_SCROLL_DOWN
                        server.injectPointerButtonPress(btn)
                        server.injectPointerButtonRelease(btn)
                        return true
                    }
                }
            }
        }
        return super.onGenericMotionEvent(event)
    }

    private fun handleHardwareTouchEvent(event: MotionEvent, server: XServer): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> flushPendingPointerTap()
            MotionEvent.ACTION_CANCEL -> {
                releaseAllHeldInputs(clearLockedCtrl = false)
                return true
            }
        }
        val mapped = mapScreenToX(event.x, event.y)
        mapped?.let { (x, y) -> server.injectPointerMove(x, y) }

        val isMouse = event.isFromSource(InputDevice.SOURCE_MOUSE)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Mouse primary/secondary/tertiary buttons arrive via ACTION_BUTTON_PRESS on Android;
                // only synthesize left click here for stylus tip contact without explicit mouse button state.
                if (!isMouse && mapped != null && event.buttonState == 0) {
                    if (pressedHardwareButtons.add(Pointer.Button.BUTTON_LEFT)) {
                        server.injectPointerButtonPress(Pointer.Button.BUTTON_LEFT)
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                if (!isMouse && pressedHardwareButtons.remove(Pointer.Button.BUTTON_LEFT)) {
                    server.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT)
                }
            }
        }
        return true
    }

    private fun isHardwarePointerEvent(event: MotionEvent): Boolean =
        event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            event.isFromSource(InputDevice.SOURCE_STYLUS) ||
            event.isFromSource(InputDevice.SOURCE_BLUETOOTH_STYLUS)

    private fun mapActionButton(actionButton: Int): Pointer.Button = when (actionButton) {
        MotionEvent.BUTTON_SECONDARY, MotionEvent.BUTTON_STYLUS_PRIMARY -> Pointer.Button.BUTTON_RIGHT
        MotionEvent.BUTTON_TERTIARY, MotionEvent.BUTTON_STYLUS_SECONDARY -> Pointer.Button.BUTTON_MIDDLE
        else -> Pointer.Button.BUTTON_LEFT
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val server = xServer ?: return super.onKeyDown(keyCode, event)
        flushPendingKeyTap()
        if (!server.keyboard.onKeyEvent(event)) return super.onKeyDown(keyCode, event)
        if (keyCode !in pressedHardwareKeyEvents) pressedHardwareKeyEvents[keyCode] = KeyEvent(event)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val server = xServer ?: return super.onKeyUp(keyCode, event)
        if (pressedHardwareKeyEvents.remove(keyCode) == null) return super.onKeyUp(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_CTRL_LEFT && (ctrlSkipLocked || ctrlLongPressActive)) return true
        return server.keyboard.onKeyEvent(event) || super.onKeyUp(keyCode, event)
    }

    private fun pressCapsuleCtrl() {
        if (KeyEvent.KEYCODE_CTRL_LEFT !in pressedHardwareKeyEvents) {
            xServer?.injectKeyPress(XKeycode.KEY_CTRL_L)
        }
    }

    private fun releaseCapsuleCtrl() {
        if (KeyEvent.KEYCODE_CTRL_LEFT !in pressedHardwareKeyEvents) {
            xServer?.injectKeyRelease(XKeycode.KEY_CTRL_L)
        }
    }

    private fun releaseHardwareKeys() {
        val held = pressedHardwareKeyEvents.values.toList()
        pressedHardwareKeyEvents.clear()
        val keyboard = xServer?.keyboard ?: return
        for (down in held) keyboard.onKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
    }

    private fun releaseLongPressCtrl() {
        if (ctrlLongPressActive) {
            ctrlLongPressActive = false
            if (!ctrlSkipLocked) {
                releaseCapsuleCtrl()
                onCtrlStateChanged?.invoke(false)
            }
        }
    }

    private fun releaseHardwareButtons() {
        val server = xServer
        if (pressedHardwareButtons.isNotEmpty()) {
            pressedHardwareButtons.toList().forEach { btn ->
                server?.injectPointerButtonRelease(btn)
            }
            pressedHardwareButtons.clear()
        }
    }

    private fun releaseAllHeldInputs(clearLockedCtrl: Boolean) {
        flushPendingPointerTap()
        flushPendingKeyTap()
        mainHandler.removeCallbacks(longPressRunnable)
        val wasCtrlHeld = ctrlLongPressActive || ctrlSkipLocked
        ctrlLongPressActive = false
        if (clearLockedCtrl) {
            ctrlSkipLocked = false
        }
        if (wasCtrlHeld && !ctrlSkipLocked) {
            releaseCapsuleCtrl()
            onCtrlStateChanged?.invoke(false)
        }
        releaseHardwareButtons()
        // A canceled touch does not end an unrelated physical key press.
        if (clearLockedCtrl) releaseHardwareKeys()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        maxPointerCount = 0
        twoFingerDidScroll = false
    }
}
