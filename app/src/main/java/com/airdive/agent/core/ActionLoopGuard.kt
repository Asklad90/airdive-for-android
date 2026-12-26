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
    private val recentActions = ArrayDeque<Attempt>()
    private var consecutiveNoChange = 0

    @Synchronized
    fun reset() {
        history.clear()
        recentActions.clear()
        consecutiveNoChange = 0
    }

    /** Check BEFORE executing a tap/click/type action. */
    @Synchronized
    fun checkBeforeAction(attempt: Attempt): Decision {
        // 2-step oscillation detector (A -> B -> A -> B -> A with A != B), resilient against
        // blinking cursors or IME toggles that make screenChanged=true on every step.
        if (attempt.tool in CYCLE_GUARD_TOOLS && recentActions.size >= 4) {
            val n = recentActions.size
            val r0 = recentActions[n - 4]
            val r1 = recentActions[n - 3]
            val r2 = recentActions[n - 2]
            val r3 = recentActions[n - 1]
            if (!isSameAction(r0, r1) &&
                isSameAction(r0, r2) &&
                isSameAction(r1, r3) &&
                isSameAction(r0, attempt)
            ) {
                return Decision.BLOCK_LOOP
            }
        }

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
        if (attempt.tool in CYCLE_GUARD_TOOLS) {
            recentActions.addLast(attempt)
            while (recentActions.size > 6) recentActions.removeFirst()
        } else if (screenChanged) {
            recentActions.clear()
        }

        if (screenChanged) {
            history.clear()
            consecutiveNoChange = 0
            return
        }
        if (attempt.tool !in TAP_TOOLS) return

        consecutiveNoChange++
        history.addLast(attempt)
        while (history.size > 8) history.removeFirst()
    }

    private fun isSameAction(a: Attempt, b: Attempt): Boolean {
        if (a.tool != b.tool) return false
        if (a.targetKey.isNotEmpty() || b.targetKey.isNotEmpty()) {
            return a.targetKey.equals(b.targetKey, ignoreCase = true)
        }
        if (a.normX != null && a.normY != null && b.normX != null && b.normY != null) {
            return hypot((a.normX - b.normX).toDouble(), (a.normY - b.normY).toDouble()) <= SAME_SPOT_RADIUS_NORM
        }
        return true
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
        private val CYCLE_GUARD_TOOLS = setOf("tap", "tap_element", "tap_text", "double_tap", "type_text", "tap_and_type")
        private const val SAME_SPOT_RADIUS_NORM = 45.0
    }
}
