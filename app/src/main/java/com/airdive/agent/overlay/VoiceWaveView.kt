package com.airdive.agent.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.airdive.agent.core.SessionState
import kotlin.math.sin

/**
 * Compact 5-bar Dynamic-Island style animated voice equalizer for the floating HUD.
 */
class VoiceWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var state: SessionState = SessionState.LISTENING
    private var micLevel: Float = 0f

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#22D3EE")
    }

    private val barRect = RectF()

    fun update(newState: SessionState, level: Float) {
        state = newState
        micLevel = level.coerceIn(0f, 1f)
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val color = when (state) {
            SessionState.LISTENING -> Color.parseColor("#22D3EE")
            SessionState.SPEAKING -> Color.parseColor("#38BDF8")
            SessionState.THINKING -> Color.parseColor("#818CF8")
            SessionState.ACTING -> Color.parseColor("#10B981")
            SessionState.PAUSED -> Color.parseColor("#F59E0B")
            SessionState.ERROR -> Color.parseColor("#F43F5E")
            else -> Color.parseColor("#64748B")
        }
        barPaint.color = color

        val count = 5
        val gap = w * 0.08f
        val barW = (w - gap * (count - 1)) / count
        val now = SystemClock.uptimeMillis() / 120.0
        val baseAmp = when (state) {
            SessionState.SPEAKING -> 0.68f
            SessionState.ACTING -> 0.55f
            SessionState.THINKING -> 0.45f
            SessionState.LISTENING -> (0.22f + micLevel * 0.78f).coerceAtMost(1f)
            SessionState.PAUSED -> 0.16f
            else -> 0.2f
        }

        for (i in 0 until count) {
            val phase = i * 0.85
            val wave = if (state == SessionState.PAUSED || state == SessionState.IDLE) {
                0.22f
            } else {
                val centerBias = 1f - kotlin.math.abs(i - 2) * 0.16f
                val osc = ((sin(now + phase) + 1.0) * 0.5).toFloat()
                (0.18f + baseAmp * centerBias * (0.45f + 0.55f * osc)).coerceIn(0.16f, 1f)
            }
            val barH = h * wave
            val left = i * (barW + gap)
            val top = (h - barH) / 2f
            barRect.set(left, top, left + barW, top + barH)
            canvas.drawRoundRect(barRect, barW / 2f, barW / 2f, barPaint)
        }

        if (state != SessionState.IDLE && state != SessionState.PAUSED && state != SessionState.ERROR) {
            postInvalidateDelayed(45L)
        }
    }
}
