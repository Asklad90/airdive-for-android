package com.airdive.agent.core

import kotlin.math.roundToInt

/**
 * Maps between Gemini's normalized 0..1000 coordinate grid and physical Android screen pixels.
 */
object CoordinateMapper {

    const val NORM_MAX = 1000f

    data class PixelPoint(val x: Float, val y: Float)
    data class NormPoint(val x: Int, val y: Int)
    data class SwipePixels(val startX: Float, val startY: Float, val endX: Float, val endY: Float)

    fun normToPixel(
        normX: Float,
        normY: Float,
        screenWidth: Int,
        screenHeight: Int
    ): PixelPoint {
        val safeW = screenWidth.coerceAtLeast(1)
        val safeH = screenHeight.coerceAtLeast(1)
        val clampedX = normX.coerceIn(0f, NORM_MAX)
        val clampedY = normY.coerceIn(0f, NORM_MAX)
        val px = (clampedX / NORM_MAX) * (safeW - 1)
        val py = (clampedY / NORM_MAX) * (safeH - 1)
        return PixelPoint(px, py)
    }

    fun pixelToNorm(
        px: Float,
        py: Float,
        screenWidth: Int,
        screenHeight: Int
    ): NormPoint {
        val safeW = screenWidth.coerceAtLeast(1)
        val safeH = screenHeight.coerceAtLeast(1)
        val nx = ((px / safeW) * NORM_MAX).roundToInt().coerceIn(0, 1000)
        val ny = ((py / safeH) * NORM_MAX).roundToInt().coerceIn(0, 1000)
        return NormPoint(nx, ny)
    }

    /**
     * Computes intuitive scroll swipe coordinates:
     * - "down": reveals content further DOWN the page (finger drags upward).
     * - "up": reveals content further UP the page (finger drags downward).
     * - "right": reveals content to the RIGHT (finger drags leftward).
     * - "left": reveals content to the LEFT (finger drags rightward).
     */
    fun scrollSwipePixels(direction: String, screenWidth: Int, screenHeight: Int): SwipePixels {
        val w = screenWidth.coerceAtLeast(1).toFloat()
        val h = screenHeight.coerceAtLeast(1).toFloat()
        return when (direction.lowercase().trim()) {
            "down" -> SwipePixels(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f)
            "up" -> SwipePixels(w * 0.5f, h * 0.28f, w * 0.5f, h * 0.72f)
            "right" -> SwipePixels(w * 0.80f, h * 0.5f, w * 0.20f, h * 0.5f)
            "left" -> SwipePixels(w * 0.20f, h * 0.5f, w * 0.80f, h * 0.5f)
            else -> SwipePixels(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f)
        }
    }
}
