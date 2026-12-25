package com.airdive.agent.core

/**
 * Pure-Kotlin parsing and detection for persistent tasks:
 * 1. Continuous screen monitors ("monitor my screen and keep clicking OK whenever it pops up")
 * 2. Continuous repeating actions ("keep scrolling down", "keep swiping up")
 * 3. Continuous gameplay / active agent mode ("open Subway Surfers and play it")
 * 4. Voice/text stop-task interruption ("stop monitoring", "stop playing", "stop")
 *
 * Zero Android dependencies so every rule is 100% JVM unit-testable.
 */
object PersistentTaskRules {

    data class MonitorSpec(
        val targets: List<String>,
        val intervalMs: Long = 350L,
        val cooldownMs: Long = 700L,
        val maxHits: Int = 0, // 0 = unlimited until user stops
        val description: String = "",
        val notifyOnly: Boolean = false, // Phase 3.3: alert user without tapping
        val timeoutMs: Long = 0L // 0 = no timeout
    )

    data class RepeatSpec(
        val actionType: String, // "tap", "swipe", "long_press", "scroll", "press_key"
        val label: String? = null,
        val x: Float? = null,
        val y: Float? = null,
        val startX: Float? = null,
        val startY: Float? = null,
        val endX: Float? = null,
        val endY: Float? = null,
        val durationMs: Long = 200L,
        val direction: String? = null,
        val amount: String = "normal",
        val key: String? = null,
        val intervalMs: Long = 600L,
        val maxCycles: Int = 0, // 0 = unlimited until user stops
        val description: String = ""
    )

    private val STOP_TASK_PHRASES = listOf(
        "stop monitoring", "stop watching", "stop playing", "stop repeating",
        "stop the monitor", "stop the watcher", "stop the task", "stop the loop",
        "stop the game", "stop auto", "stop clicking", "stop tapping",
        "stop swiping", "stop scrolling", "stop running", "cancel task",
        "cancel monitor", "cancel watching", "end task", "disable monitor",
        "turn off monitor", "stop task"
    )

    private val CONTINUOUS_MARKERS = listOf(
        "keep clicking", "keep tapping", "keep pressing", "keep hitting",
        "keep running", "keep playing", "keep going", "keep doing",
        "keep swiping", "keep scrolling", "keep farming", "keep grinding",
        "keep collecting", "keep shooting", "keep jumping", "keep attacking",
        "monitor my screen", "monitor the screen", "watch my screen", "watch the screen",
        "whenever it pops up", "when it pops up", "if it comes back", "every time it",
        "until i say stop", "until i tell you", "continuously", "on repeat",
        "auto click", "autoclick", "auto tap", "autotap", "auto play", "autoplay"
    )

    private val GAME_MARKERS = listOf(
        "play the game", "play this game", "play a game", "play game",
        "and play it", "and play the game", "start playing", "keep playing",
        "play for me", "play subway", "play temple", "play 2048",
        "play candy", "play clash", "play chess", "play solitaire",
        "play minecraft", "play roblox", "play pubg", "play cod",
        "play free fire", "play among us", "play flappy", "play tetris",
        "play mario", "play fruit ninja", "play angry birds", "play hill climb"
    )

    private val PLAY_APP_REGEX = Regex(
        """\b(?:open|launch|go to)\s+[a-z0-9][a-z0-9\s\-']{1,30}\s+and\s+(?:play|keep playing|farm|grind|run)\b"""
    )

    private val MONITOR_TRIGGER_WORDS = listOf(
        "monitor", "watch", "keep clicking", "keep tapping", "keep pressing",
        "auto click", "autoclick", "auto tap", "autotap", "whenever", "if it comes back",
        "every time", "pops up", "pop up", "popup", "notify me when", "let me know when",
        "alert me when", "tell me when"
    )

    private val NOTIFY_ONLY_MARKERS = listOf(
        "notify me", "let me know", "alert me", "tell me when",
        "don't tap", "dont tap", "do not tap", "don't click", "dont click", "do not click",
        "without tapping", "without clicking", "just notify", "watch only"
    )

    private val NOTIFY_TARGET_REGEX = Regex(
        """(?:watch for|wait for|notify me when|let me know when|alert me when|tell me when)\s+(?:the\s+)?["']?([a-z0-9][a-z0-9\s/\-]{0,28})["']?"""
    )

    private val CLICK_TARGET_REGEX = Regex(
        """(?:click|clicking|tap|tapping|press|pressing|hit|hitting)\s+(?:on\s+)?(?:the\s+)?["']?([a-z0-9][a-z0-9\s/\-]{0,24})["']?"""
    )

    private val TRAILING_CLAUSE_CUTOFFS = listOf(
        " if ", " when ", " whenever ", " every ", " again", " repeatedly",
        " continuously", " forever", " until ", " and keep", " and notify", " and let",
        " and alert", " and tell", " and ", " button", " appears", " shows up", " pops up",
        " comes up", " without ", " don't ", " dont ", " do not ",
        " popup", " pop up", " dialog", " prompt", " alert", " on my screen", " on screen"
    )

    private val GENERIC_NON_LABELS = setOf(
        "it", "that", "this", "them", "here", "there", "screen", "my screen",
        "the screen", "popup", "pop up", "pop-up", "dialog", "something",
        "anything", "game", "the game", "forward", "running", "playing"
    )

    private val SHOW_ME_PREFIXES = listOf(
        "show me where", "show me how to", "show me the ", "point to ", "highlight ",
        "where is the ", "where is "
    )

    /**
     * Phase 3.4: Detects "Show me" requests where AirDive should highlight the target control
     * using `annotate_screen` WITHOUT touching/tapping it.
     */
    fun isShowMeIntent(utterance: String): Boolean {
        val clean = normalize(utterance)
        return SHOW_ME_PREFIXES.any { clean.startsWith(it) }
    }

    /**
     * Returns true when the user wants to stop the currently running persistent monitor,
     * repeat loop, or continuous game session WITHOUT shutting down AirDive completely.
     */
    fun isStopTaskCommand(utterance: String, hasActiveTask: Boolean): Boolean {
        val clean = normalize(utterance)
        if (clean.isEmpty() || clean.length > 80) return false
        if (STOP_TASK_PHRASES.any { clean.contains(it) }) return true
        if (hasActiveTask && clean in setOf(
                "stop", "stop it", "stop now", "stop that", "cancel",
                "pause", "hold on", "enough", "that's enough", "thats enough", "never mind"
            )
        ) {
            return true
        }
        return false
    }

    /**
     * Detects whether a goal requires continuous multi-turn execution (game playing,
     * active looping, or screen monitoring) instead of a 10-step one-shot task.
     */
    fun isContinuousOrGameGoal(utterance: String): Boolean {
        val clean = normalize(utterance)
        if (clean.isEmpty()) return false
        if (CONTINUOUS_MARKERS.any { clean.contains(it) }) return true
        if (GAME_MARKERS.any { clean.contains(it) }) return true
        if (PLAY_APP_REGEX.containsMatchIn(clean)) return true
        if (clean.startsWith("play ") && !clean.contains("music") && !clean.contains("song") &&
            !clean.contains("video") && !clean.contains("youtube") && !clean.contains("spotify") &&
            !clean.contains("podcast") && !clean.contains("movie") && !clean.contains("episode")
        ) {
            return true
        }
        return false
    }

    /**
     * Parses direct screen-monitor commands into a 0-API-call [MonitorSpec], including
     * both auto-tap monitors ("click OK whenever it pops up") and Phase 3.3 watch-only
     * notifications ("let me know when Download complete appears without tapping").
     */
    fun parseQuickMonitor(utterance: String): MonitorSpec? {
        val clean = normalize(utterance)
        if (clean.isEmpty() || clean.length > 260) return null
        if (!MONITOR_TRIGGER_WORDS.any { clean.contains(it) }) return null
        // If user also asks to open an app first, let the AI planner open it and then call watch_screen
        if (Regex("""\b(?:open|launch|switch to|go to)\s+[a-z0-9]""").containsMatchIn(clean)) {
            return null
        }
        // Pure scroll/swipe repeaters are handled by parseQuickRepeat
        if (clean.contains("keep scrolling") || clean.contains("keep swiping")) return null

        val notifyOnly = NOTIFY_ONLY_MARKERS.any { clean.contains(it) }
        val extracted = linkedSetOf<String>()
        val regexToUse = if (notifyOnly) listOf(NOTIFY_TARGET_REGEX, CLICK_TARGET_REGEX) else listOf(CLICK_TARGET_REGEX)
        for (rx in regexToUse) {
            for (match in rx.findAll(clean)) {
                var candidate = match.groupValues[1].trim()
                for (cut in TRAILING_CLAUSE_CUTOFFS) {
                    val idx = candidate.indexOf(cut)
                    if (idx >= 0) {
                        candidate = candidate.substring(0, idx).trim()
                    }
                }
                val parts = candidate.split(Regex("""\s+or\s+|\s*,\s*"""))
                for (part in parts) {
                    val p = part.trim().trim('"', '\'', '.', '!', '?')
                    if (p.length in 1..26 && p !in GENERIC_NON_LABELS && p.any { it.isLetterOrDigit() }) {
                        val pretty = if (p == "ok") "OK" else p.replaceFirstChar { it.uppercaseChar() }
                        extracted.add(pretty)
                    }
                }
            }
            if (extracted.isNotEmpty()) break
        }

        if (extracted.isEmpty()) return null
        val targets = extracted.toList().take(5)
        return MonitorSpec(
            targets = targets,
            intervalMs = 350L,
            cooldownMs = 700L,
            maxHits = if (notifyOnly) 1 else 0,
            description = if (notifyOnly) {
                "Notify on ${targets.joinToString(" / ")}"
            } else {
                "Watch for ${targets.joinToString(" / ")}"
            },
            notifyOnly = notifyOnly,
            timeoutMs = if (notifyOnly) 10 * 60_000L else 0L
        )
    }

    /**
     * Parses direct zero-LLM repeating gesture commands like:
     * "keep scrolling down", "keep swiping up", "keep swiping left"
     */
    fun parseQuickRepeat(utterance: String): RepeatSpec? {
        val clean = normalize(utterance)
        if (clean.isEmpty() || clean.length > 120) return null
        if (Regex("""\b(?:open|launch|switch to|go to)\s+[a-z0-9]""").containsMatchIn(clean)) {
            return null
        }

        val scrollMatch = Regex("""\bkeep\s+scrolling\s+(down|up|left|right)\b""").find(clean)
        if (scrollMatch != null) {
            val dir = scrollMatch.groupValues[1]
            return RepeatSpec(
                actionType = "scroll",
                direction = dir,
                amount = "normal",
                intervalMs = 900L,
                description = "Keep scrolling $dir"
            )
        }

        val swipeMatch = Regex("""\bkeep\s+swiping\s+(down|up|left|right)\b""").find(clean)
        if (swipeMatch != null) {
            val dir = swipeMatch.groupValues[1]
            val (sx, sy, ex, ey) = when (dir) {
                "up" -> listOf(500f, 760f, 500f, 240f)
                "down" -> listOf(500f, 240f, 500f, 760f)
                "left" -> listOf(800f, 500f, 200f, 500f)
                else -> listOf(200f, 500f, 800f, 500f)
            }
            return RepeatSpec(
                actionType = "swipe",
                startX = sx,
                startY = sy,
                endX = ex,
                endY = ey,
                durationMs = 150L,
                intervalMs = 650L,
                description = "Keep swiping $dir"
            )
        }

        return null
    }

    private fun normalize(raw: String): String =
        raw.lowercase()
            .replace(Regex("""[.,!?;:]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
}
