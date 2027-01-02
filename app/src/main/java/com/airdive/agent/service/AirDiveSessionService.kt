package com.airdive.agent.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.airdive.agent.R
import com.airdive.agent.accessibility.AirDiveAccessibilityService
import com.airdive.agent.accessibility.ScreenElementsSnapshot
import com.airdive.agent.audio.LiveAudioEngine
import com.airdive.agent.audio.VoiceTurnCapture
import com.airdive.agent.core.ActionLoopGuard
import com.airdive.agent.core.CoordinateMapper
import com.airdive.agent.core.LoadingDetector
import com.airdive.agent.core.LocalFastPath
import com.airdive.agent.core.OcrScreenMerger
import com.airdive.agent.core.PersistentTaskRules
import com.airdive.agent.core.SafetyGuard
import com.airdive.agent.core.SessionBudget
import com.airdive.agent.core.SessionBus
import com.airdive.agent.core.SessionState
import com.airdive.agent.core.VisualScreenDiff
import com.airdive.agent.core.VisionGate
import com.airdive.agent.core.VoiceFastPath
import com.airdive.agent.accessibility.ActionOutcome
import com.airdive.agent.data.AppQuirksStore
import com.airdive.agent.data.MemoryLogic
import com.airdive.agent.data.MemoryStore
import com.airdive.agent.data.PrefsManager
import com.airdive.agent.data.RecipeStore
import com.airdive.agent.data.TaskStateStore
import com.airdive.agent.live.GeminiLiveClient
import com.airdive.agent.live.GeminiLiveProtocol
import com.airdive.agent.overlay.OverlayHudController
import com.airdive.agent.screen.LiveScreenStreamEngine
import com.airdive.agent.screen.LocalOcrEngine
import com.airdive.agent.system.SystemController
import com.airdive.agent.turn.SmartTurnClient
import com.airdive.agent.ui.MainActivity
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AirDiveSessionService : Service() {

    private data class ToolExecOutcome(
        val ok: Boolean,
        val scrolled: Boolean = false,
        val screenChanged: Boolean = true,
        val note: String = "",
        val postFrame: String? = null,
        val postOutline: ByteArray? = null,
        val postSnap: ScreenElementsSnapshot? = null,
        val postEnrichedSummary: String? = null,
        val postOcrLoading: Boolean = false,
        val postUiTs: Long = 0L
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: PrefsManager
    private val memoryStore by lazy { MemoryStore(this) }
    private val recipeStore by lazy { RecipeStore(File(filesDir, "airdive_recipes.json")) }
    private val taskStateStore by lazy { TaskStateStore(File(filesDir, "airdive_active_task.json")) }
    private val appQuirksStore by lazy { AppQuirksStore(File(filesDir, "airdive_app_quirks.json")) }
    private val sessionBudget = SessionBudget()
    private val ocrEngine by lazy { LocalOcrEngine() }
    private var liveClient: GeminiLiveClient? = null
    private var audioEngine: LiveAudioEngine? = null
    private var voiceTurnCapture: VoiceTurnCapture? = null
    private var screenStream: LiveScreenStreamEngine? = null
    private val smartTurnClient = SmartTurnClient()
    private var hud: OverlayHudController? = null

    private var screenLoopJob: Job? = null
    private var hudObserverJob: Job? = null
    private var micObserverJob: Job? = null
    private var reconnectJob: Job? = null
    private var liveHandshakeWatchdogJob: Job? = null
    private var liveCommandWatchdogJob: Job? = null
    private var smartTurnJob: Job? = null
    private var persistentTaskJob: Job? = null
    private val activeLiveToolJobs = ConcurrentHashMap<String, Job>()
    private val cancelledToolIds = ConcurrentHashMap.newKeySet<String>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var screenOffRegistered = false

    @Volatile
    private var pendingNotifConfirm: CompletableDeferred<Boolean>? = null

    @Volatile
    private var lastIncompleteGoal: String? = null

    @Volatile
    private var lastIncompletePlan: List<String> = emptyList()

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                SessionBus.log("Screen locked — ending AirDive session cleanly")
                stopSessionAndSelf()
            }
        }
    }

    private val toolMutex = Mutex()
    private val loopGuard = ActionLoopGuard()
    private val isPaused = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)
    private val isToolExecuting = AtomicBoolean(false)
    private val isModelThinking = AtomicBoolean(false)
    private val isSmartTurnActive = AtomicBoolean(false)
    private val isContinuousSmartTurn = AtomicBoolean(false)
    private val liveEverReadyThisSession = AtomicBoolean(false)
    private val thinkingStartedMs = AtomicLong(0L)
    private val lastServerActivityMs = AtomicLong(0L)
    private val userRequestedStop = AtomicBoolean(false)
    private val userInterruptedBatch = AtomicBoolean(false)
    private val lastFrameSentMs = AtomicLong(0L)
    private val lastUserSpeechMs = AtomicLong(0L)
    private val lastUserTranscriptAtMs = AtomicLong(0L)
    private val reconnectAttempts = AtomicInteger(0)
    private val usedHandleOnLastConnect = AtomicBoolean(false)

    @Volatile
    private var liveModelOverride: String? = null

    @Volatile
    private var activeTaskSummary: String? = null

    @Volatile
    private var resumptionHandle: String? = null

    @Volatile
    private var lastUserTranscript: String = ""

    @Volatile
    private var preOpenedAppKey: String? = null

    private val userCaptionBuffer = StringBuilder()
    private val agentCaptionBuffer = StringBuilder()

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsManager(this)
        SessionBus.initStorage(filesDir)
        SessionBus.installCrashLogger()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSessionAndSelf()
                return START_NOT_STICKY
            }
            ACTION_RETRY -> {
                startLiveSession(autoHome = false)
                return START_STICKY
            }
            ACTION_CONFIRM_ALLOW -> {
                resolveNotificationConfirmation(true)
                return START_STICKY
            }
            ACTION_CONFIRM_DENY -> {
                resolveNotificationConfirmation(false)
                return START_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                togglePause()
                return START_STICKY
            }
            ACTION_STOP_TASK -> {
                stopPersistentTask("notification Cancel")
                return START_STICKY
            }
            ACTION_DEBUG_COMMAND -> {
                if (com.airdive.agent.BuildConfig.DEBUG) {
                    val cmd = intent.getStringExtra(EXTRA_DEBUG_COMMAND).orEmpty().trim()
                    if (cmd.isNotEmpty()) {
                        sendTextCommand(cmd)
                    }
                }
                return START_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                toggleMute()
                updateNotification(
                    if (isMuted.get()) "Muted • Watching screen"
                    else "Live • Listening & watching screen"
                )
                return START_STICKY
            }
            ACTION_START, null -> {
                val autoHome = intent?.getBooleanExtra(EXTRA_AUTO_HOME, true) ?: true
                val projCode = intent?.getIntExtra(EXTRA_PROJECTION_CODE, Activity.RESULT_CANCELED)
                    ?: Activity.RESULT_CANCELED
                @Suppress("DEPRECATION")
                val projData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent?.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }
                startLiveSession(autoHome, projCode, projData)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        userRequestedStop.set(true)
        cleanupSession()
        ocrEngine.close()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startLiveSession(
        autoHome: Boolean = true,
        projectionResultCode: Int = Activity.RESULT_CANCELED,
        projectionData: Intent? = null
    ) {
        val apiKey = prefs.apiKey
        val backupKey = prefs.backupApiKey
        if (apiKey.isBlank() && backupKey.isBlank()) {
            SessionBus.log("Missing API key (add Gemini or Backup key in Preferences)")
            SessionBus.update { it.copy(state = SessionState.ERROR, statusText = "Missing API Key") }
            stopSelf()
            return
        }

        val hasProjection = projectionResultCode == Activity.RESULT_OK && projectionData != null
        val notification = buildNotification(
            if (hasProjection) "Live screen stream starting..." else "Starting AirDive..."
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsTypes = if (hasProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, fgsTypes)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        cleanupSession()
        userRequestedStop.set(false)
        userInterruptedBatch.set(false)
        isPaused.set(false)
        isMuted.set(false)
        isToolExecuting.set(false)
        isModelThinking.set(false)
        isSmartTurnActive.set(false)
        liveEverReadyThisSession.set(false)
        liveModelOverride = null
        smartTurnClient.resetCooldowns()
        thinkingStartedMs.set(0L)
        lastServerActivityMs.set(0L)
        lastUserSpeechMs.set(0L)
        lastUserTranscriptAtMs.set(0L)
        lastUserTranscript = ""
        preOpenedAppKey = null
        reconnectAttempts.set(0)
        resumptionHandle = null
        userCaptionBuffer.clear()
        agentCaptionBuffer.clear()
        loopGuard.reset()

        registerScreenOffReceiver()

        // Start zero-throttle MediaProjection VirtualDisplay live screen stream when granted
        var streamActive = false
        if (hasProjection) {
            val dm = resources.displayMetrics
            val (sw, sh) = AirDiveAccessibilityService.instance?.getScreenSize()
                ?: (dm.widthPixels to dm.heightPixels)
            val engineStream = LiveScreenStreamEngine(applicationContext)
            streamActive = engineStream.start(
                resultCode = projectionResultCode,
                data = projectionData!!,
                screenWidth = sw,
                screenHeight = sh,
                densityDpi = dm.densityDpi,
                onStreamStopped = {
                    SessionBus.log("Live screen stream stopped by system — falling back to Accessibility capture")
                }
            )
            if (streamActive) {
                screenStream = engineStream
            }
        }

        SessionBus.update {
            it.copy(
                state = SessionState.CONNECTING,
                statusText = "Starting...",
                userCaption = "",
                agentCaption = "",
                isMuted = false
            )
        }
        sessionBudget.reset()
        // Phase 3.2: Restore any unfinished durable task checkpoint across restarts
        taskStateStore.load()?.let { cp ->
            lastIncompleteGoal = cp.goal
            lastIncompletePlan = cp.plan
            SessionBus.log("Restored unfinished task checkpoint: '${cp.goal.take(40)}' (say 'continue' to resume)")
        }

        val engine = prefs.engineMode
        val meta = "AirDive v5.2.0 | API ${Build.VERSION.SDK_INT} | engine=$engine | liveStream=$streamActive | model=${prefs.modelId} | mode=${prefs.thinkingLevel} | silent=${!prefs.spokenRepliesEnabled} | allowAll=${prefs.allowAllCommands} | backup=${backupKey.isNotBlank()}"
        SessionBus.setSessionMeta(meta)
        SessionBus.log(
            "Starting AirDive v5.2.0 (engine=$engine, liveStream=$streamActive, model=${prefs.modelId}, silent=${!prefs.spokenRepliesEnabled})"
        )

        // Attach system-trusted Accessibility canvas (FLAG_NOT_TOUCHABLE + FLAG_KEEP_SCREEN_ON)
        AirDiveAccessibilityService.instance?.let { acc ->
            acc.showCursorEffects = prefs.showAnnotations
            acc.onScreenConfigChanged = { w, h, dpi ->
                screenStream?.reconfigure(w, h, dpi)
            }
            acc.onUserTouchInterrupt = {
                loopGuard.reset()
                acc.bumpInstructionEpoch()
                if (isToolExecuting.get()) {
                    userInterruptedBatch.set(true)
                    SessionBus.log("User touched screen — yielding control immediately")
                }
            }
            acc.attachAnnotationCanvas()
            if (autoHome) {
                acc.pressSystemKey("home")
            }
        }

        if (!prefs.minimalHudNoOrb) {
            hud = OverlayHudController(
                context = this,
                onToggleMute = { toggleMute() },
                onTogglePause = { togglePause() },
                onSendText = { txt -> sendTextCommand(txt) },
                onStopSession = { stopSessionAndSelf() }
            ).also { controller ->
                controller.show()
                AirDiveAccessibilityService.instance?.gestureGuard = controller
            }
        } else {
            AirDiveAccessibilityService.instance?.gestureGuard = null
        }

        micObserverJob?.cancel()
        micObserverJob = serviceScope.launch {
            SessionBus.micLevel.collect { level ->
                hud?.updateMicLevel(level)
            }
        }

        hudObserverJob = serviceScope.launch {
            var lastRenderedCaption = ""
            SessionBus.snapshot.collect { snap ->
                hud?.updateSnapshot(snap)
                val acc = AirDiveAccessibilityService.instance
                if (acc != null) {
                    val silentMode = !prefs.spokenRepliesEnabled
                    val (title, body, color) = when {
                        snap.state == SessionState.CONNECTING && reconnectAttempts.get() > 0 -> Triple(
                            "AirDive",
                            snap.statusText,
                            Color.parseColor("#FF9F0A")
                        )
                        snap.agentCaption.isNotBlank() -> Triple(
                            if (silentMode) "" else "AirDive",
                            snap.agentCaption,
                            Color.parseColor("#0A84FF")
                        )
                        !silentMode && snap.state == SessionState.ACTING -> Triple(
                            "AirDive",
                            snap.statusText,
                            Color.parseColor("#30D158")
                        )
                        !silentMode && snap.userCaption.isNotBlank() -> Triple(
                            "You",
                            snap.userCaption,
                            Color.parseColor("#E5E5EA")
                        )
                        else -> Triple("", "", 0)
                    }
                    val key = "$title|$body"
                    if (body.isNotBlank() && key != lastRenderedCaption) {
                        lastRenderedCaption = key
                        acc.showCaption(title, body, color)
                    }
                }
            }
        }

        // If user selected Smart Turn Only (Max Free Quota) or only has a backup key, launch Smart Turn directly
        if (engine == PrefsManager.ENGINE_SMART_TURN || apiKey.isBlank()) {
            activateSmartTurnMode("Smart Turn active (0 idle quota burn)")
            return
        }

        audioEngine = LiveAudioEngine(
            onAudioChunkBase64 = { b64 ->
                if (!isPaused.get() && !isSmartTurnActive.get() && liveClient?.isSessionReady() == true) {
                    liveClient?.sendAudioChunk(b64)
                }
            },
            onMicLevel = { level ->
                if (level > 0.14f && !isMuted.get()) {
                    lastUserSpeechMs.set(System.currentTimeMillis())
                }
                SessionBus.setMicLevel(level)
            },
            playbackEnabled = prefs.spokenRepliesEnabled
        )

        liveClient = GeminiLiveClient(object : GeminiLiveClient.Listener {
            override fun onConnected() {
                SessionBus.log("WebSocket open, configuring Gemini Live (${effectiveLiveModel()})...")
            }

            override fun onSetupComplete() {
                if (isSmartTurnActive.get()) return
                liveHandshakeWatchdogJob?.cancel()
                liveEverReadyThisSession.set(true)
                lastServerActivityMs.set(System.currentTimeMillis())
                val wasReconnect = reconnectAttempts.getAndSet(0) > 0
                reconnectJob?.cancel()
                SessionBus.log(
                    if (wasReconnect) "Reconnected cleanly! Live voice & screen resumed."
                    else "Gemini Live ready (${effectiveLiveModel()}) — streaming voice & screen"
                )
                if (!isPaused.get()) {
                    SessionBus.update {
                        it.copy(
                            state = SessionState.LISTENING,
                            statusText = if (wasReconnect) "Back online" else "Listening"
                        )
                    }
                    updateNotification("Live • Listening & watching screen")
                }

                val micStarted = audioEngine?.start() == true
                if (!micStarted) {
                    SessionBus.log("Warning: Mic failed to start (check RECORD_AUDIO permission)")
                }
                startSmartScreenLoop()
            }

            override fun onEvent(event: GeminiLiveProtocol.ServerEvent) {
                lastServerActivityMs.set(System.currentTimeMillis())
                if (event is GeminiLiveProtocol.ServerEvent.ToolCalls ||
                    event is GeminiLiveProtocol.ServerEvent.OutputTranscript ||
                    event is GeminiLiveProtocol.ServerEvent.TextPart ||
                    event is GeminiLiveProtocol.ServerEvent.AudioChunk ||
                    event is GeminiLiveProtocol.ServerEvent.TurnState
                ) {
                    liveCommandWatchdogJob?.cancel()
                }
                if (!isSmartTurnActive.get()) {
                    handleServerEvent(event)
                }
            }

            override fun onClosed(code: Int, reason: String) {
                if (userRequestedStop.get() || isSmartTurnActive.get()) return
                liveHandshakeWatchdogJob?.cancel()
                SessionBus.log("Socket closed ($code): ${reason.ifBlank { "no reason" }}")

                val invalidKey = reason.contains("API key not valid", ignoreCase = true) ||
                    reason.contains("API_KEY_INVALID", ignoreCase = true)
                if (invalidKey) {
                    showFatalError("Auth Error", "Invalid Gemini API key — check Preferences.", "Auth error — check API key")
                    return
                }

                // Instant Free-tier cascade: if paid-only gemini-live-1 rejects before SetupComplete,
                // immediately switch to Free+Paid GA gemini-4-live (0 backoff delay!).
                if (!liveEverReadyThisSession.get() && effectiveLiveModel().equals("gemini-live-1", ignoreCase = true)) {
                    liveModelOverride = "gemini-4-live"
                    SessionBus.log("gemini-live-1 unavailable on this key — switching immediately to gemini-4-live")
                    openLiveConnection()
                    return
                }

                val isQuotaOrTierClosed = isQuotaErrorMessage(reason) ||
                    reason.contains("PERMISSION_DENIED", ignoreCase = true) ||
                    reason.contains("not found", ignoreCase = true) ||
                    reason.contains("not supported", ignoreCase = true)

                if (isQuotaOrTierClosed || (!liveEverReadyThisSession.get() && prefs.engineMode == PrefsManager.ENGINE_AUTO)) {
                    if (prefs.engineMode == PrefsManager.ENGINE_AUTO) {
                        SessionBus.log("Gemini Live unavailable/quota — switching seamlessly to Smart Turn (0 idle burn)!")
                        activateSmartTurnMode("Smart Turn ready")
                    } else if (isQuotaOrTierClosed) {
                        showFatalError(
                            "Live Unavailable",
                            "Gemini Live unavailable/quota reached. Switch Engine Mode to Auto or Smart Turn in Preferences.",
                            "Live unavailable"
                        )
                    } else {
                        scheduleReconnect("Connection closed ($code)")
                    }
                    return
                }

                if (usedHandleOnLastConnect.get() && !liveClientIsEverReady()) {
                    resumptionHandle = null
                }
                scheduleReconnect("Connection closed ($code)")
            }

            override fun onFailure(error: Throwable, detail: String, httpCode: Int?) {
                if (userRequestedStop.get() || isSmartTurnActive.get()) return
                liveHandshakeWatchdogJob?.cancel()
                SessionBus.log("Socket error: $detail")

                val invalidKey = httpCode == 401 ||
                    detail.contains("API key not valid", ignoreCase = true) ||
                    detail.contains("API_KEY_INVALID", ignoreCase = true)

                if (invalidKey) {
                    showFatalError("Auth Error", detail.take(120), "Auth error — check API key")
                    return
                }

                if (!liveEverReadyThisSession.get() && effectiveLiveModel().equals("gemini-live-1", ignoreCase = true)) {
                    liveModelOverride = "gemini-4-live"
                    SessionBus.log("gemini-live-1 failed on initial connect — trying gemini-4-live immediately")
                    openLiveConnection()
                    return
                }

                if (httpCode == 429 || httpCode == 403 || isQuotaErrorMessage(detail) ||
                    (!liveEverReadyThisSession.get() && prefs.engineMode == PrefsManager.ENGINE_AUTO)
                ) {
                    if (prefs.engineMode == PrefsManager.ENGINE_AUTO) {
                        SessionBus.log("Gemini Live unreachable/rate-limited — switching immediately to Smart Turn!")
                        activateSmartTurnMode("Smart Turn ready")
                    } else {
                        showFatalError("Live Error", detail.take(120), "Live connection failed")
                    }
                    return
                }

                if (usedHandleOnLastConnect.get() && (httpCode == 400 || detail.contains("handle", ignoreCase = true))) {
                    resumptionHandle = null
                }
                scheduleReconnect("Reconnecting...")
            }
        })

        registerNetworkMonitor()
        openLiveConnection()
    }

    private fun effectiveLiveModel(): String =
        liveModelOverride?.takeIf { it.isNotBlank() } ?: prefs.modelId

    private fun isQuotaErrorMessage(msg: String): Boolean {
        val m = msg.lowercase()
        return m.contains("exceeded your current quota") ||
            m.contains("quota") ||
            m.contains("resource_exhausted") ||
            m.contains("billing") ||
            m.contains("paid") ||
            m.contains("tier") ||
            m.contains("rate limit")
    }

    private fun showFatalError(status: String, caption: String, notif: String) {
        // Phase 0.4: Full teardown so socket, mic, HUD, and network monitor never linger half-alive
        cleanupSession()
        SessionBus.setMicLevel(0f)
        SessionBus.update {
            it.copy(
                state = SessionState.ERROR,
                statusText = status,
                agentCaption = caption
            )
        }
        updateErrorNotification(notif)
    }

    private fun liveClientIsEverReady(): Boolean = liveEverReadyThisSession.get()

    private fun openLiveConnection() {
        if (userRequestedStop.get() || isSmartTurnActive.get()) return
        val apiKey = prefs.apiKey
        if (apiKey.isBlank()) return

        val handle = resumptionHandle
        usedHandleOnLastConnect.set(!handle.isNullOrBlank())
        if (!handle.isNullOrBlank()) {
            SessionBus.log("Connecting with session resumption handle...")
        }

        val modelToConnect = effectiveLiveModel()
        liveHandshakeWatchdogJob?.cancel()
        if (!liveEverReadyThisSession.get() && prefs.engineMode == PrefsManager.ENGINE_AUTO) {
            liveHandshakeWatchdogJob = serviceScope.launch {
                delay(4200L)
                if (!userRequestedStop.get() && !isSmartTurnActive.get() && liveClient?.isSessionReady() != true) {
                    SessionBus.log("Live WebSocket handshake exceeded 4.2s on mobile network — switching immediately to Smart Turn")
                    activateSmartTurnMode("Smart Turn ready")
                }
            }
        }

        liveClient?.connect(
            apiKey = apiKey,
            setupConfig = GeminiLiveProtocol.SetupConfig(
                modelId = modelToConnect,
                voiceName = prefs.voiceName,
                thinkingLevel = prefs.thinkingLevel,
                spokenReplies = prefs.spokenRepliesEnabled,
                allowAllCommands = prefs.allowAllCommands,
                memoryBlock = memoryStore.promptBlock(),
                resumptionHandle = handle
            )
        )
    }

    private fun scheduleReconnect(reasonLabel: String, immediate: Boolean = false) {
        if (userRequestedStop.get()) return
        if (reconnectJob?.isActive == true && !immediate) return

        reconnectJob?.cancel()
        reconnectJob = serviceScope.launch {
            val attempt = reconnectAttempts.incrementAndGet()
            if (attempt > MAX_RECONNECT_ATTEMPTS) {
                SessionBus.log("Max reconnect attempts reached. Tap Start to retry.")
                SessionBus.update {
                    it.copy(
                        state = SessionState.ERROR,
                        statusText = "Offline",
                        agentCaption = "Network dropped. Tap orb → Stop & restart when online."
                    )
                }
                updateNotification("Disconnected — check internet")
                return@launch
            }

            // If we failed twice in a row with a handle, clear handle so we start fresh
            if (attempt >= 2 && resumptionHandle != null) {
                resumptionHandle = null
                SessionBus.log("Clearing stale session handle for clean reconnect")
            }

            val backoffMs = if (immediate) {
                250L
            } else {
                (650L * (1 shl (attempt - 1).coerceAtMost(3))).coerceAtMost(5000L)
            }

            isModelThinking.set(false)
            audioEngine?.clearPlaybackBuffer()
            SessionBus.update {
                it.copy(
                    state = SessionState.CONNECTING,
                    statusText = if (attempt == 1) "Reconnecting..." else "Reconnecting ($attempt)..."
                )
            }
            updateNotification("$reasonLabel — reconnecting...")
            SessionBus.log("Auto-reconnecting in ${backoffMs}ms (attempt $attempt/$MAX_RECONNECT_ATTEMPTS)")

            delay(backoffMs)
            if (!userRequestedStop.get() && isActive) {
                openLiveConnection()
            }
        }
    }

    private fun registerNetworkMonitor() {
        unregisterNetworkMonitor()
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!userRequestedStop.get() &&
                        liveClient?.isSessionReady() == false &&
                        reconnectAttempts.get() > 0
                    ) {
                        SessionBus.log("Network restored — reconnecting immediately")
                        scheduleReconnect("Network restored", immediate = true)
                    }
                }
            }
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private data class CapturedFramePack(
        val jpegBase64: String?,
        val visualOutline: ByteArray?,
        val bitmapCopy: Bitmap? = null
    ) {
        fun recycleBitmap() {
            bitmapCopy?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private suspend fun captureLiveFramePack(
        acc: AirDiveAccessibilityService?,
        waitIfThrottled: Boolean,
        retryIfBlank: Boolean = true,
        encodeJpeg: Boolean = true,
        keepBitmap: Boolean = false
    ): CapturedFramePack {
        val sensitiveRects = acc?.latestSnapshot()?.stateContext?.sensitiveRects.orEmpty()
        val (sw, sh) = acc?.getScreenSize() ?: (0 to 0)

        suspend fun grabOnce(): CapturedFramePack {
            val stream = screenStream
            if (stream != null && stream.isActive()) {
                val live = stream.grabLatestFrame(
                    encodeJpeg = encodeJpeg,
                    keepBitmap = keepBitmap,
                    sensitiveRects = sensitiveRects,
                    screenWidth = sw,
                    screenHeight = sh
                )
                if (live != null) {
                    return CapturedFramePack(live.jpegBase64, live.visualOutline, live.bitmapCopy)
                }
            }
            val cap = acc?.captureScreenFrame(
                waitIfThrottled = waitIfThrottled,
                drawMarks = false,
                encodeJpeg = encodeJpeg,
                keepBitmap = keepBitmap,
                sensitiveRects = sensitiveRects
            )
            return CapturedFramePack(
                jpegBase64 = cap?.jpegBase64,
                visualOutline = cap?.visualOutline ?: acc?.getLatestVisualOutline(),
                bitmapCopy = cap?.bitmapCopy
            )
        }

        var result = grabOnce()
        if (retryIfBlank && VisualScreenDiff.isUniformOrBlankFrame(result.visualOutline)) {
            SessionBus.trace("Blank/transition frame detected — waiting briefly for screen render")
            val retryDelays = longArrayOf(250L, 350L)
            for (waitMs in retryDelays) {
                if (userRequestedStop.get() || isPaused.get()) break
                delay(waitMs)
                result.recycleBitmap()
                result = grabOnce()
                if (!VisualScreenDiff.isUniformOrBlankFrame(result.visualOutline)) break
            }
        }
        return result
    }

    private suspend fun captureLiveFrame(
        acc: AirDiveAccessibilityService?,
        waitIfThrottled: Boolean,
        retryIfBlank: Boolean = true
    ): Pair<String?, ByteArray?> {
        val pack = captureLiveFramePack(
            acc = acc,
            waitIfThrottled = waitIfThrottled,
            retryIfBlank = retryIfBlank,
            encodeJpeg = true,
            keepBitmap = false
        )
        return pack.jpegBase64 to pack.visualOutline
    }

    /**
     * Phase 2.3: Runs bundled on-device ML Kit OCR directly on the in-memory [bitmap] (zero JPEG
     * encode/decode round-trip!) whenever the Accessibility tree is sparse (<= 4 interactive nodes).
     */
    private suspend fun enrichSparseScreenWithOcr(
        snap: ScreenElementsSnapshot,
        screenshotBase64: String?,
        bitmap: Bitmap? = null
    ): Pair<String, LoadingDetector.LoadingSignal> {
        val interactiveCount = snap.elements.count { it.interactive }
        if (interactiveCount > 4 || (bitmap == null && screenshotBase64.isNullOrBlank())) {
            return snap.summaryText to LoadingDetector.LoadingSignal(false)
        }
        val ocrItems = if (bitmap != null && !bitmap.isRecycled) {
            ocrEngine.recognizeFromBitmap(bitmap)
        } else {
            ocrEngine.recognizeFromJpegBase64(screenshotBase64)
        }
        if (ocrItems.isEmpty()) {
            return snap.summaryText to LoadingDetector.LoadingSignal(false)
        }
        val ocrTexts = ocrItems.map { it.text }
        val ocrLoading = LoadingDetector.detect(
            packageName = snap.packageName,
            hasVisibleProgressBar = false,
            visibleTexts = ocrTexts,
            clickableLabels = ocrTexts,
            interactiveCount = interactiveCount
        )
        val merged = OcrScreenMerger.mergeSummary(
            baseSummary = snap.summaryText,
            ocrItems = ocrItems,
            existingLabels = snap.elements.map { it.label }.toSet(),
            ocrLoadingSignal = ocrLoading
        )
        return merged to ocrLoading
    }

    private fun latestVisualOutline(acc: AirDiveAccessibilityService?): ByteArray? {
        val stream = screenStream
        if (stream != null && stream.isActive()) {
            stream.getLatestVisualOutline()?.let { return it }
        }
        return acc?.getLatestVisualOutline()
    }

    /**
     * Phase 1.2: Continuous live screen streaming decoupled from thinking/acting pauses!
     * - Keeps MediaProjection live even while thinking/acting (sending on genuine screen updates
     *   within provider rate limit ~900ms, with sensitive password/PIN regions masked).
     * - Falls back cleanly to change-gated Accessibility capture if MediaProjection wasn't granted.
     */
    private fun startSmartScreenLoop() {
        screenLoopJob?.cancel()
        screenLoopJob = serviceScope.launch {
            delay(250L)
            while (isActive) {
                val now = System.currentTimeMillis()
                val liveStreamOn = screenStream?.isActive() == true
                val userSpeakingRecently = !liveStreamOn && (now - lastUserSpeechMs.get()) < 2500L
                val blockFallbackDuringBusy = !liveStreamOn && (isToolExecuting.get() || isModelThinking.get())
                if (!isPaused.get() && !isSmartTurnActive.get() && !blockFallbackDuringBusy && !userSpeakingRecently && liveClient?.isSessionReady() == true) {
                    val acc = AirDiveAccessibilityService.instance
                    val sinceLastFrame = now - lastFrameSentMs.get()
                    val streamUpdated = liveStreamOn && (screenStream?.getLastFrameTimestampMs() ?: 0L) > lastFrameSentMs.get()
                    val uiChangedRecently = (acc?.getLastUiChangeTimestamp() ?: 0L) > lastFrameSentMs.get()
                    val shouldCapture = when {
                        lastFrameSentMs.get() == 0L -> true
                        liveStreamOn && (streamUpdated || uiChangedRecently) && sinceLastFrame >= 900L -> true
                        liveStreamOn && !isToolExecuting.get() && sinceLastFrame >= 12_000L -> true
                        !liveStreamOn && uiChangedRecently && sinceLastFrame >= 1300L -> true
                        !liveStreamOn && sinceLastFrame >= 15_000L -> true
                        else -> false
                    }
                    if (shouldCapture) {
                        val (b64, _) = captureLiveFrame(acc, waitIfThrottled = false, retryIfBlank = false)
                        if (b64 != null && liveClient?.sendVideoFrame(b64) == true) {
                            lastFrameSentMs.set(System.currentTimeMillis())
                        }
                    }
                }
                delay(if (screenStream?.isActive() == true) 220L else 350L)
            }
        }
    }

    private fun handleServerEvent(event: GeminiLiveProtocol.ServerEvent) {
        when (event) {
            is GeminiLiveProtocol.ServerEvent.AudioChunk -> {
                if (!isPaused.get() && prefs.spokenRepliesEnabled) {
                    audioEngine?.enqueuePcm24kBase64(event.base64Pcm24k)
                    SessionBus.update { cur ->
                        if (cur.state != SessionState.ACTING) {
                            cur.copy(state = SessionState.SPEAKING, statusText = "Speaking")
                        } else cur
                    }
                }
            }

            is GeminiLiveProtocol.ServerEvent.InputTranscript -> {
                val now = System.currentTimeMillis()
                lastUserSpeechMs.set(now)
                lastUserTranscriptAtMs.set(now)
                loopGuard.reset()
                agentCaptionBuffer.clear()
                userCaptionBuffer.append(event.text)
                val text = userCaptionBuffer.toString().trim().takeLast(140)
                lastUserTranscript = text
                SessionBus.update { it.copy(userCaption = text) }

                if (hasActiveContinuousOrPersistentTask() &&
                    PersistentTaskRules.isStopTaskCommand(text, hasActiveTask = true)
                ) {
                    stopPersistentTask("voice: $text")
                }

                // Voice fast-path: pre-open the target app in ~50ms while the user finishes speaking
                if (!isPaused.get() && !isToolExecuting.get()) {
                    val appToPreOpen = VoiceFastPath.detectPreOpenApp(text, isFinal = false)
                    if (appToPreOpen != null && appToPreOpen != preOpenedAppKey) {
                        preOpenedAppKey = appToPreOpen
                        serviceScope.launch {
                            val acc = AirDiveAccessibilityService.instance ?: return@launch
                            val (ok, detail) = acc.openAppByName(appToPreOpen)
                            if (ok && !detail.contains("already open", ignoreCase = true)) {
                                SessionBus.log("Fast-path pre-opened $appToPreOpen while listening ($detail)")
                                acc.awaitUiSettled(minMs = 120L, quietMs = 160L, maxMs = 450L)
                                if (!isToolExecuting.get()) {
                                    captureLiveFrame(acc, waitIfThrottled = false).first?.let { frame ->
                                        if (liveClient?.sendVideoFrame(frame, priority = true) == true) {
                                            lastFrameSentMs.set(System.currentTimeMillis())
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            is GeminiLiveProtocol.ServerEvent.OutputTranscript -> {
                userCaptionBuffer.clear()
                preOpenedAppKey = null
                agentCaptionBuffer.append(event.text)
                val text = agentCaptionBuffer.toString().trim().takeLast(140)
                SessionBus.update { it.copy(agentCaption = text) }
            }

            is GeminiLiveProtocol.ServerEvent.TextPart -> {
                agentCaptionBuffer.append(event.text)
                val text = agentCaptionBuffer.toString().trim().takeLast(140)
                SessionBus.update { it.copy(agentCaption = text) }
            }

            is GeminiLiveProtocol.ServerEvent.TurnState -> {
                if (event.interrupted) {
                    isModelThinking.set(false)
                    preOpenedAppKey = null
                    audioEngine?.clearPlaybackBuffer()
                    agentCaptionBuffer.clear()
                    SessionBus.log("Barge-in — interrupted AI speech")
                    SessionBus.update {
                        it.copy(state = SessionState.LISTENING, statusText = "Listening")
                    }
                } else if (event.interactionStatus == "IN_PROGRESS") {
                    isModelThinking.set(true)
                    thinkingStartedMs.set(System.currentTimeMillis())
                    SessionBus.update {
                        it.copy(state = SessionState.THINKING, statusText = "Thinking")
                    }
                } else if (event.interactionStatus == "IDLE" || (event.turnComplete && event.interactionStatus == null)) {
                    isModelThinking.set(false)
                    preOpenedAppKey = null
                    if (!isPaused.get() && !isToolExecuting.get()) {
                        SessionBus.update {
                            it.copy(state = SessionState.LISTENING, statusText = "Listening")
                        }
                    }
                }
            }

            is GeminiLiveProtocol.ServerEvent.SessionResumptionUpdate -> {
                if (event.resumable && !event.newHandle.isNullOrBlank()) {
                    resumptionHandle = event.newHandle
                }
            }

            is GeminiLiveProtocol.ServerEvent.GoAway -> {
                SessionBus.log("Server GoAway (timeLeft=${event.timeLeft}) — rotating socket seamlessly...")
                scheduleReconnect("Refreshing connection", immediate = true)
            }

            is GeminiLiveProtocol.ServerEvent.ToolCalls -> {
                isModelThinking.set(false)
                preOpenedAppKey = null
                val batchEpoch = AirDiveAccessibilityService.instance?.instructionEpoch?.get() ?: 0L
                val batchJob = serviceScope.launch {
                    toolMutex.withLock {
                        isToolExecuting.set(true)
                        userInterruptedBatch.set(false)
                        try {
                            var batchFailed = false
                            var batchScrolled = false
                            val batchStartPkg = AirDiveAccessibilityService.instance?.getForegroundPackageName().orEmpty()
                            for (call in event.calls) {
                                if (cancelledToolIds.remove(call.id) ||
                                    AirDiveAccessibilityService.instance?.instructionEpoch?.get() != batchEpoch
                                ) {
                                    SessionBus.log("Aborted cancelled/stale tool ${call.name} (${call.id})")
                                    continue
                                }
                                if (userInterruptedBatch.get()) {
                                    liveClient?.sendToolResponse(
                                        call.id,
                                        call.name,
                                        JSONObject()
                                            .put("ok", false)
                                            .put("status", "interrupted_by_user")
                                            .put("message", "User touched the screen — yield control and wait for the next instruction.")
                                    )
                                    continue
                                }
                                val isTapLike = call.name in setOf("tap", "tap_element", "tap_text", "double_tap", "long_press")
                                if (isTapLike) {
                                    val curPkg = AirDiveAccessibilityService.instance?.getForegroundPackageName().orEmpty()
                                    val appSwitched = batchStartPkg.isNotEmpty() && curPkg.isNotEmpty() && curPkg != batchStartPkg
                                    if (batchFailed || batchScrolled || appSwitched) {
                                        val reason = when {
                                            appSwitched -> "App switched ($batchStartPkg -> $curPkg)"
                                            batchScrolled -> "Screen scrolled in a previous step of this batch"
                                            else -> "A previous step in this batch failed"
                                        }
                                        SessionBus.log("Skipped stale queued ${call.name}: $reason")
                                        liveClient?.sendToolResponse(
                                            call.id,
                                            call.name,
                                            JSONObject()
                                                .put("ok", false)
                                                .put("status", "stale_batch_action")
                                                .put("error", "$reason — inspect the fresh screenshot & screen_elements before tapping.")
                                        )
                                        continue
                                    }
                                }
                                val liveContinuous = PersistentTaskRules.isContinuousOrGameGoal(lastUserTranscript)
                                val outcome = executeToolCall(
                                    call,
                                    bypassLoopGuard = liveContinuous,
                                    fastSettle = liveContinuous,
                                    expectedEpoch = batchEpoch
                                )
                                if (!outcome.ok) batchFailed = true
                                if (outcome.scrolled) batchScrolled = true
                            }
                        } finally {
                            event.calls.forEach { activeLiveToolJobs.remove(it.id) }
                            isToolExecuting.set(false)
                        }
                    }
                }
                event.calls.forEach { activeLiveToolJobs[it.id] = batchJob }
            }

            is GeminiLiveProtocol.ServerEvent.ToolCallCancellation -> {
                // Phase 0.1: Actually cancel running tool jobs and bump instructionEpoch!
                AirDiveAccessibilityService.instance?.bumpInstructionEpoch()
                for (id in event.ids) {
                    cancelledToolIds.add(id)
                    activeLiveToolJobs.remove(id)?.cancel()
                }
                SessionBus.log("Cancelled tools (epoch bumped): ${event.ids.joinToString()}")
            }

            GeminiLiveProtocol.ServerEvent.SetupComplete -> Unit
        }
    }

    private suspend fun requestUserConfirmationSafe(reason: String): Boolean {
        hud?.let { return it.requestUserConfirmation(reason) }
        // Phase 0.3: Orb-less / minimalHudNoOrb fallback via actionable Allow/Deny notification
        val deferred = CompletableDeferred<Boolean>()
        pendingNotifConfirm?.complete(false)
        pendingNotifConfirm = deferred
        showConfirmationNotification(reason)
        return try {
            withTimeoutOrNull(25_000L) { deferred.await() } ?: false
        } finally {
            if (pendingNotifConfirm === deferred) pendingNotifConfirm = null
            cancelConfirmationNotification()
        }
    }

    private fun resolveNotificationConfirmation(allowed: Boolean) {
        val d = pendingNotifConfirm
        pendingNotifConfirm = null
        cancelConfirmationNotification()
        d?.complete(allowed)
    }

    private suspend fun executeToolCall(
        call: GeminiLiveProtocol.FunctionCall,
        bypassLoopGuard: Boolean = false,
        fastSettle: Boolean = false,
        expectedEpoch: Long? = null
    ): ToolExecOutcome {
        if (isPaused.get()) {
            liveClient?.sendToolResponse(
                call.id,
                call.name,
                JSONObject().put("status", "paused").put("message", "Session is paused by user.")
            )
            return ToolExecOutcome(ok = false)
        }

        val acc = AirDiveAccessibilityService.instance
        if (acc == null) {
            val err = "Accessibility Service is not enabled. Ask the user to enable AirDive in Accessibility Settings."
            SessionBus.log("Tool ${call.name} failed: Accessibility disabled")
            liveClient?.sendToolResponse(call.id, call.name, JSONObject().put("error", err))
            return ToolExecOutcome(ok = false)
        }

        val epochToArm = expectedEpoch ?: acc.instructionEpoch.get()
        if (acc.instructionEpoch.get() != epochToArm) {
            SessionBus.log("Aborted stale ${call.name} before execution (epoch changed)")
            return ToolExecOutcome(ok = false, note = "aborted_epoch")
        }
        acc.armInstructionEpoch(epochToArm)
        return try {
            executeToolCallArmed(acc, call, bypassLoopGuard, fastSettle)
        } finally {
            acc.clearArmedInstructionEpoch()
        }
    }

    private suspend fun executeToolCallArmed(
        acc: AirDiveAccessibilityService,
        call: GeminiLiveProtocol.FunctionCall,
        bypassLoopGuard: Boolean,
        fastSettle: Boolean
    ): ToolExecOutcome {
        val nonInputTools = setOf(
            "show_message", "clear_message", "end_session", "wait",
            "get_screen_elements", "system_control",
            "watch_screen", "repeat_action", "stop_task", "look"
        )
        if (call.name !in nonInputTools) {
            val blockedReason = acc.checkInputAllowed()
            if (blockedReason != null) {
                acc.clearArmedInstructionEpoch()
                SessionBus.log("Blocked ${call.name}: $blockedReason")
                liveClient?.sendToolResponse(
                    call.id,
                    call.name,
                    JSONObject().put("ok", false).put("error", blockedReason)
                )
                return ToolExecOutcome(ok = false)
            }
        }

        val friendlyAction = when (call.name) {
            "open_app" -> "Opening ${call.args.optString("app_name")}"
            "open_url" -> "Opening link"
            "tap_text" -> "Tapping ${call.args.optString("text")}"
            "tap_and_type" -> "Searching..."
            "scroll" -> "Scrolling ${call.args.optString("direction")}"
            "swipe" -> "Swiping"
            "long_press" -> call.args.optString("label").ifBlank { "Holding" }
            "type_text" -> "Typing..."
            "enter_secret_keypad" -> "Entering PIN"
            "double_tap" -> call.args.optString("label").ifBlank { "Double-tapping" }
            "tap", "tap_element" -> call.args.optString("label").ifBlank { "Tapping" }
            "watch_screen" -> "Monitoring screen"
            "repeat_action" -> call.args.optString("description").ifBlank { "Repeating action" }
            "stop_task" -> "Stopping task"
            "look" -> "Looking at screen"
            "system_control" -> call.args.optString("action").replace('_', ' ').replaceFirstChar { it.uppercase() }
            "show_message" -> "Replying"
            "clear_message" -> "Cleared"
            "end_session" -> "Stopping"
            else -> call.name.replace('_', ' ')
        }

        SessionBus.update { it.copy(state = SessionState.ACTING, statusText = friendlyAction.take(28)) }
        // Phase 2.5: Redact typed text/secret args from persistent Activity logs
        SessionBus.log("Action -> ${call.name}(${VisionGate.redactToolArgs(call.name, call.args)})")

        val labelArg = call.args.optString("label")
            .ifBlank { call.args.optString("text") }
            .ifBlank { call.args.optString("target_label") }
        val textArg = call.args.optString("text")
        // Phase 0.3: Resolve the REAL underlying UI element label under (x,y), element_id, or enter-to-send
        val resolvedElementLabel = when (call.name) {
            "tap_element" -> acc.findElementById(parseElementId(call.args))?.label
            "tap", "double_tap", "long_press" -> {
                if (call.args.has("x") && call.args.has("y")) {
                    acc.findElementAtNormalized(
                        call.args.optDouble("x", 500.0).toFloat(),
                        call.args.optDouble("y", 500.0).toFloat()
                    )?.label
                } else null
            }
            "press_key" -> {
                val k = call.args.optString("key").lowercase().trim().removePrefix("keycode_")
                if (k in setOf("enter", "return", "send", "search", "go", "done", "submit")) acc.findVisibleHighRiskActionLabel() else null
            }
            else -> null
        }

        if (!prefs.allowAllCommands && prefs.requireSafetyConfirm) {
            val combinedLabel = listOfNotNull(labelArg.ifBlank { null }, resolvedElementLabel?.ifBlank { null })
                .distinct()
                .joinToString(" / ")
            val risk = if (call.name == "watch_screen") {
                val arr = call.args.optJSONArray("targets")
                val tList = buildList {
                    if (arr != null) for (i in 0 until arr.length()) add(arr.optString(i))
                    else add(call.args.optString("target").ifBlank { call.args.optString("text") })
                }
                SafetyGuard.evaluateTargets(tList)
            } else {
                SafetyGuard.evaluate(
                    toolName = call.name,
                    label = combinedLabel.ifBlank { null },
                    extraText = textArg
                )
            }
            if (risk.requiresConfirmation) {
                SessionBus.log("Safety gate: ${risk.reason}")
                val allowed = requestUserConfirmationSafe(risk.reason)
                if (!allowed) {
                    acc.clearArmedInstructionEpoch()
                    SessionBus.log("User cancelled: ${call.name}")
                    liveClient?.sendToolResponse(
                        call.id,
                        call.name,
                        JSONObject()
                            .put("status", "cancelled_by_user")
                            .put("message", "The user declined this action.")
                    )
                    SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = "Listening") }
                    return ToolExecOutcome(ok = false)
                }
            }
        }

        val toolStartMs = System.currentTimeMillis()
        val (screenW, screenH) = acc.getScreenSize()
        val beforeSig = acc.latestSnapshot().signature
        val beforeVisualOutline = latestVisualOutline(acc)
        val attempt = when (call.name) {
            "tap", "double_tap" -> ActionLoopGuard.Attempt(
                tool = call.name,
                screenSig = beforeSig,
                normX = call.args.optDouble("x", -1.0).toFloat().takeIf { it >= 0f },
                normY = call.args.optDouble("y", -1.0).toFloat().takeIf { it >= 0f }
            )
            "tap_element" -> ActionLoopGuard.Attempt(
                tool = call.name,
                screenSig = beforeSig,
                targetKey = "el#${parseElementId(call.args)}"
            )
            "tap_text" -> ActionLoopGuard.Attempt(
                tool = call.name,
                screenSig = beforeSig,
                targetKey = "txt:${call.args.optString("text").trim()}"
            )
            "type_text" -> ActionLoopGuard.Attempt(
                tool = call.name,
                screenSig = beforeSig,
                targetKey = "type:${call.args.optString("text").trim().lowercase().hashCode()}"
            )
            "tap_and_type" -> ActionLoopGuard.Attempt(
                tool = call.name,
                screenSig = beforeSig,
                targetKey = "tat:${call.args.optString("target_label").trim().lowercase()}:${call.args.optString("text").trim().lowercase().hashCode()}"
            )
            else -> ActionLoopGuard.Attempt(tool = call.name, screenSig = beforeSig)
        }
        val loopDecision = if (bypassLoopGuard) {
            ActionLoopGuard.Decision.ALLOW
        } else {
            loopGuard.checkBeforeAction(attempt)
        }
        if (loopDecision == ActionLoopGuard.Decision.BLOCK_LOOP) {
            val loopError = "LOOP_STOPPED: You already repeated this action or 2-step cycle without progress. STOP repeating it! Press press_key('back'), scroll the main list, tap a different element, or declare stuck."
            SessionBus.log("Blocked repeat/oscillation loop on ${call.name}")
            val freshFrame = captureLiveFrame(acc, waitIfThrottled = false).first
            val snap = acc.inspectScreenElements()
            if (freshFrame != null && liveClient?.sendVideoFrame(freshFrame, priority = true) == true) {
                lastFrameSentMs.set(System.currentTimeMillis())
                delay(25L)
            }
            liveClient?.sendToolResponse(
                call.id,
                call.name,
                JSONObject()
                    .put("ok", false)
                    .put("blocked", true)
                    .put("screen_changed", false)
                    .put("active_app", snap.packageName)
                    .put("error", loopError)
                    .put("screen_elements", snap.summaryText)
            )
            if (!isPaused.get() && liveClient?.isSessionReady() == true) {
                SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = "Listening") }
            }
            return ToolExecOutcome(ok = false, screenChanged = false, note = loopError, postSnap = snap)
        }

        val response = JSONObject()
        var needsPostState = true
        var settleMaxMs = if (fastSettle) 120L else 240L

        try {
            when (call.name) {
                "open_app" -> {
                    val appName = call.args.optString("app_name")
                    val (ok, detail) = acc.openAppByName(appName)
                    if (ok && !detail.contains("already open", ignoreCase = true)) {
                        acc.awaitLoadingComplete(
                            maxWaitMs = 2500L,
                            onStillLoading = { reason ->
                                SessionBus.log("Waiting for $appName to finish loading ($reason)...")
                                SessionBus.update { it.copy(statusText = "Loading app...") }
                            },
                            isCancelled = { userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get() }
                        )
                    }
                    response.put("ok", ok).put("detail", detail)
                    settleMaxMs = if (detail.contains("already open", ignoreCase = true)) 80L else 240L
                }

                "open_url" -> {
                    val url = call.args.optString("url")
                    val (ok, detail) = acc.openUrl(url)
                    if (ok) {
                        SessionBus.update { it.copy(statusText = "Loading page...") }
                        delay(450L)
                        acc.awaitLoadingComplete(
                            maxWaitMs = 3800L,
                            onStillLoading = { reason ->
                                SessionBus.log("Waiting for site to load ($reason)...")
                                SessionBus.update { it.copy(statusText = "Loading page...") }
                            },
                            isCancelled = { userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get() }
                        )
                    }
                    response.put("ok", ok).put("detail", detail)
                    settleMaxMs = 260L
                }

                "tap_text" -> {
                    val query = call.args.optString("text")
                    val out = acc.tapElementByText(query)
                    response.put("ok", out.ok).put("detail", out.detail)
                    out.element?.let { response.put("tapped_element", it.label) }
                    if (!out.ok) response.put("error", out.detail)
                }

                "tap_and_type" -> {
                    val targetLabel = call.args.optString("target_label").ifBlank { null }
                    val elId = if (call.args.has("element_id")) parseElementId(call.args).takeIf { it > 0 } else null
                    val (txt, secretVals) = MemoryLogic.resolve(call.args.optString("text")) { memoryStore.secretValue(it) }
                    val pressEnter = call.args.optBoolean("press_enter", true)
                    val out = if (MemoryLogic.hasPlaceholder(txt)) {
                        ActionOutcome(false, "Unknown secret placeholder. Do not guess; use only listed secrets.")
                    } else {
                        acc.allowSensitiveTyping = secretVals.isNotEmpty()
                        try { acc.tapAndType(targetLabel, elId, txt, pressEnter) } finally { acc.allowSensitiveTyping = false }
                    }
                    val safeDetail = MemoryLogic.redact(out.detail, secretVals)
                    response.put("ok", out.ok).put("detail", safeDetail)
                    out.element?.let { response.put("tapped_element", it.label) }
                    if (!out.ok) response.put("error", safeDetail)
                    settleMaxMs = if (pressEnter) 750L else 260L
                }

                "tap" -> {
                    val nx = call.args.optDouble("x", 500.0).toFloat()
                    val ny = call.args.optDouble("y", 500.0).toFloat()
                    val lbl = call.args.optString("label").ifBlank { null }
                    val thenArr = call.args.optJSONArray("then")
                    val out = if (thenArr != null && thenArr.length() > 0) {
                        val pts = mutableListOf(nx to ny)
                        for (i in 0 until thenArr.length()) {
                            val ptObj = thenArr.optJSONObject(i) ?: continue
                            if (ptObj.has("x") && ptObj.has("y")) {
                                pts.add(ptObj.optDouble("x").toFloat() to ptObj.optDouble("y").toFloat())
                            }
                        }
                        acc.tapSequence(pts, lbl)
                    } else if (fastSettle && acc.latestSnapshot().elements.size <= 3) {
                        acc.tapNormalizedRaw(nx, ny, lbl)
                    } else {
                        acc.tapPointSmart(nx, ny, lbl)
                    }
                    response.put("ok", out.ok).put("detail", out.detail)
                    out.element?.let { response.put("tapped_element", it.label) }
                }

                "double_tap" -> {
                    val nx = call.args.optDouble("x", 500.0).toFloat()
                    val ny = call.args.optDouble("y", 500.0).toFloat()
                    val lbl = call.args.optString("label").ifBlank { null }
                    val out = acc.doubleTapNormalized(nx, ny, lbl)
                    response.put("ok", out.ok).put("detail", out.detail)
                }

                "tap_element" -> {
                    val elId = parseElementId(call.args)
                    val expectedLabel = call.args.optString("label").ifBlank { null }
                    val out = acc.tapElementById(elId, expectedLabel)
                    response.put("ok", out.ok).put("detail", out.detail)
                    out.element?.let { response.put("element", it.label) }
                    if (!out.ok) response.put("error", out.detail)
                }

                "long_press" -> {
                    val nx = call.args.optDouble("x", 500.0).toFloat()
                    val ny = call.args.optDouble("y", 500.0).toFloat()
                    val dur = call.args.optLong("duration_ms", 600L)
                    val pt = CoordinateMapper.normToPixel(nx, ny, screenW, screenH)
                    acc.showTapEffect(pt.x, pt.y, call.args.optString("label").ifBlank { "Hold" })
                    val ok = acc.longPressNormalized(nx, ny, dur)
                    response.put("ok", ok)
                }

                "swipe" -> {
                    val sx = call.args.optDouble("start_x", 500.0).toFloat()
                    val sy = call.args.optDouble("start_y", 700.0).toFloat()
                    val ex = call.args.optDouble("end_x", 500.0).toFloat()
                    val ey = call.args.optDouble("end_y", 300.0).toFloat()
                    val dur = call.args.optLong("duration_ms", 200L)
                    val sp = CoordinateMapper.normToPixel(sx, sy, screenW, screenH)
                    val ep = CoordinateMapper.normToPixel(ex, ey, screenW, screenH)
                    acc.showSwipeEffect(sp.x, sp.y, ep.x, ep.y)
                    val ok = acc.swipeNormalized(sx, sy, ex, ey, dur)
                    response.put("ok", ok)
                }

                "scroll" -> {
                    val dir = call.args.optString("direction", "down")
                    val amount = call.args.optString("amount", "normal").ifBlank { "normal" }
                    val anchorX = if (call.args.has("x")) call.args.optDouble("x").toFloat() else null
                    val anchorY = if (call.args.has("y")) call.args.optDouble("y").toFloat() else null
                    val (ok, swipe) = acc.scrollDirection(dir, amount, anchorX, anchorY)
                    acc.showSwipeEffect(swipe.startX, swipe.startY, swipe.endX, swipe.endY)
                    response.put("ok", ok).put("direction", dir).put("amount", amount)
                }

                "enter_secret_keypad" -> {
                    val secret = memoryStore.secretValue(MemoryLogic.slug(call.args.optString("name")))
                    val ok = secret != null && acc.tapSecretKeypad(secret)
                    response.put("ok", ok)
                    if (!ok) response.put("error", "Secret not found or keypad digits not visible.")
                    settleMaxMs = 700L
                }

                "type_text" -> {
                    val (txt, secretVals) = MemoryLogic.resolve(call.args.optString("text")) { memoryStore.secretValue(it) }
                    val clearFirst = call.args.optBoolean("clear_first", true)
                    val pressEnter = call.args.optBoolean("press_enter", false)
                    acc.allowSensitiveTyping = secretVals.isNotEmpty()
                    val ok = try { !MemoryLogic.hasPlaceholder(txt) && acc.typeText(txt, clearFirst, pressEnter) } finally { acc.allowSensitiveTyping = false }
                    response.put("ok", ok)
                    if (!ok) {
                        response.put("error", "No editable field focused (or sensitive password field blocked). Use tap_and_type or tap the input box first.")
                    }
                    settleMaxMs = if (pressEnter) 1200L else 450L
                }

                "press_key" -> {
                    val key = call.args.optString("key", "back")
                    val ok = acc.pressSystemKey(key)
                    response.put("ok", ok).put("key", key)
                }

                "system_control" -> {
                    val action = call.args.optString("action")
                    val level = if (call.args.has("level")) call.args.optInt("level") else null
                    val stream = call.args.optString("stream").ifBlank { null }
                    val panel = call.args.optString("panel").ifBlank { null }
                    val seconds = if (call.args.has("seconds")) call.args.optInt("seconds") else null
                    val hour = if (call.args.has("hour")) call.args.optInt("hour") else null
                    val minute = if (call.args.has("minute")) call.args.optInt("minute") else null
                    val lbl = call.args.optString("label").ifBlank { null }
                    val res = SystemController.execute(
                        context = this,
                        acc = acc,
                        action = action,
                        level = level,
                        stream = stream,
                        panel = panel,
                        seconds = seconds,
                        hour = hour,
                        minute = minute,
                        label = lbl
                    )
                    response.put("ok", res.ok).put("detail", res.detail)
                    if (!res.ok) response.put("error", res.detail)
                    needsPostState = res.needsPostState
                    settleMaxMs = if (res.needsPostState) 650L else 0L
                }

                "get_screen_elements" -> {
                    val snap = acc.inspectScreenElements()
                    response.put("ok", true).put("screen_elements", snap.summaryText)
                    settleMaxMs = 0L
                }

                "annotate_screen" -> {
                    val nx = call.args.optDouble("x", 500.0).toFloat()
                    val ny = call.args.optDouble("y", 500.0).toFloat()
                    val lbl = call.args.optString("label", "Look here")
                    val pt = CoordinateMapper.normToPixel(nx, ny, screenW, screenH)
                    acc.showAnnotationEffect(pt.x, pt.y, lbl)
                    response.put("ok", true).put("annotated", lbl)
                    needsPostState = false
                }

                "show_message" -> {
                    val txt = call.args.optString("text").trim()
                    val color = call.args.optString("color").ifBlank { null }
                    val size = call.args.optString("size").ifBlank { null }
                    if (txt.isNotEmpty()) {
                        acc.showMessagePill(txt, color, size)
                        SessionBus.log("Pill -> $txt")
                    }
                    response.put("ok", true).put("displayed", txt)
                    needsPostState = false
                }

                "clear_message" -> {
                    acc.clearMessagePill()
                    acc.clearCaption()
                    response.put("ok", true)
                    needsPostState = false
                }

                "end_session" -> {
                    val reason = call.args.optString("reason").ifBlank { "Ended by voice command" }
                    val recentSpeech = (System.currentTimeMillis() - lastUserTranscriptAtMs.get()) < 15_000L
                    if (!recentSpeech || !VoiceFastPath.isValidFarewell(lastUserTranscript)) {
                        SessionBus.log("Blocked accidental end_session (transcript='${lastUserTranscript.take(40)}')")
                        liveClient?.sendToolResponse(
                            call.id,
                            call.name,
                            JSONObject()
                                .put("ok", false)
                                .put("error", "The user did not ask to end the session. Stay live and wait for the next instruction.")
                        )
                        if (!isPaused.get() && liveClient?.isSessionReady() == true) {
                            SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = "Listening") }
                        }
                        return ToolExecOutcome(ok = false)
                    }
                    SessionBus.log("Ended session by voice: $reason")
                    liveClient?.sendToolResponse(
                        call.id,
                        call.name,
                        JSONObject().put("ok", true).put("status", "ending")
                    )
                    delay(200L)
                    stopSessionAndSelf()
                    return ToolExecOutcome(ok = true)
                }

                "watch_screen" -> {
                    val targetsList = mutableListOf<String>()
                    val arr = call.args.optJSONArray("targets")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val t = arr.optString(i).trim()
                            if (t.isNotEmpty()) targetsList.add(t)
                        }
                    } else {
                        val single = call.args.optString("target").ifBlank { call.args.optString("text") }.trim()
                        if (single.isNotEmpty()) targetsList.add(single)
                    }
                    if (targetsList.isEmpty()) {
                        response.put("ok", false).put("error", "Provide at least one target label in targets=[...].")
                    } else {
                        val notifyOnly = call.args.optBoolean("notify_only", false)
                        val timeoutSecs = call.args.optLong("timeout_seconds", 0L).coerceIn(0L, 3600L)
                        val defaultMaxHits = if (notifyOnly) 1 else 0
                        val spec = PersistentTaskRules.MonitorSpec(
                            targets = targetsList.take(8),
                            intervalMs = call.args.optLong("interval_ms", 350L).coerceIn(150L, 5000L),
                            cooldownMs = call.args.optLong("cooldown_ms", 700L).coerceIn(250L, 5000L),
                            maxHits = call.args.optInt("max_hits", defaultMaxHits).coerceAtLeast(0),
                            description = call.args.optString("description").ifBlank {
                                if (notifyOnly) "Notify on: ${targetsList.joinToString("/")}"
                                else "Watching: ${targetsList.joinToString("/")}"
                            },
                            notifyOnly = notifyOnly,
                            timeoutMs = timeoutSecs * 1000L
                        )
                        startScreenMonitor(spec)
                        response.put("ok", true)
                            .put("status", if (notifyOnly) "notify_watch_started" else "monitoring_started")
                            .put("notify_only", notifyOnly)
                            .put("targets", JSONArray(spec.targets))
                            .put(
                                "message",
                                if (notifyOnly) "Watch-only notifier active for ${spec.targets.joinToString(", ")}. Will alert without tapping."
                                else "Persistent monitor active for ${spec.targets.joinToString(", ")}. Runs locally until user says stop."
                            )
                    }
                    needsPostState = false
                }

                "repeat_action" -> {
                    val actionType = call.args.optString("action_type", "tap").trim().lowercase()
                    val spec = PersistentTaskRules.RepeatSpec(
                        actionType = actionType,
                        label = call.args.optString("label").ifBlank { null },
                        x = if (call.args.has("x")) call.args.optDouble("x", 500.0).toFloat() else null,
                        y = if (call.args.has("y")) call.args.optDouble("y", 500.0).toFloat() else null,
                        startX = if (call.args.has("start_x")) call.args.optDouble("start_x", 500.0).toFloat() else null,
                        startY = if (call.args.has("start_y")) call.args.optDouble("start_y", 700.0).toFloat() else null,
                        endX = if (call.args.has("end_x")) call.args.optDouble("end_x", 500.0).toFloat() else null,
                        endY = if (call.args.has("end_y")) call.args.optDouble("end_y", 300.0).toFloat() else null,
                        durationMs = call.args.optLong("duration_ms", if (actionType == "long_press") 800L else 180L),
                        direction = call.args.optString("direction").ifBlank { null },
                        amount = call.args.optString("amount", "normal").ifBlank { "normal" },
                        key = call.args.optString("key").ifBlank { null },
                        intervalMs = call.args.optLong("interval_ms", 500L).coerceIn(80L, 10_000L),
                        maxCycles = call.args.optInt("max_cycles", 0).coerceAtLeast(0),
                        description = call.args.optString("description").ifBlank { "Repeating $actionType" }
                    )
                    startRepeatAction(spec)
                    response.put("ok", true)
                        .put("status", "repeat_started")
                        .put("action_type", actionType)
                        .put("message", "Persistent repeat loop active (${spec.description}). Runs locally until user says stop.")
                    needsPostState = false
                }

                "stop_task" -> {
                    val reason = call.args.optString("reason").ifBlank { "Stopped by tool" }
                    val stopped = stopPersistentTask(reason)
                    response.put("ok", true).put("stopped", stopped)
                    needsPostState = false
                }

                "look" -> {
                    val reason = call.args.optString("reason").ifBlank { "inspect screen" }
                    response.put("ok", true).put("status", "looking").put("reason", reason)
                    needsPostState = true
                    settleMaxMs = 0L
                }

                "wait" -> {
                    val secs = call.args.optDouble("seconds", 2.5).coerceIn(0.4, 10.0)
                    val targetMs = (secs * 1000).toLong()
                    val startedLoading = acc.quickLoadingProbe().isLoading
                    SessionBus.update { it.copy(statusText = if (startedLoading) "Loading..." else "Waiting...") }
                    val waitStart = System.currentTimeMillis()
                    while (System.currentTimeMillis() - waitStart < targetMs) {
                        if (userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get()) break
                        delay(250L)
                        // Phase 1.3/1.4: Wake up immediately via cheap depth-limited probe once spinner finishes
                        if (startedLoading && System.currentTimeMillis() - waitStart >= 900L &&
                            !acc.quickLoadingProbe().isLoading
                        ) {
                            delay(220L)
                            break
                        }
                    }
                    response.put("ok", true).put("waited_ms", System.currentTimeMillis() - waitStart)
                    settleMaxMs = 0L
                }

                else -> {
                    response.put("error", "Unknown tool: ${call.name}")
                    needsPostState = false
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            response.put("ok", false).put("error", e.message ?: "Action failed")
        }

        var postFrame: String? = null
        var postOutline: ByteArray? = null
        var postSnap: ScreenElementsSnapshot? = null
        var postEnrichedSummary: String? = null
        var postOcrLoading = false
        var postUiTs = 0L

        if (needsPostState) {
            if (settleMaxMs > 0L) {
                acc.awaitUiSettled(maxMs = settleMaxMs)
            }
            // Phase 1.3/1.4: Use depth-limited quickLoadingProbe before waiting patiently on spinners/loads
            if (call.name != "wait" && acc.quickLoadingProbe().isLoading) {
                acc.awaitLoadingComplete(
                    maxWaitMs = 3200L,
                    onStillLoading = { reason ->
                        SessionBus.log("Waiting for load to finish ($reason)...")
                        SessionBus.update { it.copy(statusText = "Loading...") }
                    },
                    isCancelled = { userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get() }
                )
            }
            // v5.1.1 speed fix: Inspect UI tree first. In Smart Turn mode (liveClient == null) without
            // MediaProjection, skip expensive takeScreenshot() (1.03s throttle) on rich changed trees!
            var snap = acc.inspectScreenElements(forceRefresh = true)
            // v5.1.2: Wait briefly when Android is mid-Activity-recreation (e.g. Dark theme toggle or
            // screen transition) so we don't feed an empty tree that causes double-taps or wasted waits.
            if (snap.elements.isEmpty() && snap.packageName == "unknown") {
                val windowDeadline = System.currentTimeMillis() + 1400L
                while (System.currentTimeMillis() < windowDeadline &&
                    !userRequestedStop.get() && !isPaused.get() && !userInterruptedBatch.get()
                ) {
                    delay(140L)
                    val retrySnap = acc.inspectScreenElements(forceRefresh = true)
                    if (retrySnap.elements.isNotEmpty() || retrySnap.packageName != "unknown") {
                        snap = retrySnap
                        break
                    }
                }
            }
            val treeChanged = snap.signature != beforeSig
            val sparseForOcr = snap.elements.count { it.interactive } <= 4
            val isLiveMode = liveClient != null
            val hasFastStream = screenStream?.isActive() == true
            val needPostCapture = isLiveMode || call.name == "look" || sparseForOcr || !treeChanged || hasFastStream

            val freshFrame: String?
            val afterVisualOutline: ByteArray?
            val enrichedSummary: String
            val ocrLoading: LoadingDetector.LoadingSignal

            if (needPostCapture) {
                val pack = captureLiveFramePack(
                    acc = acc,
                    waitIfThrottled = isLiveMode || !fastSettle,
                    encodeJpeg = isLiveMode || call.name == "look" || sparseForOcr || !treeChanged || hasFastStream,
                    keepBitmap = sparseForOcr
                )
                freshFrame = pack.jpegBase64
                afterVisualOutline = pack.visualOutline
                val ocrPair = try {
                    enrichSparseScreenWithOcr(snap, freshFrame, pack.bitmapCopy)
                } finally {
                    pack.recycleBitmap()
                }
                enrichedSummary = ocrPair.first
                ocrLoading = ocrPair.second
            } else {
                freshFrame = null
                afterVisualOutline = latestVisualOutline(acc)
                enrichedSummary = snap.summaryText
                ocrLoading = LoadingDetector.LoadingSignal(false)
            }

            postFrame = freshFrame
            postOutline = afterVisualOutline
            postSnap = snap
            postEnrichedSummary = enrichedSummary
            postOcrLoading = ocrLoading.isLoading
            postUiTs = acc.getLastUiChangeTimestamp()

            val effectiveLoading = snap.stateContext.isLoading || ocrLoading.isLoading
            val effectiveLoadingReason = if (snap.stateContext.isLoading) snap.stateContext.loadingReason else ocrLoading.reason
            val visualChanged = VisualScreenDiff.outlineDiffers(beforeVisualOutline, afterVisualOutline)
            val changed = treeChanged || visualChanged
            if (!treeChanged && visualChanged) {
                SessionBus.trace("Visual pixel-diff detected screen update inside canvas/WebView")
            }
            if (!bypassLoopGuard && call.name != "wait" && call.name != "look") {
                loopGuard.recordAfterAction(attempt, changed)
            }

            response.put("active_app", snap.packageName)
            response.put("screen_changed", changed)
            response.put("is_loading", effectiveLoading)
            response.put("screen_elements", enrichedSummary)
            if (!changed && loopDecision == ActionLoopGuard.Decision.RETRY_WITH_FALLBACK) {
                response.put("ok", false)
                response.put(
                    "warning",
                    "SAME_TAP_NO_EFFECT: This spot did not respond twice. Do NOT tap here again — try press_key('enter'), a different element_id, scroll, or stop."
                )
            } else if (!changed && call.name == "scroll") {
                response.put("ok", false)
                response.put(
                    "warning",
                    "SCROLL_NO_EFFECT: The list is already at the edge or inside a sheet. Stay in this app — try swipe() inside the visible sheet/list or inspect screen_elements, and do NOT jump to unrelated apps."
                )
            }
            response.put(
                "next_step_reminder",
                when {
                    effectiveLoading -> "The page/app/game is STILL loading ($effectiveLoadingReason). Call wait(seconds=3.0) — do NOT tap, press Back, or re-open the site!"
                    changed -> "Screen updated. Inspect the clean screenshot & screen_elements above and take ONE deliberate next step if needed."
                    call.name == "scroll" -> "Scroll did not move the view. Stay in the current app and check screen_elements or try a targeted swipe inside the popup/sheet."
                    loopDecision == ActionLoopGuard.Decision.RETRY_WITH_FALLBACK -> "This spot did NOT respond twice. Do NOT tap the same spot again — choose a different action or stop."
                    else -> "Screen did not change — calmly re-check the screenshot and screen_elements instead of repeating the same tap or switching apps."
                }
            )

            if (freshFrame != null && liveClient?.sendVideoFrame(freshFrame, priority = true) == true) {
                lastFrameSentMs.set(System.currentTimeMillis())
                delay(25L)
            }
            val headerLine = snap.summaryText.lineSequence().firstOrNull().orEmpty()
            val topEls = snap.elements.filter { it.interactive }.take(8).joinToString(" | ") {
                "#${it.id}:${it.label.take(22)}@(${it.normX},${it.normY})${if (!it.enabled) "[dis]" else ""}"
            }
            SessionBus.trace("Screen: $headerLine")
            if (topEls.isNotEmpty()) SessionBus.trace("TopUI: $topEls")
        }

        liveClient?.sendToolResponse(call.id, call.name, response)
        val elapsedMs = (System.currentTimeMillis() - toolStartMs).coerceAtLeast(0L)
        val okResult = response.optBoolean("ok", true)
        SessionBus.log(
            "Done <- ${call.name} (ok=$okResult${if (needsPostState) ", changed=${response.optBoolean("screen_changed")}" else ""}, ${elapsedMs}ms)"
        )
        val diagWarn = response.optString("warning").ifBlank { response.optString("error") }
        if (diagWarn.isNotBlank()) {
            SessionBus.trace("Note: ${diagWarn.take(180)}")
        }
        if (!isPaused.get() && liveClient?.isSessionReady() == true) {
            SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = "Listening") }
        }
        return ToolExecOutcome(
            ok = okResult,
            scrolled = okResult && (call.name == "scroll" || call.name == "swipe"),
            screenChanged = if (needsPostState) response.optBoolean("screen_changed", true) else true,
            note = diagWarn.take(140),
            postFrame = postFrame,
            postOutline = postOutline,
            postSnap = postSnap,
            postEnrichedSummary = postEnrichedSummary,
            postOcrLoading = postOcrLoading,
            postUiTs = postUiTs
        )
    }

    private fun activateSmartTurnMode(bannerText: String) {
        if (userRequestedStop.get()) return
        if (!isSmartTurnActive.compareAndSet(false, true)) return

        liveHandshakeWatchdogJob?.cancel()
        liveHandshakeWatchdogJob = null
        liveCommandWatchdogJob?.cancel()
        liveCommandWatchdogJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        screenLoopJob?.cancel()
        screenLoopJob = null
        audioEngine?.stop()
        audioEngine = null
        liveClient?.disconnect()
        liveClient = null

        SessionBus.log("Smart Turn Mode active — 0 idle quota burn (Flash-Lite/Flash REST + Local FastPath)")
        SessionBus.update {
            it.copy(
                state = SessionState.LISTENING,
                statusText = "Smart Turn",
                agentCaption = bannerText
            )
        }
        updateNotification("Smart Turn • Zero-idle-burn voice & screen")

        voiceTurnCapture?.stop()
        voiceTurnCapture = VoiceTurnCapture(
            appContext = applicationContext,
            onPartial = { partial ->
                if (!isPaused.get()) {
                    SessionBus.update { it.copy(userCaption = partial.takeLast(140)) }
                }
            },
            onFinal = { spoken ->
                if (!isPaused.get() && spoken.isNotBlank()) {
                    if (isContinuousSmartTurn.get()) {
                        if (PersistentTaskRules.isStopTaskCommand(spoken, hasActiveTask = true)) {
                            stopPersistentTask("voice: $spoken")
                        } else if (spoken.lowercase().let {
                                it.startsWith("airdive") || it.startsWith("hey airdive") ||
                                    it.startsWith("open ") || it.startsWith("monitor") || it.startsWith("watch")
                            }
                        ) {
                            handleSmartTurnCommand(spoken, fromVoice = true)
                        }
                    } else {
                        handleSmartTurnCommand(spoken, fromVoice = true)
                    }
                }
            },
            onLevel = { lvl ->
                SessionBus.setMicLevel(lvl)
            }
        ).also { vtc ->
            vtc.setMuted(isMuted.get() || isPaused.get())
            val ok = vtc.start()
            if (!ok) {
                SessionBus.log("On-device speech unavailable on this ROM — use orb text box for Smart Turn commands")
            }
        }
    }

    private fun handleSmartTurnCommand(command: String, fromVoice: Boolean) {
        val now = System.currentTimeMillis()
        lastUserTranscriptAtMs.set(now)
        lastUserTranscript = command
        preOpenedAppKey = null
        loopGuard.reset()
        // Phase 0.1: Bump instructionEpoch so any in-flight gesture from a prior command aborts immediately
        AirDiveAccessibilityService.instance?.bumpInstructionEpoch()

        SessionBus.log(if (fromVoice) "Voice (SmartTurn) -> $command" else "Text (SmartTurn) -> $command")

        if (PersistentTaskRules.isStopTaskCommand(command, hasActiveContinuousOrPersistentTask())) {
            SessionBus.update { it.copy(userCaption = command) }
            val stopped = stopPersistentTask(command)
            if (!stopped) {
                SessionBus.update { it.copy(agentCaption = "No active task running") }
            }
            return
        }

        // 0ms visual acknowledgment so the orb & HUD respond the instant the user speaks or presses Send
        SessionBus.update {
            it.copy(
                state = SessionState.THINKING,
                statusText = "Working...",
                userCaption = command,
                agentCaption = "Working on it..."
            )
        }

        // Phase 0.5 & 3.2: Resume an incomplete durable task (survives restarts/reconnects) when user says "continue"
        val lowerCmd = command.trim().lowercase()
        val isResumeCmd = lowerCmd in setOf("continue", "keep going", "resume", "resume task", "carry on", "go on")
        val diskCheckpoint = if (isResumeCmd && lastIncompleteGoal.isNullOrBlank()) taskStateStore.load() else null
        val savedGoal = lastIncompleteGoal ?: diskCheckpoint?.goal
        val savedPlan = if (lastIncompletePlan.isNotEmpty()) lastIncompletePlan else diskCheckpoint?.plan.orEmpty()
        val isResuming = isResumeCmd && !savedGoal.isNullOrBlank()
        val effectiveGoal = if (isResuming) {
            if (!sessionBudget.canSpendModelCall()) {
                val newLim = sessionBudget.extend()
                SessionBus.log("Extended session budget -> $newLim model calls")
            }
            SessionBus.log("Resuming durable task -> $savedGoal")
            lastIncompleteGoal = null
            lastIncompletePlan = emptyList()
            savedGoal!!
        } else {
            lastIncompleteGoal = null
            lastIncompletePlan = emptyList()
            command
        }
        val resumePlan = if (isResuming) savedPlan else emptyList()

        val continuousGoal = PersistentTaskRules.isContinuousOrGameGoal(effectiveGoal)
        smartTurnJob?.cancel()
        smartTurnJob = serviceScope.launch {
            // Keep mic listening during continuous/game loops so the user can say "stop" anytime
            if (!continuousGoal) {
                voiceTurnCapture?.setBusy(true)
            }
            try {
                var preOpenedAppName: String? = null
                if (!isResuming) {
                    // 1. Try 0-API-call LocalFastPath (including quick screen monitors & repeat loops)
                    if (tryLocalFastPath(effectiveGoal)) {
                        return@launch
                    }
                    // 2. Skip speculative pre-open if a saved zero-API recipe exists for this exact goal
                    val accNow = AirDiveAccessibilityService.instance
                    val hasRecipe = accNow != null &&
                        !continuousGoal &&
                        !PersistentTaskRules.isShowMeIntent(effectiveGoal) &&
                        recipeStore.findMatch(effectiveGoal, accNow.latestSnapshot().packageName) != null
                    if (!hasRecipe) {
                        val preApp = VoiceFastPath.detectPreOpenApp(effectiveGoal, isFinal = false)
                        if (preApp != null) {
                            SessionBus.update {
                                it.copy(state = SessionState.ACTING, statusText = "Opening $preApp", agentCaption = "Opening $preApp...")
                            }
                            accNow?.let { acc ->
                                val (ok, detail) = acc.openAppByName(preApp)
                                if (ok) {
                                    preOpenedAppName = preApp
                                    if (!detail.contains("already open", ignoreCase = true)) {
                                        SessionBus.log("Fast-path pre-opened $preApp ($detail)")
                                    }
                                }
                            }
                        }
                    }
                }
                // 3. Run Smart Turn REST vision loop (continuous up to 250 steps for games/persistent goals)
                runSmartTurnGoal(effectiveGoal, initialPlan = resumePlan, preOpenedApp = preOpenedAppName)
            } finally {
                if (!userRequestedStop.get() && isSmartTurnActive.get()) {
                    voiceTurnCapture?.setBusy(false)
                    if (!isPaused.get() && persistentTaskJob?.isActive != true) {
                        SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = "Smart Turn") }
                    }
                }
            }
        }
    }

    private fun hasActiveContinuousOrPersistentTask(): Boolean =
        persistentTaskJob?.isActive == true || isContinuousSmartTurn.get()

    private fun startScreenMonitor(spec: PersistentTaskRules.MonitorSpec) {
        persistentTaskJob?.cancel()
        val modeVerb = if (spec.notifyOnly) "Watch-only (notify)" else "Watching"
        val label = spec.description.ifBlank { "$modeVerb: ${spec.targets.joinToString("/")}" }
        activeTaskSummary = label
        SessionBus.log(
            "Persistent monitor started (0 API calls, notifyOnly=${spec.notifyOnly}) -> targets=${spec.targets.joinToString(", ")} every ${spec.intervalMs}ms"
        )
        AirDiveAccessibilityService.instance?.showMessagePill(
            if (spec.notifyOnly) "Watching (notify): ${spec.targets.joinToString("/")}"
            else "Monitoring: ${spec.targets.joinToString("/")}"
        )
        SessionBus.update {
            it.copy(
                state = SessionState.LISTENING,
                statusText = if (spec.notifyOnly) "Waiting" else "Watching",
                agentCaption = if (spec.notifyOnly) {
                    "Will notify when ${spec.targets.joinToString(" / ")} appears (no taps) — say 'stop' to cancel"
                } else {
                    "Watching for ${spec.targets.joinToString(" / ")} — say 'stop' anytime"
                }
            )
        }
        updateWatcherNotification(
            if (spec.notifyOnly) "Waiting to notify: ${spec.targets.joinToString("/")} • Tap Cancel to stop"
            else "Watching: ${spec.targets.joinToString("/")} • Tap Cancel to stop"
        )

        var launchedJob: Job? = null
        launchedJob = serviceScope.launch {
            var hits = 0
            var scanTick = 0
            val startedAtMs = System.currentTimeMillis()
            try {
                while (isActive && !userRequestedStop.get()) {
                    if (spec.timeoutMs > 0L && System.currentTimeMillis() - startedAtMs >= spec.timeoutMs) {
                        SessionBus.log("Monitor timed out after ${spec.timeoutMs / 1000L}s ($label)")
                        AirDiveAccessibilityService.instance?.showMessagePill("Watch timed out")
                        SessionBus.update { it.copy(agentCaption = "Watch timed out: $label") }
                        break
                    }
                    if (isPaused.get()) {
                        delay(300L)
                        continue
                    }
                    val acc = AirDiveAccessibilityService.instance
                    if (acc == null) {
                        delay(500L)
                        continue
                    }
                    scanTick++
                    val match = acc.findAnyElementByTexts(spec.targets)
                    var hitLabel: String? = null
                    var triggered = false
                    if (match != null) {
                        hitLabel = match.label
                        if (spec.notifyOnly) {
                            // Phase 3.3: Watch-only mode — alert the user WITHOUT tapping!
                            triggered = true
                        } else {
                            val blockedBySafety = !prefs.allowAllCommands && prefs.requireSafetyConfirm &&
                                SafetyGuard.evaluate("watch_screen", hitLabel).requiresConfirmation
                            if (blockedBySafety) {
                                SessionBus.log("Monitor skipped high-risk target '$hitLabel' (SafetyGuard)")
                                delay(spec.cooldownMs.coerceIn(250L, 5000L))
                                continue
                            }
                            triggered = toolMutex.withLock {
                                isToolExecuting.set(true)
                                try {
                                    acc.clickElement(match).ok
                                } finally {
                                    isToolExecuting.set(false)
                                }
                            }
                        }
                    } else if (scanTick % 3 == 0 && acc.latestSnapshot().elements.count { it.interactive } <= 4) {
                        // Phase 2.3: Bitmap-direct on-device ML Kit OCR (zero JPEG encode/decode)
                        val pack = captureLiveFramePack(
                            acc = acc,
                            waitIfThrottled = false,
                            retryIfBlank = false,
                            encodeJpeg = false,
                            keepBitmap = true
                        )
                        val ocrItems = try {
                            ocrEngine.recognizeFromBitmap(pack.bitmapCopy)
                        } finally {
                            pack.recycleBitmap()
                        }
                        val ocrHit = OcrScreenMerger.findMatchingTarget(ocrItems, spec.targets)
                        if (ocrHit != null) {
                            hitLabel = "${ocrHit.text} (OCR)"
                            if (spec.notifyOnly) {
                                triggered = true
                            } else {
                                val blockedBySafety = !prefs.allowAllCommands && prefs.requireSafetyConfirm &&
                                    SafetyGuard.evaluate("watch_screen", ocrHit.text).requiresConfirmation
                                if (blockedBySafety) {
                                    SessionBus.log("Monitor skipped high-risk OCR target '${ocrHit.text}' (SafetyGuard)")
                                    delay(spec.cooldownMs.coerceIn(250L, 5000L))
                                    continue
                                }
                                triggered = toolMutex.withLock {
                                    isToolExecuting.set(true)
                                    try {
                                        acc.tapNormalizedRaw(ocrHit.normX.toFloat(), ocrHit.normY.toFloat(), ocrHit.text).ok
                                    } finally {
                                        isToolExecuting.set(false)
                                    }
                                }
                            }
                        }
                    }
                    if (triggered && hitLabel != null) {
                        hits++
                        if (spec.notifyOnly) {
                            SessionBus.log("Watch-only alert #$hits -> spotted '$hitLabel' (no tap)")
                            showWatchAlertNotification(hitLabel, label)
                            acc.showMessagePill("Spotted: $hitLabel")
                            SessionBus.update {
                                it.copy(
                                    statusText = "Spotted",
                                    agentCaption = "Spotted '$hitLabel' (notify-only — did not tap)"
                                )
                            }
                        } else {
                            SessionBus.log("Monitor hit #$hits -> tapped '$hitLabel'")
                            SessionBus.update {
                                it.copy(
                                    statusText = "Watching ($hits)",
                                    agentCaption = "Auto-tapped '$hitLabel' ($hits)"
                                )
                            }
                            updateWatcherNotification("Watching: ${spec.targets.joinToString("/")} ($hits hits)")
                        }
                        if (spec.maxHits > 0 && hits >= spec.maxHits) {
                            SessionBus.log("Monitor finished after $hits hit(s)")
                            if (!spec.notifyOnly) acc.showMessagePill("Done ($hits hits)")
                            break
                        }
                        delay(spec.cooldownMs.coerceIn(250L, 5000L))
                        continue
                    }
                    delay(spec.intervalMs.coerceIn(150L, 5000L))
                }
            } finally {
                if (persistentTaskJob === launchedJob) {
                    persistentTaskJob = null
                    activeTaskSummary = null
                    if (!userRequestedStop.get() && !isPaused.get()) {
                        val idle = if (isSmartTurnActive.get()) "Smart Turn" else "Listening"
                        SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = idle) }
                        updateNotification(
                            if (isSmartTurnActive.get()) "Smart Turn • Zero-idle-burn voice & screen"
                            else "Live • Listening & watching screen"
                        )
                    }
                }
            }
        }
        persistentTaskJob = launchedJob
    }

    private fun startRepeatAction(spec: PersistentTaskRules.RepeatSpec) {
        persistentTaskJob?.cancel()
        val label = spec.description.ifBlank { "Repeating ${spec.actionType}" }
        activeTaskSummary = label
        SessionBus.log("Persistent repeat started (0 API calls) -> $label every ${spec.intervalMs}ms")
        AirDiveAccessibilityService.instance?.showMessagePill(label.take(32))
        SessionBus.update {
            it.copy(
                state = SessionState.ACTING,
                statusText = "Repeating",
                agentCaption = "$label — say 'stop' anytime"
            )
        }
        updateNotification("$label • Say 'stop' to cancel")

        var launchedJob: Job? = null
        launchedJob = serviceScope.launch {
            var cycles = 0
            try {
                while (isActive && !userRequestedStop.get()) {
                    if (isPaused.get()) {
                        delay(300L)
                        continue
                    }
                    val acc = AirDiveAccessibilityService.instance
                    if (acc == null) {
                        delay(500L)
                        continue
                    }
                    val ok = toolMutex.withLock {
                        isToolExecuting.set(true)
                        try {
                            when (spec.actionType) {
                                "tap" -> {
                                    val lbl = spec.label
                                    val byLabel = if (!lbl.isNullOrBlank()) acc.findElementByText(lbl) else null
                                    when {
                                        byLabel != null -> acc.clickElement(byLabel).ok
                                        spec.x != null && spec.y != null -> acc.tapNormalizedRaw(spec.x, spec.y, lbl).ok
                                        else -> false
                                    }
                                }
                                "swipe" -> {
                                    val sx = spec.startX ?: 500f
                                    val sy = spec.startY ?: 700f
                                    val ex = spec.endX ?: 500f
                                    val ey = spec.endY ?: 300f
                                    acc.swipeNormalized(sx, sy, ex, ey, spec.durationMs)
                                }
                                "long_press" -> {
                                    acc.longPressNormalized(spec.x ?: 500f, spec.y ?: 500f, spec.durationMs)
                                }
                                "scroll" -> {
                                    val (moved, swipe) = acc.scrollDirection(spec.direction ?: "down", spec.amount)
                                    acc.showSwipeEffect(swipe.startX, swipe.startY, swipe.endX, swipe.endY)
                                    moved
                                }
                                "press_key" -> acc.pressSystemKey(spec.key ?: "enter")
                                else -> false
                            }
                        } finally {
                            isToolExecuting.set(false)
                        }
                    }
                    if (ok) {
                        cycles++
                        if (cycles == 1 || cycles == 5 || cycles % 10 == 0) {
                            SessionBus.log("Repeat '$label' -> cycle #$cycles")
                        }
                        SessionBus.update { it.copy(statusText = "Active ($cycles)") }
                        if (spec.maxCycles > 0 && cycles >= spec.maxCycles) {
                            SessionBus.log("Repeat '$label' completed ($cycles cycles)")
                            break
                        }
                    }
                    delay(spec.intervalMs.coerceIn(80L, 10_000L))
                }
            } finally {
                if (persistentTaskJob === launchedJob) {
                    persistentTaskJob = null
                    activeTaskSummary = null
                    if (!userRequestedStop.get() && !isPaused.get()) {
                        val idle = if (isSmartTurnActive.get()) "Smart Turn" else "Listening"
                        SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = idle) }
                        updateNotification(
                            if (isSmartTurnActive.get()) "Smart Turn • Zero-idle-burn voice & screen"
                            else "Live • Listening & watching screen"
                        )
                    }
                }
            }
        }
        persistentTaskJob = launchedJob
    }

    private fun stopPersistentTask(reason: String): Boolean {
        // Phase 0.1: Always bump instructionEpoch immediately so any in-flight gesture aborts
        AirDiveAccessibilityService.instance?.bumpInstructionEpoch()
        val hadBg = persistentTaskJob?.isActive == true
        val hadContinuous = isContinuousSmartTurn.get()
        if (!hadBg && !hadContinuous) return false

        val label = activeTaskSummary ?: "active task"
        persistentTaskJob?.cancel()
        persistentTaskJob = null
        activeTaskSummary = null

        if (hadContinuous) {
            isContinuousSmartTurn.set(false)
            userInterruptedBatch.set(true)
            smartTurnJob?.cancel()
            smartTurnJob = null
        }

        SessionBus.log("Stopped $label ($reason)")
        AirDiveAccessibilityService.instance?.showMessagePill("Stopped")
        if (!userRequestedStop.get() && !isPaused.get()) {
            val idle = if (isSmartTurnActive.get()) "Smart Turn" else "Listening"
            SessionBus.update {
                it.copy(state = SessionState.LISTENING, statusText = idle, agentCaption = "Stopped $label")
            }
            updateNotification(
                if (isSmartTurnActive.get()) "Smart Turn • Zero-idle-burn voice & screen"
                else "Live • Listening & watching screen"
            )
        }
        return true
    }

    private suspend fun tryLocalFastPath(command: String): Boolean {
        // 0. Check stop-task, quick screen monitor, and quick repeat commands first (0 API calls)
        if (PersistentTaskRules.isStopTaskCommand(command, hasActiveContinuousOrPersistentTask())) {
            val stopped = stopPersistentTask(command)
            if (!stopped) {
                SessionBus.update { it.copy(agentCaption = "No active task running") }
            }
            return true
        }
        PersistentTaskRules.parseQuickMonitor(command)?.let { spec ->
            startScreenMonitor(spec)
            return true
        }
        PersistentTaskRules.parseQuickRepeat(command)?.let { spec ->
            startRepeatAction(spec)
            return true
        }

        val action = LocalFastPath.match(command) ?: return false
        val acc = AirDiveAccessibilityService.instance ?: return false
        sessionBudget.recordFastPathHit()
        SessionBus.log("LocalFastPath (0 API calls) -> $action")

        return toolMutex.withLock {
            isToolExecuting.set(true)
            try {
                when (action) {
                    LocalFastPath.Action.EndSession -> {
                        SessionBus.log("Ended session via LocalFastPath")
                        delay(120L)
                        stopSessionAndSelf()
                        true
                    }
                    is LocalFastPath.Action.OpenApp -> {
                        val (ok, detail) = acc.openAppByName(action.appName)
                        SessionBus.update { it.copy(agentCaption = if (ok) "Opened ${action.appName}" else detail) }
                        ok
                    }
                    is LocalFastPath.Action.PressKey -> {
                        acc.pressSystemKey(action.key)
                    }
                    is LocalFastPath.Action.Scroll -> {
                        val (ok, swipe) = acc.scrollDirection(action.direction, action.amount)
                        acc.showSwipeEffect(swipe.startX, swipe.startY, swipe.endX, swipe.endY)
                        ok
                    }
                    is LocalFastPath.Action.SystemControl -> {
                        val res = SystemController.execute(
                            context = this@AirDiveSessionService,
                            acc = acc,
                            action = action.action,
                            level = action.level,
                            panel = action.panel,
                            seconds = action.seconds,
                            label = action.label
                        )
                        if (res.detail.isNotBlank()) {
                            SessionBus.update { it.copy(agentCaption = res.detail) }
                        }
                        res.ok
                    }
                }
            } finally {
                isToolExecuting.set(false)
            }
        }
    }

    /**
     * Phase 3.1 — Replayable Recipes (0 API calls when the screen matches).
     * Replays a previously verified action sequence step-by-step, checking `ok && screenChanged`
     * on each step. Falls back seamlessly to the model from the current screen if any step diverges.
     */
    private suspend fun tryReplayRecipe(userGoal: String, acc: AirDiveAccessibilityService): Boolean {
        val currentPkg = acc.latestSnapshot().packageName
        val recipe = recipeStore.findMatch(userGoal, currentPkg) ?: return false
        SessionBus.log("Recipe match (${recipe.steps.size} steps, 0 API calls) -> '${recipe.displayGoal}'")
        SessionBus.update {
            it.copy(
                state = SessionState.ACTING,
                statusText = "Replaying recipe",
                agentCaption = "Replaying saved steps (0 API calls)..."
            )
        }
        val replayEpoch = acc.instructionEpoch.get()
        for ((idx, step) in recipe.steps.withIndex()) {
            if (!serviceScope.isActive || userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get()) {
                return true
            }
            val args = try {
                JSONObject(step.argsJson)
            } catch (_: Exception) {
                JSONObject()
            }
            val outcome = toolMutex.withLock {
                isToolExecuting.set(true)
                try {
                    executeToolCall(
                        call = GeminiLiveProtocol.FunctionCall(
                            id = "rcp-${idx + 1}",
                            name = step.tool,
                            args = args
                        ),
                        bypassLoopGuard = false,
                        fastSettle = false,
                        expectedEpoch = replayEpoch
                    )
                } finally {
                    isToolExecuting.set(false)
                }
            }
            val postPkg = outcome.postSnap?.packageName.orEmpty()
            val pkgMatches = step.expectedPackage.isBlank() || postPkg.isBlank() || postPkg == step.expectedPackage
            val verified = outcome.ok && pkgMatches && (!step.expectScreenChange || outcome.screenChanged)
            if (!verified) {
                recipeStore.recordReplayOutcome(recipe, succeeded = false)
                SessionBus.log("Recipe step ${idx + 1}/${recipe.steps.size} (${step.tool}) diverged — handing off to model")
                return false
            }
            sessionBudget.recordRecipeStepReplayed()
        }
        recipeStore.recordReplayOutcome(recipe, succeeded = true)
        taskStateStore.clear()
        SessionBus.log("Recipe completed cleanly (${recipe.steps.size} steps, 0 API calls) | ${sessionBudget.summaryBadge()}")
        acc.showMessagePill("Done (recipe • 0 API)")
        SessionBus.update { it.copy(agentCaption = "Done (${recipe.steps.size} steps replayed locally)") }
        return true
    }

    /** Tolerates both JSON integers (`3`) and model-emitted `#3` string IDs. */
    private fun parseElementId(args: JSONObject, key: String = "element_id"): Int {
        val raw = args.optString(key).trim().removePrefix("#")
        return raw.toIntOrNull() ?: args.optInt(key, -1)
    }

    private suspend fun runSmartTurnGoal(
        userGoal: String,
        initialPlan: List<String> = emptyList(),
        preOpenedApp: String? = null
    ) {
        val acc = AirDiveAccessibilityService.instance
        if (acc == null) {
            SessionBus.log("Smart Turn aborted: Accessibility disabled")
            return
        }
        val continuousMode = PersistentTaskRules.isContinuousOrGameGoal(userGoal)
        val showMeOnly = !continuousMode && PersistentTaskRules.isShowMeIntent(userGoal)
        val maxSteps = if (continuousMode) MAX_CONTINUOUS_STEPS else MAX_SMART_TURN_STEPS

        // Phase 3.1: Replay verified saved recipe locally (0 API calls!) before invoking any model
        if (initialPlan.isEmpty() && !continuousMode && !showMeOnly) {
            if (tryReplayRecipe(userGoal, acc)) return
        }

        if (continuousMode) {
            isContinuousSmartTurn.set(true)
            activeTaskSummary = userGoal.take(36)
            SessionBus.log("Continuous / Game Mode active (up to $maxSteps steps — say 'stop' anytime)")
            updateWatcherNotification("Active task: ${userGoal.take(30)} • Tap Cancel to stop")
        }

        val historyRecords = mutableListOf<SmartTurnClient.TurnRecord>()
        val recordedSteps = mutableListOf<RecipeStore.RecipeStep>()
        if (!preOpenedApp.isNullOrBlank() && !continuousMode && !showMeOnly) {
            recordedSteps.add(
                RecipeStore.RecipeStep(
                    tool = "open_app",
                    argsJson = JSONObject().put("app_name", preOpenedApp).toString(),
                    expectScreenChange = false
                )
            )
        }
        val startPackage = if (!preOpenedApp.isNullOrBlank()) "" else acc.latestSnapshot().packageName
        val goalStartMs = System.currentTimeMillis()
        var activePlan: List<String> = initialPlan.take(5)
        var prevTreeSig: Int? = null
        var prevVisualOutline: ByteArray? = null
        var carriedOutcome: ToolExecOutcome? = null
        var lastStepFailedOrUnchanged = false
        var forceLookNextStep = false
        var finishedCleanly = false
        var consecutiveAppFailures = 0
        var lastFailPackage = ""
        userInterruptedBatch.set(false)

        try {
            for (step in 1..maxSteps) {
                if (!serviceScope.isActive || userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get()) {
                    break
                }
                val stepEpoch = acc.instructionEpoch.get()

                // Phase 1.3/1.4: Depth-limited quickLoadingProbe before waiting patiently (0 API calls)
                if (acc.quickLoadingProbe().isLoading) {
                    carriedOutcome = null
                    acc.awaitLoadingComplete(
                        maxWaitMs = if (step == 1) 1500L else 3200L,
                        onStillLoading = { reason ->
                            SessionBus.log("Waiting for screen to finish loading ($reason)...")
                            SessionBus.update {
                                it.copy(state = SessionState.THINKING, statusText = "Loading...")
                            }
                        },
                        isCancelled = { !serviceScope.isActive || userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get() }
                    )
                    if (!serviceScope.isActive || userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get()) {
                        break
                    }
                }

                SessionBus.update {
                    it.copy(
                        state = SessionState.THINKING,
                        statusText = if (continuousMode) "Playing ($step)" else "Thinking ($step)"
                    )
                }
                val clockLabel = SmartTurnClient.formatSessionClock(System.currentTimeMillis() - goalStartMs)

                // Phase 1.6 (Carry-Forward) + Phase 2.1 (VisionGate tree-only on rich trees)
                val reusable = carriedOutcome
                val uiDriftMs = if (reusable != null) (acc.getLastUiChangeTimestamp() - reusable.postUiTs) else Long.MAX_VALUE
                val canReuse = reusable != null &&
                    reusable.postSnap != null &&
                    !forceLookNextStep &&
                    (uiDriftMs <= 250L || acc.latestSnapshot().signature == reusable.postSnap.signature)
                carriedOutcome = null

                var snap: ScreenElementsSnapshot
                var screenshot: String?
                var visualOutline: ByteArray?
                var enrichedSummary: String
                var ocrLoading: LoadingDetector.LoadingSignal

                if (canReuse && reusable?.postSnap != null) {
                    snap = reusable.postSnap
                    val interactiveCount = snap.elements.count { it.interactive }
                    val needImage = VisionGate.shouldAttachScreenshot(
                        stepIndex = step,
                        interactiveCount = interactiveCount,
                        continuousMode = continuousMode,
                        lastStepFailedOrUnchanged = lastStepFailedOrUnchanged,
                        forceLook = forceLookNextStep,
                        hasOverlayOrDialog = snap.stateContext.isDialogOrOverlay,
                        userGoal = userGoal
                    )
                    if (needImage && reusable.postFrame == null) {
                        val pack = captureLiveFramePack(
                            acc = acc,
                            waitIfThrottled = !continuousMode,
                            encodeJpeg = true,
                            keepBitmap = false
                        )
                        screenshot = pack.jpegBase64
                        visualOutline = pack.visualOutline ?: reusable.postOutline
                    } else {
                        screenshot = if (needImage) reusable.postFrame else null
                        visualOutline = reusable.postOutline
                    }
                    enrichedSummary = reusable.postEnrichedSummary ?: snap.summaryText
                    ocrLoading = LoadingDetector.LoadingSignal(reusable.postOcrLoading, if (reusable.postOcrLoading) "OCR loading" else "")
                } else {
                    snap = acc.inspectScreenElements()
                    val interactiveCount = snap.elements.count { it.interactive }
                    val sparseForOcr = interactiveCount <= 4
                    val needImage = VisionGate.shouldAttachScreenshot(
                        stepIndex = step,
                        interactiveCount = interactiveCount,
                        continuousMode = continuousMode,
                        lastStepFailedOrUnchanged = lastStepFailedOrUnchanged,
                        forceLook = forceLookNextStep,
                        hasOverlayOrDialog = snap.stateContext.isDialogOrOverlay,
                        userGoal = userGoal
                    )
                    if (needImage || sparseForOcr) {
                        val pack = captureLiveFramePack(
                            acc = acc,
                            waitIfThrottled = !continuousMode,
                            encodeJpeg = needImage,
                            keepBitmap = sparseForOcr
                        )
                        screenshot = if (needImage) pack.jpegBase64 else null
                        visualOutline = pack.visualOutline
                        val ocrPair = try {
                            enrichSparseScreenWithOcr(snap, pack.jpegBase64, pack.bitmapCopy)
                        } finally {
                            pack.recycleBitmap()
                        }
                        enrichedSummary = ocrPair.first
                        ocrLoading = ocrPair.second
                    } else {
                        // Phase 2.1: Rich tree — skip screenshot capture/upload completely!
                        screenshot = null
                        visualOutline = latestVisualOutline(acc)
                        enrichedSummary = snap.summaryText
                        ocrLoading = LoadingDetector.LoadingSignal(false)
                    }
                }
                forceLookNextStep = false

                // If on-device OCR reads "Loading 45%" / "Connecting..." / "Downloading assets..." off a game canvas,
                // wait patiently locally (0 API calls!) up to 3 cycles before asking the AI to act!
                var ocrWaits = 0
                while (ocrLoading.isLoading && ocrWaits < 3 && serviceScope.isActive &&
                    !userRequestedStop.get() && !isPaused.get() && !userInterruptedBatch.get()
                ) {
                    ocrWaits++
                    SessionBus.log("OCR detected game/canvas loading (${ocrLoading.reason}) — waiting locally ($ocrWaits/3)...")
                    SessionBus.update { it.copy(state = SessionState.THINKING, statusText = "Loading...") }
                    delay(2200L)
                    if (!serviceScope.isActive || userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get()) break
                    snap = acc.inspectScreenElements(forceRefresh = true)
                    val rePack = captureLiveFramePack(
                        acc = acc,
                        waitIfThrottled = false,
                        encodeJpeg = true,
                        keepBitmap = snap.elements.count { it.interactive } <= 4
                    )
                    screenshot = rePack.jpegBase64
                    visualOutline = rePack.visualOutline
                    val reOcr = try {
                        enrichSparseScreenWithOcr(snap, rePack.jpegBase64, rePack.bitmapCopy)
                    } finally {
                        rePack.recycleBitmap()
                    }
                    enrichedSummary = reOcr.first
                    ocrLoading = reOcr.second
                }
                if (!serviceScope.isActive || userRequestedStop.get() || isPaused.get() || userInterruptedBatch.get()) {
                    break
                }

                val sparseCanvas = snap.elements.size <= 3
                val treeUnchanged = if (sparseCanvas && prevVisualOutline != null) {
                    !VisualScreenDiff.outlineDiffers(prevVisualOutline, visualOutline)
                } else {
                    prevTreeSig != null && snap.signature == prevTreeSig
                }
                prevTreeSig = snap.signature
                prevVisualOutline = visualOutline

                // Phase 3.6: Per-session Spend Guard
                if (!sessionBudget.canSpendModelCall()) {
                    lastIncompleteGoal = userGoal
                    lastIncompletePlan = activePlan
                    taskStateStore.save(
                        TaskStateStore.TaskCheckpoint(
                            goal = userGoal,
                            plan = activePlan,
                            stepIndex = step,
                            lastScreenSignature = snap.signature,
                            lastPackageName = snap.packageName,
                            pauseReason = "budget_limit"
                        )
                    )
                    val msg = "Session budget reached (${sessionBudget.summaryBadge()}) — say 'continue' to add +${SessionBudget.EXTENSION_INCREMENT}"
                    SessionBus.log(msg)
                    acc.showMessagePill("Budget limit — say 'continue'")
                    SessionBus.update {
                        it.copy(state = SessionState.LISTENING, statusText = "Budget cap", agentCaption = msg)
                    }
                    finishedCleanly = true
                    return
                }

                // Phase 3.5: Learned per-app quirks injected into prompt
                val quirksHint = appQuirksStore.promptHintFor(snap.packageName)
                sessionBudget.recordModelCall(withImage = screenshot != null)

                val decision = smartTurnClient.decideNextAction(
                    geminiApiKey = prefs.apiKey,
                    userGoal = userGoal,
                    stepIndex = step,
                    clockLabel = clockLabel,
                    historyRecords = historyRecords,
                    screenElements = enrichedSummary,
                    screenshotBase64 = screenshot,
                    allowAllCommands = prefs.allowAllCommands,
                    memoryBlock = memoryStore.promptBlock(),
                    activePlan = activePlan,
                    treeUnchangedSinceLastStep = treeUnchanged,
                    continuousMode = continuousMode,
                    appQuirksHint = quirksHint,
                    showMeOnly = showMeOnly,
                    backupApiKey = prefs.backupApiKey,
                    backupBaseUrl = prefs.backupBaseUrl,
                    backupModelId = prefs.backupModelId
                )

                if (!decision.ok) {
                    val errMsg = decision.error ?: "Smart Turn request failed"
                    SessionBus.log("Smart Turn error: $errMsg")
                    SessionBus.update {
                        it.copy(
                            state = SessionState.ERROR,
                            statusText = if (decision.isQuotaError) "Quota Full" else "Turn Error",
                            agentCaption = if (decision.isQuotaError) {
                                "All free models hit quota. Add a free OpenRouter/Groq backup key in Preferences."
                            } else {
                                errMsg.take(120)
                            }
                        )
                    }
                    finishedCleanly = true
                    return
                }

                if (activePlan.isEmpty() && decision.plan.isNotEmpty() && !continuousMode) {
                    activePlan = decision.plan.take(5)
                    SessionBus.log("Plan -> ${activePlan.joinToString(" | ")}")
                }

                if (decision.message.isNotBlank()) {
                    SessionBus.update { it.copy(agentCaption = decision.message) }
                }

                val stopTool = decision.tool.lowercase()
                if (stopTool == "done" || stopTool == "uncertain_complete" || stopTool == "stuck") {
                    finishedCleanly = true
                    lastIncompleteGoal = null
                    lastIncompletePlan = emptyList()
                    taskStateStore.clear()
                    if (stopTool == "done" && !continuousMode && !showMeOnly && recordedSteps.isNotEmpty()) {
                        if (recipeStore.saveSuccessfulRun(userGoal, startPackage, recordedSteps)) {
                            SessionBus.log("Saved replayable recipe (${recordedSteps.size} steps) for future 0-API repeats")
                        }
                    }
                    val label = when (stopTool) {
                        "uncertain_complete" -> decision.message.ifBlank { "Finished (please check screen)" }
                        "stuck" -> decision.message.ifBlank { "Unable to proceed further" }
                        else -> decision.message.ifBlank { "Done" }
                    }
                    SessionBus.log("Smart Turn $stopTool [$clockLabel] (${decision.modelUsed}) | ${sessionBudget.summaryBadge()}: $label")
                    if (label.isNotBlank()) {
                        acc.showMessagePill(label)
                    }
                    return
                }

                val modeTag = if (screenshot == null) "tree-only" else "vision"
                SessionBus.log("Smart Turn step $step [$clockLabel] (${decision.modelUsed}, $modeTag) -> ${decision.tool}")
                val outcome = toolMutex.withLock {
                    isToolExecuting.set(true)
                    try {
                        executeToolCall(
                            call = GeminiLiveProtocol.FunctionCall(
                                id = "st-$step",
                                name = decision.tool,
                                args = decision.args
                            ),
                            bypassLoopGuard = continuousMode,
                            fastSettle = continuousMode,
                            expectedEpoch = stepEpoch
                        )
                    } finally {
                        isToolExecuting.set(false)
                    }
                }

                // Phase 3.5: Learn per-app quirks asynchronously (zero disk I/O on step hot path)
                val pkgForQuirk = snap.packageName
                val toolForQuirk = decision.tool
                val okForQuirk = outcome.ok
                val changedForQuirk = outcome.screenChanged
                serviceScope.launch {
                    appQuirksStore.recordOutcome(
                        packageName = pkgForQuirk,
                        toolName = toolForQuirk,
                        ok = okForQuirk,
                        screenChanged = changedForQuirk
                    )
                }

                // If the model launched a zero-API-call persistent monitor or repeater, hand off cleanly!
                if (stopTool in setOf("watch_screen", "repeat_action") && outcome.ok) {
                    finishedCleanly = true
                    lastIncompleteGoal = null
                    lastIncompletePlan = emptyList()
                    taskStateStore.clear()
                    SessionBus.log("Handed off continuous goal to local background runner ($stopTool)")
                    return
                }

                // Phase 3.1: Record verified replayable step
                if (outcome.ok && !continuousMode && !showMeOnly && stopTool !in setOf("look", "annotate_screen", "wait")) {
                    recordedSteps.add(
                        RecipeStore.RecipeStep(
                            tool = decision.tool,
                            argsJson = decision.args.toString(),
                            expectedPackage = outcome.postSnap?.packageName.orEmpty(),
                            expectScreenChange = true
                        )
                    )
                }

                // Phase 3.2: Persist durable checkpoint asynchronously off the step hot path
                if (!continuousMode) {
                    val cp = TaskStateStore.TaskCheckpoint(
                        goal = userGoal,
                        plan = activePlan,
                        stepIndex = step,
                        lastScreenSignature = outcome.postSnap?.signature ?: snap.signature,
                        lastPackageName = outcome.postSnap?.packageName ?: snap.packageName
                    )
                    serviceScope.launch { taskStateStore.save(cp) }
                }

                // Phase 3.7: Two failures in the same app, then stop and ask the user
                if (!continuousMode && stopTool !in setOf("wait", "look", "annotate_screen")) {
                    if (!outcome.ok || !outcome.screenChanged) {
                        if (snap.packageName == lastFailPackage) {
                            consecutiveAppFailures++
                        } else {
                            lastFailPackage = snap.packageName
                            consecutiveAppFailures = 1
                        }
                        if (consecutiveAppFailures >= 2) {
                            lastIncompleteGoal = userGoal
                            lastIncompletePlan = activePlan
                            taskStateStore.save(
                                TaskStateStore.TaskCheckpoint(
                                    goal = userGoal,
                                    plan = activePlan,
                                    stepIndex = step,
                                    lastScreenSignature = outcome.postSnap?.signature ?: snap.signature,
                                    lastPackageName = snap.packageName,
                                    pauseReason = "two_consecutive_failures"
                                )
                            )
                            val askMsg = "2 tries didn't work here — tap it yourself or tell me what to try next"
                            SessionBus.log("Two consecutive failed/no-effect steps in ${snap.packageName} — pausing to ask user")
                            acc.showMessagePill("Need help — 2 tries failed")
                            SessionBus.update {
                                it.copy(
                                    state = SessionState.LISTENING,
                                    statusText = "Need input",
                                    agentCaption = askMsg
                                )
                            }
                            finishedCleanly = true
                            return
                        }
                    } else {
                        consecutiveAppFailures = 0
                    }
                }

                forceLookNextStep = (stopTool == "look")
                carriedOutcome = if (outcome.postSnap != null) outcome else null
                lastStepFailedOrUnchanged = (stopTool != "wait" && stopTool != "look") && (!outcome.ok || !outcome.screenChanged)

                val notePart = if (outcome.note.isNotBlank()) " note=${outcome.note}" else ""
                val critPart = if (decision.successCriterion.isNotBlank()) " goal=${decision.successCriterion.take(50)}" else ""
                val safeArgs = VisionGate.redactToolArgs(decision.tool, decision.args)
                val outcomeSummary = "${decision.tool}($safeArgs) -> ok=${outcome.ok}, screen_changed=${outcome.screenChanged}$critPart$notePart"
                val headerLine = snap.summaryText.lineSequence().firstOrNull().orEmpty()
                val modelJson = decision.rawJson.ifBlank {
                    JSONObject().put("tool", decision.tool).put("args", decision.args).toString()
                }
                historyRecords.add(
                    SmartTurnClient.TurnRecord(
                        step = step,
                        clockLabel = clockLabel,
                        screenHeader = headerLine,
                        screenshotBase64 = screenshot,
                        modelJson = modelJson,
                        outcomeSummary = outcomeSummary
                    )
                )
                while (historyRecords.size > MAX_HISTORY_WINDOW) {
                    historyRecords.removeAt(0)
                }
                if (stopTool != "wait" && stopTool != "look" && (!outcome.ok || !outcome.screenChanged)) {
                    activePlan = emptyList()
                }
            }

            // Phase 0.5 & 3.2: Explicit durable pause state if we hit the step cap without finishing
            if (!finishedCleanly && !userRequestedStop.get() && !isPaused.get() && !userInterruptedBatch.get()) {
                lastIncompleteGoal = userGoal
                lastIncompletePlan = activePlan
                taskStateStore.save(
                    TaskStateStore.TaskCheckpoint(
                        goal = userGoal,
                        plan = activePlan,
                        stepIndex = maxSteps,
                        lastScreenSignature = prevTreeSig ?: 0,
                        lastPackageName = acc.latestSnapshot().packageName,
                        pauseReason = "step_limit"
                    )
                )
                val msg = "Paused after $maxSteps steps — say 'continue' to keep going"
                SessionBus.log("Reached step limit ($maxSteps) for '${userGoal.take(40)}' — say 'continue' to resume")
                acc.showMessagePill("Paused ($maxSteps steps) — say 'continue'")
                SessionBus.update {
                    it.copy(
                        state = SessionState.LISTENING,
                        statusText = "Paused ($maxSteps)",
                        agentCaption = msg
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            if (continuousMode) {
                isContinuousSmartTurn.set(false)
                if (persistentTaskJob?.isActive != true) {
                    activeTaskSummary = null
                }
            }
        }
    }

    private fun toggleMute() {
        val next = !isMuted.get()
        isMuted.set(next)
        audioEngine?.setMuted(next)
        voiceTurnCapture?.setMuted(next)
        SessionBus.update { it.copy(isMuted = next) }
        SessionBus.log(if (next) "Microphone muted" else "Microphone unmuted")
    }

    private fun togglePause() {
        val next = !isPaused.get()
        isPaused.set(next)
        if (next) {
            // Phase 0.1: Immediately invalidate any in-flight gesture on pause
            AirDiveAccessibilityService.instance?.bumpInstructionEpoch()
            audioEngine?.clearPlaybackBuffer()
            audioEngine?.setMuted(true)
            voiceTurnCapture?.setMuted(true)
            SessionBus.update { it.copy(state = SessionState.PAUSED, statusText = "Paused", isMuted = true) }
            updateNotification("Paused • Tap orb to resume")
            SessionBus.log("Session paused")
        } else {
            audioEngine?.setMuted(isMuted.get())
            voiceTurnCapture?.setMuted(isMuted.get())
            val label = if (isSmartTurnActive.get()) "Smart Turn" else "Listening"
            SessionBus.update {
                it.copy(state = SessionState.LISTENING, statusText = label, isMuted = isMuted.get())
            }
            updateNotification(if (isSmartTurnActive.get()) "Smart Turn • Zero-idle-burn voice & screen" else "Live • Listening & watching screen")
            SessionBus.log("Session resumed")
        }
    }

    private fun sendTextCommand(text: String) {
        if (text.isBlank()) return
        if (isSmartTurnActive.get()) {
            handleSmartTurnCommand(text, fromVoice = false)
            return
        }
        // Never drop a user command if Live WebSocket is still connecting or reconnecting!
        if (liveClient?.isSessionReady() != true && prefs.engineMode == PrefsManager.ENGINE_AUTO) {
            SessionBus.log("Live socket not ready when command arrived — executing immediately via Smart Turn")
            activateSmartTurnMode("Smart Turn ready")
            handleSmartTurnCommand(text, fromVoice = false)
            return
        }
        val now = System.currentTimeMillis()
        lastUserTranscriptAtMs.set(now)
        lastUserTranscript = text
        preOpenedAppKey = null
        loopGuard.reset()
        AirDiveAccessibilityService.instance?.bumpInstructionEpoch()
        SessionBus.log("Text -> $text")
        SessionBus.update {
            it.copy(
                state = SessionState.THINKING,
                statusText = "Working...",
                userCaption = text,
                agentCaption = "Working on it..."
            )
        }
        serviceScope.launch {
            // 1. Try 0-API-call LocalFastPath first even in Live mode!
            if (tryLocalFastPath(text)) {
                if (!isPaused.get() && liveClient?.isSessionReady() == true) {
                    SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = "Listening") }
                }
                return@launch
            }
            val acc = AirDiveAccessibilityService.instance
            // 2. Try 0-API-call saved Recipe Replay!
            if (acc != null && !PersistentTaskRules.isContinuousOrGameGoal(text) &&
                !PersistentTaskRules.isShowMeIntent(text) && tryReplayRecipe(text, acc)
            ) {
                if (!isPaused.get() && liveClient?.isSessionReady() == true) {
                    SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = "Listening") }
                }
                return@launch
            }
            // 3. Speculative app pre-open so target app is already up before Gemini responds
            val preApp = VoiceFastPath.detectPreOpenApp(text, isFinal = false)
            if (preApp != null && acc != null) {
                val (ok, detail) = acc.openAppByName(preApp)
                if (ok && !detail.contains("already open", ignoreCase = true)) {
                    SessionBus.log("Fast-path pre-opened $preApp ($detail)")
                }
            }
            captureLiveFrame(acc, waitIfThrottled = false, retryIfBlank = false).first?.let {
                if (liveClient?.sendVideoFrame(it, priority = true) == true) {
                    lastFrameSentMs.set(System.currentTimeMillis())
                }
            }
            val sentAtMs = System.currentTimeMillis()
            val sent = liveClient?.sendText(text) == true
            if (!sent && prefs.engineMode == PrefsManager.ENGINE_AUTO) {
                activateSmartTurnMode("Smart Turn ready")
                handleSmartTurnCommand(text, fromVoice = false)
                return@launch
            }
            // 4. Mobile 4G half-open WebSocket watchdog: if zero server packets arrive in 5.5s, fail over!
            if (sent && prefs.engineMode == PrefsManager.ENGINE_AUTO) {
                liveCommandWatchdogJob?.cancel()
                liveCommandWatchdogJob = serviceScope.launch {
                    delay(5500L)
                    if (!userRequestedStop.get() && !isPaused.get() && !isSmartTurnActive.get() &&
                        lastServerActivityMs.get() < sentAtMs && !isToolExecuting.get()
                    ) {
                        SessionBus.log("Live WebSocket stalled for 5.5s on mobile network — failing over command to Smart Turn")
                        activateSmartTurnMode("Smart Turn ready")
                        handleSmartTurnCommand(text, fromVoice = false)
                    }
                }
            }
        }
    }

    private fun registerScreenOffReceiver() {
        if (screenOffRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenOffRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterScreenOffReceiver() {
        if (!screenOffRegistered) return
        screenOffRegistered = false
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: Exception) {
        }
    }

    private fun cleanupSession() {
        // Phase 0.1 & 0.4: Unified teardown used by normal stop AND showFatalError()
        AirDiveAccessibilityService.instance?.bumpInstructionEpoch()
        liveHandshakeWatchdogJob?.cancel()
        liveHandshakeWatchdogJob = null
        liveCommandWatchdogJob?.cancel()
        liveCommandWatchdogJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        smartTurnJob?.cancel()
        smartTurnJob = null
        persistentTaskJob?.cancel()
        persistentTaskJob = null
        activeTaskSummary = null
        isContinuousSmartTurn.set(false)
        screenLoopJob?.cancel()
        screenLoopJob = null
        hudObserverJob?.cancel()
        hudObserverJob = null
        micObserverJob?.cancel()
        micObserverJob = null

        activeLiveToolJobs.values.forEach { it.cancel() }
        activeLiveToolJobs.clear()
        cancelledToolIds.clear()

        pendingNotifConfirm?.complete(false)
        pendingNotifConfirm = null
        cancelConfirmationNotification()

        unregisterNetworkMonitor()
        unregisterScreenOffReceiver()

        audioEngine?.stop()
        audioEngine = null

        voiceTurnCapture?.stop()
        voiceTurnCapture = null
        isSmartTurnActive.set(false)

        screenStream?.stop()
        screenStream = null

        liveClient?.disconnect()
        liveClient = null

        AirDiveAccessibilityService.instance?.let { acc ->
            acc.gestureGuard = null
            acc.onUserTouchInterrupt = null
            acc.onScreenConfigChanged = null
            acc.clearArmedInstructionEpoch()
            acc.detachAnnotationCanvas()
        }

        hud?.dismiss()
        hud = null
        SessionBus.setMicLevel(0f)
    }

    private fun stopSessionAndSelf() {
        userRequestedStop.set(true)
        cleanupSession()
        SessionBus.update {
            it.copy(state = SessionState.IDLE, statusText = "Ready")
        }
        SessionBus.setMicLevel(0f)
        SessionBus.flushSync()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        nm.createNotificationChannel(channel)

        val confirmChannel = NotificationChannel(
            CONFIRM_CHANNEL_ID,
            "AirDive Safety Confirmations",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Allow or Deny high-risk actions when running without the floating orb"
        }
        nm.createNotificationChannel(confirmChannel)
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getService(
            this,
            6,
            Intent(this, AirDiveSessionService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val muteIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AirDiveSessionService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AirDiveSessionService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseLabel = if (isPaused.get()) "Resume" else "Pause"
        val muteLabel = if (isMuted.get()) "Unmute" else "Mute"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("AirDive Live Copilot")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, pauseLabel, pauseIntent)
            .addAction(android.R.drawable.ic_lock_silent_mode, muteLabel, muteIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification(content: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(content))
    }

    /** Phase 3.3/3.4: Ongoing notification for active watch/continuous tasks with one-tap Cancel. */
    private fun updateWatcherNotification(content: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelTaskIntent = PendingIntent.getService(
            this,
            7,
            Intent(this, AirDiveSessionService::class.java).apply { action = ACTION_STOP_TASK },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AirDiveSessionService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("AirDive Active Monitor")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel Task", cancelTaskIntent)
            .addAction(android.R.drawable.ic_lock_power_off, "Stop All", stopIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notif)
    }

    /** Phase 3.3: High-priority alert when a notify-only watch target appears on screen. */
    private fun showWatchAlertNotification(targetLabel: String, desc: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CONFIRM_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("AirDive Spotted: $targetLabel")
            .setContentText("$desc — appeared on screen (no tap performed)")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(WATCH_ALERT_NOTIFICATION_ID, notif)
    }

    /** Phase 0.4: Error notification with one-tap Retry & Stop actions after fatal teardown. */
    private fun updateErrorNotification(content: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val retryIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, AirDiveSessionService::class.java).apply { action = ACTION_RETRY },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AirDiveSessionService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("AirDive Session Stopped")
            .setContentText(content)
            .setOngoing(false)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_rotate, "Retry", retryIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dismiss", stopIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notif)
    }

    /** Phase 0.3: Actionable Allow/Deny notification for orb-less Minimal HUD mode. */
    private fun showConfirmationNotification(reason: String) {
        val allowIntent = PendingIntent.getService(
            this,
            4,
            Intent(this, AirDiveSessionService::class.java).apply { action = ACTION_CONFIRM_ALLOW },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val denyIntent = PendingIntent.getService(
            this,
            5,
            Intent(this, AirDiveSessionService::class.java).apply { action = ACTION_CONFIRM_DENY },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CONFIRM_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("AirDive Safety Check")
            .setContentText(reason)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_send, "Allow", allowIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Deny", denyIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(CONFIRM_NOTIFICATION_ID, notif)
    }

    private fun cancelConfirmationNotification() {
        try {
            getSystemService(NotificationManager::class.java).cancel(CONFIRM_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    companion object {
        const val ACTION_START = "com.airdive.agent.ACTION_START"
        const val ACTION_STOP = "com.airdive.agent.ACTION_STOP"
        const val ACTION_TOGGLE_MUTE = "com.airdive.agent.ACTION_TOGGLE_MUTE"
        const val ACTION_TOGGLE_PAUSE = "com.airdive.agent.ACTION_TOGGLE_PAUSE"
        const val ACTION_STOP_TASK = "com.airdive.agent.ACTION_STOP_TASK"
        const val ACTION_DEBUG_COMMAND = "com.airdive.agent.ACTION_DEBUG_COMMAND"
        const val ACTION_RETRY = "com.airdive.agent.ACTION_RETRY"
        const val ACTION_CONFIRM_ALLOW = "com.airdive.agent.ACTION_CONFIRM_ALLOW"
        const val ACTION_CONFIRM_DENY = "com.airdive.agent.ACTION_CONFIRM_DENY"
        const val EXTRA_AUTO_HOME = "extra_auto_home"
        const val EXTRA_DEBUG_COMMAND = "extra_debug_command"
        const val EXTRA_PROJECTION_CODE = "extra_projection_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        private const val CHANNEL_ID = "airdive_live_channel"
        private const val CONFIRM_CHANNEL_ID = "airdive_confirm_channel"
        private const val NOTIFICATION_ID = 4041
        private const val CONFIRM_NOTIFICATION_ID = 4042
        private const val WATCH_ALERT_NOTIFICATION_ID = 4043
        private const val MAX_RECONNECT_ATTEMPTS = 15
        private const val MAX_SMART_TURN_STEPS = 18
        private const val MAX_CONTINUOUS_STEPS = 250
        private const val MAX_HISTORY_WINDOW = 8

        fun start(
            context: Context,
            autoHome: Boolean = true,
            projectionResultCode: Int = Activity.RESULT_CANCELED,
            projectionData: Intent? = null
        ) {
            val intent = Intent(context, AirDiveSessionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_AUTO_HOME, autoHome)
                if (projectionResultCode == Activity.RESULT_OK && projectionData != null) {
                    putExtra(EXTRA_PROJECTION_CODE, projectionResultCode)
                    putExtra(EXTRA_PROJECTION_DATA, projectionData)
                }
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AirDiveSessionService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
