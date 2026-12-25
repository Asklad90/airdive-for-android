package com.airdive.agent.core

/**
 * Pure-Kotlin detector that recognizes when an Android app, browser page, or game
 * is actively loading or processing so AirDive waits patiently like a human instead
 * of tapping, pressing Back, or re-opening the same screen prematurely.
 */
object LoadingDetector {

    data class LoadingSignal(
        val isLoading: Boolean,
        val reason: String = ""
    )

    private val BROWSER_PACKAGE_HINTS = listOf(
        "chrome", "firefox", "brave", "opera", "emmx", "sbrowser",
        "duckduckgo", "vivaldi", "kiwibrowser", "ecosia", "yandex.browser", "ucmobile"
    )

    private val BROWSER_STOP_LABELS = setOf(
        "stop", "stop loading", "stop page load", "stop loading page", "cancel loading"
    )

    private val LOADING_TEXT_PATTERNS = listOf(
        Regex("""^(?:now\s+)?loading(?:\b|\.{2,}|\s*\d+%?).*"""),
        Regex("""^please\s+wait\b.*"""),
        Regex("""^(?:now\s+)?connecting(?:\b|\.{2,}).*"""),
        Regex("""^initializing\b.*"""),
        Regex("""^downloading(?:\s+(?:assets|data|resources|update|updates|files|content|patch|game)|\b|\.{2,}).*"""),
        Regex("""^(?:checking\s+for\s+)?updating(?:\b|\.{2,}).*"""),
        Regex("""^checking\s+for\s+updates\b.*"""),
        Regex("""^processing(?:\b|\.{2,}).*"""),
        Regex("""^(?:signing|logging)\s+in\b.*"""),
        Regex("""^verifying\b.*"""),
        Regex("""^buffering\b.*"""),
        Regex("""^preparing\b.*"""),
        Regex("""^fetching\b.*"""),
        Regex("""^syncing\b.*"""),
        Regex("""^opening\b.*"""),
        Regex("""^starting\s+(?:game|app|session|match)\b.*"""),
        Regex("""^entering\s+(?:game|match|world|arena)\b.*""")
    )

    /**
     * Returns true for class names that represent an active loading indicator
     * (ProgressBar / CircularProgressIndicator / SwipeRefreshLayout spinner),
     * while explicitly excluding interactive media/volume sliders (`SeekBar`, `Slider`).
     */
    fun isProgressClass(className: String?, resourceId: String? = null): Boolean {
        val cls = className?.lowercase().orEmpty()
        val rid = resourceId?.lowercase().orEmpty()
        if (cls.contains("seekbar") || cls.contains("slider") || cls.contains("ratingbar")) return false
        if (rid.contains("seek") || rid.contains("scrubber") || rid.contains("volume") || rid.contains("brightness")) {
            return false
        }
        if (cls.contains("progressbar") || cls.contains("progressindicator") || cls.contains("loadingindicator")) {
            return true
        }
        if (rid.contains("progress_bar") || rid.contains("loading_spinner") ||
            rid.contains("loading_indicator") || rid.contains("page_load_progress")
        ) {
            return true
        }
        return false
    }

    /**
     * Evaluates extracted signals from the live UI tree to determine if the current
     * screen is actively loading or processing.
     */
    fun detect(
        packageName: String,
        hasVisibleProgressBar: Boolean,
        visibleTexts: List<String>,
        clickableLabels: List<String>,
        interactiveCount: Int
    ): LoadingSignal {
        val pkg = packageName.lowercase()
        val isBrowser = BROWSER_PACKAGE_HINTS.any { pkg.contains(it) }

        if (isBrowser) {
            val stopBtn = clickableLabels.firstOrNull {
                it.trim().lowercase() in BROWSER_STOP_LABELS
            }
            if (stopBtn != null) {
                return LoadingSignal(true, "Browser still loading ('$stopBtn' button visible)")
            }
        }

        if (hasVisibleProgressBar) {
            return LoadingSignal(true, if (isBrowser) "Page load progress bar active" else "Loading spinner/progress bar active")
        }

        for (raw in visibleTexts) {
            val clean = raw.trim().lowercase().replace(Regex("\\s+"), " ")
            if (clean.length !in 4..44) continue
            if (LOADING_TEXT_PATTERNS.any { it.matches(clean) }) {
                // On a dense screen with many clickable items (e.g. a full feed that happens
                // to have one small "Loading..." footer), only flag if few controls exist OR
                // the phrase is an unmistakable full-state status like "please wait" / "processing".
                val unmistakable = clean.startsWith("please wait") ||
                    clean.startsWith("processing") ||
                    clean.startsWith("signing in") ||
                    clean.startsWith("logging in") ||
                    clean.startsWith("verifying") ||
                    clean.startsWith("connecting") ||
                    clean.startsWith("downloading") ||
                    clean.startsWith("initializing")
                if (interactiveCount <= 8 || unmistakable) {
                    return LoadingSignal(true, "\"${raw.trim().take(32)}\" visible")
                }
            }
        }

        return LoadingSignal(false)
    }
}
