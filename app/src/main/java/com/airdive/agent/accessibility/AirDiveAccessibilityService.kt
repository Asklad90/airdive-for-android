package com.airdive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import com.airdive.agent.core.AppMatcher
import com.airdive.agent.core.CoordinateMapper
import com.airdive.agent.core.EditorGuard
import com.airdive.agent.core.SessionBus
import com.airdive.agent.core.TargetResolver
import com.airdive.agent.core.VisualScreenDiff
import com.airdive.agent.overlay.ActionCanvasView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Lets the floating HUD get out of the way BEFORE AirDive injects a gesture, so AirDive can
 * never tap its own orb / stop button.
 */
interface GestureGuard {
    /** Must return only once the HUD is non-touchable and clear of (x, y) on screen. */
    suspend fun beforeAgentGesture(x: Float, y: Float)
    fun afterAgentGesture()
}

/** Result of a targeted action, reported back to Gemini. */
data class ActionOutcome(
    val ok: Boolean,
    val detail: String,
    val element: UiElement? = null,
    val method: String = ""
)

class AirDiveAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastSnapshot: ScreenElementsSnapshot? = null
    private val lastSnapshotUiTs = AtomicLong(-1L)
    private val lastSnapshotGen = AtomicLong(-1L)
    private val lastSnapshotAtMs = AtomicLong(0L)
    @Volatile private var lastSnapshotW = 0
    @Volatile private var lastSnapshotH = 0

    @Volatile
    private var lastVisualOutline: ByteArray? = null
    private val lastScreenshotMs = AtomicLong(0L)
    private val lastUiChangeMs = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Monotonic epoch bumped on human touch, app switch, or rotation (JoyRide generation pattern). */
    val inputGeneration = AtomicLong(0L)

    /**
     * Phase 0.1 hard stop invariant: bumped on every Stop, Pause, user interrupt, ToolCallCancellation,
     * or new user command. Every gesture & node click re-checks [armedInstructionEpoch] immediately
     * before dispatching to Android and aborts if the epoch moved.
     */
    val instructionEpoch = AtomicLong(1L)
    private val armedInstructionEpoch = AtomicLong(-1L)

    fun bumpInstructionEpoch(): Long = instructionEpoch.incrementAndGet()

    fun armInstructionEpoch(epoch: Long) {
        armedInstructionEpoch.set(epoch)
    }

    fun clearArmedInstructionEpoch() {
        armedInstructionEpoch.set(-1L)
    }

    fun isEpochStillValid(): Boolean {
        val armed = armedInstructionEpoch.get()
        return armed < 0L || instructionEpoch.get() == armed
    }

    private val agentGestureInFlight = AtomicBoolean(false)
    private val lastAgentGestureEndUptimeMs = AtomicLong(0L)

    @Volatile
    private var lastForegroundPkg: String = ""

    @Volatile
    private var activeImePkg: String? = null

    @Volatile
    private var activeImeInputType: Int = 0

    private var annotationCanvas: ActionCanvasView? = null

    @Volatile
    var onScreenChanged: (() -> Unit)? = null

    @Volatile
    var onUserTouchInterrupt: (() -> Unit)? = null

    @Volatile
    var onScreenConfigChanged: ((Int, Int, Int) -> Unit)? = null

    @Volatile
    var gestureGuard: GestureGuard? = null

    @Volatile
    var showCursorEffects: Boolean = true

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        SessionBus.log("Accessibility service connected")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        inputGeneration.incrementAndGet()
        lastSnapshot = null
        lastSnapshotAtMs.set(0L)
        lastUiChangeMs.set(System.currentTimeMillis())
        val (w, h) = getScreenSize()
        onScreenConfigChanged?.invoke(w, h, resources.displayMetrics.densityDpi)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): InputMethod {
        return object : InputMethod(this) {
            override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
                super.onStartInput(attribute, restarting)
                activeImePkg = attribute.packageName
                activeImeInputType = attribute.inputType
                lastUiChangeMs.set(System.currentTimeMillis())
            }

            override fun onFinishInput() {
                super.onFinishInput()
                activeImePkg = null
                activeImeInputType = 0
                lastUiChangeMs.set(System.currentTimeMillis())
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // JoyRide pattern: immediately yield to the human user the instant they touch the screen.
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            val now = SystemClock.uptimeMillis()
            val ownTouch = agentGestureInFlight.get() || (now - lastAgentGestureEndUptimeMs.get() < 260L)
            if (!ownTouch) {
                inputGeneration.incrementAndGet()
                onUserTouchInterrupt?.invoke()
            }
            return
        }

        val pkg = event.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            lastUiChangeMs.set(System.currentTimeMillis())
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                if (lastForegroundPkg.isNotEmpty() && lastForegroundPkg != pkg) {
                    inputGeneration.incrementAndGet()
                    // JoyRide pattern: clear transient annotations/pills when switching apps
                    annotationCanvas?.clearTransientOnAppSwitch()
                }
                lastForegroundPkg = pkg
            }
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
            ) {
                onScreenChanged?.invoke()
            }
        }
    }

    override fun onInterrupt() {
        SessionBus.log("Accessibility service interrupted")
    }

    override fun onDestroy() {
        detachAnnotationCanvas()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun getLastUiChangeTimestamp(): Long = lastUiChangeMs.get()

    /** JoyRide safety guard: refuse automated input while locked, asleep, or on system permission dialogs. */
    fun checkInputAllowed(): String? {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) return "Phone is locked — unlock screen first."
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == false) return "Screen is off."
        val pkg = findNonSelfRoot()?.packageName?.toString()
        if (EditorGuard.isBlockedSystemPackage(pkg)) {
            return "Android system permission/installer dialog is focused — let the user tap it directly."
        }
        return null
    }

    // ---------------------------------------------------------------- overlay canvas

    /**
     * Attaches the full-screen virtual cursor & caption canvas via TYPE_ACCESSIBILITY_OVERLAY
     * (system-trusted + FLAG_NOT_TOUCHABLE + FLAG_KEEP_SCREEN_ON, modeled on JoyRide's SkydiveOverlays).
     */
    fun attachAnnotationCanvas() {
        mainHandler.post {
            if (annotationCanvas != null) return@post
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val canvas = ActionCanvasView(this)
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
                wm.addView(canvas, params)
                annotationCanvas = canvas
            } catch (e: Exception) {
                SessionBus.log("Annotation canvas attach skipped: ${e.message}")
            }
        }
    }

    fun detachAnnotationCanvas() {
        mainHandler.post {
            val canvas = annotationCanvas ?: return@post
            annotationCanvas = null
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeView(canvas)
            } catch (_: Exception) {
            }
        }
    }

    fun showTapEffect(xPx: Float, yPx: Float, label: String?) {
        if (showCursorEffects) annotationCanvas?.showTap(xPx, yPx, label)
    }

    fun showSwipeEffect(sx: Float, sy: Float, ex: Float, ey: Float) {
        if (showCursorEffects) annotationCanvas?.showSwipe(sx, sy, ex, ey)
    }

    fun showAnnotationEffect(xPx: Float, yPx: Float, label: String) {
        annotationCanvas?.showAnnotation(xPx, yPx, label)
    }

    fun showCaption(title: String, body: String, accentColor: Int) {
        annotationCanvas?.showCaption(title, body, accentColor)
    }

    fun clearCaption() {
        annotationCanvas?.clearCaption()
    }

    fun showMessagePill(text: String, colorName: String? = null, sizeName: String? = null) {
        annotationCanvas?.showMessagePill(text, colorName, sizeName)
    }

    fun clearMessagePill() {
        annotationCanvas?.clearMessagePill()
    }

    // ---------------------------------------------------------------- screen reading

    fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        // Matches Display.DEFAULT_DISPLAY screenshot pixels 1:1 (JoyRide & PhoneUse pattern)
        val bounds = wm.maximumWindowMetrics.bounds
        return bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
    }

    fun inspectScreenElements(forceRefresh: Boolean = false): ScreenElementsSnapshot {
        val (w, h) = getScreenSize()
        val uiTs = lastUiChangeMs.get()
        val gen = inputGeneration.get()
        val now = System.currentTimeMillis()
        val cached = lastSnapshot
        if (!forceRefresh && cached != null &&
            lastSnapshotUiTs.get() == uiTs &&
            lastSnapshotGen.get() == gen &&
            lastSnapshotW == w &&
            lastSnapshotH == h &&
            (now - lastSnapshotAtMs.get()) < 450L
        ) {
            return cached
        }
        val (targetRoot, stateContext) = resolveForegroundWindowAndContext(w, h)
        val snapshot = UiTreeExtractor.extract(targetRoot, w, h, stateContext)
        lastSnapshot = snapshot
        lastSnapshotUiTs.set(uiTs)
        lastSnapshotGen.set(gen)
        lastSnapshotW = w
        lastSnapshotH = h
        lastSnapshotAtMs.set(now)
        return snapshot
    }

    /** Phase 1.3: Ultra-fast depth-limited loading probe (0ms when cached snapshot is fresh). */
    fun quickLoadingProbe(): com.airdive.agent.core.LoadingDetector.LoadingSignal {
        val cached = lastSnapshot
        val now = System.currentTimeMillis()
        if (cached != null &&
            lastSnapshotUiTs.get() == lastUiChangeMs.get() &&
            lastSnapshotGen.get() == inputGeneration.get() &&
            (now - lastSnapshotAtMs.get()) < 450L
        ) {
            return com.airdive.agent.core.LoadingDetector.LoadingSignal(
                cached.stateContext.isLoading,
                cached.stateContext.loadingReason
            )
        }
        val (w, h) = getScreenSize()
        val root = findNonSelfRoot()
        return UiTreeExtractor.quickLoadingProbe(root, w, h)
    }

    fun latestSnapshot(): ScreenElementsSnapshot = lastSnapshot ?: inspectScreenElements()

    fun getLatestVisualOutline(): ByteArray? = lastVisualOutline

    fun getForegroundPackageName(): String =
        findNonSelfRoot()?.packageName?.toString().orEmpty()

    fun findElementById(id: Int): UiElement? = lastSnapshot?.elements?.firstOrNull { it.id == id }

    /** Phase 0.3: Resolves the real interactive element underneath normalized (x,y) so SafetyGuard inspects the true button label. */
    fun findElementAtNormalized(normX: Float, normY: Float): UiElement? {
        val snap = inspectScreenElements()
        val (w, h) = getScreenSize()
        val pt = CoordinateMapper.normToPixel(normX, normY, w, h)
        val hit = TargetResolver.snapPoint(pt.x, pt.y, toTargets(snap), w * 0.03f) ?: return null
        return snap.elements.firstOrNull { it.id == hit.id }
    }

    /** Phase 0.3: Finds a visible high-risk submit/send button on screen (used when press_key('enter') might send a message/payment). */
    fun findVisibleHighRiskActionLabel(): String? {
        val snap = inspectScreenElements()
        for (el in snap.elements) {
            if (!el.clickable || !el.enabled) continue
            val risk = com.airdive.agent.core.SafetyGuard.evaluate("tap_element", el.label)
            if (risk.requiresConfirmation) return el.label
        }
        return null
    }

    /**
     * Waits until the foreground app stops changing (no accessibility events for [quietMs]),
     * bounded by [maxMs]. Tuned to Mobile Dive's snappy ~150ms settle so fast taps never feel sluggish.
     */
    suspend fun awaitUiSettled(minMs: Long = 70L, quietMs: Long = 150L, maxMs: Long = 650L) {
        val start = System.currentTimeMillis()
        delay(minMs)
        while (System.currentTimeMillis() - start < maxMs) {
            val sinceChange = System.currentTimeMillis() - lastUiChangeMs.get()
            if (sinceChange >= quietMs) return
            delay(35L)
        }
    }

    /**
     * Patient human-like wait (0 API calls) using fast [quickLoadingProbe] (Phase 1.3): while the
     * foreground browser, app, or game reports an active loading indicator, waits calmly up to
     * [maxWaitMs] until loading finishes, then extracts one fresh snapshot.
     */
    suspend fun awaitLoadingComplete(
        maxWaitMs: Long = 8000L,
        pollMs: Long = 350L,
        onStillLoading: ((String) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): ScreenElementsSnapshot {
        var sig = quickLoadingProbe()
        if (!sig.isLoading) return inspectScreenElements()

        val start = System.currentTimeMillis()
        var announced = false
        while (System.currentTimeMillis() - start < maxWaitMs && !isCancelled()) {
            if (!announced) {
                announced = true
                onStillLoading?.invoke(sig.reason)
            }
            delay(pollMs)
            if (isCancelled()) break
            sig = quickLoadingProbe()
            if (!sig.isLoading) {
                awaitUiSettled(minMs = 180L, quietMs = 200L, maxMs = 600L)
                return inspectScreenElements(forceRefresh = true)
            }
        }
        return inspectScreenElements(forceRefresh = true)
    }

    private fun toTargets(snap: ScreenElementsSnapshot): List<TargetResolver.Target> =
        snap.elements.map {
            TargetResolver.Target(
                id = it.id,
                label = it.label,
                left = it.bounds.left,
                top = it.bounds.top,
                right = it.bounds.right,
                bottom = it.bounds.bottom,
                clickable = it.clickable,
                editable = it.editable
            )
        }

    fun findElementByText(query: String, preferEditable: Boolean = false): UiElement? {
        if (query.isBlank()) return null
        val snap = inspectScreenElements()
        val match = TargetResolver.bestTextMatch(query, toTargets(snap), preferEditable) ?: return null
        return snap.elements.firstOrNull { it.id == match.id }
    }

    /**
     * Fast local scan for persistent screen monitoring: inspects the live accessibility tree
     * once and returns the first visible clickable element matching any watched [targets].
     * Uses strict matching for short labels (e.g. "OK") so "Book" or "Look" never false-triggers.
     */
    fun findAnyElementByTexts(targets: List<String>): UiElement? {
        val cleaned = targets.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return null
        val snap = inspectScreenElements()
        val clickableEls = snap.elements.filter { it.clickable || it.editable }
        val pool = clickableEls.ifEmpty { snap.elements }
        for (target in cleaned) {
            val tLow = target.lowercase()
            // 1. Exact case-insensitive label match first
            pool.firstOrNull { it.label.trim().equals(tLow, ignoreCase = true) }?.let { return it }
            // 2. For short labels (<= 3 chars like "OK", "No"), require word boundary to avoid false hits
            if (tLow.length <= 3) {
                val boundary = Regex("""\b${Regex.escape(tLow)}\b""", RegexOption.IGNORE_CASE)
                pool.firstOrNull { boundary.containsMatchIn(it.label) }?.let { return it }
            } else {
                // 3. Multi-char label: use TargetResolver best match
                val match = TargetResolver.bestTextMatch(target, toTargets(snap), preferEditable = false)
                if (match != null) {
                    snap.elements.firstOrNull { it.id == match.id }?.let { return it }
                }
            }
        }
        return null
    }

    /**
     * Always resolves the real foreground APPLICATION window — never the SystemUI status bar,
     * navigation bar, soft keyboard, or AirDive's own overlay.
     */
    private fun findNonSelfRoot(): AccessibilityNodeInfo? {
        val (w, h) = getScreenSize()
        return resolveForegroundWindowAndContext(w, h).first
    }

    private fun resolveForegroundWindowAndContext(
        screenW: Int,
        screenH: Int
    ): Pair<AccessibilityNodeInfo?, ScreenStateContext> {
        val allWindows = windows.orEmpty()

        // Detect visible soft keyboard (IME) and where it starts vertically on screen
        val imeWindow = allWindows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        var keyboardVisible = false
        var keyboardTopNormY: Int? = null
        if (imeWindow != null) {
            val imeRect = Rect()
            imeWindow.getBoundsInScreen(imeRect)
            if (imeRect.height() > 60) {
                keyboardVisible = true
                keyboardTopNormY = ((imeRect.top.toFloat() / screenH) * 1000f).toInt().coerceIn(0, 1000)
            }
        }

        val appWindows = allWindows.mapNotNull { win ->
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@mapNotNull null
            val root = try { win.root } catch (_: Exception) { null } ?: return@mapNotNull null
            if (root.packageName?.toString() == packageName) return@mapNotNull null
            win to root
        }

        val focusedPair = appWindows.firstOrNull { it.first.isFocused }
            ?: appWindows.maxByOrNull { it.first.layer }

        if (focusedPair != null) {
            val (focusedWindow, focusedRoot) = focusedPair
            val winRect = Rect()
            focusedWindow.getBoundsInScreen(winRect)
            val stackedAboveAnotherApp = appWindows.size > 1 &&
                appWindows.any { it.first !== focusedWindow && it.first.layer < focusedWindow.layer }
            val narrowModal = winRect.width() in 1 until (screenW * 0.90f).toInt()
            val shortModal = !keyboardVisible && winRect.height() in 1 until (screenH * 0.80f).toInt()
            val isDialogOrOverlay = stackedAboveAnotherApp || narrowModal || shortModal
            val title = focusedWindow.title?.toString()?.trim().orEmpty()
            return focusedRoot to ScreenStateContext(
                windowTitle = title,
                isDialogOrOverlay = isDialogOrOverlay,
                keyboardVisible = keyboardVisible,
                keyboardTopNormY = keyboardTopNormY
            )
        }

        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() != packageName) {
            return active to ScreenStateContext(
                keyboardVisible = keyboardVisible,
                keyboardTopNormY = keyboardTopNormY
            )
        }
        return null to ScreenStateContext(
            keyboardVisible = keyboardVisible,
            keyboardTopNormY = keyboardTopNormY
        )
    }

    // ---------------------------------------------------------------- precise actions

    /**
     * Human-accurate element tap (JoyRide pattern):
     * 1. Dispatches a crisp 45ms real touch gesture at the exact visible center of the element's
     *    bounds — always hits the topmost visual button/tab/Compose/WebView target and NEVER
     *    accidentally triggers a parent card wrapper via ancestor walking.
     * 2. Only falls back to ACTION_CLICK on that exact node if the gesture was cancelled.
     */
    suspend fun clickElement(el: UiElement): ActionOutcome {
        if (!isEpochStillValid()) {
            return ActionOutcome(false, "Aborted stale tap (instruction epoch changed)", el, "aborted_epoch")
        }
        val cx = el.bounds.exactCenterX()
        val cy = el.bounds.exactCenterY()
        showTapEffect(cx, cy, el.label)
        val ok = dispatchTapPixels(cx, cy, 45L)
        if (ok) {
            return ActionOutcome(true, "Tapped \"${el.label}\"", el, "gesture")
        }
        if (!isEpochStillValid()) {
            return ActionOutcome(false, "Aborted stale node click (instruction epoch changed)", el, "aborted_epoch")
        }
        val node = el.node
        if (node != null && runCatching { node.refresh() }.getOrDefault(false) &&
            node.isClickable && node.isEnabled &&
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) {
            return ActionOutcome(true, "Clicked \"${el.label}\"", el, "node_click")
        }
        return ActionOutcome(false, "Tap on \"${el.label}\" failed", el, "gesture")
    }

    /**
     * Taps an element by the ID from screen_elements. If the ID went stale (screen changed and
     * the ID now points to something with a different label), re-resolves by the expected label.
     */
    suspend fun tapElementById(elementId: Int, expectedLabel: String?): ActionOutcome {
        var el = findElementById(elementId)
        if (el != null && !TargetResolver.labelsAgree(expectedLabel, el.label)) {
            el = null
        }
        if (el == null) {
            val fresh = inspectScreenElements()
            val byId = fresh.elements.firstOrNull { it.id == elementId }
            el = when {
                byId != null && TargetResolver.labelsAgree(expectedLabel, byId.label) -> byId
                !expectedLabel.isNullOrBlank() -> findElementByText(expectedLabel)
                else -> byId
            }
        }
        if (el == null) {
            return ActionOutcome(
                false,
                "Element #$elementId${expectedLabel?.let { " (\"$it\")" } ?: ""} is not on screen anymore. Use the fresh screen_elements."
            )
        }
        return clickElement(el)
    }

    suspend fun tapElementByText(query: String): ActionOutcome {
        val el = findElementByText(query)
            ?: return ActionOutcome(false, "No visible element matches \"$query\". Check screen_elements; scroll if it is off-screen.")
        return clickElement(el)
    }

    /**
     * Visual (x,y) tap: hits the exact normalized point cleanly, only snapping when the point
     * is directly inside a real button or within a tiny 1.5% edge margin (never hijacking a
     * neighboring toolbar/tab icon).
     */
    suspend fun tapPointSmart(normX: Float, normY: Float, label: String?): ActionOutcome {
        val (w, h) = getScreenSize()
        val pt = CoordinateMapper.normToPixel(normX, normY, w, h)
        val snap = inspectScreenElements()
        val radius = w * 0.015f
        val hit = TargetResolver.snapPoint(pt.x, pt.y, toTargets(snap), radius)
        if (hit != null) {
            val el = snap.elements.firstOrNull { it.id == hit.id }
            if (el != null) {
                val out = clickElement(el)
                return out.copy(detail = out.detail + " (at ${normX.toInt()},${normY.toInt()})")
            }
        }
        showTapEffect(pt.x, pt.y, label)
        val ok = dispatchTapPixels(pt.x, pt.y, 45L)
        val detail = if (ok) "Tapped (${normX.toInt()},${normY.toInt()})" else "Aborted (instruction interrupted)"
        return ActionOutcome(ok, detail, null, "gesture")
    }

    /** JoyRide-style crisp double tap (45ms tap + 60ms gap + 45ms tap). */
    suspend fun doubleTapNormalized(normX: Float, normY: Float, label: String? = null): ActionOutcome {
        val (w, h) = getScreenSize()
        val pt = CoordinateMapper.normToPixel(normX, normY, w, h)
        showTapEffect(pt.x, pt.y, label ?: "Double tap")
        val first = dispatchTapPixels(pt.x, pt.y, 45L)
        if (!first) return ActionOutcome(false, "Aborted (double-tap interrupted)", null, "gesture")
        delay(60L)
        showTapEffect(pt.x, pt.y, null)
        val second = dispatchTapPixels(pt.x, pt.y, 45L)
        val detail = if (second) "Double-tapped (${normX.toInt()},${normY.toInt()})" else "Aborted (double-tap interrupted)"
        return ActionOutcome(second, detail, null, "gesture")
    }

    /** Direct pixel tap at normalized (0..1000) coordinates without snapping to background nodes. */
    suspend fun tapNormalizedRaw(normX: Float, normY: Float, label: String? = null): ActionOutcome {
        val (w, h) = getScreenSize()
        val pt = CoordinateMapper.normToPixel(normX, normY, w, h)
        showTapEffect(pt.x, pt.y, label)
        val ok = dispatchTapPixels(pt.x, pt.y, 45L)
        val detail = if (ok) "Tapped (${normX.toInt()},${normY.toInt()})" else "Aborted (instruction interrupted)"
        return ActionOutcome(ok, detail, null, "gesture_raw")
    }

    suspend fun longPressNormalized(normX: Float, normY: Float, durationMs: Long = 600L): Boolean {
        val (w, h) = getScreenSize()
        val pt = CoordinateMapper.normToPixel(normX, normY, w, h)
        return dispatchTapPixels(pt.x, pt.y, durationMs.coerceIn(150L, 5000L))
    }

    suspend fun swipeNormalized(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 200L
    ): Boolean {
        val (w, h) = getScreenSize()
        val start = CoordinateMapper.normToPixel(startX, startY, w, h)
        val end = CoordinateMapper.normToPixel(endX, endY, w, h)
        return dispatchSwipePixels(start.x, start.y, end.x, end.y, durationMs.coerceIn(50L, 3000L))
    }

    /**
     * Rapid same-screen multi-tap sequence (e.g. calculator/keypad entry), aborting immediately
     * if the user touches the screen or the foreground app switches mid-sequence.
     */
    suspend fun tapSequence(points: List<Pair<Float, Float>>, label: String? = null): ActionOutcome {
        if (points.isEmpty()) return ActionOutcome(false, "No tap points provided")
        val (w, h) = getScreenSize()
        val startGen = inputGeneration.get()
        var done = 0
        for ((idx, pair) in points.take(12).withIndex()) {
            if (idx > 0 && inputGeneration.get() != startGen) {
                return ActionOutcome(false, "Stopped after $done taps because screen/app changed or user touched screen")
            }
            val pt = CoordinateMapper.normToPixel(pair.first, pair.second, w, h)
            showTapEffect(pt.x, pt.y, if (idx == 0) label else null)
            val ok = dispatchTapPixels(pt.x, pt.y, 45L)
            if (!ok) {
                return ActionOutcome(false, "Tap sequence failed at step ${idx + 1} (completed $done)")
            }
            done++
            if (idx + 1 < points.size) delay(70L)
        }
        return ActionOutcome(true, "Completed $done taps${label?.let { " ($it)" } ?: ""}", null, "gesture_seq")
    }

    /**
     * Human-accurate scrolling:
     * 1. Supports optional `amount` ("little" ~15%, "normal" ~44%, "page" ~70%) and optional
     *    normalized `(anchorNormX, anchorNormY)` to scroll a specific bottom sheet or inner pane.
     * 2. Performs a real finger swipe FIRST (expanding Material BottomSheetDialogs reliably),
     *    falling back to AccessibilityNodeInfo ACTION_SCROLL_* only if the gesture fails.
     */
    suspend fun scrollDirection(
        direction: String,
        amount: String = "normal",
        anchorNormX: Float? = null,
        anchorNormY: Float? = null
    ): Pair<Boolean, CoordinateMapper.SwipePixels> {
        val (w, h) = getScreenSize()
        val root = findNonSelfRoot()
        val scroller = root?.let { findLargestScrollable(it) }
        val swipe = computeSmartScrollSwipe(direction, amount, anchorNormX, anchorNormY, w, h, scroller, root)

        val durMs = when (amount.lowercase().trim()) {
            "little" -> 180L
            "page" -> 300L
            else -> 240L
        }
        val gestured = dispatchSwipePixels(swipe.startX, swipe.startY, swipe.endX, swipe.endY, durMs)
        if (gestured) {
            return true to swipe
        }

        if (scroller != null) {
            val action = when (direction.lowercase()) {
                "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
                "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
                "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
                else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
            }
            val generic = if (direction.lowercase() in setOf("down", "right")) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (scroller.performAction(action.id) || scroller.performAction(generic)) {
                return true to swipe
            }
        }
        return false to swipe
    }

    private fun computeSmartScrollSwipe(
        direction: String,
        amount: String,
        anchorNormX: Float?,
        anchorNormY: Float?,
        screenW: Int,
        screenH: Int,
        scroller: AccessibilityNodeInfo?,
        root: AccessibilityNodeInfo?
    ): CoordinateMapper.SwipePixels {
        val travelFrac = when (amount.lowercase().trim()) {
            "little" -> 0.16f
            "page" -> 0.68f
            else -> 0.42f
        }

        // If Gemini passed explicit (x, y) anchor coordinates inside a specific sheet/list, honor them directly
        if (anchorNormX != null && anchorNormY != null) {
            val ax = CoordinateMapper.normToPixel(anchorNormX, anchorNormY, screenW, screenH).x
                .coerceIn(screenW * 0.10f, screenW * 0.90f)
            val ay = CoordinateMapper.normToPixel(anchorNormX, anchorNormY, screenW, screenH).y
                .coerceIn(screenH * 0.16f, screenH * 0.88f)
            val halfV = (screenH * travelFrac * 0.5f).coerceAtLeast(85f)
            val halfH = (screenW * travelFrac * 0.5f).coerceAtLeast(85f)
            return when (direction.lowercase().trim()) {
                "down" -> {
                    val sy = (ay + halfV).coerceIn(screenH * 0.25f, screenH * 0.89f)
                    val ey = (sy - halfV * 2f).coerceIn(screenH * 0.13f, sy - 95f)
                    CoordinateMapper.SwipePixels(ax, sy, ax, ey)
                }
                "up" -> {
                    val sy = (ay - halfV).coerceIn(screenH * 0.15f, screenH * 0.76f)
                    val ey = (sy + halfV * 2f).coerceIn(sy + 95f, screenH * 0.89f)
                    CoordinateMapper.SwipePixels(ax, sy, ax, ey)
                }
                "left" -> {
                    val sx = (ax + halfH).coerceIn(screenW * 0.24f, screenW * 0.91f)
                    val ex = (sx - halfH * 2f).coerceIn(screenW * 0.09f, sx - 90f)
                    CoordinateMapper.SwipePixels(sx, ay, ex, ay)
                }
                "right" -> {
                    val sx = (ax - halfH).coerceIn(screenW * 0.09f, screenW * 0.76f)
                    val ex = (sx + halfH * 2f).coerceIn(sx + 90f, screenW * 0.91f)
                    CoordinateMapper.SwipePixels(sx, ay, ex, ay)
                }
                else -> CoordinateMapper.scrollSwipePixels(direction, screenW, screenH)
            }
        }

        val fallback = CoordinateMapper.scrollSwipePixels(direction, screenW, screenH)
        val screenRect = Rect(0, 0, screenW, screenH)
        val targetRect = Rect()
        val hasBounds = when {
            scroller != null -> {
                scroller.getBoundsInScreen(targetRect)
                targetRect.intersect(screenRect) &&
                    targetRect.width() >= (screenW * 0.30f).toInt() &&
                    targetRect.height() >= (screenH * 0.16f).toInt()
            }
            root != null -> {
                root.getBoundsInScreen(targetRect)
                targetRect.intersect(screenRect) &&
                    targetRect.width() >= (screenW * 0.30f).toInt() &&
                    targetRect.height() >= (screenH * 0.16f).toInt()
            }
            else -> false
        }
        if (!hasBounds) return fallback

        val cx = targetRect.exactCenterX().coerceIn(screenW * 0.12f, screenW * 0.88f)
        val cy = targetRect.exactCenterY().coerceIn(screenH * 0.15f, screenH * 0.88f)
        val boxH = targetRect.height().toFloat()
        val boxW = targetRect.width().toFloat()

        return when (direction.lowercase().trim()) {
            "down" -> {
                val startY = (targetRect.bottom - boxH * 0.18f).coerceIn(screenH * 0.25f, screenH * 0.88f)
                val idealEndY = minOf(targetRect.top + boxH * 0.15f, startY - screenH * travelFrac)
                val endY = idealEndY.coerceIn(screenH * 0.14f, startY - 100f)
                CoordinateMapper.SwipePixels(cx, startY, cx, endY)
            }
            "up" -> {
                val startY = (targetRect.top + boxH * 0.18f).coerceIn(screenH * 0.16f, screenH * 0.75f)
                val endY = (startY + maxOf(boxH * 0.55f, screenH * travelFrac)).coerceIn(startY + 100f, screenH * 0.88f)
                CoordinateMapper.SwipePixels(cx, startY, cx, endY)
            }
            "left" -> {
                val startX = (targetRect.right - boxW * 0.15f).coerceIn(screenW * 0.25f, screenW * 0.90f)
                val endX = (startX - screenW * travelFrac).coerceIn(screenW * 0.10f, startX - 95f)
                CoordinateMapper.SwipePixels(startX, cy, endX, cy)
            }
            "right" -> {
                val startX = (targetRect.left + boxW * 0.15f).coerceIn(screenW * 0.10f, screenW * 0.75f)
                val endX = (startX + screenW * travelFrac).coerceIn(startX + 95f, screenW * 0.90f)
                CoordinateMapper.SwipePixels(startX, cy, endX, cy)
            }
            else -> fallback
        }
    }

    private fun findLargestScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var steps = 0
        val r = android.graphics.Rect()
        while (queue.isNotEmpty() && steps < 800) {
            steps++
            val cur = queue.removeFirst()
            if (cur.isScrollable && cur.isVisibleToUser) {
                cur.getBoundsInScreen(r)
                val area = r.width().toLong() * r.height().toLong()
                if (area > bestArea) {
                    bestArea = area
                    best = cur
                }
            }
            for (i in 0 until cur.childCount) cur.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    /**
     * JoyRide-grade text entry:
     * 1. Refuses password / sensitive fields automatically (security guard).
     * 2. On Android 13+ (API 33+), uses the live Accessibility InputMethod's InputConnection directly
     *    (`commitText`, `selectAll` + `KEYCODE_DEL`, and real `performEditorAction` / `KEYCODE_ENTER`),
     *    which works across Compose, GitHub search bars, WebViews, Flutter, and custom editors.
     * 3. Falls back cleanly to ACTION_SET_TEXT + ACTION_IME_ENTER (and clipboard paste as last resort)
     *    on Android 11–12 or editors without an active IME connection.
     */
    /** Set only by the session service while entering a user-saved secret (their own PIN). */
    @Volatile var allowSensitiveTyping: Boolean = false

    /** Taps each character of [secret] on an on-screen keypad (digits matched by label). */
    suspend fun tapSecretKeypad(secret: String): Boolean {
        for (ch in secret) {
            val el = findElementByText(ch.toString()) ?: run {
                awaitUiSettled(minMs = 80L, quietMs = 150L, maxMs = 400L)
                findElementByText(ch.toString())
            } ?: return false
            if (!clickElement(el).ok) return false
            delay(90L)
        }
        return true
    }

    fun typeText(
        text: String,
        clearFirst: Boolean = true,
        pressEnter: Boolean = false,
        target: AccessibilityNodeInfo? = null
    ): Boolean {
        if (text.isEmpty() || text.length > 8192) return false

        val node = target?.takeIf { it.isEditable } ?: run {
            findNonSelfRoot()?.let { findFocusedOrEditableNode(it) }
        }
        if (node != null && !allowSensitiveTyping && (node.isPassword || EditorGuard.isSensitiveInputType(node.inputType))) {
            SessionBus.log("Blocked typing into password/sensitive field")
            return false
        }
        if (!allowSensitiveTyping && EditorGuard.isSensitiveInputType(activeImeInputType)) {
            SessionBus.log("Blocked typing into sensitive IME field")
            return false
        }

        // Path 1: Android 13+ direct Accessibility InputConnection (JoyRide SkydiveEditor pattern)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val ime = inputMethod
            val info = ime?.currentInputEditorInfo
            val conn = if (info != null && ime.currentInputStarted) ime.currentInputConnection else null
            if (conn != null && info != null && (allowSensitiveTyping || !EditorGuard.isSensitiveInputType(info.inputType))) {
                val nodePkg = node?.packageName?.toString()
                if (nodePkg == null || info.packageName == nodePkg) {
                    try {
                        if (clearFirst) {
                            val hasExisting = node == null ||
                                (!node.isShowingHintText && !node.text.isNullOrEmpty())
                            if (hasExisting) {
                                conn.performContextMenuAction(android.R.id.selectAll)
                                sendImeKey(conn, KeyEvent.KEYCODE_DEL)
                            }
                        }
                        conn.commitText(text, 1, null)
                        if (pressEnter) {
                            val imeAction = EditorGuard.resolveImeSubmitAction(info.imeOptions)
                            if (imeAction != null) {
                                conn.performEditorAction(imeAction)
                            } else {
                                sendImeKey(conn, KeyEvent.KEYCODE_ENTER)
                            }
                        }
                        return true
                    } catch (_: Exception) {
                        // Fall through to node-based ACTION_SET_TEXT
                    }
                }
            }
        }

        // Path 2: AccessibilityNodeInfo fallback (Android 11–12 or non-IME editors)
        if (node == null) return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val finalText = if (clearFirst) text else existing + text

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
        }
        var ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        if (!ok) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AirDive", finalText))
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {
            }
        }

        if (ok && pressEnter) {
            val entered = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            if (!entered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pressEditorKey("enter")
            }
        }
        return ok
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun sendImeKey(
        conn: android.accessibilityservice.InputMethod.AccessibilityInputConnection,
        keyCode: Int,
        metaState: Int = 0
    ) {
        val now = SystemClock.uptimeMillis()
        conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState))
        conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState))
    }

    /** Sends an editor key (enter, backspace, delete, select_all, tab) via Android 13+ IME or node actions. */
    fun pressEditorKey(keyName: String): Boolean {
        val k = keyName.lowercase().trim().removePrefix("keycode_")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val ime = inputMethod
            val info = ime?.currentInputEditorInfo
            val conn = if (info != null && ime.currentInputStarted) ime.currentInputConnection else null
            if (conn != null && info != null && (allowSensitiveTyping || !EditorGuard.isSensitiveInputType(info.inputType))) {
                return when (k) {
                    "enter", "return", "search", "go", "done", "submit", "numpad_enter" -> {
                        val action = EditorGuard.resolveImeSubmitAction(info.imeOptions)
                        if (action != null) conn.performEditorAction(action)
                        else sendImeKey(conn, KeyEvent.KEYCODE_ENTER)
                        true
                    }
                    "backspace", "del" -> { sendImeKey(conn, KeyEvent.KEYCODE_DEL); true }
                    "delete", "forward_del" -> { sendImeKey(conn, KeyEvent.KEYCODE_FORWARD_DEL); true }
                    "select_all", "ctrl+a" -> { conn.performContextMenuAction(android.R.id.selectAll); true }
                    "tab" -> {
                        val action = EditorGuard.resolveTabNavigationAction(info.imeOptions) ?: return false
                        conn.performEditorAction(action)
                        true
                    }
                    else -> false
                }
            }
        }
        val root = findNonSelfRoot() ?: return false
        val focused = findFocusedOrEditableNode(root) ?: return false
        return when (k) {
            "enter", "return", "search", "go", "done", "submit", "numpad_enter" ->
                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            "select_all", "ctrl+a" -> {
                val len = if (focused.isShowingHintText) 0 else focused.text?.length ?: 0
                if (len == 0) false else focused.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                    }
                )
            }
            else -> false
        }
    }

    /**
     * Compound action: resolve the search/input target, focus it precisely, type, and submit.
     * Handles both "field is already visible" and Chrome's NTP fake search box -> real top omnibox
     * transition by re-querying the live focused editable node after tapping and verifying text entry.
     */
    suspend fun tapAndType(
        targetLabelOrNull: String?,
        elementId: Int?,
        text: String,
        pressEnter: Boolean = true
    ): ActionOutcome {
        val snap = inspectScreenElements()
        var target: UiElement? = null
        if (elementId != null && elementId > 0) {
            target = snap.elements.firstOrNull { it.id == elementId }
                ?.takeIf { TargetResolver.labelsAgree(targetLabelOrNull, it.label) }
        }
        if (target == null && !targetLabelOrNull.isNullOrBlank()) {
            target = findElementByText(targetLabelOrNull, preferEditable = true)
        }
        if (target == null) {
            target = latestSnapshot().elements.filter { it.editable }.singleOrNull()
        }

        if (target != null && target.editable) {
            val cx = target.bounds.exactCenterX()
            val cy = target.bounds.exactCenterY()
            showTapEffect(cx, cy, target.label)
            dispatchTapPixels(cx, cy, 45L)
            // Wait up to 550ms for IME or a replacement real EditText (e.g. Chrome NTP -> top omnibox)
            val focusDeadline = System.currentTimeMillis() + 550L
            var liveField: AccessibilityNodeInfo? = null
            while (System.currentTimeMillis() < focusDeadline) {
                delay(75L)
                val root = findNonSelfRoot()
                val focused = root?.let { findFocusedOrEditableNode(it) }
                val imeReady = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    inputMethod?.currentInputStarted == true &&
                    inputMethod?.currentInputConnection != null
                if (focused != null && (focused.isFocused || imeReady)) {
                    liveField = focused
                    if (imeReady) break
                }
            }
            val fieldToUse = liveField ?: findNonSelfRoot()?.let { findFocusedOrEditableNode(it) } ?: target.node
            var typed = typeText(text, clearFirst = true, pressEnter = false, target = fieldToUse)

            // Verify non-secret text actually landed in the live focused field (catches Chrome fake NTP box!)
            if (typed && !allowSensitiveTyping) {
                delay(110L)
                val verifyNode = findNonSelfRoot()?.let { findFocusedOrEditableNode(it) }
                val currentText = if (verifyNode == null || verifyNode.isShowingHintText) "" else verifyNode.text?.toString().orEmpty()
                if (verifyNode != null && currentText.isBlank()) {
                    typed = typeText(text, clearFirst = true, pressEnter = false, target = verifyNode)
                }
            }
            if (typed) {
                if (pressEnter) {
                    delay(80L)
                    pressEditorKey("enter")
                }
                return ActionOutcome(true, "Typed \"$text\" into \"${target.label}\"${if (pressEnter) " and submitted" else ""}", target, "ime_or_set_text")
            }
        } else if (target != null) {
            // Search icon / button: open it, then wait for the input field or IME connection to appear
            clickElement(target)
            val deadline = System.currentTimeMillis() + 1800L
            while (System.currentTimeMillis() < deadline) {
                awaitUiSettled(minMs = 80L, quietMs = 150L, maxMs = 550L)
                val root = findNonSelfRoot()
                val field = root?.let { findFocusedOrEditableNode(it) }
                val imeReady = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    inputMethod?.currentInputStarted == true &&
                    inputMethod?.currentInputConnection != null
                if ((field != null || imeReady) &&
                    typeText(text, clearFirst = true, pressEnter = false, target = field)
                ) {
                    if (pressEnter) {
                        delay(80L)
                        pressEditorKey("enter")
                    }
                    return ActionOutcome(true, "Opened \"${target.label}\", typed \"$text\"${if (pressEnter) " and submitted" else ""}", target, "ime_or_set_text")
                }
            }
            return ActionOutcome(false, "Tapped \"${target.label}\" but no text field appeared. Look at screen_elements for a [field].", target)
        }

        if (typeText(text, clearFirst = true, pressEnter = false)) {
            if (pressEnter) {
                delay(80L)
                pressEditorKey("enter")
            }
            return ActionOutcome(true, "Typed \"$text\" into the focused field${if (pressEnter) " and submitted" else ""}", null, "ime_or_set_text")
        }
        return ActionOutcome(false, "No text field found. Tap the search icon first (it is usually a magnifier [tap] element).")
    }

    fun pressSystemKey(key: String): Boolean {
        val k = key.lowercase().trim().removePrefix("keycode_")
        if (k in setOf("enter", "return", "search", "go", "done", "submit", "numpad_enter", "backspace", "del", "delete", "forward_del", "select_all", "ctrl+a", "tab")) {
            return pressEditorKey(k)
        }
        if (k == "app_drawer" || k == "spotlight") {
            return try {
                val home = packageManager.resolveActivity(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                    0
                )
                val pkg = home?.activityInfo?.packageName
                val intent = Intent(Intent.ACTION_ALL_APPS).apply {
                    if (!pkg.isNullOrBlank()) setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                true
            } catch (_: Exception) {
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }
        val action = when (k) {
            "back", "esc", "escape" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "app_switch" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "screenshot", "take_screenshot", "sysrq" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            "lock_screen", "lock" -> GLOBAL_ACTION_LOCK_SCREEN
            "power_menu", "power" -> GLOBAL_ACTION_POWER_DIALOG
            "split_screen" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            "close_shade" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
            } else {
                GLOBAL_ACTION_BACK
            }
            else -> return false
        }
        return performGlobalAction(action)
    }

    /** Triggers Android's native system screenshot (saves directly to Gallery / Screenshots). */
    fun takeSystemScreenshot(): Boolean = performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)

    /** Runs a global Android system action (lock_screen, power_menu, quick_settings, notifications, close_shade, split_screen). */
    fun performSystemGlobal(actionName: String): Boolean = pressSystemKey(actionName)

    fun openUrl(url: String): Pair<Boolean, String> {
        val clean = url.trim().let {
            if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it"
        }
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(clean)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true to "Opened URL: $clean"
        } catch (e: Exception) {
            false to "Failed to open URL '$clean': ${e.message}"
        }
    }

    suspend fun openAppByName(query: String): Pair<Boolean, String> {
        val q = query.trim()
        if (q.isEmpty()) return false to "Empty app name"

        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val candidates = apps.map { info ->
            AppMatcher.InstalledApp(
                label = info.loadLabel(pm).toString(),
                packageName = info.activityInfo.packageName
            )
        }
        val matched = AppMatcher.findBestMatch(q, candidates)
            ?: return false to "Could not find installed app matching '$query'"

        val targetPkg = matched.packageName
        val label = matched.label
        // If speculative pre-launch (or user) already opened this app, return immediately with zero flicker!
        if (getForegroundPackageName() == targetPkg) {
            return true to "$label is already open"
        }

        val launchIntent = pm.getLaunchIntentForPackage(targetPkg)
            ?: return false to "App '$label' has no launchable activity"

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            startActivity(launchIntent)
            // Wait patiently until the app is in front AND past splash/loading screens
            val deadline = System.currentTimeMillis() + 5500L
            var inFrontSinceMs = 0L
            while (System.currentTimeMillis() < deadline) {
                awaitUiSettled(minMs = 120L, quietMs = 180L, maxMs = 600L)
                val snap = inspectScreenElements()
                if (snap.packageName == targetPkg) {
                    if (inFrontSinceMs == 0L) inFrontSinceMs = System.currentTimeMillis()
                    val interactiveCount = snap.elements.count { it.interactive }
                    if (!snap.stateContext.isLoading && interactiveCount >= 2) {
                        return true to "Opened $label and it is ready"
                    }
                    // For OpenGL/Unity games with 0-1 accessibility nodes, allow at least 2.5s of splash/boot
                    // before returning so AirDive doesn't immediately tap a boot logo.
                    if (!snap.stateContext.isLoading && interactiveCount <= 1 &&
                        System.currentTimeMillis() - inFrontSinceMs >= 2600L
                    ) {
                        return true to "Opened $label (game/canvas booting — check screenshot and wait() if still loading)"
                    }
                }
            }
            true to "Opened $label (still loading — call wait() until content/menu appears)"
        } catch (e: Exception) {
            false to "Failed to open $label: ${e.message}"
        }
    }

    // ---------------------------------------------------------------- screenshots

    private val markBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FFE60A")
    }
    private val markFieldBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#5AC8FA")
    }
    private val markBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
        color = Color.argb(150, 255, 230, 10)
    }
    private val markTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        isFakeBoldText = true
    }

    /**
     * Captures a crisp, unobstructed 540px short-edge screenshot (~25–35 KB for fast 4G delivery,
     * no cluttered yellow boxes covering icons) and updates the lightweight 48x96 visual outline
     * for pixel-accurate `screen_changed` detection even inside WebViews/Flutter/canvas apps.
     */
    data class CapturedScreenFrame(
        val jpegBase64: String?,
        val visualOutline: ByteArray?,
        val bitmapCopy: Bitmap? = null
    )

    private val sensitiveMaskPaint = Paint().apply {
        color = Color.parseColor("#111114")
        style = Paint.Style.FILL
    }

    suspend fun captureScreenJpegBase64(
        shortEdgePx: Int = 540,
        jpegQuality: Int = 60,
        waitIfThrottled: Boolean = false,
        drawMarks: Boolean = false
    ): String? = captureScreenFrame(
        shortEdgePx = shortEdgePx,
        jpegQuality = jpegQuality,
        waitIfThrottled = waitIfThrottled,
        drawMarks = drawMarks,
        encodeJpeg = true,
        keepBitmap = false
    )?.jpegBase64

    /**
     * Captures a crisp 540px short-edge screenshot with:
     * - Phase 1.5 sensitive-field masking (password/PIN boxes painted dark before upload)
     * - Phase 2.3 optional direct Bitmap passthrough for zero-redecode OCR
     * - Phase 2.4 fast bulk `getPixels()` luma outline
     */
    suspend fun captureScreenFrame(
        shortEdgePx: Int = 540,
        jpegQuality: Int = 60,
        waitIfThrottled: Boolean = false,
        drawMarks: Boolean = false,
        encodeJpeg: Boolean = true,
        keepBitmap: Boolean = false,
        sensitiveRects: List<Rect> = emptyList()
    ): CapturedScreenFrame? {
        val now = System.currentTimeMillis()
        val elapsed = now - lastScreenshotMs.get()
        if (elapsed < 1030L) {
            if (!waitIfThrottled) return null
            delay(1050L - elapsed)
        }

        val bmpDeferred = CompletableDeferred<Bitmap?>()
        try {
            lastScreenshotMs.set(System.currentTimeMillis())
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                Dispatchers.Default.asExecutor(),
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hwBuf = screenshot.hardwareBuffer
                        try {
                            val hwBmp = Bitmap.wrapHardwareBuffer(hwBuf, screenshot.colorSpace)
                            bmpDeferred.complete(hwBmp?.copy(Bitmap.Config.ARGB_8888, true).also { hwBmp?.recycle() })
                        } catch (_: Exception) {
                            bmpDeferred.complete(null)
                        } finally {
                            try {
                                hwBuf.close()
                            } catch (_: Exception) {
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        bmpDeferred.complete(null)
                    }
                }
            )
        } catch (_: Exception) {
            bmpDeferred.complete(null)
        }

        val softBmp = withTimeoutOrNull(2800L) { bmpDeferred.await() } ?: return null

        return withContext(Dispatchers.Default) {
            var drawable: Bitmap? = null
            try {
                val (screenW, screenH) = getScreenSize()
                val (targetW, targetH) = EditorGuard.captureDimensions(softBmp.width, softBmp.height, shortEdgePx)
                val scaled = if (softBmp.width != targetW || softBmp.height != targetH) {
                    Bitmap.createScaledBitmap(softBmp, targetW, targetH, true).also { softBmp.recycle() }
                } else {
                    softBmp
                }
                drawable = if (scaled.isMutable) scaled else scaled.copy(Bitmap.Config.ARGB_8888, true).also { scaled.recycle() }

                val outline = com.airdive.agent.screen.LiveScreenStreamEngine.extractOutlineBulk(drawable)
                lastVisualOutline = outline

                // Phase 1.5: Mask password/PIN fields before JPEG encoding or OCR
                val rectsToMask = sensitiveRects.ifEmpty { lastSnapshot?.stateContext?.sensitiveRects.orEmpty() }
                if (rectsToMask.isNotEmpty()) {
                    com.airdive.agent.screen.LiveScreenStreamEngine.maskSensitiveRegions(
                        drawable, rectsToMask, screenW, screenH, sensitiveMaskPaint
                    )
                }

                if (drawMarks) {
                    val snap = inspectScreenElements()
                    drawSetOfMarks(drawable, snap, drawable.width.toFloat() / screenW.toFloat())
                }

                val b64 = if (encodeJpeg) {
                    val out = ByteArrayOutputStream()
                    drawable.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                    Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                } else null

                val returnedBmp = if (keepBitmap) {
                    val pass = drawable
                    drawable = null // caller takes ownership
                    pass
                } else null

                CapturedScreenFrame(b64, outline, returnedBmp)
            } catch (_: Exception) {
                null
            } finally {
                drawable?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    private fun drawSetOfMarks(bmp: Bitmap, snap: ScreenElementsSnapshot, scale: Float) {
        val canvas = Canvas(bmp)
        markTextPaint.textSize = (bmp.width / 42f).coerceIn(11f, 17f)
        val padH = markTextPaint.textSize * 0.28f
        val tagH = markTextPaint.textSize * 1.18f
        for (el in snap.elements) {
            if (!el.interactive) continue
            val l = el.bounds.left * scale
            val t = el.bounds.top * scale
            val r = el.bounds.right * scale
            val b = el.bounds.bottom * scale
            canvas.drawRect(l, t, r, b, markBoxPaint)
            val txt = el.id.toString()
            val tw = markTextPaint.measureText(txt)
            val tag = RectF(l, t, l + tw + padH * 2, t + tagH)
            canvas.drawRoundRect(tag, 3f, 3f, if (el.editable) markFieldBgPaint else markBgPaint)
            canvas.drawText(txt, l + padH, t + tagH - markTextPaint.textSize * 0.26f, markTextPaint)
        }
    }

    // ---------------------------------------------------------------- gestures

    private suspend fun dispatchTapPixels(x: Float, y: Float, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture, x, y)
    }

    private suspend fun dispatchSwipePixels(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture, startX, startY)
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription, x: Float, y: Float): Boolean {
        // Phase 0.1 hard invariant: NEVER dispatch a gesture if Stop/interrupt bumped the epoch!
        if (!isEpochStillValid()) return false
        val guard = gestureGuard
        // Wait until the HUD is truly non-touchable and out of the way before injecting
        guard?.beforeAgentGesture(x, y)
        if (!isEpochStillValid()) {
            guard?.afterAgentGesture()
            return false
        }
        agentGestureInFlight.set(true)
        return try {
            val deferred = CompletableDeferred<Boolean>()
            val started = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        deferred.complete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        deferred.complete(false)
                    }
                },
                null
            )
            if (!started) false else (withTimeoutOrNull(3000L) { deferred.await() } ?: false)
        } finally {
            lastAgentGestureEndUptimeMs.set(SystemClock.uptimeMillis())
            agentGestureInFlight.set(false)
            guard?.afterAgentGesture()
        }
    }

    private fun findFocusedOrEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { focused ->
            if (focused.isEditable) return focused
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var steps = 0
        while (queue.isNotEmpty() && steps < 1200) {
            steps++
            val cur = queue.removeFirst()
            if (cur.isEditable && cur.isVisibleToUser) return cur
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    companion object {
        @Volatile
        var instance: AirDiveAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}
