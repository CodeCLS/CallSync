package com.callsync.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.callsync.app.R
import kotlin.math.hypot

/**
 * A small round Tundra bubble floating over the in-call screen (like Telegram's
 * chat heads). Tap it to record; while recording it carries a red dot and a tap
 * opens the recording screen. It can be dragged anywhere and snaps to the nearest
 * side; dropping it on the ✕ at the bottom means "not this call".
 *
 * Needs "Display over other apps"; [ShizukuManager] grants it through the shell.
 * When it isn't granted, [show] returns false and the caller falls back to the
 * notification. The bubble is not focusable, so the call screen keeps working.
 */
class RecordPromptOverlay(private val context: Context) {

    private val wm = context.getSystemService(WindowManager::class.java)
    private var view: View? = null
    private var recordingDot: View? = null
    private var dismissTarget: View? = null
    private var recording = false

    /** @return true if the bubble is on screen. */
    fun show(onRecord: () -> Unit, onOpen: () -> Unit, onDismiss: () -> Unit): Boolean {
        if (view != null) return true
        if (!Settings.canDrawOverlays(context)) return false
        val bubble = buildBubble()
        bubble.setOnClickListener { if (recording) onOpen() else onRecord() }
        val params = layoutParams(dp(WINDOW_DP), dp(WINDOW_DP)).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = wm.currentWindowMetrics.bounds.width() - dp(WINDOW_DP)
            y = dp(160)
        }
        enableDrag(bubble, params, onDismiss)
        return runCatching {
            wm.addView(bubble, params)
            view = bubble
            setRecording(false)
            true
        }
            .onFailure { Log.w(TAG, "could not show overlay", it) }
            .getOrDefault(false)
    }

    /** Show whether the call is being recorded right now. */
    fun setRecording(on: Boolean) {
        recording = on
        setPaused(false)
        recordingDot?.visibility = if (on) View.VISIBLE else View.GONE
        view?.contentDescription = if (on) "Recording this call. Open recording" else "Record this call"
    }

    /** Grey dot while paused, red while audio is being captured. */
    fun setPaused(paused: Boolean) {
        (recordingDot?.background as? GradientDrawable)?.setColor(if (paused) GREY else RED)
    }

    fun hide() {
        hideDismissTarget()
        val v = view ?: return
        view = null
        recordingDot = null
        recording = false
        runCatching { wm.removeView(v) }
    }

    private fun buildBubble(): View {
        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_tundra_mark)
            scaleType = ImageView.ScaleType.FIT_CENTER
            // The peak makes the mark bottom-heavy; lift it slightly to look centred.
            setPadding(dp(11), dp(10), dp(11), dp(13))
            background = oval(INK)
            elevation = dp(4).toFloat()
        }
        val dot = View(context).apply {
            background = oval(RED).apply { setStroke(dp(2), 0xFFFFFFFF.toInt()) }
            elevation = dp(5).toFloat()
            visibility = View.GONE
        }
        recordingDot = dot
        return FrameLayout(context).apply {
            addView(icon, FrameLayout.LayoutParams(dp(BUBBLE_DP), dp(BUBBLE_DP), Gravity.CENTER))
            addView(dot, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.TOP or Gravity.RIGHT).apply {
                topMargin = dp(7)
                rightMargin = dp(7)
            })
        }
    }

    /** A short touch is a tap; moving past the touch slop drags the bubble. */
    @SuppressLint("ClickableViewAccessibility")
    private fun enableDrag(v: View, params: WindowManager.LayoutParams, onDismiss: () -> Unit) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false

        fun snapToSide() {
            val screenWidth = wm.currentWindowMetrics.bounds.width()
            params.x = if (params.x + v.width / 2 < screenWidth / 2) 0 else screenWidth - v.width
            runCatching { wm.updateViewLayout(v, params) }
        }

        fun moveTo(e: MotionEvent) {
            val dx = e.rawX - touchX
            val dy = e.rawY - touchY
            if (!dragging && hypot(dx, dy) > slop) {
                dragging = true
                // While recording there is nothing to decline.
                if (!recording) showDismissTarget()
            }
            if (!dragging) return
            val screen = wm.currentWindowMetrics.bounds
            params.x = (startX + dx).toInt().coerceIn(0, (screen.width() - v.width).coerceAtLeast(0))
            params.y = (startY + dy).toInt().coerceIn(0, (screen.height() - v.height).coerceAtLeast(0))
            runCatching { wm.updateViewLayout(v, params) }
        }

        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y
                    touchX = e.rawX; touchY = e.rawY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> moveTo(e)
                MotionEvent.ACTION_UP -> {
                    // A fast flick can end without any MOVE; it must not count as a tap.
                    moveTo(e)
                    if (!dragging) {
                        v.performClick()
                    } else {
                        val dismissed = dismissTarget != null && isOverDismissTarget(e.rawX, e.rawY)
                        hideDismissTarget()
                        if (dismissed) { hide(); onDismiss() } else snapToSide()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    hideDismissTarget()
                    if (dragging) snapToSide()
                }
            }
            true
        }
    }

    private fun showDismissTarget() {
        if (dismissTarget != null) return
        val target = TextView(context).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            background = oval(0xCC202124.toInt())
        }
        val params = layoutParams(dp(BUBBLE_DP), dp(BUBBLE_DP)).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        runCatching { wm.addView(target, params); dismissTarget = target }
            .onFailure { Log.w(TAG, "could not show dismiss target", it) }
    }

    private fun hideDismissTarget() {
        val v = dismissTarget ?: return
        dismissTarget = null
        runCatching { wm.removeView(v) }
    }

    private fun isOverDismissTarget(rawX: Float, rawY: Float): Boolean {
        val v = dismissTarget ?: return false
        val pos = IntArray(2).also { v.getLocationOnScreen(it) }
        return hypot(rawX - (pos[0] + v.width / 2f), rawY - (pos[1] + v.height / 2f)) < dp(DISMISS_RADIUS_DP)
    }

    private fun layoutParams(width: Int, height: Int) = WindowManager.LayoutParams(
        width,
        height,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    )

    private fun oval(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "RecordPromptOverlay"
        private const val BUBBLE_DP = 56
        /** Bubble plus room for its shadow. */
        private const val WINDOW_DP = 72
        private const val DISMISS_RADIUS_DP = 72
        private val INK = 0xFF3B3A35.toInt()
        private val GREY = 0xFF9E9E9E.toInt()
        private val RED = 0xFFC62828.toInt()
    }
}
