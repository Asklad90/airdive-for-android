package com.airdive.agent.core

import kotlin.math.abs

/**
 * Pure-Kotlin lightweight visual screen-change & local tap-patch differ inspired by Mobile Dive's
 * `ScreenPatch.swift`.
 *
 * Works on tiny downsampled grayscale grids (48x96, ~4.6 KB) so:
 * 1. `screen_changed` stays accurate inside WebViews, Flutter, and custom canvases where Android's
 *    Accessibility tree signature may not change.
 * 2. Tiny blinking text cursors or status-bar clock ticks are ignored (`diffCells >= 3` threshold).
 * 3. `patchChangeScore` checks whether a small region around a tap point `(normX, normY)` shifted
 *    unexpectedly between frames.
 */
object VisualScreenDiff {

    const val GRID_W = 48
    const val GRID_H = 96
    const val GRID_SIZE = GRID_W * GRID_H

    /**
     * Returns true when at least [minCells] cells (out of 48x96) changed by more than [cellThreshold]
     * luminance levels (0..255). Ignores blinking cursors while catching real UI updates.
     */
    fun outlineDiffers(
        oldGrid: ByteArray?,
        newGrid: ByteArray?,
        cellThreshold: Int = 12,
        minCells: Int = 4
    ): Boolean {
        if (oldGrid == null || newGrid == null) return false
        if (oldGrid.size != newGrid.size || oldGrid.isEmpty()) return false
        var changed = 0
        for (i in oldGrid.indices) {
            val a = oldGrid[i].toInt() and 0xFF
            val b = newGrid[i].toInt() and 0xFF
            if (abs(a - b) > cellThreshold) {
                changed++
                if (changed >= minCells) return true
            }
        }
        return false
    }

    /**
     * Computes mean absolute luminance difference (0..255) in a ~14% x 6% patch centered at
     * normalized coordinates `(normX, normY)` (0..1000).
     */
    fun patchChangeScore(
        oldGrid: ByteArray?,
        newGrid: ByteArray?,
        normX: Float,
        normY: Float,
        gridW: Int = GRID_W,
        gridH: Int = GRID_H
    ): Double {
        if (oldGrid == null || newGrid == null) return 0.0
        if (oldGrid.size != gridW * gridH || newGrid.size != gridW * gridH) return 0.0

        val cx = ((normX.coerceIn(0f, 1000f) / 1000f) * gridW).toInt()
        val cy = ((normY.coerceIn(0f, 1000f) / 1000f) * gridH).toInt()
        val halfW = (gridW * 0.07f).toInt().coerceAtLeast(2)
        val halfH = (gridH * 0.03f).toInt().coerceAtLeast(2)

        val x0 = (cx - halfW).coerceIn(0, gridW - 1)
        val x1 = (cx + halfW).coerceIn(x0, gridW - 1)
        val y0 = (cy - halfH).coerceIn(0, gridH - 1)
        val y1 = (cy + halfH).coerceIn(y0, gridH - 1)

        var sum = 0L
        var count = 0
        for (y in y0..y1) {
            val rowOff = y * gridW
            for (x in x0..x1) {
                val idx = rowOff + x
                val a = oldGrid[idx].toInt() and 0xFF
                val b = newGrid[idx].toInt() and 0xFF
                sum += abs(a - b)
                count++
            }
        }
        return if (count == 0) 0.0 else sum.toDouble() / count.toDouble()
    }

    /**
     * Blank / black / solid-white transition frame readiness guard.
     * Inspects the interior of the 48x96 luma outline (skipping status/nav bars) and returns true
     * when >= 97% of cells are flat uniform (e.g. black launch frame or blank white loading canvas),
     * signaling captureLiveFrame to retry briefly instead of sending an empty frame to the model.
     */
    fun isUniformOrBlankFrame(
        grid: ByteArray?,
        gridW: Int = GRID_W,
        gridH: Int = GRID_H
    ): Boolean {
        if (grid == null || grid.size != gridW * gridH) return false
        val yStart = (gridH * 0.06f).toInt().coerceAtLeast(1)
        val yEnd = (gridH * 0.94f).toInt().coerceAtMost(gridH - 1)
        var sum = 0L
        var count = 0
        for (y in yStart until yEnd) {
            val rowOff = y * gridW
            for (x in 0 until gridW) {
                sum += (grid[rowOff + x].toInt() and 0xFF)
                count++
            }
        }
        if (count == 0) return false
        val mean = (sum / count).toInt()
        var flatCount = 0
        for (y in yStart until yEnd) {
            val rowOff = y * gridW
            for (x in 0 until gridW) {
                val lum = grid[rowOff + x].toInt() and 0xFF
                if (abs(lum - mean) <= 8) flatCount++
            }
        }
        return (flatCount.toDouble() / count.toDouble()) >= 0.97
    }
}
