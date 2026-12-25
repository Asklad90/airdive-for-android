package com.airdive.agent.core

import kotlin.math.hypot

/**
 * Pure, Android-free targeting logic so it can be unit tested on the JVM.
 *
 * Decides WHICH element a command refers to:
 * - [bestTextMatch]: scores labels (exact > word-start > contains > token overlap) and prefers real buttons/fields.
 * - [labelsAgree]: verifies a model-supplied element_id still points at the element the model meant (stale-ID guard).
 * - [snapPoint]: turns an imprecise visual (x,y) guess into the button the model was most likely aiming at.
 */
object TargetResolver {

    data class Target(
        val id: Int,
        val label: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val clickable: Boolean,
        val editable: Boolean
    ) {
        val interactive: Boolean get() = clickable || editable
        val area: Long get() = (right - left).toLong().coerceAtLeast(0) * (bottom - top).toLong().coerceAtLeast(0)
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom
    }

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    /** 0 = no match, higher = better. */
    fun scoreText(query: String, label: String): Int {
        val q = normalize(query)
        val l = normalize(label)
        if (q.isEmpty() || l.isEmpty()) return 0
        if (l == q) return 100
        if (l.startsWith("$q ") || l.endsWith(" $q")) return 80
        if (l.split(" ").any { it == q }) return 70
        if (l.startsWith(q)) return 60
        if (l.contains(q)) return 45
        if (q.contains(l) && l.length >= 3) return 35
        val qTokens = q.split(" ").filter { it.length >= 2 }.toSet()
        val lTokens = l.split(" ").filter { it.length >= 2 }.toSet()
        if (qTokens.isEmpty()) return 0
        val overlap = qTokens.intersect(lTokens).size
        return if (overlap == 0) 0 else (30 * overlap / qTokens.size).coerceAtLeast(10)
    }

    fun bestTextMatch(query: String, targets: List<Target>, preferEditable: Boolean = false): Target? {
        var best: Target? = null
        var bestScore = 0
        for (t in targets) {
            var s = scoreText(query, t.label)
            if (s == 0) continue
            if (t.interactive) s += 15
            if (preferEditable && t.editable) s += 25
            // Slight preference for long labels being exact is already handled; penalize huge containers
            if (t.label.length > query.length * 4 + 20) s -= 10
            if (s > bestScore) {
                bestScore = s
                best = t
            }
        }
        return if (bestScore >= 25) best else null
    }

    /** True if the label the model expected is plausibly the element's current label. */
    fun labelsAgree(expected: String?, actual: String): Boolean {
        if (expected.isNullOrBlank()) return true
        return scoreText(expected, actual) >= 35 || scoreText(actual, expected) >= 35
    }

    /**
     * Snap a raw (x,y) pixel to the intended interactive element:
     * 1. Smallest interactive element containing the point.
     * 2. Otherwise the nearest interactive element whose center lies within [radiusPx].
     * Returns null if nothing is close enough (caller then taps the raw point).
     */
    fun snapPoint(x: Float, y: Float, targets: List<Target>, radiusPx: Float): Target? {
        val containing = targets.filter { it.interactive && it.contains(x, y) }
        if (containing.isNotEmpty()) return containing.minByOrNull { it.area }

        var best: Target? = null
        var bestDist = Float.MAX_VALUE
        for (t in targets) {
            if (!t.interactive) continue
            // Distance from point to the element's rectangle edge (0 if inside)
            val dx = maxOf(t.left - x, 0f, x - t.right)
            val dy = maxOf(t.top - y, 0f, y - t.bottom)
            val d = hypot(dx, dy)
            if (d < bestDist) {
                bestDist = d
                best = t
            }
        }
        return if (bestDist <= radiusPx) best else null
    }
}
