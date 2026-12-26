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
 * Debug-only ADB E2E benchmark & live-command receiver.
 * Compiled ONLY in `debug` builds and guarded by `BuildConfig.DEBUG`.
 *
 * Allows a real Android emulator (e.g. GitHub Actions KVM runner) to:
 * 1. Configure Smart Turn / API key / Minimal HUD (`DEBUG_CONFIGURE`)
 * 2. Execute real on-OS accessibility, LocalFastPath, UI tree caching, quickLoadingProbe,
 *    screenshot capture, and instructionEpoch stop benchmarks (`DEBUG_RUN_BENCHMARK`)
 * 3. Send live voice/text commands to AirDiveSessionService (`DEBUG_SEND_COMMAND`)
 */
class DebugE2EReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val appCtx = context.applicationContext
        when (intent.action) {
            ACTION_CONFIGURE -> handleConfigure(appCtx, intent)
            ACTION_SEND_COMMAND -> handleSendCommand(appCtx, intent)
            ACTION_RUN_BENCHMARK -> {
                val pending = goAsync()
                val liveGoal = intent.getStringExtra("live_goal").orEmpty().trim()
                scope.launch {
                    try {
                        runOnDeviceBenchmark(appCtx, liveGoal)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Benchmark crashed", t)
                        writeReport(appCtx, JSONObject().put("ok", false).put("error", t.toString()))
                    } finally {
                        pending.finish()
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

    private suspend fun runOnDeviceBenchmark(context: Context, liveGoal: String) {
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
        val (opened, openDetail) = acc.openAppByName(openAppName)
        delay(1200L)
        val snapSettings = acc.inspectScreenElements(forceRefresh = true)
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
            acc.awaitUiSettled(maxMs = 450L)
            val afterSnap = acc.inspectScreenElements(forceRefresh = true)
            val changed = afterSnap.signature != beforeSig
            record(
                "real_settings_tap",
                tapOut.ok && changed,
                System.currentTimeMillis() - t3,
                "tapped='$targetRow' ok=${tapOut.ok} changed=$changed nodes=${afterSnap.elements.size}"
            )
            // Navigate back to Settings root
            acc.pressSystemKey("back")
            delay(500L)
        } else {
            record("real_settings_tap", false, System.currentTimeMillis() - t3, "No standard Settings row found in ${forcedSnap.elements.take(5).map { it.label }}")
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
        delay(600L)
        val homeSnap = acc.inspectScreenElements(forceRefresh = true)
        record(
            "scroll_and_home",
            scrolled && wentHome,
            System.currentTimeMillis() - t6,
            "scrolled=$scrolled wentHome=$wentHome finalPkg=${homeSnap.packageName}"
        )

        // 7. Optional Live Gemini Smart Turn end-to-end test (if GEMINI_API_KEY configured & live_goal passed)
        val prefs = PrefsManager(context)
        if (liveGoal.isNotEmpty() && prefs.apiKey.isNotBlank()) {
            val t7 = System.currentTimeMillis()
            AirDiveSessionService.start(context, autoHome = false)
            delay(2000L)
            val sendIntent = Intent(context, AirDiveSessionService::class.java).apply {
                action = AirDiveSessionService.ACTION_DEBUG_COMMAND
                putExtra(AirDiveSessionService.EXTRA_DEBUG_COMMAND, liveGoal)
            }
            context.startService(sendIntent)
            // Poll up to 45s for Smart Turn completion
            val deadline = System.currentTimeMillis() + 45_000L
            var sawDone = false
            while (System.currentTimeMillis() < deadline) {
                delay(1000L)
                val logs = SessionBus.logs.value
                if (logs.any { it.contains("Smart Turn done") || it.contains("Recipe completed") }) {
                    sawDone = true
                    break
                }
                if (logs.any { it.contains("Smart Turn error:") || it.contains("Smart Turn stuck") }) {
                    break
                }
            }
            record(
                "live_gemini_smart_turn",
                sawDone,
                System.currentTimeMillis() - t7,
                "goal='$liveGoal' completed=$sawDone"
            )
            AirDiveSessionService.stop(context)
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
