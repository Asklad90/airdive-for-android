package com.airdive.agent.core

/**
 * Pure-Kotlin helpers for merging on-device OCR detections (from games, WebViews, or
 * custom canvases with sparse Accessibility trees) into `screen_elements` and matching
 * watched popup labels like "OK", "Skip", "Play", or "Claim".
 */
object OcrScreenMerger {

    data class OcrItem(
        val text: String,
        val normX: Int,
        val normY: Int
    )

    private const val MAX_OCR_ITEMS = 40

    /**
     * Formats detected OCR text lines with exact 0..1000 normalized centers, skipping
     * duplicates already present in [existingLabels] (unless empty).
     */
    fun formatOcrBlock(
        items: List<OcrItem>,
        existingLabels: Set<String> = emptySet()
    ): String {
        val existingLow = existingLabels.map { it.trim().lowercase() }.toSet()
        val filtered = items
            .map { it.copy(text = it.text.trim().replace('\n', ' ').replace(Regex("\\s+"), " ").take(48)) }
            .filter { it.text.isNotEmpty() && it.text.lowercase() !in existingLow }
            .sortedWith(compareBy<OcrItem>({ it.normY / 25 }, { it.normX }))
            .take(MAX_OCR_ITEMS)
        if (filtered.isEmpty()) return ""
        return buildString {
            appendLine("OCR text detected on canvas/game (0..1000 centers — use tap(x, y) to hit these):")
            for (item in filtered) {
                val safe = item.text.replace('"', '\'')
                appendLine("[ocr] \"$safe\" @(${item.normX},${item.normY})")
            }
        }.trim()
    }

    /**
     * Combines an Accessibility summary with an on-device OCR block and optional OCR-detected
     * loading banner (e.g. a Unity/OpenGL game painting "Loading 42%..." with 0 accessibility nodes).
     */
    fun mergeSummary(
        baseSummary: String,
        ocrItems: List<OcrItem>,
        existingLabels: Set<String> = emptySet(),
        ocrLoadingSignal: LoadingDetector.LoadingSignal = LoadingDetector.LoadingSignal(false)
    ): String {
        val block = formatOcrBlock(ocrItems, existingLabels)
        val loadingLine = if (ocrLoadingSignal.isLoading && !baseSummary.contains("LOADING: ACTIVE")) {
            "LOADING: ACTIVE (OCR: ${ocrLoadingSignal.reason}) — WAIT before tapping or playing!"
        } else ""
        return buildString {
            if (loadingLine.isNotEmpty()) appendLine(loadingLine)
            append(baseSummary.trim())
            if (block.isNotEmpty()) {
                appendLine()
                append(block)
            }
        }.trim()
    }

    /**
     * Matches watched monitor targets (e.g. ["OK"], ["Skip", "Claim"]) against on-device OCR items.
     * Uses strict word-boundary matching for short labels (<= 3 chars) so "OK" never matches "Book".
     */
    fun findMatchingTarget(items: List<OcrItem>, targets: List<String>): OcrItem? {
        val cleaned = targets.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty() || items.isEmpty()) return null
        for (target in cleaned) {
            val tLow = target.lowercase()
            // 1. Exact match
            items.firstOrNull { it.text.trim().equals(tLow, ignoreCase = true) }?.let { return it }
            // 2. Word-boundary match
            val boundary = Regex("""\b${Regex.escape(tLow)}\b""", RegexOption.IGNORE_CASE)
            items.firstOrNull { boundary.containsMatchIn(it.text) }?.let { return it }
            // 3. Substring match for longer phrases (> 3 chars)
            if (tLow.length > 3) {
                items.firstOrNull { it.text.lowercase().contains(tLow) }?.let { return it }
            }
        }
        return null
    }
}
