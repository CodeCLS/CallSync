package com.callsync.app.service

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Snow falling inside the round bubble: the sign that a call is being recorded.
 * Frozen while paused, and also when the user has turned system animations off
 * (the flakes are still visible then).
 */
class SnowView(context: Context) : View(context) {

    /** Positions are fractions of the view; [speed] is whole falls per cycle, so loops are seamless. */
    private class Flake(val x: Float, val y: Float, val radiusDp: Float, val speed: Int, val phase: Float)

    private val flakes = Random(7).let { r ->
        List(FLAKES) {
            Flake(r.nextFloat(), (it + r.nextFloat()) / FLAKES, 0.9f + r.nextFloat() * 0.9f, 2 + r.nextInt(3), r.nextFloat())
        }
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val circle = Path()
    private var elapsedMs = 0L
    private var lastFrameMs = 0L

    var paused = false
        set(value) {
            field = value
            lastFrameMs = 0L
            invalidate()
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        circle.reset()
        circle.addCircle(w / 2f, h / 2f, minOf(w, h) / 2f, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        val animate = !paused && ValueAnimator.areAnimatorsEnabled()
        if (animate) {
            val now = SystemClock.uptimeMillis()
            if (lastFrameMs != 0L) elapsedMs += now - lastFrameMs
            lastFrameMs = now
        }
        val t = (elapsedMs % CYCLE_MS) / CYCLE_MS.toFloat()
        val density = resources.displayMetrics.density
        canvas.clipPath(circle)
        for (f in flakes) {
            val r = f.radiusDp * density
            val fall = (f.y + t * f.speed) % 1f
            val sway = sin((t * f.speed + f.phase) * 2 * PI).toFloat() * 2f * density
            canvas.drawCircle(f.x * width + sway, fall * (height + 2 * r) - r, r, paint)
        }
        // ~25 fps is plenty for drifting snow and easy on the battery in long calls.
        if (animate) postInvalidateDelayed(FRAME_MS)
    }

    private companion object {
        const val FLAKES = 16
        const val CYCLE_MS = 9_000L
        const val FRAME_MS = 40L
    }
}
