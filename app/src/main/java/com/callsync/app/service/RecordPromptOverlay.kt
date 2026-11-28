package com.callsync.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A floating card drawn on top of the in-call screen (like Notion's "start
 * transcribing?" pop-up) with ● Record and Not now. A notification alone is easy
 * to miss: many phones don't show heads-up notifications over the call UI.
 *
 * Needs "Display over other apps"; [ShizukuManager] grants it through the shell.
 * When it isn't granted, [show] returns false and the caller falls back to the
 * notification. The card is not focusable, so the call screen keeps working
 * underneath it, and it can be dragged up or down out of the way.
 */
class RecordPromptOverlay(private val context: Context) {

    private val wm = context.getSystemService(WindowManager::class.java)
    private var view: View? = null

    val isShowing: Boolean get() = view != null

    /** @return true if the card is on screen. */
    fun show(onRecord: () -> Unit, onDismiss: () -> Unit): Boolean {
        if (view != null) return true
        if (!Settings.canDrawOverlays(context)) return false
        val card = buildCard(onRecord, onDismiss)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP
            y = dp(72)
        }
        enableDrag(card, params)
        return runCatching { wm.addView(card, params); view = card; true }
            .onFailure { Log.w(TAG, "could not show overlay", it) }
            .getOrDefault(false)
    }

    fun hide() {
        val v = view ?: return
        view = null
        runCatching { wm.removeView(v) }
    }

    private fun buildCard(onRecord: () -> Unit, onDismiss: () -> Unit): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0xF2202124.toInt())
            }
            elevation = dp(8).toFloat()
        }
        val wrapper = LinearLayout(context).apply {
            setPadding(dp(12), 0, dp(12), 0)
            addView(root, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        root.addView(TextView(context).apply {
            text = "Record this call?"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(context).apply {
            text = "CallSync adds the transcript to this call in Notion. Let the other person know first."
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(12))
        })
        val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(pill("Not now", 0x33FFFFFF) { hide(); onDismiss() },
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        buttons.addView(pill("●  Record", 0xFFC62828.toInt()) { hide(); onRecord() },
            LinearLayout.LayoutParams(0, dp(48), 1.4f))
        root.addView(buttons)
        return wrapper
    }

    private fun pill(label: String, color: Int, onClick: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        setTextColor(0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = Typeface.DEFAULT_BOLD
        stateListAnimator = null
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(color)
        }
        setOnClickListener { onClick() }
    }

    /** Vertical drag on the card background moves it out of the way of the call controls. */
    @SuppressLint("ClickableViewAccessibility")
    private fun enableDrag(v: View, params: WindowManager.LayoutParams) {
        var startY = 0
        var touchY = 0f
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { startY = params.y; touchY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    params.y = (startY + (e.rawY - touchY)).toInt().coerceAtLeast(0)
                    runCatching { wm.updateViewLayout(v, params) }
                    true
                }
                else -> false
            }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    companion object { private const val TAG = "RecordPromptOverlay" }
}
