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

    private fun primaryPart(s: String): String =
        s.substringBefore(" · ").substringBefore(" - ").trim()

    /** 0 = no match, higher = better. */
    fun scoreText(query: String, label: String): Int {
        val q = normalize(query)
        val l = normalize(label)
        if (q.isEmpty() || l.isEmpty()) return 0
        if (l == q) return 100

        val queryHasSubtitle = query.contains(" · ")
        val pq = normalize(primaryPart(query))
        val pl = normalize(primaryPart(label))
        if (pq.isNotEmpty() && pl.isNotEmpty()) {
            if (pl == pq) return 90
            if (pl.startsWith("$pq ") || pl.endsWith(" $pq")) return 80
            if (pl.split(" ").any { it == pq }) return 72
        }

        // If the query is a full composite "Title · Subtitle" label (e.g. from tap_element/recipe),
        // only match targets whose primary title matches `pq` — never match another row via subtitle words.
        if (queryHasSubtitle) {
            if (pq.isNotEmpty() && pl.isNotEmpty()) {
                if (pl.startsWith(pq)) return 60
                if (pl.contains(pq)) return 45
                if (pq.startsWith("$pl ") || (pl.length >= 3 && pl.length * 2 >= pq.length && pq.contains(pl))) {
                    return 35
                }
            }
            return 0
        }

        if (l.startsWith("$q ") || l.endsWith(" $q")) return 78
        if (l.split(" ").any { it == q }) return 70
        if (l.startsWith(q)) return 60
        if (l.contains(q)) return 45
        // Reverse containment only counts when `label` matches the primary title (not a buried subtitle word!)
        if (pq.isNotEmpty() && (pq.startsWith("$l ") || (l.length >= 3 && l.length * 2 >= pq.length && pq.contains(l)))) {
            return 35
        }
        val baseQ = pq.ifEmpty { q }
        val baseL = pl.ifEmpty { l }
        val qTokens = baseQ.split(" ").filter { it.length >= 2 }.toSet()
        val lTokens = baseL.split(" ").filter { it.length >= 2 }.toSet()
        if (qTokens.isEmpty() || lTokens.isEmpty()) return 0
        val overlap = qTokens.intersect(lTokens).size
        if (overlap == 0) return 0
        val ratio = overlap.toFloat() / maxOf(qTokens.size, 1)
        return if (ratio >= 0.5f) (30 * overlap / qTokens.size).coerceAtLeast(15) else 0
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
        val expPrimary = primaryPart(expected)
        val actPrimary = primaryPart(actual)
        return scoreText(expPrimary, actPrimary) >= 35 || scoreText(actPrimary, expPrimary) >= 35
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
