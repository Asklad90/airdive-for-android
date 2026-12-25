package com.airdive.agent.core

import kotlin.math.PI
import kotlin.math.sin

/**
 * Pure JVM-testable guards & cursor-idle math inspired by JoyRide's SkydiveEditor / SkydiveWindows / CursorIdle.
 */
object EditorGuard {

    // Mirrors android.text.InputType masks without requiring Android framework classes in JVM tests.
    private const val TYPE_MASK_CLASS = 0x0000000f
    private const val TYPE_MASK_VARIATION = 0x00000ff0

    // Mirrors android.view.inputmethod.EditorInfo constants.
    const val IME_MASK_ACTION = 0x000000ff
    const val IME_ACTION_GO = 2
    const val IME_ACTION_SEARCH = 3
    const val IME_ACTION_SEND = 4
    const val IME_ACTION_NEXT = 5
    const val IME_ACTION_DONE = 6
    const val IME_ACTION_PREVIOUS = 7
    const val IME_FLAG_NO_ENTER_ACTION = 0x40000000
    const val IME_FLAG_NAVIGATE_NEXT = 0x08000000

    private val BLOCKED_SYSTEM_PACKAGES = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller"
    )

    /**
     * Returns true for Android password / sensitive input types:
     * 0x81 = textPassword, 0x91 = textVisiblePassword, 0xe1 = textWebPassword, 0x12 = numberPassword.
     */
    fun isSensitiveInputType(inputType: Int): Boolean =
        when (inputType and (TYPE_MASK_CLASS or TYPE_MASK_VARIATION)) {
            0x81, 0x91, 0xe1, 0x12 -> true
            else -> false
        }

    /** Never allow automated tapping inside Android runtime permission dialogs or APK installers. */
    fun isBlockedSystemPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        return pkg in BLOCKED_SYSTEM_PACKAGES
    }

    /**
     * Resolves the best IME editor action when submitting a field (Search, Go, Send, Done, Next).
     * Returns null when the field expects a raw Enter key or has NO_ENTER_ACTION set.
     */
    fun resolveImeSubmitAction(imeOptions: Int): Int? {
        if ((imeOptions and IME_FLAG_NO_ENTER_ACTION) != 0) return null
        val action = imeOptions and IME_MASK_ACTION
        return action.takeIf { it in IME_ACTION_GO..IME_ACTION_PREVIOUS }
    }

    /** Resolves Tab navigation to IME_ACTION_NEXT without ever firing Send/Go/Done. */
    fun resolveTabNavigationAction(imeOptions: Int): Int? {
        val action = imeOptions and IME_MASK_ACTION
        return IME_ACTION_NEXT.takeIf {
            action == IME_ACTION_NEXT || (imeOptions and IME_FLAG_NAVIGATE_NEXT) != 0
        }
    }

    /**
     * Computes a crisp, even-dimension capture size targeting a 540px short edge
     * (matches JoyRide's SkydiveVideo pixel budget for fast upload + crisp numbered tags).
     */
    fun captureDimensions(screenW: Int, screenH: Int, shortEdge: Int = 540): Pair<Int, Int> {
        val w = screenW.coerceAtLeast(1)
        val h = screenH.coerceAtLeast(1)
        val minDim = minOf(w, h)
        val maxDim = maxOf(w, h)
        val clampedShort = minOf(shortEdge, minDim).let { it - (it % 2) }.coerceAtLeast(2)
        val longEdge = ((clampedShort / 2) * maxDim / minDim * 2).coerceAtLeast(2)
        return if (w > h) longEdge to clampedShort else clampedShort to longEdge
    }
}

/**
 * Continuous gentle cursor rocking math modeled on JoyRide's CursorIdle:
 * fades smoothly to 0° during glides/clicks and fades back in after resting.
 */
class CursorIdleMath {
    companion object {
        const val PERIOD_MS = 4800L
        private const val FADE_OUT_MS = 150f
        private const val REST_MS = 240L
        private const val FADE_IN_MS = 480f
    }

    private var riseAt = 0L
    private var fallAt = 0L
    private var resumeAt = 0L

    fun reset() {
        riseAt = 0L
        fallAt = 0L
        resumeAt = 0L
    }

    fun onMove(nowMs: Long, durationMs: Long) {
        if (nowMs >= resumeAt) {
            riseAt = resumeAt
            fallAt = nowMs
        }
        resumeAt = maxOf(resumeAt, nowMs + durationMs + REST_MS)
    }

    fun angleDegrees(nowMs: Long): Float {
        val strength = if (nowMs >= resumeAt) {
            smoothstep((nowMs - resumeAt) / FADE_IN_MS)
        } else {
            smoothstep((nowMs - riseAt) / FADE_IN_MS) * (1f - smoothstep((nowMs - fallAt) / FADE_OUT_MS))
        }
        val phase = (nowMs % PERIOD_MS) * (2.0 * PI / PERIOD_MS)
        return (strength * (-3.5 * sin(phase) - 0.75 * sin(2.0 * phase))).toFloat()
    }

    private fun smoothstep(progress: Float): Float {
        val x = progress.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }
}
