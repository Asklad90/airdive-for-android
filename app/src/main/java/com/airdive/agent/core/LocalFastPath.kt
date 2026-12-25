package com.airdive.agent.core

/**
 * Versailles-inspired Zero-LLM Local FastPath (~0.1ms on-device).
 *
 * Recognizes standalone instant commands so AirDive executes them immediately with 0 API calls,
 * saving Gemini quota and feeling instantaneous (<50ms). Multi-step commands (e.g. "open GitHub
 * and search JoyRide") return null so they route to the AI vision loop (while VoiceFastPath
 * speculatively pre-opens the app).
 */
object LocalFastPath {

    sealed class Action {
        data class OpenApp(val appName: String) : Action()
        data class PressKey(val key: String) : Action()
        data class Scroll(val direction: String, val amount: String = "normal") : Action()
        data class SystemControl(
            val action: String,
            val level: Int? = null,
            val seconds: Int? = null,
            val panel: String? = null,
            val label: String? = null
        ) : Action()
        data object EndSession : Action()
    }

    private val POLITE_PREFIXES = listOf(
        "please ", "okay, ", "okay ", "ok, ", "ok ", "hey airdive, ", "hey airdive ",
        "airdive, ", "airdive ", "hey ", "can you ", "could you ", "just ", "now "
    )

    private val MULTI_STEP_JOINERS = listOf(
        " and ", " then ", " after that ", " to search", " to find", " to send",
        " to check", " to play", " to open", " to install", " to download", " go to ", " search "
    )

    private val VOLUME_NUM_REGEX = Regex("""(?:set|turn|put)?\s*(?:the\s+)?volume\s+(?:to\s+)?(\d{1,3})\s*%?""")
    private val BRIGHTNESS_NUM_REGEX = Regex("""(?:set|turn|put)?\s*(?:the\s+)?brightness\s+(?:to\s+)?(\d{1,3})\s*%?""")
    private val TIMER_REGEX = Regex("""(?:set\s+(?:a\s+)?)?timer\s+(?:for\s+)?(\d{1,3})\s*(second|seconds|sec|secs|minute|minutes|min|mins|hour|hours|hr|hrs)""")

    fun match(utterance: String): Action? {
        var text = utterance.trim().lowercase()
        if (text.isEmpty() || text.length > 90) return null

        // Farewell / stop always wins
        if (VoiceFastPath.isValidFarewell(text)) {
            return Action.EndSession
        }

        // Strip polite prefixes
        var changed = true
        while (changed) {
            changed = false
            for (p in POLITE_PREFIXES) {
                if (text.startsWith(p)) {
                    text = text.removePrefix(p).trimStart()
                    changed = true
                }
            }
        }
        text = text.trimEnd('.', '!', '?', ',').trim()
        val trailingPolite = listOf(" please", " for me", " right now", " now")
        var trimmedTail = true
        while (trimmedTail) {
            trimmedTail = false
            for (s in trailingPolite) {
                if (text.endsWith(s)) {
                    text = text.removeSuffix(s).trimEnd('.', '!', '?', ',', ' ')
                    trimmedTail = true
                }
            }
        }
        if (text.isEmpty()) return null

        // Multi-step requests must go to the AI planner, NOT local fast-path
        if (MULTI_STEP_JOINERS.any { text.contains(it) }) {
            return null
        }

        // 1. Screenshot
        if (text in setOf("take a screenshot", "take screenshot", "screenshot", "capture screen", "capture the screen", "screen shot")) {
            return Action.SystemControl("take_screenshot")
        }

        // 2. Flashlight / Torch
        if (text in setOf("turn on flashlight", "turn on the flashlight", "flashlight on", "torch on", "turn on torch", "turn on the torch")) {
            return Action.SystemControl("flashlight_on")
        }
        if (text in setOf("turn off flashlight", "turn off the flashlight", "flashlight off", "torch off", "turn off torch", "turn off the torch")) {
            return Action.SystemControl("flashlight_off")
        }

        // 3. Volume
        VOLUME_NUM_REGEX.find(text)?.let { m ->
            val pct = m.groupValues[1].toIntOrNull()?.coerceIn(0, 100)
            if (pct != null) return Action.SystemControl("volume_set", level = pct)
        }
        if (text in setOf("volume up", "turn up volume", "turn up the volume", "turn the volume up", "increase volume", "louder")) {
            return Action.SystemControl("volume_up")
        }
        if (text in setOf("volume down", "turn down volume", "turn down the volume", "turn the volume down", "decrease volume", "quieter", "lower volume")) {
            return Action.SystemControl("volume_down")
        }
        if (text in setOf("mute volume", "mute media", "mute audio", "mute sound")) {
            return Action.SystemControl("volume_mute")
        }

        // 4. Brightness
        BRIGHTNESS_NUM_REGEX.find(text)?.let { m ->
            val pct = m.groupValues[1].toIntOrNull()?.coerceIn(0, 100)
            if (pct != null) return Action.SystemControl("brightness_set", level = pct)
        }
        if (text in setOf("brightness up", "increase brightness", "brighter", "turn up brightness", "turn up the brightness")) {
            return Action.SystemControl("brightness_up")
        }
        if (text in setOf("brightness down", "decrease brightness", "dimmer", "turn down brightness", "turn down the brightness")) {
            return Action.SystemControl("brightness_down")
        }

        // 5. Media playback
        if (text in setOf("play", "pause", "play music", "pause music", "resume music", "play pause", "resume")) {
            return Action.SystemControl("media_play_pause")
        }
        if (text in setOf("next song", "next track", "skip song", "skip track", "skip")) {
            return Action.SystemControl("media_next")
        }
        if (text in setOf("previous song", "previous track", "last song", "go back a song")) {
            return Action.SystemControl("media_previous")
        }

        // 6. Lock screen / panels / timer
        if (text in setOf("lock screen", "lock the screen", "lock phone", "lock the phone", "turn off screen")) {
            return Action.SystemControl("lock_screen")
        }
        if (text in setOf("open wifi", "open wi-fi", "wifi settings", "wi-fi settings", "open wifi settings")) {
            return Action.SystemControl("open_panel", panel = "wifi")
        }
        if (text in setOf("open bluetooth", "bluetooth settings", "open bluetooth settings")) {
            return Action.SystemControl("open_panel", panel = "bluetooth")
        }
        TIMER_REGEX.find(text)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()
            val unit = m.groupValues[2]
            if (n != null && n > 0) {
                val secs = when {
                    unit.startsWith("h") -> n * 3600
                    unit.startsWith("m") -> n * 60
                    else -> n
                }
                return Action.SystemControl("set_timer", seconds = secs, label = "AirDive Timer")
            }
        }

        // 7. System navigation keys
        when (text) {
            "go home", "home", "home screen", "go to home", "go to home screen" -> return Action.PressKey("home")
            "go back", "back" -> return Action.PressKey("back")
            "recents", "recent apps", "open recents", "app switcher" -> return Action.PressKey("recents")
            "open notifications", "notifications", "show notifications" -> return Action.PressKey("notifications")
            "quick settings", "open quick settings" -> return Action.PressKey("quick_settings")
        }

        // 8. Scroll commands
        if (text.startsWith("scroll ")) {
            val rest = text.removePrefix("scroll ").trim()
            val amount = when {
                rest.contains("little") || rest.contains("bit") -> "little"
                rest.contains("page") || rest.contains("lot") || rest.contains("far") -> "page"
                else -> "normal"
            }
            val dir = when {
                rest.startsWith("down") -> "down"
                rest.startsWith("up") -> "up"
                rest.startsWith("left") -> "left"
                rest.startsWith("right") -> "right"
                else -> null
            }
            if (dir != null) return Action.Scroll(dir, amount)
        }

        // 9. Standalone "open <App>" (reuses VoiceFastPath validation with isFinal = true)
        val appName = VoiceFastPath.detectPreOpenApp(text, isFinal = true)
        if (appName != null) {
            return Action.OpenApp(appName)
        }

        return null
    }
}
