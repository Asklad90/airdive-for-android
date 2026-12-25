package com.airdive.agent.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.airdive.agent.core.SessionState
import kotlin.math.sin

/**
 * Apple Liquid-Glass inspired 3D floating sphere with machined titanium specular highlights,
 * subtle optical refraction, and a sculpted silver-white Antigravity delta emblem.
 * Supports both floating overlay size (58dp) and hero display size (112dp).
 */
class FloatingOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var state: SessionState = SessionState.LISTENING
    private var micLevel: Float = 0f

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val spherePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val leftWingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rightWingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val wingPathLeft = Path()
    private val wingPathRight = Path()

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

        val cx = w / 2f
        val cy = h / 2f
        val maxR = minOf(w, h) / 2f
        val sphereR = maxR * 0.74f

        val now = SystemClock.uptimeMillis() / 360.0
        val breathe = ((sin(now) + 1.0) * 0.5).toFloat()

        // Refined single-accent optical refraction colors (zero neon purple)
        val refractionColor = when (state) {
            SessionState.LISTENING, SessionState.SPEAKING, SessionState.IDLE -> Color.parseColor("#0A84FF")
            SessionState.THINKING -> Color.parseColor("#5AC8FA")
            SessionState.ACTING -> Color.parseColor("#30D158")
            SessionState.PAUSED -> Color.parseColor("#FF9F0A")
            SessionState.ERROR -> Color.parseColor("#FF453A")
            SessionState.CONNECTING -> Color.parseColor("#64D2FF")
        }

        // 1. Subtle ambient optical glow behind the glass sphere
        val reactiveBoost = when (state) {
            SessionState.SPEAKING -> 0.14f + breathe * 0.12f
            SessionState.ACTING -> 0.12f + breathe * 0.10f
            SessionState.LISTENING -> 0.04f + micLevel * 0.22f + breathe * 0.05f
            SessionState.THINKING, SessionState.CONNECTING -> 0.08f + breathe * 0.12f
            SessionState.IDLE -> 0.05f + breathe * 0.05f
            else -> 0.02f
        }
        val haloR = (sphereR * (1.08f + reactiveBoost)).coerceAtMost(maxR)
        haloPaint.shader = RadialGradient(
            cx, cy, haloR,
            intArrayOf(
                Color.argb(105, Color.red(refractionColor), Color.green(refractionColor), Color.blue(refractionColor)),
                Color.argb(26, Color.red(refractionColor), Color.green(refractionColor), Color.blue(refractionColor)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.58f, 0.82f, 1.0f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, haloR, haloPaint)

        // 2. Machined obsidian-titanium glass sphere body
        spherePaint.shader = RadialGradient(
            cx - sphereR * 0.30f,
            cy - sphereR * 0.34f,
            sphereR * 1.42f,
            intArrayOf(
                Color.parseColor("#31333B"),
                Color.parseColor("#16171C"),
                Color.parseColor("#070709")
            ),
            floatArrayOf(0f, 0.56f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, sphereR, spherePaint)

        // 3. Soft internal caustic light pool along bottom rim
        glossPaint.shader = RadialGradient(
            cx + sphereR * 0.18f,
            cy + sphereR * 0.44f,
            sphereR * 0.78f,
            intArrayOf(
                Color.argb(105, Color.red(refractionColor), Color.green(refractionColor), Color.blue(refractionColor)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, sphereR * 0.96f, glossPaint)

        // 4. Crisp top-left optical specular glass sheen
        glossPaint.shader = RadialGradient(
            cx - sphereR * 0.28f,
            cy - sphereR * 0.36f,
            sphereR * 0.58f,
            intArrayOf(Color.argb(110, 255, 255, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx - sphereR * 0.20f, cy - sphereR * 0.28f, sphereR * 0.46f, glossPaint)

        // 5. Fine brushed-silver glass rim bezel
        rimPaint.strokeWidth = (sphereR * 0.042f).coerceIn(2f, 4f)
        rimPaint.shader = LinearGradient(
            cx - sphereR, cy - sphereR,
            cx + sphereR, cy + sphereR,
            intArrayOf(
                Color.argb(170, 255, 255, 255),
                Color.argb(55, 255, 255, 255),
                Color.argb(145, Color.red(refractionColor), Color.green(refractionColor), Color.blue(refractionColor))
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, sphereR - rimPaint.strokeWidth / 2f, rimPaint)

        // 6. Sculpted Silver-White Antigravity Delta Emblem
        val floatOffset = if (state == SessionState.PAUSED) 0f else (breathe - 0.5f) * (sphereR * 0.07f)
        val iconTopY = cy - sphereR * 0.44f + floatOffset
        val iconBottomY = cy + sphereR * 0.36f + floatOffset
        val iconMidY = cy + sphereR * 0.14f + floatOffset
        val wingSpan = sphereR * 0.41f

        wingPathLeft.reset()
        wingPathLeft.moveTo(cx, iconTopY)
        wingPathLeft.lineTo(cx - wingSpan, iconBottomY)
        wingPathLeft.lineTo(cx, iconMidY)
        wingPathLeft.close()

        leftWingPaint.shader = LinearGradient(
            cx, iconTopY, cx - wingSpan, iconBottomY,
            Color.WHITE, Color.parseColor("#D8DEE9"), Shader.TileMode.CLAMP
        )
        canvas.drawPath(wingPathLeft, leftWingPaint)

        wingPathRight.reset()
        wingPathRight.moveTo(cx, iconTopY)
        wingPathRight.lineTo(cx + wingSpan, iconBottomY)
        wingPathRight.lineTo(cx, iconMidY)
        wingPathRight.close()

        rightWingPaint.shader = LinearGradient(
            cx, iconTopY, cx + wingSpan, iconBottomY,
            Color.parseColor("#E5E9F0"),
            Color.argb(230, Color.red(refractionColor), Color.green(refractionColor), Color.blue(refractionColor)),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(wingPathRight, rightWingPaint)

        if (state != SessionState.PAUSED && state != SessionState.ERROR) {
            postInvalidateDelayed(42L)
        }
    }
}
