package io.github.caqingtgas.shioribox.ui.game

import android.view.MotionEvent
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure touch gesture filter for the WebView visual-novel viewport:
 * - Single-finger taps respect [TouchGestureConfig.tapDebounceMs] to prevent accidental dialogue
 *   double-skips, while passing normal taps, slider drags, and native HTML `<input>` / `<textarea>`
 *   interactions straight through to WebView.
 * - Two-finger tap dispatches a standard `contextmenu` (falling back to `Escape` if uncanceled).
 * - Two-finger vertical swipe dispatches standard `wheel` backlog scroll events.
 * - Three-or-more-finger gestures (e.g. system screenshots) never trigger right-click or scroll.
 */
internal class WebVnTouchGestureFilter(private val density: Float) {
    sealed interface Action {
        data object ForwardToWebView : Action
        data object ConsumeOnly : Action
        data object CancelWebViewAndConsume : Action
        data class TriggerContextMenuOrEscape(val viewX: Float, val viewY: Float) : Action
        data class TriggerWheelScroll(val scrollUp: Boolean, val viewX: Float, val viewY: Float) : Action
    }

    val scrollStepPx: Float = 28f * density
    private val slopPx: Float = 12f * density

    private var config: TouchGestureConfig = TouchGestureConfig()
    private var maxPointers: Int = 0
    private var singleDownX: Float = 0f
    private var singleDownY: Float = 0f
    private var downTimeMs: Long = 0L
    private var singleMoved: Boolean = false
    private var suppressDebouncedSingleTouch: Boolean = false
    private var webViewTouchCancelledForMulti: Boolean = false
    private var lastAcceptedSingleTapUpMs: Long? = null

    private var twoFingerStartX: Float = 0f
    private var twoFingerStartY: Float = 0f
    private var twoFingerLastMidY: Float = 0f
    private var twoFingerScrollAccum: Float = 0f
    private var twoFingerMoved: Boolean = false

    init {
        require(density > 0f && density.isFinite()) { "density must be positive and finite" }
    }

    fun updateConfig(newConfig: TouchGestureConfig) {
        if (config != newConfig) {
            config = newConfig
            resetGesture(resetTapHistory = true)
        }
    }

    fun resetGesture(resetTapHistory: Boolean = false) {
        maxPointers = 0
        singleMoved = false
        suppressDebouncedSingleTouch = false
        webViewTouchCancelledForMulti = false
        twoFingerScrollAccum = 0f
        twoFingerMoved = false
        if (resetTapHistory) {
            lastAcceptedSingleTapUpMs = null
        }
    }

    fun onDown(
        x: Float,
        y: Float,
        eventTimeMs: Long,
        editableInputActive: Boolean = false,
    ): Action {
        maxPointers = 1
        singleDownX = x
        singleDownY = y
        downTimeMs = eventTimeMs
        singleMoved = false
        webViewTouchCancelledForMulti = false
        twoFingerScrollAccum = 0f
        twoFingerMoved = false

        val debounced = !editableInputActive &&
            config.tapDebounceMs > 0L &&
            lastAcceptedSingleTapUpMs?.let { eventTimeMs - it in 0 until config.tapDebounceMs } == true
        suppressDebouncedSingleTouch = debounced
        return if (debounced) Action.ConsumeOnly else Action.ForwardToWebView
    }

    fun onPointerDown(
        pointerCount: Int,
        midX: Float,
        midY: Float,
    ): Action {
        maxPointers = maxOf(maxPointers, pointerCount)
        if (maxPointers == 2) {
            twoFingerStartX = midX
            twoFingerStartY = midY
            twoFingerLastMidY = midY
            twoFingerScrollAccum = 0f
            twoFingerMoved = false
        }
        return if (!suppressDebouncedSingleTouch && !webViewTouchCancelledForMulti) {
            webViewTouchCancelledForMulti = true
            Action.CancelWebViewAndConsume
        } else {
            webViewTouchCancelledForMulti = true
            Action.ConsumeOnly
        }
    }

    fun onMoveSingle(x: Float, y: Float): Action {
        if (maxPointers > 1 || webViewTouchCancelledForMulti) {
            return Action.ConsumeOnly
        }
        if (hypot(x - singleDownX, y - singleDownY) > slopPx) {
            singleMoved = true
        }
        return if (suppressDebouncedSingleTouch) Action.ConsumeOnly else Action.ForwardToWebView
    }

    fun onMoveTwoFinger(midX: Float, midY: Float): List<Action> {
        if (maxPointers != 2 || !midX.isFinite() || !midY.isFinite()) {
            return listOf(Action.ConsumeOnly)
        }
        if (hypot(midX - twoFingerStartX, midY - twoFingerStartY) > slopPx) {
            twoFingerMoved = true
        }
        if (!config.twoFingerVerticalScroll) {
            return listOf(Action.ConsumeOnly)
        }
        twoFingerScrollAccum += midY - twoFingerLastMidY
        twoFingerLastMidY = midY
        val emitted = mutableListOf<Action>()
        while (abs(twoFingerScrollAccum) >= scrollStepPx) {
            val scrollUp = twoFingerScrollAccum < 0f
            emitted.add(Action.TriggerWheelScroll(scrollUp, twoFingerStartX, twoFingerStartY))
            twoFingerScrollAccum += if (scrollUp) scrollStepPx else -scrollStepPx
            twoFingerMoved = true
        }
        return if (emitted.isEmpty()) listOf(Action.ConsumeOnly) else emitted
    }

    fun onPointerUp(pointerCount: Int): Action {
        return if (maxPointers > 1 || webViewTouchCancelledForMulti || suppressDebouncedSingleTouch) {
            Action.ConsumeOnly
        } else {
            Action.ForwardToWebView
        }
    }

    fun onUp(x: Float, y: Float, eventTimeMs: Long): Action {
        val duration = eventTimeMs - downTimeMs
        val result: Action = when {
            maxPointers == 2 &&
                !twoFingerMoved &&
                config.twoFingerTapRightClick &&
                duration in 0L..420L -> {
                Action.TriggerContextMenuOrEscape(twoFingerStartX, twoFingerStartY)
            }

            maxPointers > 1 || webViewTouchCancelledForMulti -> {
                Action.ConsumeOnly
            }

            suppressDebouncedSingleTouch -> {
                Action.ConsumeOnly
            }

            else -> {
                if (!singleMoved &&
                    duration in 0L..450L &&
                    hypot(x - singleDownX, y - singleDownY) <= slopPx
                ) {
                    lastAcceptedSingleTapUpMs = eventTimeMs
                }
                Action.ForwardToWebView
            }
        }
        resetGesture(resetTapHistory = false)
        return result
    }

    fun onCancel(): Action {
        val shouldForward = !suppressDebouncedSingleTouch && !webViewTouchCancelledForMulti
        resetGesture(resetTapHistory = false)
        return if (shouldForward) Action.ForwardToWebView else Action.ConsumeOnly
    }

    companion object {
        fun buildContextMenuOrEscapeJs(viewX: Float, viewY: Float, density: Float): String {
            val safeDensity = density.takeIf { it > 0f && it.isFinite() } ?: 1f
            val cx = String.format(Locale.ROOT, "%.1f", (viewX / safeDensity).coerceAtLeast(0f))
            val cy = String.format(Locale.ROOT, "%.1f", (viewY / safeDensity).coerceAtLeast(0f))
            return """
                (function() {
                  var cx = $cx, cy = $cy;
                  var target = document.elementFromPoint(cx, cy) || document.querySelector('canvas') || document.body || document;
                  var ctx = new MouseEvent('contextmenu', {
                    bubbles: true, cancelable: true, view: window, button: 2, buttons: 2, clientX: cx, clientY: cy
                  });
                  var notCanceled = target.dispatchEvent(ctx);
                  if (notCanceled) {
                    var down = new KeyboardEvent('keydown', {
                      key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true
                    });
                    var up = new KeyboardEvent('keyup', {
                      key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true
                    });
                    var keyTarget = (target && target !== document) ? target : (document.body || window);
                    keyTarget.dispatchEvent(down);
                    keyTarget.dispatchEvent(up);
                  }
                })();
            """.trimIndent()
        }

        fun buildWheelScrollJs(scrollUp: Boolean, viewX: Float, viewY: Float, density: Float): String {
            val safeDensity = density.takeIf { it > 0f && it.isFinite() } ?: 1f
            val cx = String.format(Locale.ROOT, "%.1f", (viewX / safeDensity).coerceAtLeast(0f))
            val cy = String.format(Locale.ROOT, "%.1f", (viewY / safeDensity).coerceAtLeast(0f))
            val deltaY = if (scrollUp) -120 else 120
            return """
                (function() {
                  var cx = $cx, cy = $cy;
                  var target = document.elementFromPoint(cx, cy) || document.querySelector('canvas') || document.body || window;
                  var ev = new WheelEvent('wheel', {
                    deltaY: $deltaY, deltaMode: 0, clientX: cx, clientY: cy, bubbles: true, cancelable: true
                  });
                  target.dispatchEvent(ev);
                })();
            """.trimIndent()
        }

        fun midX(event: MotionEvent): Float = (event.getX(0) + event.getX(1)) * 0.5f
        fun midY(event: MotionEvent): Float = (event.getY(0) + event.getY(1)) * 0.5f
    }
}
