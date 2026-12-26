package com.airdive.agent.core

import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.6 — Per-session Spend Guard & Cheap-Model Router.
 *
 * Tracks model calls, vision-frame calls, zero-API local fast-path hits, and recipe replays
 * per session so continuous/long runs can never silently burn unbounded quota.
 */
class SessionBudget(initialLimit: Int = DEFAULT_SESSION_LIMIT) {

    private val limit = AtomicInteger(initialLimit.coerceAtLeast(10))
    private val modelCalls = AtomicInteger(0)
    private val visionCalls = AtomicInteger(0)
    private val recipeReplays = AtomicInteger(0)
    private val fastPathHits = AtomicInteger(0)

    fun reset(newLimit: Int = DEFAULT_SESSION_LIMIT) {
        limit.set(newLimit.coerceAtLeast(10))
        modelCalls.set(0)
        visionCalls.set(0)
        recipeReplays.set(0)
        fastPathHits.set(0)
    }

    fun canSpendModelCall(): Boolean = modelCalls.get() < limit.get()

    fun recordModelCall(withImage: Boolean) {
        modelCalls.incrementAndGet()
        if (withImage) visionCalls.incrementAndGet()
    }

    fun recordRecipeStepReplayed() {
        recipeReplays.incrementAndGet()
    }

    fun recordFastPathHit() {
        fastPathHits.incrementAndGet()
    }

    fun extend(extraCalls: Int = EXTENSION_INCREMENT): Int =
        limit.addAndGet(extraCalls.coerceAtLeast(10))

    fun usedCalls(): Int = modelCalls.get()
    fun currentLimit(): Int = limit.get()
    fun remainingCalls(): Int = (limit.get() - modelCalls.get()).coerceAtLeast(0)
    fun visionCallCount(): Int = visionCalls.get()
    fun recipeStepCount(): Int = recipeReplays.get()

    fun summaryBadge(): String =
        "${modelCalls.get()}/${limit.get()} calls (${visionCalls.get()} vision, ${recipeReplays.get()} recipe, ${fastPathHits.get()} local)"

    companion object {
        const val DEFAULT_SESSION_LIMIT = 80
        const val EXTENSION_INCREMENT = 40

        /**
         * Routes routine steps (both tree-only and normal vision) to the fastest Flash-Lite model
         * first for crisp ~1s response times; only escalates to heavier Flash models when a prior
         * step failed or produced no change (and not in fast-twitch continuous/game mode).
         */
        fun shouldPreferLiteModel(
            hasScreenshot: Boolean,
            continuousMode: Boolean,
            escalateFromFailure: Boolean = false
        ): Boolean = continuousMode || !hasScreenshot || !escalateFromFailure
    }
}
