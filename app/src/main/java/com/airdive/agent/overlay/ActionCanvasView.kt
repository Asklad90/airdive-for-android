package com.airdive.agent.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import android.view.animation.PathInterpolator
import com.airdive.agent.core.CursorIdleMath
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * System-trusted full-screen non-touchable canvas (TYPE_ACCESSIBILITY_OVERLAY) rendering:
 * 1. JoyRide-inspired living virtual cursor (matte obsidian pointer, white outline, soft shadow)
 *    with 100ms cubic-bezier glide, click spring-squish, continuous idle rocking, auto edge-flip,
 *    and crisp dual-ring expanding tap pulses.
 * 2. Minimal Skydive dark-glass announcement pill (`#F5111111`, hairline border) that auto-clears
 *    cleanly when switching apps.
 */
class ActionCanvasView(context: Context) : View(context) {

    private data class TapEffect(
        val x: Float,
        val y: Float,
        val label: String?,
        val createdAt: Long,
        val durationMs: Long = 340L
    )

    private data class SwipeEffect(
        val sx: Float,
        val sy: Float,
        val ex: Float,
        val ey: Float,
        val createdAt: Long,
        val durationMs: Long = 520L
    )

    private data class AnnotationEffect(
        val x: Float,
        val y: Float,
        val label: String,
        val createdAt: Long,
        val durationMs: Long = 4200L
    )

    private val density = resources.displayMetrics.density
    private val glideInterpolator = PathInterpolator(0.2f, 0f, 0.15f, 1f)
    private val cursorIdle = CursorIdleMath()

    private var cursorVisible = false
    private var cursorFromX = 0f
    private var cursorFromY = 0f
    private var cursorToX = 0f
    private var cursorToY = 0f
    private var cursorCurX = 0f
    private var cursorCurY = 0f
    private var cursorMoveStartMs = 0L
    private var cursorMoveDurationMs = 100L
    private var cursorClickAtMs = 0L
    private var cursorLastActiveMs = 0L

    private var captionTitle: String = ""
    private var captionBody: String = ""
    private var captionUpdatedAtMs: Long = 0L
    private var captionAccentColor: Int = Color.parseColor("#0A84FF")

    private var pillMessageText: String = ""
    private var pillMessageColor: Int = Color.WHITE
    private var pillMessageTextSize: Float = 36f
    private var pillMessageUpdatedAtMs: Long = 0L

    private val taps = mutableListOf<TapEffect>()
    private val swipes = mutableListOf<SwipeEffect>()
    private val annotations = mutableListOf<AnnotationEffect>()

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
    }

    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
        color = Color.parseColor("#161522")
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val swipePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
    }

    private val cursorShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(115, 16, 20, 44)
    }

    private val cursorBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#111114")
    }

    private val cursorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeJoin = Paint.Join.ROUND
        color = Color.WHITE
    }

    private val cursorGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F5111111")
    }

    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = Color.argb(38, 255, 255, 255)
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 29f
        isFakeBoldText = true
    }

    private val chatBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F5111111")
    }

    private val chatStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }

    private val chatDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val chatTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9898A2")
        textSize = 26f
        isFakeBoldText = true
    }

    private val chatBodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 33f
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F5111111")
    }

    private val pillTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        isFakeBoldText = true
    }

    private val cursorPath = Path()

    init {
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun showMessagePill(text: String, colorName: String? = null, sizeName: String? = null) {
        post {
            val clean = text.trim().take(180)
            if (clean.isBlank()) return@post
            pillMessageText = clean
            pillMessageColor = when (colorName?.trim()?.lowercase()) {
                "red", "rose" -> Color.parseColor("#FF453A")
                "blue", "cyan" -> Color.parseColor("#0A84FF")
                "green", "emerald" -> Color.parseColor("#30D158")
                "amber", "yellow", "orange" -> Color.parseColor("#FF9F0A")
                else -> Color.WHITE
            }
            pillMessageTextSize = when (sizeName?.trim()?.lowercase()) {
                "xlarge", "xl", "huge" -> 72f
                "large", "lg", "big" -> 52f
                else -> 36f
            }
            pillMessageUpdatedAtMs = SystemClock.uptimeMillis()
            captionUpdatedAtMs = 0L
            captionBody = ""
            visibility = VISIBLE
            invalidate()
        }
    }

    fun clearMessagePill() {
        post {
            pillMessageUpdatedAtMs = 0L
            pillMessageText = ""
            invalidate()
        }
    }

    fun showCaption(title: String, body: String, accentColor: Int) {
        post {
            if (body.isBlank() && title.isBlank()) return@post
            captionTitle = title.take(28)
            captionBody = body.trim().take(150)
            captionAccentColor = accentColor
            captionUpdatedAtMs = SystemClock.uptimeMillis()
            visibility = VISIBLE
            invalidate()
        }
    }

    fun clearCaption() {
        post {
            captionUpdatedAtMs = 0L
            captionBody = ""
            captionTitle = ""
            invalidate()
        }
    }

    /** JoyRide pattern: clear stale screen ink/annotations & transient captions on app switch. */
    fun clearTransientOnAppSwitch() {
        post {
            if (annotations.isEmpty() && captionBody.isEmpty()) return@post
            annotations.clear()
            captionUpdatedAtMs = 0L
            captionBody = ""
            invalidate()
        }
    }

    fun showTap(x: Float, y: Float, label: String? = null) {
        post {
            val now = SystemClock.uptimeMillis()
            // JoyRide zero-delay physics: pulse fires immediately with the touch, 100ms glide
            startCursorGlideTo(x, y, now, durationMs = 100L, withClick = true)
            taps.add(TapEffect(x, y, label?.take(26), now))
            visibility = VISIBLE
            invalidate()
        }
    }

    fun showSwipe(sx: Float, sy: Float, ex: Float, ey: Float) {
        post {
            val now = SystemClock.uptimeMillis()
            cursorFromX = sx
            cursorFromY = sy
            cursorCurX = sx
            cursorCurY = sy
            cursorToX = ex
            cursorToY = ey
            cursorMoveStartMs = now
            cursorMoveDurationMs = 200L
            cursorClickAtMs = 0L
            cursorVisible = true
            cursorLastActiveMs = now
            cursorIdle.onMove(now, 200L)
            swipes.add(SwipeEffect(sx, sy, ex, ey, now))
            visibility = VISIBLE
            invalidate()
        }
    }

    fun showAnnotation(x: Float, y: Float, label: String) {
        post {
            val now = SystemClock.uptimeMillis()
            startCursorGlideTo(x, y, now, durationMs = 140L, withClick = false)
            annotations.add(AnnotationEffect(x, y, label.take(40), now))
            visibility = VISIBLE
            invalidate()
        }
    }

    fun clearAll() {
        post {
            taps.clear()
            swipes.clear()
            annotations.clear()
            cursorVisible = false
            cursorIdle.reset()
            captionUpdatedAtMs = 0L
            captionBody = ""
            pillMessageUpdatedAtMs = 0L
            pillMessageText = ""
            visibility = GONE
            invalidate()
        }
    }

    private fun startCursorGlideTo(targetX: Float, targetY: Float, now: Long, durationMs: Long, withClick: Boolean) {
        if (!cursorVisible) {
            cursorFromX = if (width > 0) width * 0.38f else targetX
            cursorFromY = if (height > 0) height * 0.33f else targetY
            cursorCurX = cursorFromX
            cursorCurY = cursorFromY
        } else {
            cursorFromX = cursorCurX
            cursorFromY = cursorCurY
        }
        cursorToX = targetX
        cursorToY = targetY
        cursorMoveStartMs = now
        cursorMoveDurationMs = durationMs
        cursorClickAtMs = if (withClick) now else 0L
        cursorVisible = true
        cursorLastActiveMs = now
        cursorIdle.onMove(now, if (withClick) maxOf(durationMs, 190L) else durationMs)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        var keepAnimating = false

        // 1. Crisp JoyRide dual-ring tap pulse (obsidian rim + crisp white inner ring)
        val tapIt = taps.iterator()
        while (tapIt.hasNext()) {
            val t = tapIt.next()
            if (now < t.createdAt) {
                keepAnimating = true
                continue
            }
            val progress = (now - t.createdAt).toFloat() / t.durationMs
            if (progress >= 1f) {
                tapIt.remove()
                continue
            }
            keepAnimating = true
            val alpha = ((1f - progress) * 255).toInt().coerceIn(0, 255)
            val radius = (7f + progress * 22f) * density

            outerRingPaint.alpha = (alpha * 0.85f).toInt()
            outerRingPaint.strokeWidth = 5f * density
            canvas.drawCircle(t.x, t.y, radius, outerRingPaint)

            ringPaint.color = Color.argb(alpha, 255, 255, 255)
            ringPaint.strokeWidth = 3f * density
            canvas.drawCircle(t.x, t.y, radius, ringPaint)

            if (!t.label.isNullOrBlank()) {
                drawMicroBadge(canvas, t.x, (t.y - 44f * density).coerceAtLeast(110f), t.label, alpha)
            }
        }

        // 2. Clean swipe trajectories
        val swipeIt = swipes.iterator()
        while (swipeIt.hasNext()) {
            val s = swipeIt.next()
            val progress = (now - s.createdAt).toFloat() / s.durationMs
            if (progress >= 1f) {
                swipeIt.remove()
                continue
            }
            keepAnimating = true
            val alpha = ((1f - progress) * 220).toInt().coerceIn(0, 220)
            swipePaint.color = Color.argb(alpha, 10, 132, 255)

            val moveT = (progress / 0.55f).coerceAtMost(1f)
            val curX = s.sx + (s.ex - s.sx) * moveT
            val curY = s.sy + (s.ey - s.sy) * moveT
            canvas.drawLine(s.sx, s.sy, curX, curY, swipePaint)

            val angle = atan2((s.ey - s.sy).toDouble(), (s.ex - s.sx).toDouble())
            val headLen = 20f
            canvas.drawLine(curX, curY, curX - headLen * cos(angle - 0.5).toFloat(), curY - headLen * sin(angle - 0.5).toFloat(), swipePaint)
            canvas.drawLine(curX, curY, curX - headLen * cos(angle + 0.5).toFloat(), curY - headLen * sin(angle + 0.5).toFloat(), swipePaint)
        }

        // 3. Guidance rings
        val annIt = annotations.iterator()
        while (annIt.hasNext()) {
            val a = annIt.next()
            val elapsed = now - a.createdAt
            val progress = elapsed.toFloat() / a.durationMs
            if (progress >= 1f) {
                annIt.remove()
                continue
            }
            keepAnimating = true
            val fade = if (progress > 0.8f) ((1f - progress) / 0.2f) else 1f
            val alpha = (fade * 255).toInt().coerceIn(0, 255)
            val pulse = 38f + (sin(elapsed / 180.0).toFloat() * 7f)

            ringPaint.color = Color.argb(alpha, 10, 132, 255)
            ringPaint.strokeWidth = 5f
            canvas.drawCircle(a.x, a.y, pulse, ringPaint)
            drawMicroBadge(canvas, a.x, (a.y - pulse - 48f).coerceAtLeast(120f), a.label, alpha)
        }

        // 4. Sculpted Living Virtual Cursor (JoyRide glide + press squish + gentle idle sway + edge flip)
        if (cursorVisible) {
            val idleMs = now - cursorLastActiveMs
            val maxIdleMs = 3400L
            if (idleMs >= maxIdleMs) {
                cursorVisible = false
            } else {
                keepAnimating = true
                val rawT = ((now - cursorMoveStartMs).toFloat() / cursorMoveDurationMs).coerceIn(0f, 1f)
                val eased = glideInterpolator.getInterpolation(rawT)
                cursorCurX = cursorFromX + (cursorToX - cursorFromX) * eased
                cursorCurY = cursorFromY + (cursorToY - cursorFromY) * eased

                val fade = if (idleMs > maxIdleMs - 450L) {
                    ((maxIdleMs - idleMs).toFloat() / 450f).coerceIn(0f, 1f)
                } else 1f

                // JoyRide press squish (0.82x, 0.74y) rebounding over 190ms
                var pressSx = 1f
                var pressSy = 1f
                if (cursorClickAtMs > 0L && now >= cursorClickAtMs && now < cursorClickAtMs + 190L) {
                    val ct = (now - cursorClickAtMs) / 190f
                    val dip = sin(ct * Math.PI).toFloat()
                    pressSx = 1f - 0.18f * dip
                    pressSy = 1f - 0.26f * dip
                }

                // Auto-flip near right/bottom screen edges (JoyRide SkydivePointer pattern)
                val edgeMargin = 41f * density
                val flipX = if (width > 0 && cursorCurX + edgeMargin > width) -1f else 1f
                val flipY = if (height > 0 && cursorCurY + edgeMargin > height) -1f else 1f
                val idleRot = cursorIdle.angleDegrees(now)

                drawVirtualCursor(
                    canvas,
                    cursorCurX,
                    cursorCurY,
                    flipX * pressSx,
                    flipY * pressSy,
                    idleRot,
                    (fade * 255).toInt()
                )
            }
        }

        // 5. Skydive Floating Message Pill (explicit show_message tool) OR transient caption box
        var pillActive = false
        if (pillMessageUpdatedAtMs > 0L && pillMessageText.isNotBlank()) {
            val ageMs = now - pillMessageUpdatedAtMs
            val holdMs = 6500L
            if (ageMs >= holdMs) {
                pillMessageUpdatedAtMs = 0L
                pillMessageText = ""
            } else {
                pillActive = true
                keepAnimating = true
                val fadeIn = (ageMs / 140f).coerceIn(0f, 1f)
                val fadeOut = if (ageMs > holdMs - 420L) ((holdMs - ageMs) / 420f).coerceIn(0f, 1f) else 1f
                val alpha = (minOf(fadeIn, fadeOut) * 255).toInt().coerceIn(0, 255)
                drawSkydiveMessagePill(canvas, alpha, slideOffset = (1f - fadeIn) * 12f)
            }
        }

        if (!pillActive && captionUpdatedAtMs > 0L && captionBody.isNotBlank()) {
            val ageMs = now - captionUpdatedAtMs
            val holdMs = 3500L
            if (ageMs >= holdMs) {
                captionUpdatedAtMs = 0L
            } else {
                keepAnimating = true
                val fadeIn = (ageMs / 150f).coerceIn(0f, 1f)
                val fadeOut = if (ageMs > holdMs - 400L) ((holdMs - ageMs) / 400f).coerceIn(0f, 1f) else 1f
                val alpha = (minOf(fadeIn, fadeOut) * 255).toInt().coerceIn(0, 255)
                drawMinimalChatBox(canvas, alpha, slideOffset = (1f - fadeIn) * 14f)
            }
        }

        if (keepAnimating) {
            postInvalidateOnAnimation()
        } else {
            visibility = GONE
        }
    }

    private fun drawVirtualCursor(
        canvas: Canvas,
        x: Float,
        y: Float,
        scaleX: Float,
        scaleY: Float,
        rotationDeg: Float,
        alpha: Int
    ) {
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(rotationDeg)
        canvas.scale(scaleX, scaleY)

        // Subtle System Blue optical halo at the pointer tip
        cursorGlowPaint.shader = RadialGradient(
            4f, 4f, 30f,
            intArrayOf(Color.argb((alpha * 0.30f).toInt(), 10, 132, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(4f, 4f, 30f, cursorGlowPaint)

        // Refined macOS/Skydive precision pointer silhouette
        cursorPath.reset()
        cursorPath.moveTo(0f, 0f)
        cursorPath.lineTo(0f, 44f)
        cursorPath.lineTo(12f, 33f)
        cursorPath.lineTo(22f, 50f)
        cursorPath.lineTo(28.5f, 46.5f)
        cursorPath.lineTo(18.5f, 30f)
        cursorPath.lineTo(34f, 30f)
        cursorPath.close()

        // Soft drop shadow
        canvas.save()
        canvas.translate(2.5f, 4.5f)
        cursorShadowPaint.alpha = (alpha * 0.48f).toInt()
        canvas.drawPath(cursorPath, cursorShadowPaint)
        canvas.restore()

        // Matte obsidian pointer body with crisp white edge
        cursorBodyPaint.alpha = alpha
        cursorStrokePaint.alpha = alpha
        canvas.drawPath(cursorPath, cursorBodyPaint)
        canvas.drawPath(cursorPath, cursorStrokePaint)

        canvas.restore()
    }

    private fun drawSkydiveMessagePill(canvas: Canvas, alpha: Int, slideOffset: Float) {
        if (width <= 0 || height <= 0) return
        val maxBoxW = (width * 0.88f).coerceAtMost(920f)
        val padH = 38f
        val padV = if (pillMessageTextSize >= 64f) 28f else 22f
        val dotReserve = 28f
        val textMaxW = (maxBoxW - padH * 2 - dotReserve).toInt().coerceAtLeast(180)

        pillTextPaint.textSize = pillMessageTextSize
        pillTextPaint.color = Color.argb(
            alpha,
            Color.red(pillMessageColor),
            Color.green(pillMessageColor),
            Color.blue(pillMessageColor)
        )

        val layout = StaticLayout.Builder
            .obtain(pillMessageText, 0, pillMessageText.length, pillTextPaint, textMaxW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(4)
            .build()

        var widestLine = 0f
        for (i in 0 until layout.lineCount) {
            widestLine = maxOf(widestLine, layout.getLineWidth(i))
        }
        val boxW = (widestLine + padH * 2 + dotReserve).coerceIn(200f, maxBoxW)
        val boxH = padV * 2 + layout.height
        val cornerRadius = minOf(boxH / 2f, 44f)

        val left = (width - boxW) / 2f
        val bottom = height - 195f + slideOffset
        val top = (bottom - boxH).coerceAtLeast(140f)
        val rect = RectF(left, top, left + boxW, top + boxH)

        pillBgPaint.alpha = (alpha * 0.94f).toInt()
        chatStrokePaint.color = Color.argb((alpha * 0.18f).toInt(), 255, 255, 255)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, pillBgPaint)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, chatStrokePaint)

        canvas.save()
        canvas.translate(left + padH, top + padV)
        layout.draw(canvas)
        canvas.restore()

        // Subtle Skydive status dot on the right side of the pill
        chatDotPaint.color = Color.argb((alpha * 0.85f).toInt(), 10, 132, 255)
        canvas.drawCircle(rect.right - padH * 0.65f, rect.centerY(), 6.5f, chatDotPaint)
    }

    private fun drawMinimalChatBox(canvas: Canvas, alpha: Int, slideOffset: Float) {
        if (width <= 0 || height <= 0) return
        val maxBoxW = (width * 0.84f).coerceAtMost(840f)
        val padH = 34f
        val padV = 22f
        val textMaxW = (maxBoxW - padH * 2).toInt().coerceAtLeast(180)

        chatBodyPaint.alpha = alpha
        chatTitlePaint.alpha = alpha

        val layout = StaticLayout.Builder
            .obtain(captionBody, 0, captionBody.length, chatBodyPaint, textMaxW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(3)
            .build()

        var widestLine = 0f
        for (i in 0 until layout.lineCount) {
            widestLine = maxOf(widestLine, layout.getLineWidth(i))
        }
        val titleW = if (captionTitle.isNotBlank()) chatTitlePaint.measureText(captionTitle) + 24f else 0f
        val boxW = (maxOf(widestLine, titleW) + padH * 2).coerceIn(220f, maxBoxW)
        val titleH = if (captionTitle.isNotBlank()) 34f else 0f
        val boxH = padV * 2 + titleH + layout.height

        val left = (width - boxW) / 2f
        val bottom = height - 185f + slideOffset
        val top = (bottom - boxH).coerceAtLeast(140f)
        val rect = RectF(left, top, left + boxW, top + boxH)

        chatBgPaint.alpha = (alpha * 0.92f).toInt()
        // Neutral frosted hairline border (never neon!)
        chatStrokePaint.color = Color.argb((alpha * 0.16f).toInt(), 255, 255, 255)
        canvas.drawRoundRect(rect, 34f, 34f, chatBgPaint)
        canvas.drawRoundRect(rect, 34f, 34f, chatStrokePaint)

        var curY = top + padV
        if (captionTitle.isNotBlank()) {
            chatDotPaint.color = Color.argb(alpha, Color.red(captionAccentColor), Color.green(captionAccentColor), Color.blue(captionAccentColor))
            canvas.drawCircle(left + padH + 6f, curY + 10f, 6f, chatDotPaint)
            canvas.drawText(captionTitle, left + padH + 22f, curY + 20f, chatTitlePaint)
            curY += titleH
        }

        canvas.save()
        canvas.translate(left + padH, curY)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawMicroBadge(canvas: Canvas, cx: Float, cy: Float, text: String, alpha: Int) {
        val padH = 20f
        val padV = 10f
        val textW = badgeTextPaint.measureText(text)
        val halfW = textW / 2f + padH
        val clampedCx = cx.coerceIn(halfW + 16f, (width - halfW - 16f).coerceAtLeast(halfW + 16f))
        val rect = RectF(
            clampedCx - halfW,
            cy - 26f - padV,
            clampedCx + halfW,
            cy + padV
        )
        badgeBgPaint.alpha = (alpha * 0.92f).toInt()
        badgeStrokePaint.alpha = (alpha * 0.18f).toInt()
        badgeTextPaint.alpha = alpha
        canvas.drawRoundRect(rect, 18f, 18f, badgeBgPaint)
        canvas.drawRoundRect(rect, 18f, 18f, badgeStrokePaint)
        canvas.drawText(text, clampedCx - textW / 2f, cy - 3f, badgeTextPaint)
    }
}
