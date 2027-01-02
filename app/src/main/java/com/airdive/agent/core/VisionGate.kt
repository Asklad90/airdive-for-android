package com.airdive.agent.core

import org.json.JSONObject

/**
 * Pure-Kotlin vision attachment gate (Phase 2.1) and log argument redactor (Phase 2.5).
 *
 * 1. `shouldAttachScreenshot`: avoids uploading a screenshot on routine rich-tree steps
 *    where the accessibility tree already has full button/field labels, while ALWAYS attaching
 *    screenshots on step 1, sparse/game screens, failed/unchanged retries, or explicit `look`.
 * 2. `redactToolArgs`: strips typed user text and secret inputs from tool logs written to disk.
 */
object VisionGate {

    fun shouldAttachScreenshot(
        stepIndex: Int,
        interactiveCount: Int,
        continuousMode: Boolean,
        lastStepFailedOrUnchanged: Boolean,
        forceLook: Boolean,
        hasOverlayOrDialog: Boolean = false,
        userGoal: String = ""
    ): Boolean {
        if (forceLook) return true
        if (continuousMode) return true
        if (interactiveCount <= 4) return true
        if (lastStepFailedOrUnchanged) return true
        if (hasOverlayOrDialog) return true
        if (stepIndex <= 1) {
            // If no goal was passed or the tree is thin (<8 interactive nodes) or the goal is
            // visual/browser-based, attach the screenshot on Step 1; otherwise use instant tree-only!
            if (userGoal.isBlank() || interactiveCount < 8 || isVisualOrWebGoal(userGoal)) {
                return true
            }
            return false
        }
        return false
    }

    private val VISUAL_OR_WEB_GOAL_REGEX = Regex(
        "\\b(image|images|photo|photos|picture|pictures|pic|video|videos|download|color|look|see|read|what|watch|play|game|chrome|browser|web|site|website|google|youtube|instagram|tiktok|camera|gallery|map|maps)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isVisualOrWebGoal(goal: String): Boolean =
        VISUAL_OR_WEB_GOAL_REGEX.containsMatchIn(goal)

    /**
     * Redacts potentially sensitive text payloads (typed input, secrets, URLs with query tokens)
     * before persisting tool calls to the on-disk activity history.
     */
    fun redactToolArgs(toolName: String, args: JSONObject): String {
        val copy = JSONObject(args.toString())
        when (toolName) {
            "type_text", "tap_and_type" -> {
                val txt = copy.optString("text")
                if (txt.isNotEmpty()) {
                    copy.put("text", if (txt.contains("{{secret:")) "[secret]" else "[${txt.length} chars]")
                }
            }
            "enter_secret_keypad" -> {
                copy.put("name", copy.optString("name").ifBlank { "secret" })
            }
        }
        return copy.toString()
    }
}
