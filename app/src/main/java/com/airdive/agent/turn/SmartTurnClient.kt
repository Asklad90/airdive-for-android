package com.airdive.agent.turn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Zero-idle-burn turn-based REST vision agent for AirDive.
 * Sends a single screenshot + UI tree only when a user command arrives, rotating across
 * free Gemini Flash/Flash-Lite models and falling back to an optional OpenAI-compatible provider.
 */
class SmartTurnClient {

    data class TurnRecord(
        val step: Int,
        val clockLabel: String,
        val screenHeader: String,
        val screenshotBase64: String?,
        val modelJson: String,
        val outcomeSummary: String
    )

    data class TurnDecision(
        val ok: Boolean,
        val tool: String = "done",
        val args: JSONObject = JSONObject(),
        val message: String = "",
        val plan: List<String> = emptyList(),
        val successCriterion: String = "",
        val rawJson: String = "",
        val modelUsed: String = "",
        val error: String? = null,
        val isQuotaError: Boolean = false
    )

    data class KeyTestResult(
        val ok: Boolean,
        val summary: String
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(11, TimeUnit.SECONDS)
        .build()

    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var stickyFastModel: String? = null

    fun resetCooldowns() {
        cooldownUntilMs.clear()
        stickyFastModel = null
    }

    /** Cancellable OkHttp execution: immediately aborts the underlying socket call on Stop/cancel. */
    private suspend fun executeCancellable(req: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(req)
            cont.invokeOnCancellation {
                try {
                    call.cancel()
                } catch (_: Throwable) {
                }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        try {
                            response.close()
                        } catch (_: Throwable) {
                        }
                    }
                }
            })
        }

    suspend fun decideNextAction(
        geminiApiKey: String,
        userGoal: String,
        stepIndex: Int,
        clockLabel: String = "T+00:00",
        historyRecords: List<TurnRecord> = emptyList(),
        screenElements: String,
        screenshotBase64: String?,
        allowAllCommands: Boolean,
        memoryBlock: String = "",
        activePlan: List<String> = emptyList(),
        treeUnchangedSinceLastStep: Boolean = false,
        continuousMode: Boolean = false,
        appQuirksHint: String = "",
        showMeOnly: Boolean = false,
        backupApiKey: String = "",
        backupBaseUrl: String = "",
        backupModelId: String = ""
    ): TurnDecision {
        val now = System.currentTimeMillis()
        var lastError = "No API key configured"
        var sawQuota = false
        // Only attach a historical screenshot in continuous/game mode; normal app navigation only needs text outcomes!
        val scrubbedHistory = scrubHistoryTurns(
            historyRecords,
            maxImagesToKeep = if (continuousMode) 1 else 0
        )

        if (geminiApiKey.isNotBlank()) {
            val preferLite = com.airdive.agent.core.SessionBudget.shouldPreferLiteModel(
                hasScreenshot = !screenshotBase64.isNullOrBlank(),
                continuousMode = continuousMode,
                escalateFromFailure = treeUnchangedSinceLastStep
            )
            val baseOrdered = orderedPoolFor(preferLite)
            val sticky = stickyFastModel
            val ordered = if (sticky != null && preferLite && sticky in baseOrdered) {
                listOf(sticky) + baseOrdered.filterNot { it == sticky }
            } else {
                baseOrdered
            }
            val pool = ordered.filter { (cooldownUntilMs[it] ?: 0L) <= now }
                .ifEmpty { ordered }

            for (model in pool) {
                val res = invokeGemini(
                    apiKey = geminiApiKey,
                    model = model,
                    userGoal = userGoal,
                    stepIndex = stepIndex,
                    clockLabel = clockLabel,
                    scrubbedHistory = scrubbedHistory,
                    screenElements = screenElements,
                    screenshotBase64 = screenshotBase64,
                    allowAllCommands = allowAllCommands,
                    memoryBlock = memoryBlock,
                    activePlan = activePlan,
                    treeUnchanged = treeUnchangedSinceLastStep,
                    continuousMode = continuousMode,
                    appQuirksHint = appQuirksHint,
                    showMeOnly = showMeOnly
                )
                if (res.ok) {
                    if (model.contains("lite", ignoreCase = true) || stickyFastModel == null) {
                        stickyFastModel = model
                    }
                    return res
                }

                lastError = res.error ?: "Gemini REST error on $model"
                if (stickyFastModel == model) stickyFastModel = null

                val invalidKey = lastError.contains("401") ||
                    lastError.contains("API key not valid", ignoreCase = true) ||
                    lastError.contains("API_KEY_INVALID", ignoreCase = true)
                if (invalidKey) {
                    break
                } else if (res.isQuotaError) {
                    sawQuota = true
                    cooldownUntilMs[model] = System.currentTimeMillis() + QUOTA_COOLDOWN_MS
                } else if (
                    lastError.contains("404") ||
                    lastError.contains("403") ||
                    lastError.contains("not found", ignoreCase = true) ||
                    lastError.contains("requires prior", ignoreCase = true)
                ) {
                    // Model deprecated or gated on this key (e.g. gemini-2.5-flash-lite without prior 2.5 history)
                    cooldownUntilMs[model] = System.currentTimeMillis() + NOT_FOUND_COOLDOWN_MS
                } else {
                    // Timeout, 5xx, or truncated non-JSON -> cool down for 75s so next step doesn't stall again!
                    cooldownUntilMs[model] = System.currentTimeMillis() + TRANSIENT_FAILURE_COOLDOWN_MS
                }
            }
        }

        if (backupApiKey.isNotBlank() && backupBaseUrl.isNotBlank() && backupModelId.isNotBlank()) {
            val backup = invokeOpenAiEndpoint(
                apiKey = backupApiKey,
                baseUrl = backupBaseUrl,
                model = backupModelId,
                userGoal = userGoal,
                stepIndex = stepIndex,
                clockLabel = clockLabel,
                scrubbedHistory = scrubbedHistory,
                screenElements = screenElements,
                screenshotBase64 = screenshotBase64,
                allowAllCommands = allowAllCommands,
                memoryBlock = memoryBlock,
                activePlan = activePlan,
                treeUnchanged = treeUnchangedSinceLastStep,
                continuousMode = continuousMode,
                appQuirksHint = appQuirksHint,
                showMeOnly = showMeOnly
            )
            if (backup.ok) return backup
            lastError = "Backup ($backupModelId): ${backup.error ?: "failed"} | Primary: $lastError"
            sawQuota = sawQuota || backup.isQuotaError
        }

        return TurnDecision(ok = false, error = lastError, isQuotaError = sawQuota)
    }

    fun testGeminiKey(apiKey: String): KeyTestResult {
        if (apiKey.isBlank()) return KeyTestResult(false, "API key is empty.")
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1")
            .header("x-goog-api-key", apiKey.trim())
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                when (resp.code) {
                    200 -> KeyTestResult(true, "Key verified! Ready for Gemini Live and Smart Turn.")
                    400, 401, 403 -> KeyTestResult(false, "Invalid or restricted API key (HTTP ${resp.code}).")
                    429 -> KeyTestResult(false, "Key is valid, but currently rate-limited (HTTP 429).")
                    else -> KeyTestResult(false, "HTTP ${resp.code}: ${resp.message}")
                }
            }
        } catch (e: Exception) {
            KeyTestResult(false, "Connection failed: ${e.message ?: "check internet"}")
        }
    }

    private suspend fun invokeGemini(
        apiKey: String,
        model: String,
        userGoal: String,
        stepIndex: Int,
        clockLabel: String,
        scrubbedHistory: List<TurnRecord>,
        screenElements: String,
        screenshotBase64: String?,
        allowAllCommands: Boolean,
        memoryBlock: String = "",
        activePlan: List<String>,
        treeUnchanged: Boolean,
        continuousMode: Boolean = false,
        appQuirksHint: String = "",
        showMeOnly: Boolean = false
    ): TurnDecision {
        // Single-turn compact user payload: avoids multi-turn thoughtSignature 400 errors on
        // Gemini 3 MINIMAL thinking AND halves prompt prefill overhead!
        val lastOutcome = scrubbedHistory.lastOrNull()?.outcomeSummary.orEmpty()
        val compactHistorySummary = if (scrubbedHistory.isEmpty()) {
            ""
        } else {
            buildString {
                appendLine("Recent Steps:")
                for (rec in scrubbedHistory.takeLast(5)) {
                    appendLine("- Step ${rec.step} [${rec.clockLabel}]: ${rec.outcomeSummary}")
                }
            }.trim()
        }

        val liveParts = JSONArray().apply {
            val prevFrame = scrubbedHistory.lastOrNull { !it.screenshotBase64.isNullOrBlank() }?.screenshotBase64
            if (!prevFrame.isNullOrBlank()) {
                put(JSONObject().put("text", "[Previous game/canvas frame for motion comparison:]"))
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().put("mime_type", "image/jpeg").put("data", prevFrame)
                    )
                )
            }
            val turnText = buildString {
                if (compactHistorySummary.isNotEmpty()) {
                    appendLine(compactHistorySummary)
                    appendLine()
                }
                append(
                    buildUserTurnText(
                        userGoal = userGoal,
                        stepIndex = stepIndex,
                        clockLabel = clockLabel,
                        lastOutcome = lastOutcome,
                        screenElements = screenElements,
                        activePlan = activePlan,
                        treeUnchanged = treeUnchanged,
                        continuousMode = continuousMode,
                        hasScreenshot = screenshotBase64 != null,
                        appQuirksHint = appQuirksHint,
                        showMeOnly = showMeOnly
                    )
                )
            }
            put(JSONObject().put("text", turnText))
            if (!screenshotBase64.isNullOrBlank()) {
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().put("mime_type", "image/jpeg").put("data", screenshotBase64)
                    )
                )
            }
        }
        val contents = JSONArray().put(JSONObject().put("role", "user").put("parts", liveParts))

        val genConfig = buildFastGenerationConfig(
            model = model,
            escalateReasoning = treeUnchanged && !continuousMode
        )

        val payload = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", buildSystemPrompt(allowAllCommands) + memoryBlock)))
            )
            .put("contents", contents)
            .put("generationConfig", genConfig)

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey.trim())
            .post(payload.toString().toRequestBody(MEDIA_JSON))
            .build()

        return try {
            executeCancellable(req).use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val isQuota = resp.code == 429 ||
                        raw.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                        raw.contains("quota", ignoreCase = true)
                    return TurnDecision(
                        ok = false,
                        modelUsed = model,
                        error = "HTTP ${resp.code} ($model): ${extractErrorText(raw)}",
                        isQuotaError = isQuota
                    )
                }
                val text = extractNonThoughtCandidateText(raw)
                parseDecisionJson(text, modelUsed = model)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            TurnDecision(ok = false, modelUsed = model, error = "$model timeout/network: ${e.message ?: "failed"}")
        }
    }

    private suspend fun invokeOpenAiEndpoint(
        apiKey: String,
        baseUrl: String,
        model: String,
        userGoal: String,
        stepIndex: Int,
        clockLabel: String,
        scrubbedHistory: List<TurnRecord>,
        screenElements: String,
        screenshotBase64: String?,
        allowAllCommands: Boolean,
        memoryBlock: String = "",
        activePlan: List<String>,
        treeUnchanged: Boolean,
        continuousMode: Boolean = false,
        appQuirksHint: String = "",
        showMeOnly: Boolean = false
    ): TurnDecision {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", buildSystemPrompt(allowAllCommands) + memoryBlock))

        for (rec in scrubbedHistory) {
            val histContent = JSONArray().apply {
                val histText = buildString {
                    appendLine("# OBSERVATION [${rec.clockLabel}] (Step ${rec.step})")
                    if (rec.screenHeader.isNotBlank()) appendLine(rec.screenHeader)
                    if (rec.screenshotBase64 == null) appendLine("[Historical frame scrubbed]")
                }.trim()
                put(JSONObject().put("type", "text").put("text", histText))
                if (!rec.screenshotBase64.isNullOrBlank()) {
                    put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,${rec.screenshotBase64}"))
                    )
                }
            }
            messages.put(JSONObject().put("role", "user").put("content", histContent))
            messages.put(JSONObject().put("role", "assistant").put("content", rec.modelJson))
        }

        val lastOutcome = scrubbedHistory.lastOrNull()?.outcomeSummary.orEmpty()
        val liveContent = JSONArray().apply {
            put(
                JSONObject()
                    .put("type", "text")
                    .put(
                        "text",
                        buildUserTurnText(
                            userGoal = userGoal,
                            stepIndex = stepIndex,
                            clockLabel = clockLabel,
                            lastOutcome = lastOutcome,
                            screenElements = screenElements,
                            activePlan = activePlan,
                            treeUnchanged = treeUnchanged,
                            continuousMode = continuousMode,
                            hasScreenshot = screenshotBase64 != null,
                            appQuirksHint = appQuirksHint,
                            showMeOnly = showMeOnly
                        )
                    )
            )
            if (!screenshotBase64.isNullOrBlank()) {
                put(
                    JSONObject()
                        .put("type", "image_url")
                        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64"))
                )
            }
        }
        messages.put(JSONObject().put("role", "user").put("content", liveContent))

        val payload = JSONObject()
            .put("model", model)
            .put("temperature", 0.1)
            .put("max_tokens", 420)
            .put("messages", messages)

        val req = Request.Builder()
            .url(baseUrl.trim())
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("HTTP-Referer", "https://airdive.app")
            .header("X-Title", "AirDive Android")
            .post(payload.toString().toRequestBody(MEDIA_JSON))
            .build()

        return try {
            executeCancellable(req).use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val isQuota = resp.code == 429 || raw.contains("quota", ignoreCase = true) || raw.contains("rate", ignoreCase = true)
                    return TurnDecision(
                        ok = false,
                        modelUsed = model,
                        error = "HTTP ${resp.code}: ${extractErrorText(raw)}",
                        isQuotaError = isQuota
                    )
                }
                val text = JSONObject(raw)
                    .optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                    .orEmpty()
                parseDecisionJson(text, modelUsed = model)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            TurnDecision(ok = false, modelUsed = model, error = e.message ?: "Backup network error")
        }
    }

    companion object {
        private val MEDIA_JSON = "application/json; charset=utf-8".toMediaType()
        private const val QUOTA_COOLDOWN_MS = 65_000L
        private const val TRANSIENT_FAILURE_COOLDOWN_MS = 75_000L
        private const val NOT_FOUND_COOLDOWN_MS = 30 * 60_000L

        val GEMINI_FREE_POOL = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.6-flash",
            "gemini-3-flash-preview",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite"
        )

        /** Phase 3.6: Routes cheap tree-only / continuous ticks to Flash-Lite first; escalates to Flash on retry. */
        fun orderedPoolFor(preferLite: Boolean): List<String> {
            if (preferLite) return GEMINI_FREE_POOL
            val nonLite = GEMINI_FREE_POOL.filter { !it.contains("lite", ignoreCase = true) }
            val lite = GEMINI_FREE_POOL.filter { it.contains("lite", ignoreCase = true) }
            return nonLite + lite
        }

        /**
         * Explicit low-latency thinking configuration per Gemini model family:
         * - Gemini 3.x (`3.5-flash-lite`, `3.6-flash`, `3-flash-preview`): uses `thinkingLevel = "MINIMAL"`
         *   by default (instead of default MEDIUM/HIGH dynamic thinking up to 8,192 tokens!), escalating to
         *   `"LOW"` only when retrying an unchanged screen.
         * - Gemini 2.5 (`2.5-flash`, `2.5-flash-lite`): uses numeric `thinkingBudget = 0` (256 on retry).
         */
        fun buildFastGenerationConfig(model: String, escalateReasoning: Boolean = false): JSONObject {
            val m = model.trim().lowercase()
            val cfg = JSONObject()
                .put("temperature", 0.1)
                .put("maxOutputTokens", 1024)
                .put("responseMimeType", "application/json")
            when {
                m.contains("gemini-2.5") -> {
                    cfg.put(
                        "thinkingConfig",
                        JSONObject().put("thinkingBudget", if (escalateReasoning) 256 else 0)
                    )
                }
                m.contains("gemini-3") -> {
                    val minSupported = !m.contains("3.8") && !m.contains("3.7") && !m.contains("pro")
                    val level = when {
                        escalateReasoning -> "LOW"
                        minSupported -> "MINIMAL"
                        else -> "LOW"
                    }
                    cfg.put(
                        "thinkingConfig",
                        JSONObject().put("thinkingLevel", level)
                    )
                }
            }
            return cfg
        }

        /** Extracts the JSON answer part while skipping any intermediate `"thought": true` parts. */
        fun extractNonThoughtCandidateText(rawJson: String): String {
            val parts = try {
                JSONObject(rawJson)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
            } catch (_: Exception) {
                null
            } ?: return ""
            var fallback = ""
            var answer = ""
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                val txt = p.optString("text").trim()
                if (txt.isEmpty()) continue
                fallback = txt
                if (!p.optBoolean("thought", false)) {
                    answer = txt
                }
            }
            return answer.ifEmpty { fallback }
        }

        fun formatSessionClock(elapsedMs: Long): String {
            val totalSecs = (elapsedMs.coerceAtLeast(0L) / 1000L).toInt()
            val mins = totalSecs / 60
            val secs = totalSecs % 60
            return String.format(java.util.Locale.US, "T+%02d:%02d", mins, secs)
        }

        /**
         * Artemis Scrub-Edge compressor: keeps screenshots only on the latest [maxImagesToKeep]
         * historical turns (plus the live observation), scrubbing older screenshots to keep token
         * usage compact while preserving multi-turn reasoning and outcomes.
         */
        fun scrubHistoryTurns(
            records: List<TurnRecord>,
            maxImagesToKeep: Int = 1
        ): List<TurnRecord> {
            if (records.isEmpty()) return emptyList()
            val keepFrom = (records.size - maxImagesToKeep.coerceAtLeast(0)).coerceAtLeast(0)
            return records.mapIndexed { idx, rec ->
                if (idx < keepFrom && rec.screenshotBase64 != null) {
                    rec.copy(screenshotBase64 = null)
                } else {
                    rec
                }
            }
        }

        fun buildSystemPrompt(allowAllCommands: Boolean): String = buildString {
            appendLine("You are the action-resolution engine for AirDive, an Android on-screen assistant.")
            appendLine("Each turn you receive `# CURRENT OBSERVATION [T+mm:ss]`, the live accessibility UI tree (#id, @(x,y), state tags, [overlapped] warnings, and [N/M] duplicate-label order), plus a screen frame. Choose exactly ONE next action, or declare the task complete.")
            appendLine("Output ONLY valid JSON (no prose, no markdown):")
            appendLine("""{"tool":"<name>","args":{...},"success_criterion":"<short visible condition>","plan":["step 1: ...","step 2: ..."],"say":"<optional 2-6 word status>"}""")
            appendLine("(Only include \"plan\" on step 1 for multi-step goals; omit \"plan\" on later steps while the active plan is already provided.)")
            appendLine()
            appendLine("TOOLS (ACTION SELECTION PRIORITY):")
            appendLine("1. tap_element {element_id, label} — preferred whenever an unambiguous non-overlapped node #id exists (including exposed WebView child nodes).")
            appendLine("2. tap_text {text} — when matching visible text uniquely identifies the target.")
            appendLine("3. tap_and_type {target_label, text, press_enter} / type_text {text, press_enter} — for input/search boxes. enter_secret_keypad {name} taps a saved PIN on a custom keypad.")
            appendLine("4. tap {x, y, label, then:[{x, y}]} / double_tap {x, y, label} / long_press {x, y, duration_ms, label} / swipe {start_x, start_y, end_x, end_y, duration_ms} / scroll {direction, amount, x, y} — for game canvases, unlabeled UI, flicks, holds (up to 5000ms), or atomic transient-UI sequences.")
            appendLine("5. Persistent background tasks (0 API calls, run until user says stop):")
            appendLine("   - watch_screen {targets:[\"OK\",...], notify_only:false, timeout_seconds:0, interval_ms, cooldown_ms, max_hits, description} — continuously monitors screen and taps any listed popup/button OR (when notify_only=true) alerts the user without tapping.")
            appendLine("   - repeat_action {action_type:\"tap\"|\"swipe\"|\"long_press\"|\"scroll\"|\"press_key\", label, x, y, start_x, start_y, end_x, end_y, duration_ms, direction, amount, key, interval_ms, max_cycles, description} — continuously repeats an action (e.g. keep tapping Attack, keep swiping up, keep holding Run).")
            appendLine("   - stop_task {reason} — stops the active persistent monitor/repeat loop.")
            appendLine("Other tools: open_app {app_name}, open_url {url}, press_key {key}, system_control {action, level, panel, seconds}, annotate_screen {x, y, label} (highlights a control WITHOUT touching it for 'show me' requests), wait {seconds}, look {reason} (requests a fresh screenshot on the next turn if the UI tree alone is not enough).")
            appendLine("Stop tools: done {summary}, uncertain_complete {summary}, stuck {summary}.")
            appendLine()
            appendLine("HUMAN PATIENCE & LOADING AWARENESS (CRITICAL — ACT LIKE A REAL HUMAN):")
            appendLine("- BEFORE tapping, swiping, or pressing Back, ALWAYS check both the screenshot AND the `LOADING:` header!")
            appendLine("- Websites loading: if you see a browser progress bar, spinning icon, 'Stop' / 'X' reload button, skeleton placeholders, or a blank/half-loaded page right after opening a site or tapping a link -> NEVER tap randomly, NEVER press Back, and NEVER re-type/re-open the same site! Call wait {seconds: 3.0} calmly until the page finishes loading.")
            appendLine("- Games booting/loading: if you see a splash logo (Unity/Unreal/developer logo), loading bar, percentage (e.g. '45%'), 'Loading...', 'Connecting...', 'Downloading assets...', 'Checking updates...', or no Play/Start button or gameplay HUD yet -> DO NOT tap or swipe to play yet! Call wait {seconds: 3.5} repeatedly until the actual menu or playable game screen appears.")
            appendLine("- App processing: if you see 'Please wait', 'Processing...', 'Signing in...', 'Verifying...', 'Submitting...', or a spinner -> NEVER re-tap Submit or press Back; call wait {seconds: 2.5}.")
            appendLine()
            appendLine("PERSISTENT TASKS, MONITORING & GAMEPLAY:")
            appendLine("- Screen monitoring (e.g. 'monitor my screen, click OK whenever a popup comes up'): call watch_screen {targets:[\"OK\"]} immediately! If the user asks to be notified WITHOUT tapping ('let me know when X appears', 'watch for X without tapping'), set notify_only:true.")
            appendLine("- 'Show me' requests ('show me where X is', 'highlight the button'): call annotate_screen {x, y, label} to visually highlight the control WITHOUT tapping it, then done.")
            appendLine("- Active repeating actions (e.g. 'keep tapping Attack', 'keep running forward', 'keep swiping'): once on the target screen, call repeat_action with the exact coordinates/label/swipe/hold and interval_ms.")
            appendLine("- Playing games ('open <game> and play it', 'play this game'): open the game if asked, WAIT patiently through all splash/loading screens using wait {seconds: 3.5}, then tap Start/Play/Continue/Retry, and actively play using the screenshot! OpenGL/Unity games have 0–2 screen_elements — NEVER give up or call stuck just because screen_elements is empty. Aim directly from the screenshot using tap, tap.then combos, fast swipe (60–150ms), joystick drag swipe (400–2000ms), or long_press (up to 4000ms). Keep playing turn after turn — do NOT call done after 1 move!")
            appendLine()
            appendLine("OVERLAPS, TRANSIENT UI & STATE DRIFT (ARTEMIS FLASH RULES):")
            appendLine("- Duplicate labels are tagged [N/M] left-to-right, top-to-bottom. Always pick the exact #id using [N/M].")
            appendLine("- Heed [overlapped] warnings: an element covered by a sheet/banner/modal may not receive taps — dismiss or handle the overlay first.")
            appendLine("- Time-Sensitive / Auto-Hiding UI (e.g. YouTube player controls, transient toolbars): chain trigger + target atomically in ONE call: tap {x: triggerX, y: triggerY, then: [{x: targetX, y: targetY}]}.")
            appendLine("- State-Drift Tolerance: pages finish loading, ads skip, or redirects land while you think. Adapt smoothly to the live screen instead of treating progress as an error; use wait(seconds) for active spinners.")
            appendLine("- Browser image downloads: tap thumbnail to open preview, then long_press(x, y, 700) directly on the preview and tap 'Download image'.")
            appendLine("- Search fallback: if a search bar stays empty or shows no results after typing once, press_key('back') and scroll the main list directly instead of re-tapping the search bar.")
            appendLine("- In normal (non-game) tasks, never repeat an action or 2-step cycle that produced no progress or was blocked by ActionLoopGuard; press Back, scroll, or try a different path.")
            appendLine("- Never open Recents or tap 'Clear all' to close the user's apps unless explicitly asked.")
            appendLine("- For normal one-shot tasks, declare done the exact moment the final success criterion is met. For continuous/game tasks, KEEP GOING until the user stops you or the persistent watcher/repeater has been launched.")
            if (allowAllCommands) {
                appendLine("- Execute all requested commands immediately without asking for confirmation.")
            }
        }

        private fun buildUserTurnText(
            userGoal: String,
            stepIndex: Int,
            clockLabel: String,
            lastOutcome: String,
            screenElements: String,
            activePlan: List<String>,
            treeUnchanged: Boolean,
            continuousMode: Boolean = false,
            hasScreenshot: Boolean = true,
            appQuirksHint: String = "",
            showMeOnly: Boolean = false
        ): String = buildString {
            appendLine("# CURRENT OBSERVATION [$clockLabel] (Step $stepIndex)")
            appendLine("Goal: $userGoal")
            if (showMeOnly) {
                appendLine("MODE: SHOW ME ONLY — Do NOT tap or modify anything. Locate the requested control and call annotate_screen {x, y, label} to highlight it, then return done.")
            }
            if (!hasScreenshot) {
                appendLine("Observation mode: TREE-ONLY (fast path — call look {reason} if you need to see images/icons).")
            }
            if (appQuirksHint.isNotBlank()) {
                appendLine(appQuirksHint)
            }
            if (continuousMode) {
                appendLine("MODE: CONTINUOUS / GAMEPLAY — First check if the game/screen is still loading or showing a splash logo/progress bar; if so, call wait {seconds: 3.5} instead of tapping! Once playable, read the screenshot directly for game canvases (ignore sparse screen_elements) and keep playing move by move. Use watch_screen or repeat_action if a steady local loop fits. Do NOT call done after a single move.")
            }
            if (activePlan.isNotEmpty() && !continuousMode) {
                appendLine("Active Plan (do not re-plan unless a step failed):")
                activePlan.forEach { appendLine("- $it") }
            }
            if (lastOutcome.isNotBlank()) {
                appendLine("Last Action Result: $lastOutcome")
            }
            if (treeUnchanged && !continuousMode) {
                appendLine("NOTE: Screen tree signature is UNCHANGED since last action — do NOT repeat the same action.")
            }
            appendLine("Screen:")
            appendLine(screenElements.take(3600))
        }

        fun parseDecisionJson(rawText: String, modelUsed: String = ""): TurnDecision {
            val trimmed = rawText.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start < 0 || end <= start) {
                return TurnDecision(ok = false, modelUsed = modelUsed, error = "Non-JSON reply: ${trimmed.take(120)}")
            }
            val jsonSlice = trimmed.substring(start, end + 1)
            return try {
                val obj = JSONObject(jsonSlice)
                val tool = obj.optString("tool").ifBlank { obj.optString("action") }.trim().ifEmpty { "done" }
                val args = obj.optJSONObject("args") ?: obj.optJSONObject("target") ?: JSONObject()
                val msg = obj.optString("say").ifBlank { args.optString("summary") }.trim()
                val criterion = obj.optString("success_criterion").trim()
                val planArr = obj.optJSONArray("plan")
                val planList = mutableListOf<String>()
                if (planArr != null) {
                    for (i in 0 until planArr.length()) {
                        val s = planArr.optString(i).trim()
                        if (s.isNotEmpty()) planList.add(s)
                    }
                }
                TurnDecision(
                    ok = true,
                    tool = tool,
                    args = args,
                    message = msg,
                    plan = planList,
                    successCriterion = criterion,
                    rawJson = jsonSlice,
                    modelUsed = modelUsed
                )
            } catch (e: Exception) {
                TurnDecision(ok = false, modelUsed = modelUsed, error = "JSON parse error: ${e.message}")
            }
        }

        private fun extractErrorText(raw: String): String {
            return try {
                val obj = JSONObject(raw)
                obj.optJSONObject("error")?.optString("message")?.take(160)
                    ?: obj.optString("message").take(160).ifBlank { raw.take(160) }
            } catch (_: Exception) {
                raw.take(160)
            }
        }
    }
}
