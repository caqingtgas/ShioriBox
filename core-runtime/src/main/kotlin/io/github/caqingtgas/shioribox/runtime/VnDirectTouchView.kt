package io.github.caqingtgas.shioribox.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.winlator.cmod.renderer.GLRenderer
import com.winlator.cmod.widget.XServerView
import com.winlator.cmod.xserver.Keyboard
import com.winlator.cmod.xserver.Pointer
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.WindowManager
import com.winlator.cmod.xserver.XKeycode
import com.winlator.cmod.xserver.XServer
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.ViewportBounds
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 面向视觉小说重塑的双端（手机 + 正常安卓平板）直接触控与外设视图：
 * - 默认 Direct Touch（指哪点哪，黑边区域自动忽略不误触）
 * - 精准双指轻点 = 右键菜单（三指截屏手势不会误触发右键）
 * - 双指上下滑动 = 滚轮翻回想（Backlog）
 * - 单指拖动调节滑块，可选长按快进（松手/失焦/退出会话自动释放）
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

    private val gestures = VnGestureState(resources.displayMetrics.density)
    private val inputs = VnVirtualInputState(
        postDelayed = mainHandler::postDelayed,
        cancel = mainHandler::removeCallbacks,
        sendKey = { key, down, keysym ->
            if (down) xServer?.injectKeyPress(key, keysym) else xServer?.injectKeyRelease(key)
        },
        sendButton = { button, down ->
            if (down) xServer?.injectPointerButtonPress(button) else xServer?.injectPointerButtonRelease(button)
        },
        moveToCenter = ::moveToCenter,
        manualTouch = { gestures.manualTouch },
        canRepeat = { xServer?.isInputIdle == true },
    )
    private var imeVisible = false
    private var onImeDismissed: (() -> Unit)? = null
    private var onNonAsciiText: ((String) -> Unit)? = null

    private var onViewportBoundsChanged: ((ViewportBounds) -> Unit)? = null
    private var lastViewportBounds = ViewportBounds()
    private var onFirstWindowMapped: (() -> Unit)? = null
    private var windowListener: WindowManager.OnWindowModificationListener? = null
    private var firstWindowSignaled = false

    private val longPressRunnable = Runnable {
        if (!inputs.fastForwardActive && xServer != null && gestures.longPress(SystemClock.uptimeMillis())) {
            inputs.setActive(true, fromLongPress = true)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (imeVisible && !visible) onImeDismissed?.invoke()
            imeVisible = visible
            insets
        }
        layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    /** Fallback for a rejected IME commit. Accepted commits have already been queued for Wine. */
    fun setOnNonAsciiTextListener(listener: ((String) -> Unit)?) {
        onNonAsciiText = listener
    }

    fun setOnImeDismissedListener(listener: (() -> Unit)?) {
        onImeDismissed = listener
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_ACTION_DONE
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        val target = xServer
        return object : BaseInputConnection(this, true) {
            private var closed = false
            private fun active() = !closed && target != null && target === xServer

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!active() || text == null) return false
                val server = target ?: return false
                val committed = text.toString()
                editable?.clear()
                // Queue releases before a clipboard handoff can suspend the X11 dispatcher.
                inputs.finishKeyTaps()
                if (VnImeKeys.commitToWine(committed, ::sendImeStroke, server::sendUnicodeText)) return true
                onNonAsciiText?.invoke(committed) ?: return false
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (!active() || beforeLength < 0 || afterLength < 0) return false
                if (!editable.isNullOrEmpty()) return super.deleteSurroundingText(beforeLength, afterLength)
                repeat(beforeLength.coerceAtMost(1024)) { sendImeStroke(VnImeKeys.Stroke(XKeycode.KEY_BKSP)) }
                repeat(afterLength.coerceAtMost(1024)) { sendImeStroke(VnImeKeys.Stroke(XKeycode.KEY_DEL)) }
                return true
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                deleteSurroundingText(beforeLength, afterLength)

            override fun performEditorAction(actionCode: Int): Boolean {
                if (!active()) return false
                sendImeStroke(VnImeKeys.Stroke(XKeycode.KEY_ENTER))
                if (actionCode == EditorInfo.IME_ACTION_DONE) {
                    context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (!active()) return false
                val key = when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> XKeycode.KEY_BKSP
                    KeyEvent.KEYCODE_FORWARD_DEL -> XKeycode.KEY_DEL
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> XKeycode.KEY_ENTER
                    else -> return super.sendKeyEvent(event)
                }
                if (event.action == KeyEvent.ACTION_DOWN) sendImeStroke(VnImeKeys.Stroke(key))
                return true
            }

            override fun closeConnection() {
                closed = true
                super.closeConnection()
            }
        }
    }

    private fun sendImeStroke(stroke: VnImeKeys.Stroke) {
        if (xServer != null) inputs.imeStroke(stroke.key, stroke.shift)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!changed || width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val limit = (200 * density).toInt()
        val side = minOf((24 * density).toInt(), width / 2)
        val sideTop = (height - limit).coerceAtLeast(0)
        val halfBar = minOf(limit, width) / 2
        val barTop = (height - (48 * density).toInt()).coerceAtLeast(0)
        ViewCompat.setSystemGestureExclusionRects(this, listOf(
            Rect(0, sideTop, side, height),
            Rect(width - side, sideTop, width, height),
            Rect(width / 2 - halfBar, barTop, width / 2 + halfBar, height),
        ))
    }

    fun setOnFastForwardStateChangedListener(listener: ((Boolean) -> Unit)?) {
        inputs.onFastForwardChanged = listener
        listener?.invoke(inputs.fastForwardActive)
    }

    fun setOnCtrlStateChangedListener(listener: ((Boolean) -> Unit)?) =
        setOnFastForwardStateChangedListener(listener)

    fun setOnLockedModifiersChangedListener(listener: ((Set<VirtualPcKey>) -> Unit)?) {
        inputs.onLockedChanged = listener
        listener?.invoke(inputs.lockedModifiers)
    }

    fun setOnFirstWindowMappedListener(listener: (() -> Unit)?) {
        onFirstWindowMapped = listener
    }

    fun setOnViewportBoundsChangedListener(listener: ((ViewportBounds) -> Unit)?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { setOnViewportBoundsChangedListener(listener) }
            return
        }
        onViewportBoundsChanged = listener
        lastViewportBounds = ViewportBounds()
        publishViewportBounds()
    }

    private fun publishViewportBounds() {
        val listener = onViewportBoundsChanged ?: return
        val bounds = currentViewport()?.let {
            ViewportBounds(it.surfaceWidth, it.surfaceHeight, it.viewOffsetX, it.viewOffsetY, it.viewWidth, it.viewHeight)
        } ?: ViewportBounds()
        if (bounds == lastViewportBounds) return
        lastViewportBounds = bounds
        listener(bounds)
    }

    fun onHostResume() {
        xServerView?.onResume()
        xServerView?.requestRender()
    }

    fun onHostPause() {
        releaseAllVirtualInputs()
        xServerView?.renderer?.onSurfaceDetached()
        xServerView?.onPause()
    }

    override fun attachXServer(xServer: XServer?) {
        val applyBlock = {
            releaseAllVirtualInputs()
            windowListener?.let { oldListener ->
                this.xServer?.windowManager?.removeOnWindowModificationListener(oldListener)
            }
            windowListener = null
            firstWindowSignaled = false
            xServerView?.renderer?.setViewportChangeListener(null)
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
                    view.renderer.setViewportChangeListener {
                        // A queued update from the previous session must not reposition this game's controls.
                        mainHandler.post { if (xServerView === view) publishViewportBounds() }
                    }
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
            publishViewportBounds()
            if (isFocused) context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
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
        if (!gainFocus) releaseAllVirtualInputs()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            releaseAllVirtualInputs()
        }
    }

    override fun onDetachedFromWindow() {
        releaseAllVirtualInputs()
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
        if (this.config != config) {
            mainHandler.removeCallbacks(longPressRunnable)
            inputs.endLongPress()
            gestures.cancel(resetHistory = true)
            inputs.setSlider(false)
        }
        this.config = config
        xServerView?.renderer?.setCursorVisible(config.precisionTrackpadMode)
        xServerView?.renderer?.setAutoFitActiveWindow(config.autoFitActiveWindow)
    }

    fun setAutoFitActiveWindow(enabled: Boolean) {
        config = config.copy(autoFitActiveWindow = enabled)
        xServerView?.renderer?.setAutoFitActiveWindow(enabled)
    }

    fun attachSession(session: ActiveVnSession?) {
        if (session == null) releaseAllVirtualInputs()
        this.session = session
    }

    fun setFastForwardMode(mode: FastForwardMode) = inputs.setMode(mode)

    fun setFastForwardActive(active: Boolean) {
        if (active && xServer == null) {
            inputs.onFastForwardChanged?.invoke(false)
            return
        }
        inputs.setActive(active)
    }

    fun setCtrlSkipLocked(locked: Boolean) = setFastForwardActive(locked)

    fun sendVirtualKeyTap(key: VirtualPcKey) {
        if (xServer != null) inputs.keyTap(key)
    }

    fun setVirtualModifierLocked(key: VirtualPcKey, locked: Boolean) {
        if (xServer != null) inputs.setModifier(key, locked)
    }

    fun toggleVirtualModifier(key: VirtualPcKey) {
        if (xServer != null) inputs.toggleModifier(key)
    }

    fun getLockedVirtualModifiers(): Set<VirtualPcKey> = inputs.lockedModifiers

    fun sendVirtualMouseAction(action: VirtualMouseAction) {
        if (xServer != null) inputs.mouseAction(action, config.precisionTrackpadMode)
    }

    fun releaseAllVirtualInputs() {
        mainHandler.removeCallbacks(longPressRunnable)
        gestures.cancel(resetHistory = true)
        inputs.releaseAll()
    }

    private fun cancelPointerGesture() {
        // ACTION_CANCEL does not end a separate physical key press or a locked fast-forward.
        mainHandler.removeCallbacks(longPressRunnable)
        gestures.cancel()
        inputs.cancelPointer()
    }

    private fun moveToCenter() {
        val server = xServer ?: return
        val snap = currentViewport()
        val cx = snap?.let { it.regionX + it.regionWidth / 2 } ?: (server.screenInfo.width / 2)
        val cy = snap?.let { it.regionY + it.regionHeight / 2 } ?: (server.screenInfo.height / 2)
        server.injectPointerMove(cx, cy)
    }

    fun triggerRightClickCenter() = sendVirtualMouseAction(VirtualMouseAction.RIGHT_CLICK)

    fun triggerKeyPress(keyCode: Int) {
        sendVirtualKeyTap(
            when (keyCode) {
                KeyEvent.KEYCODE_SPACE -> VirtualPcKey.SPACE
                KeyEvent.KEYCODE_ENTER -> VirtualPcKey.ENTER
                KeyEvent.KEYCODE_ESCAPE -> VirtualPcKey.ESC
                else -> if (session != null) VirtualPcKey.SPACE else return
            },
        )
    }

    private fun moveFinger(x: Float, y: Float, server: XServer) {
        val point = if (config.precisionTrackpadMode) null else mapScreenToX(x, y)
        when (gestures.move(x, y, point != null)) {
            VnGestureState.Motion.START_DRAG -> {
                // Pick up at DOWN, then follow the finger. Pressing first at the new position
                // misses narrow slider thumbs and the scrollbar in the history window.
                inputs.finishPointerTap()
                val start = mapScreenToX(gestures.startX, gestures.startY) ?: return
                if (inputs.hasHardwareButton) return
                server.injectPointerMove(start.first, start.second)
                inputs.setSlider(true)
                point?.let { server.injectPointerMove(it.first, it.second) }
            }
            VnGestureState.Motion.DRAG, VnGestureState.Motion.HOVER ->
                point?.let { server.injectPointerMove(it.first, it.second) }
            VnGestureState.Motion.TRACKPAD -> {
                inputs.finishPointerTap()
                val snap = currentViewport()
                if (snap == null) {
                    server.injectPointerMoveDelta(gestures.deltaX, gestures.deltaY)
                } else {
                    server.injectPointerMoveDeltaClamped(
                        gestures.deltaX, gestures.deltaY, snap.regionX, snap.regionY,
                        snap.regionX + snap.regionWidth - 1, snap.regionY + snap.regionHeight - 1,
                    )
                }
            }
            VnGestureState.Motion.NONE -> Unit
        }
        if (!gestures.canLongPress) mainHandler.removeCallbacks(longPressRunnable)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val server = xServer ?: return true
        if (isHardwarePointerEvent(event)) return handleHardwareTouchEvent(event, server)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mainHandler.removeCallbacks(longPressRunnable)
                inputs.setSlider(false)
                inputs.endLongPress()
                inputs.interruptRapidTap()
                val point = mapScreenToX(event.x, event.y)
                gestures.down(event.x, event.y, event.eventTime, point != null, config)
                // A debounced tap must not shorten the previous 75ms click or drag its pointer.
                if (!config.precisionTrackpadMode && config.directTouchEnabled && !inputs.hasPendingClick) {
                    point?.let { (x, y) -> server.injectPointerMove(x, y) }
                }
                if (gestures.canLongPress && !inputs.fastForwardActive && (point != null || config.precisionTrackpadMode)) {
                    mainHandler.postAtTime(longPressRunnable, event.eventTime + config.longPressThresholdMs)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                mainHandler.removeCallbacks(longPressRunnable)
                inputs.endLongPress()
                if (gestures.pointerDown(event.pointerCount, event.midX(), event.midY())) inputs.setSlider(false)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 2) {
                    gestures.scroll(event.midX(), event.midY(), inputs::scroll)
                } else if (event.pointerCount == 1) moveFinger(event.x, event.y, server)
            }
            MotionEvent.ACTION_CANCEL -> cancelPointerGesture()
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                inputs.endLongPress()
                val point = mapScreenToX(event.x, event.y)
                when (gestures.up(event.x, event.y, event.eventTime, point != null)) {
                    VnGestureState.Finish.RELEASE_DRAG -> {
                        if (inputs.sliderHeld) point?.let { server.injectPointerMove(it.first, it.second) }
                        inputs.setSlider(false)
                    }
                    VnGestureState.Finish.LEFT -> {
                        inputs.finishPointerTap()
                        if (!config.precisionTrackpadMode) point?.let { server.injectPointerMove(it.first, it.second) }
                        inputs.pointerClick(Pointer.Button.BUTTON_LEFT)
                    }
                    VnGestureState.Finish.RIGHT -> {
                        inputs.finishPointerTap()
                        if (!config.precisionTrackpadMode) {
                            mapScreenToX(gestures.startX, gestures.startY)?.let {
                                server.injectPointerMove(it.first, it.second)
                            }
                        }
                        inputs.pointerClick(Pointer.Button.BUTTON_RIGHT)
                    }
                    VnGestureState.Finish.NONE -> Unit
                }
            }
        }
        return true
    }

    private fun MotionEvent.midX() = (getX(0) + getX(1)) * 0.5f
    private fun MotionEvent.midY() = (getY(0) + getY(1)) * 0.5f

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val server = xServer ?: return super.onGenericMotionEvent(event)
        if (isHardwarePointerEvent(event)) {
            inputs.interruptRapidTap()
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_ENTER -> {
                    mapScreenToX(event.x, event.y)?.let { (x, y) ->
                        server.injectPointerMove(x, y)
                    }
                    return true
                }

                MotionEvent.ACTION_BUTTON_PRESS -> {
                    inputs.finishPointerTap()
                    mapScreenToX(event.x, event.y)?.let { (x, y) ->
                        server.injectPointerMove(x, y)
                    }
                    inputs.hardwareButton(mapActionButton(event.actionButton), true)
                    return true
                }

                MotionEvent.ACTION_BUTTON_RELEASE -> {
                    mapScreenToX(event.x, event.y)?.let { (x, y) ->
                        server.injectPointerMove(x, y)
                    }
                    inputs.hardwareButton(mapActionButton(event.actionButton), false)
                    return true
                }

                MotionEvent.ACTION_SCROLL -> {
                    val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    if (vScroll != 0f) {
                        val btn = if (vScroll > 0f) Pointer.Button.BUTTON_SCROLL_UP else Pointer.Button.BUTTON_SCROLL_DOWN
                        inputs.scroll(btn)
                        return true
                    }
                }
            }
        }
        return super.onGenericMotionEvent(event)
    }

    private fun handleHardwareTouchEvent(event: MotionEvent, server: XServer): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> inputs.finishPointerTap()
            MotionEvent.ACTION_CANCEL -> {
                cancelPointerGesture()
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
                    inputs.hardwareButton(Pointer.Button.BUTTON_LEFT, true)
                }
            }

            MotionEvent.ACTION_UP -> {
                if (!isMouse) inputs.hardwareButton(Pointer.Button.BUTTON_LEFT, false)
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

    private fun KeyEvent.physicalId(): Long = (deviceId.toLong() shl 32) or keyCode.toLong()

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (xServer == null) return super.onKeyDown(keyCode, event)
        val key = Keyboard.mapKeyEvent(event) ?: return super.onKeyDown(keyCode, event)
        inputs.hardwareDown(event.physicalId(), key, Keyboard.keysymForEvent(key, event), Keyboard.needsShift(event))
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        inputs.hardwareUp(event.physicalId()) || super.onKeyUp(keyCode, event)
}

/**
 * Gesture recognition in view pixels and MotionEvent uptime. No View, Handler or real clock is
 * needed to replay a gesture. Pointer movement stays in the renderer's coordinate transform.
 */
internal class VnGestureState(private val density: Float) {
    enum class Motion { NONE, START_DRAG, DRAG, HOVER, TRACKPAD }
    enum class Finish { NONE, LEFT, RIGHT, RELEASE_DRAG }

    val scrollStepPx = 28f * density
    private val slop = 12f * density
    private val trackpadTapSlop = 4f * density
    private var config = TouchGestureConfig()
    var startX = 0f
        private set
    var startY = 0f
        private set
    private var startTime = 0L
    private var lastTap: Long? = null
    private var maxPointers = 0
    private var valid = false
    private var moved = false
    private var longPressed = false
    private var dragging = false
    private var twoFingerStartX = 0f
    private var twoFingerStartY = 0f
    private var twoFingerLastMidY = 0f
    private var twoFingerScrollAccum = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var trackpadRemainderX = 0.0
    private var trackpadRemainderY = 0.0
    var deltaX = 0
        private set
    var deltaY = 0
        private set

    init { require(density > 0 && density.isFinite()) }

    val manualTouch get() = maxPointers > 0 && !longPressed
    val canLongPress get() = valid && config.longPressCtrlSkip && maxPointers == 1 && !moved && !longPressed

    fun down(x: Float, y: Float, time: Long, inViewport: Boolean, settings: TouchGestureConfig) {
        config = settings
        startX = x
        startY = y
        lastX = x
        lastY = y
        startTime = time
        maxPointers = 1
        valid = inViewport || config.precisionTrackpadMode
        moved = false
        dragging = false
        longPressed = false
        twoFingerScrollAccum = 0f
        trackpadRemainderX = 0.0
        trackpadRemainderY = 0.0
    }

    fun longPress(time: Long): Boolean {
        if (!canLongPress || time - startTime < config.longPressThresholdMs) return false
        longPressed = true
        return true
    }

    /** The second finger takes over the gesture. The caller releases any outstanding slider press. */
    fun pointerDown(count: Int, midX: Float, midY: Float): Boolean {
        val release = dragging
        dragging = false
        maxPointers = maxOf(maxPointers, count)
        if (maxPointers == 2) {
            twoFingerStartX = midX
            twoFingerStartY = midY
            twoFingerLastMidY = midY
            twoFingerScrollAccum = 0f
        }
        return release
    }

    fun scroll(midX: Float, midY: Float, send: (Pointer.Button) -> Unit) {
        if (!valid || maxPointers != 2 || longPressed || !midY.isFinite()) return
        if (hypot(midX - twoFingerStartX, midY - twoFingerStartY) > slop) moved = true
        if (!config.twoFingerVerticalScroll) return
        twoFingerScrollAccum += midY - twoFingerLastMidY
        twoFingerLastMidY = midY
        while (abs(twoFingerScrollAccum) >= scrollStepPx) {
            // Android Y increases downwards. Subtract the signed step and keep sub-step motion.
            val scrollUp = twoFingerScrollAccum < 0f
            send(if (scrollUp) Pointer.Button.BUTTON_SCROLL_UP else Pointer.Button.BUTTON_SCROLL_DOWN)
            twoFingerScrollAccum += if (scrollUp) scrollStepPx else -scrollStepPx
            moved = true
        }
    }

    fun move(x: Float, y: Float, inViewport: Boolean = true): Motion {
        if (maxPointers != 1 || !valid || longPressed) return Motion.NONE
        val moveSlop = if (config.precisionTrackpadMode) trackpadTapSlop else slop
        if (hypot(x - startX, y - startY) > moveSlop) moved = true
        if (config.precisionTrackpadMode) {
            trackpadRemainderX += (x - lastX) * 1.25
            trackpadRemainderY += (y - lastY) * 1.25
            lastX = x
            lastY = y
            deltaX = trackpadRemainderX.toInt()
            deltaY = trackpadRemainderY.toInt()
            trackpadRemainderX -= deltaX
            trackpadRemainderY -= deltaY
            return if (deltaX != 0 || deltaY != 0) Motion.TRACKPAD else Motion.NONE
        }
        if (!config.directTouchEnabled || !moved || !inViewport) return Motion.NONE
        if (!config.enableSliderDrag) return Motion.HOVER
        if (dragging) return Motion.DRAG
        dragging = true
        return Motion.START_DRAG
    }

    fun up(x: Float, y: Float, time: Long, inViewport: Boolean): Finish {
        val duration = time - startTime
        val tapSlop = if (config.precisionTrackpadMode) trackpadTapSlop else slop
        val result = when {
            dragging -> Finish.RELEASE_DRAG
            !valid || longPressed || moved -> Finish.NONE
            maxPointers == 2 && config.twoFingerTapRightClick && duration in 0..420L -> Finish.RIGHT
            maxPointers != 1 || duration !in 0..450L || hypot(x - startX, y - startY) > tapSlop -> Finish.NONE
            !config.precisionTrackpadMode && (!config.directTouchEnabled || !inViewport) -> Finish.NONE
            config.tapDebounceMs > 0 && lastTap?.let { time - it in 0 until config.tapDebounceMs } == true -> Finish.NONE
            else -> {
                lastTap = time
                Finish.LEFT
            }
        }
        cancel()
        return result
    }

    fun cancel(resetHistory: Boolean = false): Boolean {
        val release = dragging
        valid = false
        dragging = false
        maxPointers = 0
        if (resetHistory) {
            lastTap = null
            trackpadRemainderX = 0.0
            trackpadRemainderY = 0.0
        }
        return release
    }
}

/** US physical X11 layout, matching Keyboard.createKeyboard. */
internal object VnImeKeys {
    data class Stroke(val key: XKeycode, val shift: Boolean = false)

    private val ascii = buildMap {
        fun bind(base: Char, shifted: Char, key: XKeycode) {
            put(base, Stroke(key))
            put(shifted, Stroke(key, true))
        }
        for (letter in 'a'..'z') bind(letter, letter.uppercaseChar(), XKeycode.valueOf("KEY_${letter.uppercaseChar()}"))
        for ((index, shifted) in ")!@#$%^&*(".withIndex()) {
            bind('0' + index, shifted, XKeycode.valueOf("KEY_$index"))
        }
        bind('\u0060', '~', XKeycode.KEY_GRAVE)
        bind('-', '_', XKeycode.KEY_MINUS)
        bind('=', '+', XKeycode.KEY_EQUAL)
        bind('[', '{', XKeycode.KEY_BRACKET_LEFT)
        bind(']', '}', XKeycode.KEY_BRACKET_RIGHT)
        bind('\\', '|', XKeycode.KEY_BACKSLASH)
        bind(';', ':', XKeycode.KEY_SEMICOLON)
        bind('\'', '"', XKeycode.KEY_APOSTROPHE)
        bind(',', '<', XKeycode.KEY_COMMA)
        bind('.', '>', XKeycode.KEY_PERIOD)
        bind('/', '?', XKeycode.KEY_SLASH)
        put(' ', Stroke(XKeycode.KEY_SPACE))
        put('\t', Stroke(XKeycode.KEY_TAB))
        put('\n', Stroke(XKeycode.KEY_ENTER))
        put('\r', Stroke(XKeycode.KEY_ENTER))
        put('\b', Stroke(XKeycode.KEY_BKSP))
        put('\u007f', Stroke(XKeycode.KEY_DEL))
    }

    /** A mixed commit must be pasted as a whole. A trailing key can otherwise overtake Wine's clipboard import. */
    fun commitToWine(text: String, send: (Stroke) -> Unit, paste: (String) -> Boolean): Boolean =
        commit(text, send, null) || paste(text)

    fun commit(text: CharSequence, send: (Stroke) -> Unit, nonAscii: ((String) -> Unit)?): Boolean {
        if (nonAscii == null && text.any { it !in ascii }) return false
        var i = 0
        while (i < text.length) {
            val key = ascii[text[i]]
            if (key != null) {
                send(key)
                if (text[i] == '\r' && text.getOrNull(i + 1) == '\n') i++
                i++
            } else {
                val first = i++
                while (i < text.length && text[i] !in ascii) i++
                nonAscii?.invoke(text.subSequence(first, i).toString())
            }
        }
        return true
    }
}
