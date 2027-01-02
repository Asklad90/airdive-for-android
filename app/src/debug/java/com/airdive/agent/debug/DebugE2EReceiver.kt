package com.airdive.agent.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.airdive.agent.BuildConfig
import com.airdive.agent.accessibility.AirDiveAccessibilityService
import com.airdive.agent.core.LocalFastPath
import com.airdive.agent.core.SessionBus
import com.airdive.agent.core.VisualScreenDiff
import com.airdive.agent.data.PrefsManager
import com.airdive.agent.service.AirDiveSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Debug-only ADB E2E benchmark & live multi-task Gemini stress-test receiver.
 * Compiled ONLY in `debug` builds and guarded by `BuildConfig.DEBUG`.
 */
class DebugE2EReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val appCtx = context.applicationContext
        when (intent.action) {
            ACTION_CONFIGURE -> handleConfigure(appCtx, intent)
            ACTION_SEND_COMMAND -> handleSendCommand(appCtx, intent)
            ACTION_RUN_BENCHMARK -> {
                // Do NOT use goAsync() for a multi-minute E2E suite — Android fires a Broadcast ANR
                // ("AirDive isn't responding") if PendingResult isn't finished within ~60s!
                // AirDiveAccessibilityService + AirDiveSessionService keep the process alive cleanly.
                val b64Goals = intent.getStringExtra("live_goals_b64").orEmpty().trim()
                val liveGoalsRaw = if (b64Goals.isNotEmpty()) {
                    String(android.util.Base64.decode(b64Goals, android.util.Base64.DEFAULT), Charsets.UTF_8).trim()
                } else {
                    intent.getStringExtra("live_goals")
                        ?.ifBlank { intent.getStringExtra("live_goal") }
                        .orEmpty()
                        .trim()
                }
                scope.launch {
                    try {
                        runOnDeviceBenchmark(appCtx, liveGoalsRaw)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Benchmark crashed", t)
                        writeReport(appCtx, JSONObject().put("ok", false).put("error", t.toString()))
                    }
                }
            }
        }
    }

    private fun handleConfigure(context: Context, intent: Intent) {
        val prefs = PrefsManager(context)
        intent.getStringExtra("api_key")?.let { prefs.apiKey = it }
        intent.getStringExtra("engine_mode")?.let { prefs.engineMode = it }
        if (intent.hasExtra("allow_all")) {
            prefs.allowAllCommands = intent.getBooleanExtra("allow_all", true)
        }
        if (intent.hasExtra("minimal_hud")) {
            prefs.minimalHudNoOrb = intent.getBooleanExtra("minimal_hud", true)
        }
        Log.i(TAG, "Configured prefs: engine=${prefs.engineMode}, hasKey=${prefs.apiKey.isNotBlank()}, allowAll=${prefs.allowAllCommands}")
    }

    private fun handleSendCommand(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("command").orEmpty().trim()
        if (cmd.isEmpty()) return
        val svcIntent = Intent(context, AirDiveSessionService::class.java).apply {
            action = AirDiveSessionService.ACTION_DEBUG_COMMAND
            putExtra(AirDiveSessionService.EXTRA_DEBUG_COMMAND, cmd)
        }
        context.startService(svcIntent)
        Log.i(TAG, "Forwarded debug command -> $cmd")
    }

    private suspend fun runOnDeviceBenchmark(context: Context, liveGoalsRaw: String) {
        val results = JSONArray()
        var allPassed = true

        fun record(name: String, passed: Boolean, elapsedMs: Long, detail: String) {
            if (!passed) allPassed = false
            val line = "[E2E_BENCH] $name | pass=$passed | ${elapsedMs}ms | $detail"
            Log.i(TAG, line)
            SessionBus.log(line)
            results.put(
                JSONObject()
                    .put("name", name)
                    .put("passed", passed)
                    .put("elapsed_ms", elapsedMs)
                    .put("detail", detail)
            )
        }

        // Wait up to 8s for AccessibilityService to bind
        var acc: AirDiveAccessibilityService? = null
        val waitStart = System.currentTimeMillis()
        while (acc == null && System.currentTimeMillis() - waitStart < 8000L) {
            acc = AirDiveAccessibilityService.instance
            if (acc == null) delay(250L)
        }
        if (acc == null) {
            record("accessibility_bound", false, System.currentTimeMillis() - waitStart, "AirDiveAccessibilityService is NOT bound")
            writeReport(context, JSONObject().put("ok", false).put("results", results))
            return
        }
        record("accessibility_bound", true, System.currentTimeMillis() - waitStart, "Bound cleanly on API ${android.os.Build.VERSION.SDK_INT}")

        // 1. Paraphrase LocalFastPath -> open Settings on real Android OS
        val t1 = System.currentTimeMillis()
        val matchedOpen = LocalFastPath.match("fire up settings")
        val openAppName = (matchedOpen as? LocalFastPath.Action.OpenApp)?.appName ?: "settings"
        var (opened, openDetail) = acc.openAppByName(openAppName)
        delay(1200L)
        var snapSettings = acc.inspectScreenElements(forceRefresh = true)
        if (snapSettings.packageName == "android") {
            // Cold-boot software-GPU emulator occasionally shows an ANR dialog ("Wait" / "Close app")
            acc.tapElementByText("Wait")
            delay(600L)
            val retry = acc.openAppByName(openAppName)
            opened = retry.first
            openDetail = retry.second
            delay(1400L)
            snapSettings = acc.inspectScreenElements(forceRefresh = true)
        }
        val settingsVisible = opened && snapSettings.packageName.contains("settings", ignoreCase = true)
        record(
            "open_settings_fastpath",
            settingsVisible,
            System.currentTimeMillis() - t1,
            "match=$matchedOpen pkg=${snapSettings.packageName} nodes=${snapSettings.elements.size} ($openDetail)"
        )

        // 2. Cached vs Forced inspectScreenElements + quickLoadingProbe timings
        val t2a = System.currentTimeMillis()
        val forcedSnap = acc.inspectScreenElements(forceRefresh = true)
        val forcedMs = System.currentTimeMillis() - t2a

        val t2b = System.currentTimeMillis()
        val cachedSnap = acc.inspectScreenElements(forceRefresh = false)
        val cachedMs = System.currentTimeMillis() - t2b

        val t2c = System.currentTimeMillis()
        val probe = acc.quickLoadingProbe()
        val probeMs = System.currentTimeMillis() - t2c

        record(
            "ui_tree_cache_and_probe",
            forcedSnap.elements.isNotEmpty() && cachedSnap.signature == forcedSnap.signature,
            forcedMs,
            "forced=${forcedMs}ms cached=${cachedMs}ms quickProbe=${probeMs}ms loading=${probe.isLoading} interactive=${forcedSnap.elements.count { it.interactive }}"
        )

        // 3. Real tapElementByText on an actual Android Settings row + screen_changed check
        val candidateRows = listOf("Network & internet", "Connected devices", "Apps", "Battery", "Display", "Sound & vibration", "System")
        val targetRow = candidateRows.firstOrNull { label ->
            forcedSnap.elements.any { it.interactive && it.label.contains(label, ignoreCase = true) }
        }
        val t3 = System.currentTimeMillis()
        if (targetRow != null) {
            val beforeSig = forcedSnap.signature
            val tapOut = acc.tapElementByText(targetRow)
            // Software-GPU CI emulators can take ~700ms to render a new Settings sub-screen
            acc.awaitUiSettled(minMs = 250L, quietMs = 250L, maxMs = 1400L)
            val afterSnap = acc.inspectScreenElements(forceRefresh = true)
            val changed = afterSnap.signature != beforeSig
            record(
                "real_settings_tap",
                tapOut.ok && changed,
                System.currentTimeMillis() - t3,
                "tapped='$targetRow' ok=${tapOut.ok} changed=$changed nodes=${afterSnap.elements.size}"
            )
            acc.pressSystemKey("back")
            delay(600L)
        } else {
            record("real_settings_tap", false, System.currentTimeMillis() - t3, "No standard Settings row found")
        }

        // 4. Phase 0.1 Hard Gate: ZERO gestures after instructionEpoch bump!
        val t4 = System.currentTimeMillis()
        val eBefore = acc.instructionEpoch.get()
        acc.armInstructionEpoch(eBefore)
        acc.bumpInstructionEpoch()
        val staleTap = acc.tapNormalizedRaw(500f, 500f, "ShouldAbort")
        acc.clearArmedInstructionEpoch()
        record(
            "zero_gestures_after_stop_epoch",
            !staleTap.ok && staleTap.detail.contains("Aborted", ignoreCase = true),
            System.currentTimeMillis() - t4,
            "result=${staleTap.ok} detail='${staleTap.detail}'"
        )

        // 5. Real Android 14 captureScreenFrame + bulk luma outline timing
        val t5 = System.currentTimeMillis()
        val cap = acc.captureScreenFrame(waitIfThrottled = false, drawMarks = false, encodeJpeg = true, keepBitmap = false)
        val capMs = System.currentTimeMillis() - t5
        val nonBlank = cap?.visualOutline != null && !VisualScreenDiff.isUniformOrBlankFrame(cap.visualOutline)
        record(
            "screenshot_and_outline",
            cap != null && !cap.jpegBase64.isNullOrBlank(),
            capMs,
            "b64Len=${cap?.jpegBase64?.length ?: 0} nonBlank=$nonBlank"
        )

        // 6. Real scroll gesture + go home
        val t6 = System.currentTimeMillis()
        val (scrolled, _) = acc.scrollDirection("down", "normal")
        delay(350L)
        val wentHome = acc.pressSystemKey("home")
        delay(800L)
        val homeSnap = acc.inspectScreenElements(forceRefresh = true)
        record(
            "scroll_and_home",
            scrolled && wentHome,
            System.currentTimeMillis() - t6,
            "scrolled=$scrolled wentHome=$wentHome finalPkg=${homeSnap.packageName}"
        )

        // 7. Live Multi-Task Gemini Stress Tests (when GEMINI_API_KEY is configured!)
        val prefs = PrefsManager(context)
        val liveGoals = liveGoalsRaw.split("||").map { it.trim() }.filter { it.isNotEmpty() }
        if (liveGoals.isNotEmpty() && prefs.apiKey.isNotBlank()) {
            // 7a. Real-device ENGINE_AUTO startup & Free-tier Live cascade benchmark:
            // Verifies a user starting in default AUTO mode (even with legacy gemini-live-1 saved)
            // reaches LISTENING (via gemini-4-live or Smart Turn failover) in < 6.5s with zero deadlock!
            val prevEngine = prefs.engineMode
            val prevModel = prefs.modelId
            prefs.engineMode = PrefsManager.ENGINE_AUTO
            prefs.modelId = "gemini-live-1"
            val autoLogBase = SessionBus.logs.value.size
            val tAuto = System.currentTimeMillis()
            AirDiveSessionService.start(context, autoHome = false)
            var autoReady = false
            while (System.currentTimeMillis() - tAuto < 6500L) {
                delay(120L)
                val snap = SessionBus.snapshot.value
                if (snap.state == com.airdive.agent.core.SessionState.LISTENING) {
                    autoReady = true
                    break
                }
            }
            val autoElapsed = System.currentTimeMillis() - tAuto
            val autoSnap = SessionBus.snapshot.value
            val autoTrace = SessionBus.logs.value.drop(autoLogBase).takeLast(3).joinToString(" ; ")
            record(
                "auto_mode_startup_latency",
                autoReady,
                autoElapsed,
                "state=${autoSnap.state} status='${autoSnap.statusText}' | $autoTrace"
            )
            AirDiveSessionService.stop(context)
            delay(600L)
            prefs.engineMode = prevEngine
            prefs.modelId = prevModel.takeIf { it != "gemini-live-1" } ?: PrefsManager.DEFAULT_MODEL_ID

            AirDiveSessionService.start(context, autoHome = true)
            delay(2000L)

            val taskDetails = JSONArray()
            for ((idx, goal) in liveGoals.withIndex()) {
                val taskNum = idx + 1
                // Return to Home cleanly before each independent task
                acc.pressSystemKey("home")
                delay(1000L)

                val beforeLogCount = SessionBus.logs.value.size
                val tTask = System.currentTimeMillis()
                Log.i(TAG, "[LIVE_TASK_$taskNum] Starting -> $goal")
                val sendIntent = Intent(context, AirDiveSessionService::class.java).apply {
                    action = AirDiveSessionService.ACTION_DEBUG_COMMAND
                    putExtra(AirDiveSessionService.EXTRA_DEBUG_COMMAND, goal)
                }
                context.startService(sendIntent)

                val deadline = System.currentTimeMillis() + 95_000L
                var outcomeStatus = "timeout"
                var finalMessage = ""
                var firstActionMs = -1L
                while (System.currentTimeMillis() < deadline) {
                    delay(400L)
                    val newLogs = SessionBus.logs.value.drop(beforeLogCount)
                    if (firstActionMs < 0L && newLogs.any {
                            it.contains("Fast-path pre-opened") || it.contains("Action ->") || it.contains("LocalFastPath")
                        }
                    ) {
                        firstActionMs = System.currentTimeMillis() - tTask
                    }
                    val terminal = newLogs.lastOrNull { line ->
                        line.contains("Smart Turn done") ||
                            line.contains("Smart Turn uncertain_complete") ||
                            line.contains("Smart Turn stuck") ||
                            line.contains("Smart Turn error:") ||
                            line.contains("Recipe completed cleanly") ||
                            line.contains("Two consecutive failed/no-effect steps") ||
                            line.contains("Reached step limit") ||
                            line.contains("Session budget reached")
                    }
                    if (terminal != null) {
                        outcomeStatus = when {
                            terminal.contains("Recipe completed cleanly") -> "recipe_replayed"
                            terminal.contains("Smart Turn done") -> "done"
                            terminal.contains("Smart Turn uncertain_complete") -> "uncertain_complete"
                            terminal.contains("Smart Turn stuck") -> "stuck"
                            terminal.contains("Two consecutive failed") -> "paused_two_failures"
                            terminal.contains("Reached step limit") -> "step_limit"
                            terminal.contains("Session budget reached") -> "budget_cap"
                            else -> "error"
                        }
                        finalMessage = terminal
                        break
                    }
                }

                val elapsed = System.currentTimeMillis() - tTask
                val taskLogs = SessionBus.logs.value.drop(beforeLogCount)
                val stepLogs = taskLogs.filter { it.contains("Smart Turn step ") }
                val treeOnlySteps = stepLogs.count { it.contains("tree-only") }
                val visionSteps = stepLogs.count { it.contains("vision") }
                val endSnap = acc.inspectScreenElements(forceRefresh = true)

                // Save end-of-task JPEG frame for visual inspection
                saveTaskFrame(context, acc, "live_task_${taskNum}.jpg")

                val semanticVerified = when {
                    goal.contains("spiderman", ignoreCase = true) ->
                        endSnap.summaryText.contains("spiderman", ignoreCase = true)
                    goal.contains("dark theme", ignoreCase = true) -> {
                        val nightMask = context.resources.configuration.uiMode and
                            android.content.res.Configuration.UI_MODE_NIGHT_MASK
                        nightMask == android.content.res.Configuration.UI_MODE_NIGHT_YES ||
                            endSnap.elements.any { it.label.contains("Dark theme", ignoreCase = true) && it.checked }
                    }
                    goal.contains("languages", ignoreCase = true) ->
                        endSnap.summaryText.contains("System Languages", ignoreCase = true) ||
                            endSnap.summaryText.contains("Screen: \"Languages\"", ignoreCase = true) ||
                            endSnap.elements.any { it.label.contains("App languages", ignoreCase = true) }
                    else -> true
                }
                val passed = outcomeStatus in setOf("done", "recipe_replayed", "uncertain_complete") && semanticVerified
                val summary = "status=$outcomeStatus verified=$semanticVerified firstAction=${firstActionMs}ms steps=${stepLogs.size} (vision=$visionSteps, treeOnly=$treeOnlySteps) endPkg=${endSnap.packageName} | ${finalMessage.take(140)}"
                record("live_task_${taskNum}", passed, elapsed, "$goal => $summary")

                taskDetails.put(
                    JSONObject()
                        .put("task_num", taskNum)
                        .put("goal", goal)
                        .put("status", outcomeStatus)
                        .put("elapsed_ms", elapsed)
                        .put("first_action_ms", firstActionMs)
                        .put("steps", stepLogs.size)
                        .put("vision_steps", visionSteps)
                        .put("tree_only_steps", treeOnlySteps)
                        .put("end_package", endSnap.packageName)
                        .put("logs", JSONArray(taskLogs))
                )
            }

            AirDiveSessionService.stop(context)
            delay(800L)
            SessionBus.flushSync()
            val report = JSONObject()
                .put("ok", allPassed)
                .put("api_level", android.os.Build.VERSION.SDK_INT)
                .put("results", results)
                .put("live_tasks", taskDetails)
                .put("trace", SessionBus.exportTraceText())
            writeReport(context, report)
            Log.i(TAG, "[E2E_COMPLETE] allPassed=$allPassed totalTests=${results.length()}")
            return
        }

        SessionBus.flushSync()
        val report = JSONObject()
            .put("ok", allPassed)
            .put("api_level", android.os.Build.VERSION.SDK_INT)
            .put("results", results)
            .put("trace", SessionBus.exportTraceText())
        writeReport(context, report)
        Log.i(TAG, "[E2E_COMPLETE] allPassed=$allPassed totalTests=${results.length()}")
    }

    private suspend fun saveTaskFrame(context: Context, acc: AirDiveAccessibilityService, filename: String) {
        try {
            val cap = acc.captureScreenFrame(waitIfThrottled = true, drawMarks = false, encodeJpeg = true, keepBitmap = false)
            val b64 = cap?.jpegBase64 ?: return
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            val outDir = context.getExternalFilesDir(null) ?: context.filesDir
            outDir.mkdirs()
            File(outDir, filename).writeBytes(bytes)
        } catch (_: Exception) {
        }
    }

    private fun writeReport(context: Context, json: JSONObject) {
        try {
            val outDir = context.getExternalFilesDir(null) ?: context.filesDir
            outDir.mkdirs()
            File(outDir, "airdive_e2e_report.json").writeText(json.toString(2))
            Log.i(TAG, "Wrote report to ${File(outDir, "airdive_e2e_report.json").absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing report", e)
        }
    }

    companion object {
        private const val TAG = "AirDiveE2E"
        const val ACTION_CONFIGURE = "com.airdive.agent.DEBUG_CONFIGURE"
        const val ACTION_RUN_BENCHMARK = "com.airdive.agent.DEBUG_RUN_BENCHMARK"
        const val ACTION_SEND_COMMAND = "com.airdive.agent.DEBUG_SEND_COMMAND"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
