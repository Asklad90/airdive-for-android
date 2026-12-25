package com.airdive.agent.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.airdive.agent.R
import com.airdive.agent.accessibility.GestureGuard
import com.airdive.agent.core.SessionSnapshot
import com.airdive.agent.core.SessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * Manages the single compact 3D floating Antigravity orb on the side edge of the screen.
 *
 * Key Skydive behaviors:
 * - Parks cleanly on the right side edge (never over top search bars or bottom keyboards).
 * - Smooth drag-anywhere with automatic left/right edge snap.
 * - Tap the 3D orb to toggle the compact 4-button control strip (Mute / Type / Pause / Stop).
 * - Supports instant `setGhostTouchThrough(true)` while AirDive executes taps so the orb can
 *   NEVER intercept AirDive's own gestures even if parked directly over a target button.
 */
class OverlayHudController(
    private val context: Context,
    private val onToggleMute: () -> Unit,
    private val onTogglePause: () -> Unit,
    private val onSendText: (String) -> Unit,
    private val onStopSession: () -> Unit
) : GestureGuard {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var agentGestureActive = false

    @Volatile
    private var lastAgentGestureEndMs = 0L

    private var hudView: View? = null
    private var hudParams: WindowManager.LayoutParams? = null

    private var orbView: FloatingOrbView? = null
    private var menuCard: LinearLayout? = null
    private var muteBtn: ImageView? = null
    private var pauseBtn: ImageView? = null
    private var textRow: LinearLayout? = null
    private var textInput: EditText? = null
    private var confirmRow: LinearLayout? = null
    private var confirmText: TextView? = null

    private var isMenuOpen = false

    @Volatile
    private var pendingConfirm: CompletableDeferred<Boolean>? = null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (!canDrawOverlays()) return
        mainHandler.post {
            if (hudView != null) return@post

            val bounds = windowManager.maximumWindowMetrics.bounds
            val screenW = bounds.width().coerceAtLeast(1)
            val screenH = bounds.height().coerceAtLeast(1)
            val density = context.resources.displayMetrics.density
            val orbPx = (60 * density).toInt()
            val edgeMargin = (10 * density).toInt()

            val root = LayoutInflater.from(context).inflate(R.layout.overlay_hud, null)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                // Park cleanly on right edge, lower-middle — clear of top search bars & bottom keyboards
                gravity = Gravity.TOP or Gravity.START
                x = (screenW - orbPx - edgeMargin).coerceAtLeast(0)
                y = (screenH * 0.62f).toInt()
            }

            orbView = root.findViewById(R.id.hudOrbView)
            menuCard = root.findViewById(R.id.hudMenuCard)
            muteBtn = root.findViewById(R.id.btnHudMute)
            pauseBtn = root.findViewById(R.id.btnHudPause)
            textRow = root.findViewById(R.id.hudTextRow)
            textInput = root.findViewById(R.id.hudTextInput)
            confirmRow = root.findViewById(R.id.hudConfirmRow)
            confirmText = root.findViewById(R.id.hudConfirmText)

            muteBtn?.setOnClickListener {
                if (isAgentEcho()) return@setOnClickListener
                onToggleMute()
                closeMenu()
            }
            pauseBtn?.setOnClickListener {
                if (isAgentEcho()) return@setOnClickListener
                onTogglePause()
                closeMenu()
            }
            root.findViewById<View>(R.id.btnHudStop)?.setOnClickListener {
                if (isAgentEcho()) return@setOnClickListener
                onStopSession()
            }
            root.findViewById<View>(R.id.btnHudType)?.setOnClickListener {
                toggleTextInput()
            }
            root.findViewById<View>(R.id.btnHudSend)?.setOnClickListener {
                submitTextInput()
            }
            textInput?.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitTextInput()
                    true
                } else {
                    false
                }
            }

            root.findViewById<View>(R.id.btnHudAllow)?.setOnClickListener {
                resolveConfirmation(true)
            }
            root.findViewById<View>(R.id.btnHudDeny)?.setOnClickListener {
                resolveConfirmation(false)
            }

            // Close mini menu or text bar whenever user taps outside the orb
            root.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_OUTSIDE) {
                    if (textRow?.visibility == View.VISIBLE) closeTextInput()
                    if (isMenuOpen) closeMenu()
                }
                false
            }

            // Smooth drag-anywhere + edge snap + clean tap detection on the 3D orb
            var initialX = 0
            var initialY = 0
            var touchX = 0f
            var touchY = 0f
            var moved = false
            orbView?.setOnTouchListener { _, event ->
                val curWidth = root.width.coerceAtLeast(orbPx)
                val curHeight = root.height.coerceAtLeast(orbPx)
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (abs(dx) > 10 || abs(dy) > 10) {
                            moved = true
                            params.x = (initialX + dx).coerceIn(0, (screenW - curWidth).coerceAtLeast(0))
                            params.y = (initialY + dy).coerceIn(80, (screenH - curHeight - 80).coerceAtLeast(80))
                            try {
                                windowManager.updateViewLayout(root, params)
                            } catch (_: Exception) {
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            if (!isAgentEcho()) toggleMenu()
                        } else {
                            // Snap cleanly to nearest left or right screen edge so center stays wide open
                            val centerX = params.x + curWidth / 2
                            val snapRight = centerX >= screenW / 2
                            params.x = if (snapRight) {
                                (screenW - curWidth - edgeMargin).coerceAtLeast(0)
                            } else {
                                edgeMargin
                            }
                            (root as? LinearLayout)?.gravity = if (snapRight) Gravity.END else Gravity.START
                            try {
                                windowManager.updateViewLayout(root, params)
                            } catch (_: Exception) {
                            }
                        }
                        true
                    }
                    else -> false
                }
            }

            try {
                windowManager.addView(root, params)
                hudView = root
                hudParams = params
            } catch (_: Exception) {
            }
        }
    }

    /**
     * GestureGuard: called by the Accessibility service right before AirDive injects a gesture.
     * Suspends until the HUD window is confirmed NON-touchable (two frames drawn after the
     * layout update), and relocates the orb if it sits on top of the target point. This makes
     * it physically impossible for AirDive to tap its own orb, menu, or stop button.
     */
    override suspend fun beforeAgentGesture(x: Float, y: Float) {
        agentGestureActive = true
        val done = CompletableDeferred<Unit>()
        mainHandler.post {
            val root = hudView
            val params = hudParams
            if (root == null || params == null) {
                done.complete(Unit)
                return@post
            }
            closeMenu()
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            root.alpha = 0.35f

            val pad = 28 * context.resources.displayMetrics.density
            val overlaps = x >= params.x - pad && x <= params.x + root.width + pad &&
                y >= params.y - pad && y <= params.y + root.height + pad
            if (overlaps) {
                val screenH = windowManager.maximumWindowMetrics.bounds.height()
                params.y = if (y > screenH / 2f) (screenH * 0.24f).toInt() else (screenH * 0.64f).toInt()
            }
            try {
                windowManager.updateViewLayout(root, params)
            } catch (_: Exception) {
            }
            // Wait for 2 frames so the window manager has applied the new input region
            Choreographer.getInstance().postFrameCallback {
                Choreographer.getInstance().postFrameCallback { done.complete(Unit) }
            }
        }
        withTimeoutOrNull(250L) { done.await() }
    }

    override fun afterAgentGesture() {
        lastAgentGestureEndMs = SystemClock.uptimeMillis()
        agentGestureActive = false
        mainHandler.postDelayed({
            if (agentGestureActive) return@postDelayed
            val root = hudView ?: return@postDelayed
            val params = hudParams ?: return@postDelayed
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            root.alpha = 1.0f
            try {
                windowManager.updateViewLayout(root, params)
            } catch (_: Exception) {
            }
        }, 120L)
    }

    /** True if a click on the HUD could be an echo of an AirDive gesture rather than the user. */
    private fun isAgentEcho(): Boolean =
        agentGestureActive || SystemClock.uptimeMillis() - lastAgentGestureEndMs < 700L

    private fun toggleMenu() {
        if (isMenuOpen) {
            closeMenu()
        } else {
            isMenuOpen = true
            menuCard?.visibility = View.VISIBLE
        }
    }

    private fun closeMenu() {
        isMenuOpen = false
        menuCard?.visibility = View.GONE
    }

    private fun toggleTextInput() {
        if (textRow?.visibility == View.VISIBLE) {
            closeTextInput()
        } else {
            openTextInput()
        }
    }

    private fun openTextInput() {
        val row = textRow ?: return
        val params = hudParams ?: return
        val root = hudView ?: return
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

        closeMenu()
        row.visibility = View.VISIBLE
        params.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        try {
            windowManager.updateViewLayout(root, params)
        } catch (_: Exception) {
        }
        textInput?.requestFocus()
        textInput?.postDelayed({
            textInput?.let { imm.showSoftInput(it, InputMethodManager.SHOW_IMPLICIT) }
        }, 120L)
    }

    private fun closeTextInput() {
        val row = textRow ?: return
        val params = hudParams ?: return
        val root = hudView ?: return
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

        row.visibility = View.GONE
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        try {
            windowManager.updateViewLayout(root, params)
        } catch (_: Exception) {
        }
        textInput?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun submitTextInput() {
        val text = textInput?.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            textInput?.setText("")
            onSendText(text)
        }
        closeTextInput()
    }

    suspend fun requestUserConfirmation(message: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingConfirm?.complete(false)
        pendingConfirm = deferred
        mainHandler.post {
            closeMenu()
            confirmText?.text = "Confirm: $message"
            confirmRow?.visibility = View.VISIBLE
        }
        return deferred.await()
    }

    private fun resolveConfirmation(allowed: Boolean) {
        val d = pendingConfirm
        pendingConfirm = null
        mainHandler.post {
            confirmRow?.visibility = View.GONE
        }
        d?.complete(allowed)
    }

    @Volatile
    private var lastState: SessionState = SessionState.IDLE

    fun updateMicLevel(level: Float) {
        mainHandler.post {
            orbView?.update(lastState, level)
        }
    }

    fun updateSnapshot(snapshot: SessionSnapshot) {
        lastState = snapshot.state
        mainHandler.post {
            orbView?.update(snapshot.state, com.airdive.agent.core.SessionBus.micLevel.value)

            muteBtn?.setImageResource(if (snapshot.isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
            muteBtn?.setColorFilter(
                ContextCompat.getColor(
                    context,
                    if (snapshot.isMuted) R.color.accent_amber else R.color.text_primary
                )
            )

            val paused = snapshot.state == SessionState.PAUSED
            pauseBtn?.setImageResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause)
            pauseBtn?.setColorFilter(
                ContextCompat.getColor(
                    context,
                    if (paused) R.color.accent_emerald else R.color.text_primary
                )
            )
        }
    }

    fun dismiss() {
        resolveConfirmation(false)
        mainHandler.post {
            try {
                hudView?.let { windowManager.removeView(it) }
            } catch (_: Exception) {
            }
            hudView = null
            hudParams = null
        }
    }
}
