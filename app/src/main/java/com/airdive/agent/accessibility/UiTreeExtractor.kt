package com.airdive.agent.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.airdive.agent.core.CoordinateMapper
import com.airdive.agent.core.EditorGuard
import com.airdive.agent.core.ElementLabeler
import com.airdive.agent.core.LoadingDetector
import kotlin.math.abs

/**
 * Snapshot of active window/overlay/keyboard/loading context reported at the top of `screen_elements`
 * so AirDive immediately recognizes popups, open keyboards, focused fields, and active loading states.
 */
data class ScreenStateContext(
    val windowTitle: String = "",
    val isDialogOrOverlay: Boolean = false,
    val keyboardVisible: Boolean = false,
    val keyboardTopNormY: Int? = null,
    val isLoading: Boolean = false,
    val loadingReason: String = "",
    val sensitiveRects: List<Rect> = emptyList()
)

data class UiElement(
    val id: Int,
    val role: String,
    val label: String,
    /** Bounds clipped to the visible screen area. */
    val bounds: Rect,
    val normX: Int,
    val normY: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean = false,
    val enabled: Boolean = true,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val focused: Boolean = false,
    val stateDescription: String = "",
    val isInferredLabel: Boolean = false,
    /** Live node reference used for precise ACTION_CLICK / ACTION_SET_TEXT (never serialized). */
    val node: AccessibilityNodeInfo? = null
) {
    val interactive: Boolean get() = clickable || editable
}

data class ScreenElementsSnapshot(
    val packageName: String,
    val elements: List<UiElement>,
    val summaryText: String,
    val stateContext: ScreenStateContext = ScreenStateContext()
) {
    /**
     * Fingerprint used to detect whether an action actually changed the screen.
     * Includes toggle/selection/focus/enabled states and keyboard/dialog state so tapping a
     * switch, opening the keyboard, or popping up a dialog always registers as a screen change.
     */
    val signature: Int by lazy {
        var h = packageName.hashCode()
        h = 31 * h + if (stateContext.keyboardVisible) 1 else 0
        h = 31 * h + if (stateContext.isDialogOrOverlay) 1 else 0
        for (el in elements) {
            h = 31 * h + el.label.hashCode()
            h = 31 * h + (el.normX / 20) * 53 + (el.normY / 20)
            val stateBits =
                (if (el.enabled) 1 else 0) or
                    (if (el.checked) 2 else 0) or
                    (if (el.selected) 4 else 0) or
                    (if (el.focused) 8 else 0)
            h = 31 * h + stateBits * 97
        }
        h
    }
}

/**
 * Extracts a compact, model-friendly list of on-screen elements with rich state tags,
 * humanized resource IDs, spatial/neighbor hints for unlabeled icon buttons, and a
 * screen-state header (dialog/overlay, keyboard, focused field, scrollability).
 */
object UiTreeExtractor {

    private const val MAX_INTERACTIVE = 80
    private const val MAX_TEXT = 30
    private const val MAX_NODES_VISITED = 1500

    private class Candidate(
        val role: String,
        var label: String,
        var needsInferredHint: Boolean,
        val bounds: Rect,
        val normX: Int,
        val normY: Int,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val enabled: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val selected: Boolean,
        val focused: Boolean,
        val stateDescription: String,
        val drawOrder: Int,
        val node: AccessibilityNodeInfo
    )

    fun extract(
        root: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int,
        context: ScreenStateContext = ScreenStateContext()
    ): ScreenElementsSnapshot {
        if (root == null) {
            return ScreenElementsSnapshot(
                packageName = "unknown",
                elements = emptyList(),
                summaryText = "No active window content available.",
                stateContext = context
            )
        }

        val pkg = root.packageName?.toString().orEmpty().ifBlank { "unknown" }
        val screenRect = Rect(0, 0, screenWidth, screenHeight)
        val interactive = mutableListOf<Candidate>()
        val texts = mutableListOf<Candidate>()
        val seenKeys = HashSet<String>()
        val sensitiveRects = mutableListOf<Rect>()
        var hasScrollable = false
        var hasVisibleProgressBar = false
        var rootPaneTitle = root.paneTitle?.toString()?.trim().orEmpty()
        var visited = 0

        fun walk(node: AccessibilityNodeInfo?, depth: Int, insideInteractive: Boolean) {
            if (node == null || depth > 32 || visited >= MAX_NODES_VISITED) return
            visited++
            if (!node.isVisibleToUser) return

            if (rootPaneTitle.isEmpty() && depth <= 3) {
                val pt = node.paneTitle?.toString()?.trim().orEmpty()
                if (pt.isNotEmpty()) rootPaneTitle = pt.take(48)
            }

            val raw = Rect()
            node.getBoundsInScreen(raw)
            val clipped = Rect(raw)
            val intersectsScreen = clipped.intersect(screenRect)
            if (!hasVisibleProgressBar && intersectsScreen && clipped.width() >= 4 && clipped.height() >= 2 &&
                LoadingDetector.isProgressClass(node.className?.toString(), node.viewIdResourceName)
            ) {
                val range = node.rangeInfo
                val activelyInProgress = range == null ||
                    range.max <= range.min ||
                    (range.current > range.min && range.current < range.max)
                if (activelyInProgress) {
                    hasVisibleProgressBar = true
                }
            }
            val onScreen = intersectsScreen && clipped.width() >= 8 && clipped.height() >= 8
            if (onScreen && (node.isPassword || EditorGuard.isSensitiveInputType(node.inputType))) {
                sensitiveRects.add(Rect(clipped))
            }

            val supportsClick = node.isClickable || node.isCheckable ||
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val editable = node.isEditable
            val scrollable = node.isScrollable
            if (scrollable && onScreen && clipped.height() >= screenHeight * 0.2f) {
                hasScrollable = true
            }

            // Never treat scrollable list containers as tappable buttons (PhoneUse SemanticProjection pattern)
            val clickable = supportsClick && !scrollable
            val isInteractive = (clickable || editable) && onScreen
            val role = shortClassName(node.className?.toString())
            val stateDesc = node.stateDescription?.toString()?.trim()
                ?.replace('\n', ' ')?.replace(Regex("\\s+"), " ")?.take(28).orEmpty()

            if (isInteractive) {
                val own = ownLabel(node)
                val resolved = (own.ifEmpty { descendantLabel(node) }).ifEmpty {
                    ElementLabeler.humanizeResourceId(node.viewIdResourceName)
                }
                val key = "${clipped.left / 8},${clipped.top / 8},${clipped.right / 8},${clipped.bottom / 8}"
                // Skip large non-editable container wrappers so they never swallow inner buttons
                val oversizedContainer = !editable &&
                    clipped.width() >= screenWidth * 0.88f && clipped.height() >= screenHeight * 0.42f
                if (!oversizedContainer && seenKeys.add(key) && interactive.size < MAX_INTERACTIVE) {
                    val center = CoordinateMapper.pixelToNorm(
                        clipped.exactCenterX(),
                        clipped.exactCenterY(),
                        screenWidth,
                        screenHeight
                    )
                    interactive.add(
                        Candidate(
                            role = role,
                            label = resolved,
                            needsInferredHint = resolved.isEmpty(),
                            bounds = clipped,
                            normX = center.x,
                            normY = center.y,
                            clickable = clickable,
                            editable = editable,
                            scrollable = scrollable,
                            enabled = node.isEnabled,
                            checkable = node.isCheckable,
                            checked = node.isChecked,
                            selected = node.isSelected,
                            focused = node.isFocused,
                            stateDescription = stateDesc,
                            drawOrder = visited,
                            node = node
                        )
                    )
                }
            } else if (!insideInteractive && onScreen) {
                val own = ownLabel(node)
                if (own.length >= 2 && texts.size < MAX_TEXT) {
                    val key = "t|$own|${clipped.centerX() / 20}|${clipped.centerY() / 20}"
                    if (seenKeys.add(key)) {
                        val center = CoordinateMapper.pixelToNorm(
                            clipped.exactCenterX(),
                            clipped.exactCenterY(),
                            screenWidth,
                            screenHeight
                        )
                        texts.add(
                            Candidate(
                                role = role,
                                label = own,
                                needsInferredHint = false,
                                bounds = clipped,
                                normX = center.x,
                                normY = center.y,
                                clickable = false,
                                editable = false,
                                scrollable = scrollable,
                                enabled = node.isEnabled,
                                checkable = false,
                                checked = false,
                                selected = node.isSelected,
                                focused = node.isFocused,
                                stateDescription = stateDesc,
                                drawOrder = visited,
                                node = node
                            )
                        )
                    }
                }
            }

            val passInside = insideInteractive || (isInteractive && clipped.height() < screenHeight * 0.14f)
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1, passInside)
            }
        }

        walk(root, 0, false)

        // Enrich completely unlabeled buttons with nearby field / text context or spatial hints
        val labeledFields = interactive.filter { it.editable && it.label.isNotEmpty() }
        val labeledTexts = texts.filter { it.label.isNotEmpty() }
        for (c in interactive) {
            if (!c.needsInferredHint) continue
            val nearField = labeledFields
                .filter { abs(it.normY - c.normY) <= 65 && it !== c }
                .minByOrNull { abs(it.normX - c.normX) }
            val nearText = if (nearField == null) {
                labeledTexts
                    .filter { abs(it.normY - c.normY) <= 55 }
                    .minByOrNull { abs(it.normX - c.normX) }
            } else null

            c.label = ElementLabeler.inferUnlabeledHint(
                role = c.role,
                normX = c.normX,
                normY = c.normY,
                checkable = c.checkable,
                editable = c.editable,
                nearbyFieldLabel = nearField?.label,
                nearbyFieldX = nearField?.normX,
                nearbyTextLabel = nearText?.label
            )
        }

        // Stable reading order: rows (~2.5% screen height bands) top-to-bottom, then left-to-right
        val band = (screenHeight / 40).coerceAtLeast(1)
        val ordered = (interactive + texts).sortedWith(
            compareBy<Candidate>({ it.bounds.centerY() / band }, { it.bounds.left })
        )

        val elements = ordered.mapIndexed { idx, c ->
            UiElement(
                id = idx + 1,
                role = c.role,
                label = c.label.take(60),
                bounds = c.bounds,
                normX = c.normX,
                normY = c.normY,
                clickable = c.clickable,
                editable = c.editable,
                scrollable = c.scrollable,
                enabled = c.enabled,
                checkable = c.checkable,
                checked = c.checked,
                selected = c.selected,
                focused = c.focused,
                stateDescription = c.stateDescription,
                isInferredLabel = c.needsInferredHint,
                node = c.node
            )
        }

        val loadingSignal = LoadingDetector.detect(
            packageName = pkg,
            hasVisibleProgressBar = hasVisibleProgressBar,
            visibleTexts = elements.map { it.label },
            clickableLabels = elements.filter { it.clickable }.map { it.label },
            interactiveCount = elements.count { it.interactive }
        )

        val effectiveTitle = context.windowTitle.ifBlank { rootPaneTitle }
        val effectiveContext = context.copy(
            windowTitle = effectiveTitle,
            isLoading = loadingSignal.isLoading,
            loadingReason = loadingSignal.reason,
            sensitiveRects = sensitiveRects.toList()
        )
        val focusedField = elements.firstOrNull { it.editable && it.focused }
            ?: elements.firstOrNull { it.focused }

        val headerParts = mutableListOf("Active app: $pkg")
        if (effectiveTitle.isNotBlank() && !effectiveTitle.equals(pkg, ignoreCase = true)) {
            headerParts.add("Screen: \"${effectiveTitle.take(40)}\"")
        }
        if (effectiveContext.isLoading) {
            headerParts.add("LOADING: ACTIVE (${effectiveContext.loadingReason}) — WAIT before tapping/navigating")
        }
        if (effectiveContext.isDialogOrOverlay) {
            headerParts.add("Overlay/Dialog: ACTIVE")
        }
        if (effectiveContext.keyboardVisible) {
            val kbNote = effectiveContext.keyboardTopNormY?.let { " (covers y>=$it)" }.orEmpty()
            headerParts.add("Keyboard: OPEN$kbNote")
        }
        if (focusedField != null) {
            headerParts.add("Focused: #${focusedField.id} \"${focusedField.label.take(28)}\"")
        }
        if (hasScrollable) {
            headerParts.add("Scrollable: yes")
        }

        val dupTags = ElementLabeler.computeDuplicateRankTags(elements.map { it.label })
        val overlappedIndices = ElementLabeler.detectOverlappedIndices(
            boxes = ordered.map {
                ElementLabeler.Box(
                    left = it.bounds.left,
                    top = it.bounds.top,
                    right = it.bounds.right,
                    bottom = it.bounds.bottom,
                    drawOrder = it.drawOrder
                )
            },
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )
        val summary = buildString {
            appendLine(headerParts.joinToString(" | "))
            if (elements.isEmpty()) {
                appendLine("No accessibility elements found. Use tap(x,y) on the 0..1000 grid from the clean screenshot.")
            } else {
                appendLine("Visible elements ([tap]=button, [field]=text box, [text]=label, [N/M]=Nth of M matching labels left-to-right, top-to-bottom, [overlapped]=covered by overlay; @(x,y) is 0..1000 center):")
                for ((idx, el) in elements.withIndex()) {
                    val kind = when {
                        el.editable -> "[field]"
                        el.clickable -> "[tap]"
                        else -> "[text]"
                    }
                    val states = if (el.interactive) {
                        ElementLabeler.formatStateTags(
                            label = el.label,
                            enabled = el.enabled,
                            checked = el.checked,
                            checkable = el.checkable,
                            selected = el.selected,
                            focused = el.focused,
                            stateDescription = el.stateDescription
                        )
                    } else ""
                    val dup = dupTags[idx]
                    val ovl = if (el.interactive && idx in overlappedIndices) "[overlapped]" else ""
                    val safeLabel = el.label.replace('"', '\'')
                    appendLine("#${el.id} $kind$states$ovl$dup \"$safeLabel\" @(${el.normX},${el.normY})")
                }
            }
        }.trim()

        return ScreenElementsSnapshot(pkg, elements, summary, effectiveContext)
    }

    private fun ownLabel(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val tooltip = node.tooltipText?.toString()?.trim().orEmpty()
        val hint = node.hintText?.toString()?.trim().orEmpty()
        val label = when {
            text.isNotEmpty() -> text
            desc.isNotEmpty() -> desc
            tooltip.isNotEmpty() -> tooltip
            hint.isNotEmpty() -> hint
            else -> ""
        }
        return label.replace('\n', ' ').replace(Regex("\\s+"), " ").take(60)
    }

    /** Collects up to 3 short text fragments from descendants (BFS, depth-limited). */
    private fun descendantLabel(node: AccessibilityNodeInfo): String {
        val parts = mutableListOf<String>()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it to 1) }
        var steps = 0
        while (queue.isNotEmpty() && parts.size < 3 && steps < 40) {
            steps++
            val (cur, d) = queue.removeFirst()
            if (!cur.isVisibleToUser) continue
            val l = ownLabel(cur)
            if (l.isNotEmpty() && parts.none { it.equals(l, ignoreCase = true) }) parts.add(l)
            if (d < 4) {
                for (i in 0 until cur.childCount) cur.getChild(i)?.let { queue.add(it to d + 1) }
            }
        }
        return parts.joinToString(" · ").take(60)
    }

    private fun shortClassName(raw: String?): String {
        if (raw.isNullOrBlank()) return "View"
        return raw.substringAfterLast('.').ifBlank { "View" }
    }

    /**
     * Phase 1.3: Ultra-fast, depth-limited loading probe (max 180 nodes / depth 12) used by
     * `awaitLoadingComplete` and `wait` loops so polling never pays for a full 1,500-node walk.
     */
    fun quickLoadingProbe(
        root: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int
    ): LoadingDetector.LoadingSignal {
        if (root == null) return LoadingDetector.LoadingSignal(false)
        val pkg = root.packageName?.toString().orEmpty().ifBlank { "unknown" }
        val screenRect = Rect(0, 0, screenWidth, screenHeight)
        var hasProgress = false
        val texts = mutableListOf<String>()
        val clickables = mutableListOf<String>()
        var interactiveCount = 0
        var visited = 0

        fun probe(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 12 || visited >= 180 || hasProgress) return
            visited++
            if (!node.isVisibleToUser) return

            val raw = Rect()
            node.getBoundsInScreen(raw)
            val clipped = Rect(raw)
            val onScreen = clipped.intersect(screenRect)
            if (onScreen && clipped.width() >= 4 && clipped.height() >= 2 &&
                LoadingDetector.isProgressClass(node.className?.toString(), node.viewIdResourceName)
            ) {
                val range = node.rangeInfo
                val active = range == null || range.max <= range.min ||
                    (range.current > range.min && range.current < range.max)
                if (active) {
                    hasProgress = true
                    return
                }
            }
            if (onScreen && clipped.width() >= 8 && clipped.height() >= 8) {
                val lbl = ownLabel(node)
                val clickable = node.isClickable || node.isCheckable
                if (clickable || node.isEditable) {
                    interactiveCount++
                    if (lbl.isNotEmpty() && clickables.size < 25) clickables.add(lbl)
                }
                if (lbl.isNotEmpty() && texts.size < 25) texts.add(lbl)
            }
            for (i in 0 until node.childCount) {
                probe(node.getChild(i), depth + 1)
                if (hasProgress) return
            }
        }

        probe(root, 0)
        return LoadingDetector.detect(
            packageName = pkg,
            hasVisibleProgressBar = hasProgress,
            visibleTexts = texts,
            clickableLabels = clickables,
            interactiveCount = interactiveCount
        )
    }
}
