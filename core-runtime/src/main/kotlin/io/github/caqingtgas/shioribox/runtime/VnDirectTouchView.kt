package io.github.caqingtgas.shioribox.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import com.winlator.cmod.renderer.ViewTransformation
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
    private var xServerView: XServerView? = null
    private var session: ActiveVnSession? = null
    private var config: TouchGestureConfig = TouchGestureConfig()
    private val viewTransform = ViewTransformation()
    private val mainHandler = Handler(Looper.getMainLooper())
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

    private val longPressRunnable = Runnable {
        if (config.longPressCtrlSkip && !ctrlSkipLocked && maxPointerCount == 1 && xServer != null) {
            ctrlLongPressActive = true
            xServer?.injectKeyPress(XKeycode.KEY_CTRL_L)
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
                    xServer.setRenderer(view.renderer)
                    addView(
                        view,
                        LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                    )
                    updateTransform(width, height, xServer)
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

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        xServer?.let { updateTransform(w, h, it) }
    }

    private fun updateTransform(outerW: Int, outerH: Int, server: XServer) {
        if (outerW <= 0 || outerH <= 0) return
        viewTransform.update(outerW, outerH, server.screenInfo.width.toInt(), server.screenInfo.height.toInt())
    }

    /**
     * Maps view coordinates to XServer coordinates.
     * Returns null when the point lies outside the rendered game viewport (letterbox black bars)
     * unless [allowClamp] is explicitly requested.
     */
    private fun mapScreenToX(sx: Float, sy: Float, allowClamp: Boolean = false): Pair<Int, Int>? {
        val server = xServer ?: return null
        updateTransform(width, height, server)
        val aspect = viewTransform.aspect.takeIf { it > 0f } ?: return null
        val screenW = server.screenInfo.width.toInt()
        val screenH = server.screenInfo.height.toInt()
        val rawX = (sx - viewTransform.viewOffsetX) / aspect
        val rawY = (sy - viewTransform.viewOffsetY) / aspect
        if (!allowClamp && (rawX < 0f || rawY < 0f || rawX >= screenW || rawY >= screenH)) {
            return null
        }
        return rawX.toInt().coerceIn(0, screenW - 1) to rawY.toInt().coerceIn(0, screenH - 1)
    }

    fun updateGestureConfig(config: TouchGestureConfig) {
        this.config = config
        xServerView?.renderer?.setCursorVisible(config.precisionTrackpadMode)
    }

    fun attachSession(session: ActiveVnSession?) {
        this.session = session
    }

    fun setCtrlSkipLocked(locked: Boolean) {
        if (ctrlSkipLocked == locked) return
        ctrlSkipLocked = locked
        if (locked) {
            if (!ctrlLongPressActive) {
                xServer?.injectKeyPress(XKeycode.KEY_CTRL_L)
            }
        } else {
            if (!ctrlLongPressActive) {
                xServer?.injectKeyRelease(XKeycode.KEY_CTRL_L)
            }
        }
        onCtrlStateChanged?.invoke(ctrlSkipLocked || ctrlLongPressActive)
    }

    fun triggerRightClickCenter() {
        val server = xServer ?: return
        val cx = server.screenInfo.width / 2
        val cy = server.screenInfo.height / 2
        server.injectPointerMove(cx, cy)
        server.injectPointerButtonPress(Pointer.Button.BUTTON_RIGHT)
        server.injectPointerButtonRelease(Pointer.Button.BUTTON_RIGHT)
    }

    fun triggerKeyPress(keyCode: Int) {
        session?.sendKeyTap(keyCode) ?: run {
            val mapped = when (keyCode) {
                KeyEvent.KEYCODE_SPACE -> XKeycode.KEY_SPACE
                KeyEvent.KEYCODE_ENTER -> XKeycode.KEY_ENTER
                KeyEvent.KEYCODE_ESCAPE -> XKeycode.KEY_ESC
                else -> return
            }
            xServer?.injectKeyPress(mapped)
            xServer?.injectKeyRelease(mapped)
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
                activePointerId = event.getPointerId(0)
                gestureStartX = event.x
                gestureStartY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                gestureStartTimeMs = System.currentTimeMillis()
                maxPointerCount = 1
                twoFingerDidScroll = false
                twoFingerScrollAccum = 0f

                if (config.longPressCtrlSkip && !ctrlSkipLocked && mapScreenToX(event.x, event.y) != null) {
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
                    val step = 28f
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
                    if (dist > 24f) {
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (config.precisionTrackpadMode) {
                        val dx = ((curX - lastTouchX) * 1.25f).toInt()
                        val dy = ((curY - lastTouchY) * 1.25f).toInt()
                        if (dx != 0 || dy != 0) {
                            server.injectPointerMoveDelta(dx, dy)
                        }
                    } else if (config.directTouchEnabled && dist > 18f && !ctrlLongPressActive) {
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

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                val wasLongPress = ctrlLongPressActive
                releaseLongPressCtrl()

                val duration = System.currentTimeMillis() - gestureStartTimeMs
                val idx = event.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                val endX = event.getX(idx)
                val endY = event.getY(idx)
                val travel = hypot(endX - gestureStartX, endY - gestureStartY)

                if (event.actionMasked == MotionEvent.ACTION_UP && !wasLongPress) {
                    if (maxPointerCount == 2 && !twoFingerDidScroll && config.twoFingerTapRightClick && duration < 380L) {
                        // Exact 2-finger tap only (3+ finger OS gestures will not trigger right-click)
                        server.injectPointerButtonPress(Pointer.Button.BUTTON_RIGHT)
                        server.injectPointerButtonRelease(Pointer.Button.BUTTON_RIGHT)
                    } else if (maxPointerCount == 1 && travel < 36f && duration < 350L) {
                        if (config.precisionTrackpadMode) {
                            server.injectPointerButtonPress(Pointer.Button.BUTTON_LEFT)
                            server.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT)
                        } else if (config.directTouchEnabled) {
                            // Ignore taps on letterbox black bars outside the rendered viewport
                            mapScreenToX(endX, endY)?.let { (x, y) ->
                                server.injectPointerMove(x, y)
                                server.injectPointerButtonPress(Pointer.Button.BUTTON_LEFT)
                                server.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT)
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

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isMouse && pressedHardwareButtons.remove(Pointer.Button.BUTTON_LEFT)) {
                    server.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT)
                }
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    releaseHardwareButtons()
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
        return server.keyboard.onKeyEvent(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val server = xServer ?: return super.onKeyUp(keyCode, event)
        return server.keyboard.onKeyEvent(event) || super.onKeyUp(keyCode, event)
    }

    private fun releaseLongPressCtrl() {
        if (ctrlLongPressActive) {
            ctrlLongPressActive = false
            if (!ctrlSkipLocked) {
                xServer?.injectKeyRelease(XKeycode.KEY_CTRL_L)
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
        mainHandler.removeCallbacks(longPressRunnable)
        val wasCtrlHeld = ctrlLongPressActive || ctrlSkipLocked
        ctrlLongPressActive = false
        if (clearLockedCtrl) {
            ctrlSkipLocked = false
        }
        if (wasCtrlHeld && !ctrlSkipLocked) {
            xServer?.injectKeyRelease(XKeycode.KEY_CTRL_L)
            onCtrlStateChanged?.invoke(false)
        }
        releaseHardwareButtons()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        maxPointerCount = 0
        twoFingerDidScroll = false
    }
}
