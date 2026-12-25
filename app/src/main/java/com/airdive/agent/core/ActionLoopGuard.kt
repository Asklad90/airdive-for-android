package com.airdive.agent.core

import kotlin.math.hypot

/**
 * Hard circuit breaker that stops AirDive from repeatedly tapping the exact same dead spot
 * when the screen isn't changing (e.g. looping 10+ times on a Send button).
 *
 * Pure Kotlin so it is 100% JVM unit-testable.
 */
class ActionLoopGuard {

    data class Attempt(
        val tool: String,
        val screenSig: Int,
        val normX: Float? = null,
        val normY: Float? = null,
        val targetKey: String = ""
    )

    enum class Decision {
        ALLOW,
        /** Second identical attempt on the same unchanged screen: allow once more, prefer fallback. */
        RETRY_WITH_FALLBACK,
        /** Third+ identical attempt or 4+ consecutive no-change taps: block to stop infinite loops. */
        BLOCK_LOOP
    }

    private val history = ArrayDeque<Attempt>()
    private var consecutiveNoChange = 0

    @Synchronized
    fun reset() {
        history.clear()
        consecutiveNoChange = 0
    }

    /** Check BEFORE executing a tap/click action. */
    @Synchronized
    fun checkBeforeAction(attempt: Attempt): Decision {
        if (attempt.tool !in TAP_TOOLS) return Decision.ALLOW

        val sameSpotCount = history.count { prev -> isSameTargetOnSameScreen(prev, attempt) }
        return when {
            sameSpotCount >= 2 -> Decision.BLOCK_LOOP
            consecutiveNoChange >= 4 -> Decision.BLOCK_LOOP
            sameSpotCount == 1 -> Decision.RETRY_WITH_FALLBACK
            else -> Decision.ALLOW
        }
    }

    /** Record the outcome AFTER executing the action. */
    @Synchronized
    fun recordAfterAction(attempt: Attempt, screenChanged: Boolean) {
        if (screenChanged) {
            reset()
            return
        }
        if (attempt.tool !in TAP_TOOLS) return

        consecutiveNoChange++
        history.addLast(attempt)
        while (history.size > 8) history.removeFirst()
    }

    private fun isSameTargetOnSameScreen(a: Attempt, b: Attempt): Boolean {
        if (a.screenSig != b.screenSig) return false
        if (a.targetKey.isNotEmpty() && a.targetKey.equals(b.targetKey, ignoreCase = true)) {
            return true
        }
        if (a.normX != null && a.normY != null && b.normX != null && b.normY != null) {
            return hypot((a.normX - b.normX).toDouble(), (a.normY - b.normY).toDouble()) <= SAME_SPOT_RADIUS_NORM
        }
        return false
    }

    companion object {
        private val TAP_TOOLS = setOf("tap", "tap_element", "tap_text", "double_tap")
        private const val SAME_SPOT_RADIUS_NORM = 45.0
    }
}
