package com.airdive.agent.core

/**
 * Evaluates whether a requested UI action could have irreversible or sensitive side effects
 * (sending messages, spending money, deleting data, changing security settings) and requires
 * explicit on-screen confirmation from the user.
 */
object SafetyGuard {

    data class RiskAssessment(
        val requiresConfirmation: Boolean,
        val reason: String = ""
    )

    private val HIGH_RISK_KEYWORDS = listOf(
        "pay", "purchase", "buy now", "checkout", "place order", "confirm order",
        "transfer", "send money", "wire", "withdraw",
        "send", "post", "publish", "tweet", "reply",
        "delete", "remove", "erase", "uninstall", "factory reset", "wipe", "format",
        "sign out", "log out", "deactivate", "close account",
        "grant", "allow all", "trust device"
    )

    private val SAFE_EXCLUSIONS = listOf(
        "send feedback", "delete character", "backspace"
    )

    fun evaluate(toolName: String, label: String?, extraText: String? = null): RiskAssessment {
        val combined = listOfNotNull(label, extraText)
            .joinToString(" ")
            .lowercase()
            .trim()

        if (combined.isEmpty()) {
            return RiskAssessment(false)
        }

        if (SAFE_EXCLUSIONS.any { combined.contains(it) }) {
            return RiskAssessment(false)
        }

        val matched = HIGH_RISK_KEYWORDS.firstOrNull { keyword ->
            Regex("\\b${Regex.escape(keyword)}\\b").containsMatchIn(combined)
        }

        if (matched != null && toolName in GATED_TOOLS) {
            return RiskAssessment(
                requiresConfirmation = true,
                reason = "Action targets \"$matched\" (${label?.ifBlank { toolName } ?: toolName})"
            )
        }

        return RiskAssessment(false)
    }

    /** Evaluates a list of auto-tap targets (e.g. from watch_screen) against high-risk keywords. */
    fun evaluateTargets(targets: List<String>): RiskAssessment {
        for (target in targets) {
            val res = evaluate("watch_screen", target)
            if (res.requiresConfirmation) return res
        }
        return RiskAssessment(false)
    }

    private val GATED_TOOLS = setOf(
        "tap", "tap_element", "tap_text", "tap_and_type", "double_tap",
        "long_press", "type_text", "press_key", "watch_screen", "repeat_action"
    )
}
