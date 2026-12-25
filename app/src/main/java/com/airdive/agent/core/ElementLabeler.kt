package com.airdive.agent.core

/**
 * Pure-Kotlin helper that turns unlabeled Android accessibility nodes and noisy resource IDs
 * into concise, human-meaningful labels and state tags for Gemini Live.
 */
object ElementLabeler {

    private val GENERIC_TOKENS = setOf(
        "btn", "button", "ib", "iv", "ic", "icon", "img", "image", "imageview", "imagebutton",
        "tv", "txt", "text", "text1", "text2", "et", "edit", "edittext", "input",
        "ll", "rl", "fl", "cl", "rv", "vg", "vw", "view", "layout", "frame", "container",
        "wrapper", "root", "content", "parent", "holder", "item", "row", "cell", "card",
        "bg", "background", "overlay", "divider", "spacer", "bar", "panel", "group",
        "act", "action", "menu", "nav", "tab", "fab", "widget", "control", "element"
    )

    private val LEADING_PREFIXES = setOf(
        "btn", "ib", "iv", "ic", "img", "tv", "txt", "et", "ll", "rl", "fl", "cl",
        "rv", "vg", "vw", "fab", "act", "action", "menu", "nav", "tab", "item", "button", "icon"
    )

    private val CAMEL_BOUNDARY = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
    private val SPLIT_SEPARATORS = Regex("[_\\-\\s.]+")

    /**
     * Converts an Android resource ID (e.g. `com.app:id/btn_send_message`, `ivBackArrow`,
     * `fabCompose`) into a readable label (`Send Message`, `Back Arrow`, `Compose`),
     * returning empty string if the ID is purely generic or numeric.
     */
    fun humanizeResourceId(rawResId: String?): String {
        if (rawResId.isNullOrBlank()) return ""
        val local = rawResId.substringAfterLast('/').trim()
        if (local.isEmpty()) return ""

        val rawTokens = local
            .replace(CAMEL_BOUNDARY, " ")
            .split(SPLIT_SEPARATORS)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (rawTokens.isEmpty()) return ""

        // Strip Hungarian / UI prefixes only if meaningful words remain after them
        val cleaned = rawTokens.toMutableList()
        while (cleaned.size > 1 && cleaned.first().lowercase() in LEADING_PREFIXES) {
            cleaned.removeAt(0)
        }

        // Drop purely numeric suffixes (e.g. "item_0", "ic_24")
        val meaningful = cleaned.filterNot { it.all(Char::isDigit) }
        if (meaningful.isEmpty()) return ""

        // If every remaining token is generic (e.g. "image_button", "container"), skip it
        if (meaningful.all { it.lowercase() in GENERIC_TOKENS }) return ""

        return meaningful.joinToString(" ") { token ->
            val lower = token.lowercase()
            when {
                lower.length <= 2 && lower in setOf("ok", "ai", "qr", "hd", "id", "ui", "tv", "cc") ->
                    lower.uppercase()
                else -> lower.replaceFirstChar { it.uppercase() }
            }
        }.take(48)
    }

    /**
     * Generates a clean semantic hint for a completely unlabeled interactive element using
     * its nearby editable field / text label on the same row, or its screen position.
     */
    fun inferUnlabeledHint(
        role: String,
        normX: Int,
        normY: Int,
        checkable: Boolean = false,
        editable: Boolean = false,
        nearbyFieldLabel: String? = null,
        nearbyFieldX: Int? = null,
        nearbyTextLabel: String? = null
    ): String {
        val kind = semanticKind(role, checkable, editable)

        val fieldClean = nearbyFieldLabel?.trim()?.take(24).orEmpty()
        if (fieldClean.isNotEmpty() && !editable) {
            val side = when {
                nearbyFieldX == null -> "next to"
                normX > nearbyFieldX -> "right of"
                else -> "left of"
            }
            return "$kind $side \"$fieldClean\" field"
        }

        val textClean = nearbyTextLabel?.trim()?.take(26).orEmpty()
        if (textClean.isNotEmpty()) {
            return if (checkable) {
                "Toggle for \"$textClean\""
            } else {
                "$kind next to \"$textClean\""
            }
        }

        val vZone = when {
            normY < 160 -> "Top"
            normY > 820 -> "Bottom"
            else -> "Middle"
        }
        val hZone = when {
            normX < 280 -> "left"
            normX > 720 -> "right"
            else -> "center"
        }
        val pos = if (vZone == "Middle" && hZone == "center") "Center" else "$vZone-$hZone"
        return "$pos ${kind.lowercase()}"
    }

    /**
     * Builds concise bracketed state tags like `[disabled]`, `[focused]`, `[checked]`, `[selected]`.
     */
    fun formatStateTags(
        label: String,
        enabled: Boolean,
        checked: Boolean,
        checkable: Boolean,
        selected: Boolean,
        focused: Boolean,
        stateDescription: String?
    ): String {
        val sb = StringBuilder()
        if (!enabled) sb.append("[disabled]")
        if (focused) sb.append("[focused]")

        val sd = stateDescription?.trim()?.take(24).orEmpty()
        val sdHasCheckState = sd.equals("on", true) || sd.equals("off", true) ||
            sd.equals("checked", true) || sd.equals("unchecked", true)

        if (checkable && !sdHasCheckState) {
            sb.append(if (checked) "[checked]" else "[unchecked]")
        }
        if (selected) sb.append("[selected]")

        if (sd.isNotEmpty() && !label.contains(sd, ignoreCase = true)) {
            sb.append('[').append(sd).append(']')
        }
        return sb.toString()
    }

    /**
     * Disambiguates duplicate visible labels in reading order (top-to-bottom, left-to-right).
     * For any label occurring M >= 2 times, returns "[1/M]", "[2/M]", ..., "[M/M]"; unique labels get "".
     */
    fun computeDuplicateRankTags(labels: List<String>): List<String> {
        val totals = HashMap<String, Int>()
        for (raw in labels) {
            val key = raw.trim().lowercase()
            if (key.isNotEmpty()) {
                totals[key] = (totals[key] ?: 0) + 1
            }
        }
        val seen = HashMap<String, Int>()
        return labels.map { raw ->
            val key = raw.trim().lowercase()
            val total = totals[key] ?: 0
            if (total >= 2) {
                val rank = (seen[key] ?: 0) + 1
                seen[key] = rank
                "[$rank/$total]"
            } else {
                ""
            }
        }
    }

    /**
     * Geometry descriptor used to detect elements whose tap center is covered by a later-drawn
     * overlay, dialog, snackbar, or nested control (Artemis overlap-warning pattern).
     */
    data class Box(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val drawOrder: Int
    ) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        fun containsPoint(x: Int, y: Int): Boolean = x in left..right && y in top..bottom
    }

    /**
     * Returns indices of elements whose center point is occluded by a later-drawn element
     * (`drawOrder > current.drawOrder`), ignoring full-screen container wrappers.
     */
    fun detectOverlappedIndices(
        boxes: List<Box>,
        screenWidth: Int,
        screenHeight: Int
    ): Set<Int> {
        if (boxes.size < 2) return emptySet()
        val overlapped = HashSet<Int>()
        val maxCoverW = (screenWidth * 0.92f).toInt()
        val maxCoverH = (screenHeight * 0.88f).toInt()

        for (i in boxes.indices) {
            val target = boxes[i]
            val cx = target.centerX
            val cy = target.centerY
            for (j in boxes.indices) {
                if (i == j) continue
                val other = boxes[j]
                if (other.drawOrder <= target.drawOrder) continue
                val ow = other.right - other.left
                val oh = other.bottom - other.top
                if (ow >= maxCoverW && oh >= maxCoverH) continue
                if (other.containsPoint(cx, cy)) {
                    overlapped.add(i)
                    break
                }
            }
        }
        return overlapped
    }

    private fun semanticKind(role: String, checkable: Boolean, editable: Boolean): String {
        val r = role.lowercase()
        return when {
            editable || "edit" in r -> "Field"
            checkable || "switch" in r || "check" in r || "toggle" in r || "radio" in r -> "Toggle"
            "image" in r || "icon" in r -> "Icon"
            else -> "Button"
        }
    }
}
