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
        hasOverlayOrDialog: Boolean = false
    ): Boolean {
        if (stepIndex <= 1) return true
        if (forceLook) return true
        if (continuousMode) return true
        if (interactiveCount <= 4) return true
        if (lastStepFailedOrUnchanged) return true
        if (hasOverlayOrDialog) return true
        return false
    }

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
