package com.airdive.agent.core

/**
 * Pure-Kotlin voice fast-path and safety guards inspired by Mobile Dive's `PhoneMove.swift`:
 * 1. `detectPreOpenApp`: detects an app name as soon as the user says "Open GitHub and ..."
 *    or "In Drive, ..." so AirDive can pre-launch the app in ~50ms while the user finishes speaking.
 * 2. `isValidFarewell`: prevents the AI from accidentally ending a live session unless the user
 *    actually spoke a short stop/goodbye phrase.
 */
object VoiceFastPath {

    private val POLITE_PREFIXES = listOf(
        "please ", "okay, ", "okay ", "ok, ", "ok ", "hey airdive, ", "hey airdive ",
        "airdive, ", "airdive ", "hey ", "can you ", "could you ", "just "
    )

    private val OPEN_VERBS = listOf(
        "open up ", "open ", "launch ", "switch to ", "go to "
    )

    private val STOP_WORDS = setOf(
        "my", "the", "a", "an", "to", "for", "with", "from", "on", "at", "that", "this", "it"
    )

    private val FAREWELL_PHRASES = listOf(
        "stop airdive", "stop session", "end session", "end the session", "end call",
        "hang up", "close airdive", "quit airdive", "turn off airdive", "exit airdive",
        "goodbye", "bye airdive", "bye bye", "shut down", "stop listening", "stop now",
        "that's all stop", "you can stop"
    )

    /**
     * Extracts the target app name mid-sentence from a live voice transcript once the app name
     * is complete (e.g. "Open GitHub and search JoyRide" -> "GitHub", "In Drive, download..." -> "Drive").
     * Also handles standalone short commands like "Open Drive" when [isFinal] is true.
     */
    fun detectPreOpenApp(transcript: String, isFinal: Boolean = false): String? {
        var rest = transcript.trim().lowercase()
        if (rest.length < 6) return null

        var changed = true
        while (changed) {
            changed = false
            for (prefix in POLITE_PREFIXES) {
                if (rest.startsWith(prefix)) {
                    rest = rest.removePrefix(prefix).trimStart()
                    changed = true
                }
            }
        }

        val delimiters: List<String>
        when {
            OPEN_VERBS.any { rest.startsWith(it) } -> {
                val verb = OPEN_VERBS.first { rest.startsWith(it) }
                rest = rest.removePrefix(verb).trimStart()
                delimiters = listOf(" and ", ", ", " then ", " to ")
            }
            rest.startsWith("in ") -> {
                rest = rest.removePrefix("in ").trimStart()
                delimiters = listOf(", ", " and ")
            }
            else -> return null
        }

        if (rest.startsWith("the ")) rest = rest.removePrefix("the ").trimStart()
        if (rest.startsWith("my ")) rest = rest.removePrefix("my ").trimStart()

        val splitIdx = delimiters
            .mapNotNull { d -> rest.indexOf(d).takeIf { it > 0 } }
            .minOrNull()

        var rawName = when {
            splitIdx != null -> rest.substring(0, splitIdx)
            isFinal -> rest.trimEnd('.', '!', '?', ',')
            else -> return null
        }.trim()

        if (rawName.endsWith(" app")) {
            rawName = rawName.removeSuffix(" app").trim()
        }
        rawName = rawName.trimEnd('.', ',', '!', '?').trim()

        if (!isValidAppPhrase(rawName)) return null
        return rawName
    }

    /**
     * Returns true only when the user's recent transcript actually asks to stop/hang up
     * (prevents the model from closing the session just because a task finished).
     */
    fun isValidFarewell(latestUserTranscript: String): Boolean {
        val clean = latestUserTranscript
            .lowercase()
            .replace(Regex("[^a-z0-9'\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty() || clean.length > 70) return false
        if (clean == "stop" || clean == "bye" || clean == "quit" || clean == "exit") return true
        return FAREWELL_PHRASES.any { clean.contains(it) }
    }

    private fun isValidAppPhrase(phrase: String): Boolean {
        if (phrase.length !in 2..36) return false
        if (phrase.contains("http") || phrase.contains("/") || phrase.contains("..")) return false
        val words = phrase.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 3) return false
        if (words.all { it in STOP_WORDS }) return false
        if (words.any { it in setOf("search", "find", "send", "scroll", "tap", "click", "type", "screenshot") }) {
            return false
        }
        return phrase.any { it.isLetter() }
    }
}
