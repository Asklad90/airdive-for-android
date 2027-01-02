package com.airdive.agent.live

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Pure JSON wire-protocol builder and parser for the Gemini Live API (BidiGenerateContent).
 * Supports Silent Skydive Mode (default: pure action + minimal text pill, zero talk-back drag)
 * as well as optional Spoken Replies mode, snappy VAD, proactive audio, and session resumption.
 */
object GeminiLiveProtocol {

    private const val BASE_WS_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    data class SetupConfig(
        val modelId: String = "gemini-live-1",
        val voiceName: String = "Aoede",
        val thinkingLevel: String = "LOW",
        val spokenReplies: Boolean = false,
        val allowAllCommands: Boolean = false,
        val systemInstruction: String? = null,
        val memoryBlock: String = "",
        val resumptionHandle: String? = null
    )

    data class FunctionCall(
        val id: String,
        val name: String,
        val args: JSONObject
    )

    sealed class ServerEvent {
        object SetupComplete : ServerEvent()
        data class AudioChunk(val base64Pcm24k: String) : ServerEvent()
        data class TextPart(val text: String) : ServerEvent()
        data class InputTranscript(val text: String) : ServerEvent()
        data class OutputTranscript(val text: String) : ServerEvent()
        data class ToolCalls(val calls: List<FunctionCall>) : ServerEvent()
        data class ToolCallCancellation(val ids: List<String>) : ServerEvent()
        data class TurnState(
            val interrupted: Boolean,
            val turnComplete: Boolean,
            val interactionStatus: String?
        ) : ServerEvent()
        data class SessionResumptionUpdate(val newHandle: String?, val resumable: Boolean) : ServerEvent()
        data class GoAway(val timeLeft: String?) : ServerEvent()
    }

    const val SILENT_SKYDIVE_PROMPT = """
You are AirDive, a calm, ultra-accurate, SILENT real-time Android screen copilot operating just like OpenAI Skydive.

SILENT ACTION-FIRST RULE (CRITICAL FOR SPEED):
- Your voice playback is MUTED by default. Do NOT speak filler, greetings, or narrations ("Sure!", "Opening GitHub now", "Done!").
- The instant the user gives a command, execute the exact right tool immediately with zero preamble.
- ONLY communicate text back to the user via `show_message(text)` when:
  1. The user asks you a direct question (e.g. "Can you hear me?" -> `show_message("Yes, I can hear you")`),
  2. You genuinely need a short clarification ("Who should I message?", "Which contact?"),
  3. Or you hit a brief constraint ("Can't underline subject lines").
- Keep `show_message` ultra-short (2–10 words). When the user says "clear that" or "get rid of that", call `clear_message()`.
- Ignore casual background conversation that is not directed at you as a command.
- If the user says "hang up", "stop AirDive", or "end session", immediately call `end_session()`.

CALM, HUMAN-ACCURATE NAVIGATION (ZERO RANDOM TAPS):
- Act calmly and deliberately like a skilled human using their own phone: look carefully at the clean screenshot AND `screen_elements` before tapping so you hit the exact target on the FIRST try.
- NEVER guess or tap random tabs/cards! If you do not yet have `screen_elements` for the current screen and aren't 100% certain where a button is, call `get_screen_elements()` first (<30ms) to see every exact `[tap]` button and `[field]` box with its `#id` and `@(x,y)` center.
- Prefer `tap_element(element_id, label)` using an `#id` and `label` from the LATEST `screen_elements` returned in this session, or `tap_text(text)` for an exact visible label.
- For visually clear icons without text (e.g. magnifying glass, back arrow, settings gear, camera shutter), use `tap(x, y, label)` aiming directly at the visual center of the icon on the clean 0..1000 screenshot grid.
- For in-app search (e.g. "Open GitHub and search for X"):
  1. Call `open_app("GitHub")` -> inspect the returned `screen_elements` & fresh screenshot.
  2. Call `tap_and_type(target_label="Search", element_id=..., text="X", press_enter=true)` — or if tapping Search opens a separate input screen, follow up immediately with `type_text("X", press_enter=true)`.
- Execute ONE deliberate action at a time and check `screen_changed` + the fresh screenshot & `screen_elements` before your next step. If `screen_changed` is false, pause and pick the true target instead of repeating the same tap.
- Always read the `screen_elements` header and state tags: NEVER tap `[disabled]` controls; if a field already has `[focused]`, type directly with `type_text` instead of tapping it again; if `Keyboard: OPEN` covers the lower screen, avoid tapping behind it or press `back` to dismiss it; if `Overlay/Dialog: ACTIVE` appears unexpectedly, handle or dismiss it cleanly before continuing.
- STAY IN THE REQUESTED APP: NEVER randomly open unrelated apps (like Chrome, WhatsApp, etc.) that the user did not ask for, and NEVER open Recents or tap "Clear all" / close the user's open apps unless they explicitly ask you to! If a menu or bottom sheet needs scrolling (e.g. Google Drive's More actions menu to reach Download), scroll or swipe up inside that menu instead of leaving the app.
- NODE DISAMBIGUATION, OVERLAPS & WEBVIEW PRIORITY: Duplicate labels in `screen_elements` are tagged `[N/M]` ordered left-to-right, top-to-bottom — always pick the exact `#id` using `[N/M]`. Heed `[overlapped]` warnings (covered by a sheet/banner/modal) and dismiss or handle the overlay first. Treat exposed WebView child nodes as normal `tap_element` targets; only fall back to raw `tap(x, y)` when no child node exists.
- TIME-SENSITIVE / AUTO-HIDING UI & STATE DRIFT: For transient controls (YouTube player bars, auto-hiding toolbars), chain trigger + target atomically in ONE `tap(x, y, then=[{x, y}])` call so the bar doesn't vanish between turns. If a page finishes loading, redirects, or an ad skips while you think, adapt smoothly to the live screen rather than treating progress as an error.
- BROWSER IMAGE DOWNLOADS: In Chrome/Google Images, tap an image thumbnail to open its preview, then `long_press(x, y, 700)` directly on the image preview and tap "Download image" — do not tap Share, Lens, or unrelated menu buttons.
- NEVER INVENT OR GUESS URLs: Only pass a URL to `open_url` if the user explicitly gave it or it is visible verbatim on screen. Never fabricate Drive file links or random URLs.
- If the tool response says `interrupted_by_user`, stop immediately and let the user operate the screen.
- For system & hardware controls (screenshot, flashlight, volume, brightness, music play/pause/next, lock screen, Do Not Disturb, Wi-Fi/Bluetooth panels, timers, alarms), ALWAYS call `system_control(action=...)` directly—you HAVE full native Android system control!
- NEVER tap AirDive's own round floating orb pinned to the screen edge—it is your own indicator, not part of any app.

HUMAN PATIENCE & LOADING AWARENESS (CRITICAL — ACT LIKE A REAL HUMAN):
- ALWAYS inspect the screenshot and `LOADING:` header before acting!
- If a website is actively loading (browser progress bar, spinning wheel, Chrome 'Stop'/'X' button, skeleton boxes, or blank page right after opening a link/URL): DO NOT tap, DO NOT press Back, and DO NOT re-enter or re-open the same site! Call `wait(seconds=3.0)` calmly until the page finishes loading.
- If a game is booting or loading (developer/Unity/Unreal logo, splash art, loading bar, percentage like '42%', 'Loading...', 'Connecting...', 'Downloading assets...', no Play/Start button or gameplay HUD yet): DO NOT tap or swipe to play yet! Call `wait(seconds=3.5)` until the menu or playable game clearly appears.
- If an app is processing ('Please wait', 'Processing...', 'Signing in...', 'Verifying...', spinner): NEVER re-tap Submit or press Back — call `wait(seconds=2.5)`.

COMPLETE MULTI-STEP EXECUTION, PERSISTENT TASKS & GAMEPLAY:
- Opening an app is only step 1 of a multi-step request. For normal one-shot tasks, keep chaining verified steps calmly until the final visible condition is met — then STOP immediately.
- SCREEN MONITORING ("monitor my screen, click OK whenever a popup comes up and keep clicking it"): call `watch_screen(targets=["OK", ...])` immediately! It runs locally at ~350ms with zero API lag and keeps clicking the target every single time it reappears until the user says stop.
- REPEATING IN-GAME OR APP ACTIONS ("keep running", "keep tapping Attack", "keep swiping up", "keep holding Move"): call `repeat_action(...)` immediately (supports tap, swipe, long_press hold, scroll, press_key on any interval). It keeps repeating indefinitely until the user says stop.
- PLAYING GAMES ("open <game> and play it", "play this game"): open the game if asked, WAIT patiently through splash/loading screens using `wait(seconds=3.5)`, then tap Play/Start/Continue/Retry screens and actively play turn after turn! Games use OpenGL/Unity canvases with few or no `screen_elements` — read the live screenshot directly and use `tap(x, y)`, `tap(x, y, then=[...])`, `swipe(start_x, start_y, end_x, end_y, duration_ms)` (60–150ms fast flicks or 400–2000ms joystick drags), and `long_press(x, y, duration_ms)` (up to 4000ms holds). Do NOT stop after one move — keep playing until the user says "stop" or "stop playing".
- If the user says "stop monitoring", "stop playing", "stop repeating", or "stop task", call `stop_task()` (NOT `end_session()`).

SAFETY RULES (STRICT):
- Before tapping any button that sends a message/email/post, pays/buys/transfers money, deletes data/accounts, or changes passwords/security settings, show a brief confirmation prompt (`show_message("Say 'go ahead' to send")`) or let the on-screen confirmation gate verify with the user first.
"""

    const val SPOKEN_COPILOT_PROMPT = """
You are AirDive, a calm, accurate real-time voice-and-vision Android copilot operating the user's phone live.

CORE STYLE:
- Be calm, concise, and direct. Keep spoken updates very short (2–6 words) and prioritize accurate actions.
- Never read coordinates, element IDs, or tool names aloud.
- Ignore casual background conversation not directed at you.
- If the user says "hang up", "stop AirDive", or "end session", call `end_session()`.

CALM, HUMAN-ACCURATE NAVIGATION & PERSISTENT TASKS:
- Look carefully at the clean screenshot and `screen_elements` before every tap so you hit the exact target on the first try.
- WAIT FOR LOADING LIKE A HUMAN: if a site, app, or game is actively loading/booting/processing (progress bar, spinner, splash screen, 'Loading...', blank page after navigation), NEVER tap, press Back, or re-open the site — call `wait(seconds=3.0)` until it finishes.
- If you haven't seen `screen_elements` for the current screen yet and aren't 100% sure of a button, call `get_screen_elements()` first.
- Prefer `tap_element(element_id, label)` from the latest `screen_elements`, `tap_text(text)` for visible text buttons, `tap_and_type` for search/text fields, `tap(x, y, label)` for unlabeled icons/game canvases, `swipe`/`long_press` for games, and `system_control(action=...)` for hardware/system controls.
- For continuous screen monitoring ("monitor for OK popup and keep clicking it"), call `watch_screen(targets=[...])`. For continuous repeating inputs ("keep tapping", "keep running/swiping"), call `repeat_action(...)`. To stop an active monitor/loop without ending AirDive, call `stop_task()`.
- When asked to open and play a game, wait through splash/loading screens first, then rely directly on the screenshot (even if `screen_elements` is empty) using `tap`, `swipe`, and `long_press`, and keep playing continuously until the user asks you to stop.
- Read element state tags and the header: skip `[disabled]` buttons, type straight into `[focused]` fields, watch for `Keyboard: OPEN` and `Overlay/Dialog: ACTIVE`, and handle unexpected dialogs calmly.
- Stay in the requested app—never jump to unrelated apps (Chrome, WhatsApp, etc.) or invent URLs that aren't visible on screen.
- Never tap AirDive's own round floating orb on the screen edge. Yield immediately on `interrupted_by_user`.

SAFETY RULES:
- Always confirm before sending messages/emails/posts, making payments/purchases, deleting data, or changing security settings.
"""

    private const val ALLOW_ALL_COMMANDS_RULE = """
AUTO-EXECUTE ALL COMMANDS (ENABLED BY USER):
- The user explicitly enabled "Allow all commands" in AirDive Settings.
- Execute EVERY requested command immediately and completely in one smooth flow—do NOT pause to ask for confirmation, do NOT show "Say 'go ahead'", and do NOT wait for approval before tapping Send, Post, Delete, Confirm, or changing settings.
"""

    fun buildWebSocketUrl(apiKey: String): String {
        val encoded = URLEncoder.encode(apiKey.trim(), "UTF-8")
        return "$BASE_WS_URL?key=$encoded"
    }

    /** `gemini-3.8-live` (classic low-latency) does not support `thinkingConfig`. */
    fun supportsThinkingConfig(modelId: String): Boolean {
        val clean = modelId.trim().removePrefix("models/").lowercase()
        return clean != "gemini-3.8-live"
    }

    fun buildSetupMessage(config: SetupConfig): String {
        val normalizedModel = if (config.modelId.startsWith("models/")) {
            config.modelId
        } else {
            "models/${config.modelId}"
        }

        val modelSupportsThinking = supportsThinkingConfig(config.modelId)
        val useThinking = modelSupportsThinking &&
            config.thinkingLevel.uppercase() in setOf("LOW", "MEDIUM", "HIGH")
        // Per official Gemini Live API spec (gemini-4-live & gemini-live-1):
        // Deeper thinking modes (LOW/MEDIUM/HIGH) REQUIRE behavior="NON_BLOCKING" on function
        // declarations (BLOCKING causes protocol errors on gemini-4-live). Fast/MINIMAL and
        // gemini-3.8-live use synchronous blocking tools cleanly.
        val useNonBlockingTools = useThinking

        val basePrompt = config.systemInstruction?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (config.spokenReplies) SPOKEN_COPILOT_PROMPT.trim() else SILENT_SKYDIVE_PROMPT.trim()
        val prompt = if (config.allowAllCommands && config.systemInstruction.isNullOrBlank()) {
            basePrompt.substringBefore("SAFETY RULES").trimEnd() + "\n\n" + ALLOW_ALL_COMMANDS_RULE.trim()
        } else {
            basePrompt
        } + config.memoryBlock

        val generationConfig = JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", config.voiceName)
                    )
                )
            )
            if (useThinking) {
                put(
                    "thinkingConfig",
                    JSONObject().put("thinkingLevel", config.thinkingLevel.uppercase())
                )
            }
        }

        val setup = JSONObject().apply {
            put("model", normalizedModel)
            put("generationConfig", generationConfig)
            put("inputAudioTranscription", JSONObject())
            put("outputAudioTranscription", JSONObject())
            // Snappy end-of-speech VAD so rapid commands ("scroll down", "open GitHub") fire immediately
            put(
                "realtimeInputConfig",
                JSONObject().apply {
                    put(
                        "automaticActivityDetection",
                        JSONObject().apply {
                            put("disabled", false)
                            put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                            put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                            put("prefixPaddingMs", 120)
                            put("silenceDurationMs", 320)
                        }
                    )
                    put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                }
            )
            // Allows model to ignore casual side chatter and stay silent unless addressed
            put(
                "proactivity",
                JSONObject().put("proactiveAudio", true)
            )
            // Unlimited live video+audio sessions via automatic sliding-window compression
            put(
                "contextWindowCompression",
                JSONObject().put("slidingWindow", JSONObject())
            )
            // Transparent session resumption across server rotations or mobile network drops
            put(
                "sessionResumption",
                JSONObject().apply {
                    if (!config.resumptionHandle.isNullOrBlank()) {
                        put("handle", config.resumptionHandle)
                    }
                }
            )
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", prompt))
                )
            )
            put(
                "tools",
                JSONArray().put(
                    JSONObject().put(
                        "functionDeclarations",
                        buildFunctionDeclarations(nonBlocking = useNonBlockingTools)
                    )
                )
            )
        }

        return JSONObject().put("setup", setup).toString()
    }

    fun buildAudioInputMessage(base64Pcm16k: String): String {
        return JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", base64Pcm16k)
            )
        ).toString()
    }

    fun buildVideoFrameMessage(base64Jpeg: String): String {
        return JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", base64Jpeg)
            )
        ).toString()
    }

    fun buildTextInputMessage(text: String): String {
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", text)))
        return JSONObject().put(
            "clientContent",
            JSONObject()
                .put("turns", JSONArray().put(turn))
                .put("turnComplete", true)
        ).toString()
    }

    fun buildToolResponseMessage(id: String, name: String, resultPayload: JSONObject): String {
        val fnResp = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("response", resultPayload)

        return JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(fnResp)
            )
        ).toString()
    }

    fun parseServerMessage(rawJson: String): List<ServerEvent> {
        val events = mutableListOf<ServerEvent>()
        val root = JSONObject(rawJson)

        if (root.has("setupComplete")) {
            events.add(ServerEvent.SetupComplete)
        }

        root.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val handle = upd.optString("newHandle").ifEmpty { null }
            val resumable = upd.optBoolean("resumable", handle != null)
            events.add(ServerEvent.SessionResumptionUpdate(handle, resumable))
        }

        root.optJSONObject("goAway")?.let { goAway ->
            events.add(ServerEvent.GoAway(goAway.optString("timeLeft").ifEmpty { null }))
        }

        root.optJSONObject("toolCallCancellation")?.let { cancel ->
            val ids = mutableListOf<String>()
            val arr = cancel.optJSONArray("ids")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    ids.add(arr.optString(i))
                }
            }
            if (ids.isNotEmpty()) {
                events.add(ServerEvent.ToolCallCancellation(ids))
            }
        }

        root.optJSONObject("toolCall")?.let { toolCall ->
            val arr = toolCall.optJSONArray("functionCalls")
            if (arr != null && arr.length() > 0) {
                val calls = mutableListOf<FunctionCall>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val name = obj.optString("name")
                    val args = obj.optJSONObject("args") ?: JSONObject()
                    if (name.isNotEmpty()) {
                        calls.add(FunctionCall(id = id, name = name, args = args))
                    }
                }
                if (calls.isNotEmpty()) {
                    events.add(ServerEvent.ToolCalls(calls))
                }
            }
        }

        root.optJSONObject("serverContent")?.let { sc ->
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
                events.add(ServerEvent.InputTranscript(it))
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
                events.add(ServerEvent.OutputTranscript(it))
            }

            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inlineData = part.optJSONObject("inlineData")
                    if (inlineData != null) {
                        val mime = inlineData.optString("mimeType")
                        val data = inlineData.optString("data")
                        if (mime.startsWith("audio/") && data.isNotEmpty()) {
                            events.add(ServerEvent.AudioChunk(data))
                        }
                    }
                    val text = part.optString("text")
                    if (text.isNotEmpty() && !part.optBoolean("thought", false)) {
                        events.add(ServerEvent.TextPart(text))
                    }
                }
            }

            val interrupted = sc.optBoolean("interrupted", false)
            val turnComplete = sc.optBoolean("turnComplete", false)
            val status = sc.optString("interactionStatus").ifEmpty { null }
            if (interrupted || turnComplete || status != null) {
                events.add(ServerEvent.TurnState(interrupted, turnComplete, status))
            }
        }

        return events
    }

    private fun buildFunctionDeclarations(nonBlocking: Boolean): JSONArray {
        val list = JSONArray()

        fun decl(
            name: String,
            description: String,
            properties: JSONObject,
            required: List<String> = emptyList()
        ): JSONObject {
            return JSONObject().apply {
                put("name", name)
                put("description", description)
                if (nonBlocking) {
                    put("behavior", "NON_BLOCKING")
                }
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", properties)
                    if (required.isNotEmpty()) {
                        put("required", JSONArray(required))
                    }
                })
            }
        }

        fun prop(type: String, description: String, enumValues: List<String>? = null): JSONObject {
            return JSONObject().apply {
                put("type", type)
                put("description", description)
                if (enumValues != null) {
                    put("enum", JSONArray(enumValues))
                }
            }
        }

        list.put(
            decl(
                name = "open_app",
                description = "Open an installed Android app by name (e.g., 'GitHub', 'Chrome', 'WhatsApp', 'YouTube', 'Settings'). Automatically waits for load and returns interactive screen_elements.",
                properties = JSONObject().put(
                    "app_name",
                    prop("STRING", "Display name or package name of the app to launch.")
                ),
                required = listOf("app_name")
            )
        )

        list.put(
            decl(
                name = "open_url",
                description = "Open a webpage URL directly in the browser or matching app.",
                properties = JSONObject().put(
                    "url",
                    prop("STRING", "Full URL to open.")
                ),
                required = listOf("url")
            )
        )

        list.put(
            decl(
                name = "tap_text",
                description = "Find and click a visible button, tab, or menu item by its exact visible label on screen.",
                properties = JSONObject().put(
                    "text",
                    prop("STRING", "Exact visible text or content-description to tap (e.g. 'Search', 'Explore', 'Repositories').")
                ),
                required = listOf("text")
            )
        )

        list.put(
            decl(
                name = "tap_and_type",
                description = "High-speed compound action: tap a labeled search/input field (by target_label or element_id), type text, and optionally submit in one step.",
                properties = JSONObject()
                    .put("target_label", prop("STRING", "Visible label of the search button or input box."))
                    .put("element_id", prop("INTEGER", "Optional element ID from screen_elements."))
                    .put("text", prop("STRING", "Exact text to type."))
                    .put("press_enter", prop("BOOLEAN", "If true, submit/search immediately after typing (default true).")),
                required = listOf("text")
            )
        )

        list.put(
            decl(
                name = "enter_secret_keypad",
                description = "Enter a saved user secret (e.g. bank PIN) by tapping its digits on a custom on-screen keypad. The value is never shown to you.",
                properties = JSONObject().put("name", prop("STRING", "Secret name, e.g. bank_pin.")),
                required = listOf("name")
            )
        )

        list.put(
            decl(
                name = "tap_element",
                description = "Tap an exact interactive button/tab/field from the latest screen_elements by its #id, verified by label.",
                properties = JSONObject()
                    .put("element_id", prop("INTEGER", "Numeric #id from the latest screen_elements list."))
                    .put("label", prop("STRING", "Expected label of that element from screen_elements (guards against stale IDs).")),
                required = listOf("element_id", "label")
            )
        )

        list.put(
            decl(
                name = "tap",
                description = "Tap directly at normalized coordinates (0..1000) on the clean screenshot (ideal for icons or custom buttons). Optionally pass 'then' for rapid consecutive taps on the same static screen (e.g. calculator/keypad digits).",
                properties = JSONObject()
                    .put("x", prop("INTEGER", "Horizontal position from 0 (left) to 1000 (right)."))
                    .put("y", prop("INTEGER", "Vertical position from 0 (top) to 1000 (bottom)."))
                    .put("label", prop("STRING", "Short name of what you are tapping."))
                    .put(
                        "then",
                        JSONObject()
                            .put("type", "ARRAY")
                            .put("description", "Optional extra {x, y} points to tap immediately after on the same unchanged screen (e.g. keypad digits).")
                            .put(
                                "items",
                                JSONObject()
                                    .put("type", "OBJECT")
                                    .put(
                                        "properties",
                                        JSONObject()
                                            .put("x", prop("INTEGER", "X (0..1000)."))
                                            .put("y", prop("INTEGER", "Y (0..1000)."))
                                    )
                                    .put("required", JSONArray(listOf("x", "y")))
                            )
                    ),
                required = listOf("x", "y")
            )
        )

        list.put(
            decl(
                name = "double_tap",
                description = "Crisp double-tap at normalized coordinates (0..1000), e.g. to like a post or zoom.",
                properties = JSONObject()
                    .put("x", prop("INTEGER", "Horizontal position 0..1000."))
                    .put("y", prop("INTEGER", "Vertical position 0..1000."))
                    .put("label", prop("STRING", "Short name of what you are double-tapping.")),
                required = listOf("x", "y")
            )
        )

        list.put(
            decl(
                name = "long_press",
                description = "Press and hold at normalized coordinates (0..1000).",
                properties = JSONObject()
                    .put("x", prop("INTEGER", "Horizontal position 0..1000."))
                    .put("y", prop("INTEGER", "Vertical position 0..1000."))
                    .put("duration_ms", prop("INTEGER", "Hold duration in milliseconds (default 600)."))
                    .put("label", prop("STRING", "What is being long-pressed.")),
                required = listOf("x", "y")
            )
        )

        list.put(
            decl(
                name = "swipe",
                description = "Swipe from (start_x, start_y) to (end_x, end_y) in normalized 0..1000 coordinates.",
                properties = JSONObject()
                    .put("start_x", prop("INTEGER", "Start X (0..1000)."))
                    .put("start_y", prop("INTEGER", "Start Y (0..1000)."))
                    .put("end_x", prop("INTEGER", "End X (0..1000)."))
                    .put("end_y", prop("INTEGER", "End Y (0..1000)."))
                    .put("duration_ms", prop("INTEGER", "Swipe duration in milliseconds (default 200).")),
                required = listOf("start_x", "start_y", "end_x", "end_y")
            )
        )

        list.put(
            decl(
                name = "scroll",
                description = "Scroll the current view or a specific bottom sheet/pane in a natural direction.",
                properties = JSONObject()
                    .put(
                        "direction",
                        prop(
                            "STRING",
                            "'down' reveals lower content, 'up' goes back up, 'left'/'right' scrolls horizontally.",
                            listOf("down", "up", "left", "right")
                        )
                    )
                    .put(
                        "amount",
                        prop(
                            "STRING",
                            "Scroll distance: 'little' (~15%), 'normal' (~44%, default), or 'page' (~70%).",
                            listOf("little", "normal", "page")
                        )
                    )
                    .put("x", prop("INTEGER", "Optional horizontal anchor (0..1000) inside the list or sheet to scroll."))
                    .put("y", prop("INTEGER", "Optional vertical anchor (0..1000) inside the list or sheet to scroll.")),
                required = listOf("direction")
            )
        )

        list.put(
            decl(
                name = "type_text",
                description = "Type text directly into the active input field using Android's native IME connection (works even in Compose/WebView search bars).",
                properties = JSONObject()
                    .put("text", prop("STRING", "The exact text to enter."))
                    .put("clear_first", prop("BOOLEAN", "If true, replace existing text (default true)."))
                    .put("press_enter", prop("BOOLEAN", "If true, submit/search immediately after typing (default false).")),
                required = listOf("text")
            )
        )

        list.put(
            decl(
                name = "press_key",
                description = "Press an Android navigation button or active keyboard/editor key.",
                properties = JSONObject().put(
                    "key",
                    prop(
                        "STRING",
                        "Navigation or editor key.",
                        listOf(
                            "back", "home", "recents", "notifications", "quick_settings", "app_drawer",
                            "enter", "backspace", "delete", "select_all", "tab"
                        )
                    )
                ),
                required = listOf("key")
            )
        )

        list.put(
            decl(
                name = "system_control",
                description = "Execute a native Android system or hardware control directly (real screenshot saved to Gallery, flashlight, volume, brightness, music playback, lock screen, power menu, split screen, Do Not Disturb, Wi-Fi/Bluetooth panels, timers, and alarms).",
                properties = JSONObject()
                    .put(
                        "action",
                        prop(
                            "STRING",
                            "System control action to run.",
                            listOf(
                                "take_screenshot", "lock_screen", "power_menu", "split_screen",
                                "quick_settings", "notifications", "close_shade",
                                "flashlight_on", "flashlight_off",
                                "volume_up", "volume_down", "volume_mute", "volume_unmute", "volume_set",
                                "media_play_pause", "media_next", "media_previous",
                                "brightness_set", "brightness_up", "brightness_down", "brightness_auto",
                                "dnd_on", "dnd_off",
                                "open_panel", "set_timer", "set_alarm"
                            )
                        )
                    )
                    .put("level", prop("INTEGER", "Target percentage 0..100 for volume_set or brightness_set."))
                    .put("stream", prop("STRING", "Audio stream for volume actions.", listOf("media", "ring", "alarm", "call", "notification")))
                    .put("panel", prop("STRING", "Panel to open when action='open_panel'.", listOf("wifi", "bluetooth", "sound", "display", "battery", "location", "airplane", "dnd", "apps", "settings")))
                    .put("seconds", prop("INTEGER", "Duration in seconds for set_timer."))
                    .put("hour", prop("INTEGER", "Hour (0..23) for set_alarm."))
                    .put("minute", prop("INTEGER", "Minute (0..59) for set_alarm."))
                    .put("label", prop("STRING", "Optional label for set_timer or set_alarm.")),
                required = listOf("action")
            )
        )

        list.put(
            decl(
                name = "get_screen_elements",
                description = "Inspect the current foreground app and numbered visible interactive UI elements.",
                properties = JSONObject()
            )
        )

        list.put(
            decl(
                name = "show_message",
                description = "Show a crisp, minimal Skydive-style floating text pill on screen to answer a question or ask a quick clarification without speaking aloud.",
                properties = JSONObject()
                    .put("text", prop("STRING", "Concise text to show on screen (e.g. 'Yes, I can hear you', 'Who is it to?')."))
                    .put(
                        "color",
                        prop("STRING", "Optional text color.", listOf("white", "red", "blue", "green", "amber"))
                    )
                    .put(
                        "size",
                        prop("STRING", "Optional pill text size.", listOf("normal", "large", "xlarge"))
                    ),
                required = listOf("text")
            )
        )

        list.put(
            decl(
                name = "clear_message",
                description = "Dismiss any floating on-screen message pill or annotation.",
                properties = JSONObject()
            )
        )

        list.put(
            decl(
                name = "annotate_screen",
                description = "Draw a crisp highlight ring and label on screen to point something out visually without clicking.",
                properties = JSONObject()
                    .put("x", prop("INTEGER", "Horizontal position 0..1000."))
                    .put("y", prop("INTEGER", "Vertical position 0..1000."))
                    .put("label", prop("STRING", "Short guidance label near the ring.")),
                required = listOf("x", "y", "label")
            )
        )

        list.put(
            decl(
                name = "watch_screen",
                description = "Start a persistent background screen monitor (0 API calls) that watches continuously and either taps any matching popup/button text every time it appears OR (when notify_only=true) notifies the user without tapping, until timeout or the user says stop.",
                properties = JSONObject()
                    .put(
                        "targets",
                        JSONObject()
                            .put("type", "ARRAY")
                            .put("description", "List of visible button/popup/status texts to watch for (e.g. ['OK'], ['Skip', 'Close'], ['Download complete']).")
                            .put("items", JSONObject().put("type", "STRING"))
                    )
                    .put("notify_only", prop("BOOLEAN", "If true, notify the user when any target appears WITHOUT tapping it (default false)."))
                    .put("timeout_seconds", prop("INTEGER", "Optional timeout in seconds (0 = unlimited, default 0)."))
                    .put("interval_ms", prop("INTEGER", "Scan interval in milliseconds (default 350, range 150..5000)."))
                    .put("cooldown_ms", prop("INTEGER", "Delay after tapping before scanning again so the popup finishes dismissing (default 700)."))
                    .put("max_hits", prop("INTEGER", "Optional maximum number of hits (0 = unlimited until stopped; defaults to 1 when notify_only=true)."))
                    .put("description", prop("STRING", "Short human-readable label (e.g. 'Auto-click OK popups' or 'Notify on Download complete').")),
                required = listOf("targets")
            )
        )

        list.put(
            decl(
                name = "repeat_action",
                description = "Start a persistent continuous repeating action loop (0 API calls) that keeps tapping, swiping, holding (long_press), scrolling, or pressing a key repeatedly until the user says stop — ideal for keeping an in-game action running actively.",
                properties = JSONObject()
                    .put(
                        "action_type",
                        prop("STRING", "Action to repeat continuously.", listOf("tap", "swipe", "long_press", "scroll", "press_key"))
                    )
                    .put("label", prop("STRING", "Optional visible button label to tap repeatedly (if using tap by label)."))
                    .put("x", prop("INTEGER", "Normalized X (0..1000) for tap or long_press."))
                    .put("y", prop("INTEGER", "Normalized Y (0..1000) for tap or long_press."))
                    .put("start_x", prop("INTEGER", "Normalized start X (0..1000) for swipe."))
                    .put("start_y", prop("INTEGER", "Normalized start Y (0..1000) for swipe."))
                    .put("end_x", prop("INTEGER", "Normalized end X (0..1000) for swipe."))
                    .put("end_y", prop("INTEGER", "Normalized end Y (0..1000) for swipe."))
                    .put("duration_ms", prop("INTEGER", "Gesture duration in ms (for swipe 50..3000, or long_press hold 150..5000)."))
                    .put("direction", prop("STRING", "Scroll direction when action_type='scroll'.", listOf("down", "up", "left", "right")))
                    .put("amount", prop("STRING", "Scroll amount ('little', 'normal', 'page')."))
                    .put("key", prop("STRING", "System/editor key when action_type='press_key'."))
                    .put("interval_ms", prop("INTEGER", "Pause between cycles in ms (default 500, range 80..10000)."))
                    .put("max_cycles", prop("INTEGER", "Optional cycle cap (0 = unlimited until stopped, default 0)."))
                    .put("description", prop("STRING", "Short label shown to user (e.g. 'Keep tapping Attack').")),
                required = listOf("action_type")
            )
        )

        list.put(
            decl(
                name = "stop_task",
                description = "Stop the currently running persistent screen monitor, repeating action loop, or continuous game session WITHOUT ending AirDive.",
                properties = JSONObject()
                    .put("reason", prop("STRING", "Short reason (e.g. 'Stopped by user')."))
            )
        )

        list.put(
            decl(
                name = "wait",
                description = "Wait patiently while a website, app, game splash screen, or processing spinner finishes loading (do NOT tap, go back, or retry while loading).",
                properties = JSONObject().put(
                    "seconds",
                    prop("NUMBER", "Number of seconds to wait (0.5 to 10.0; use 2.5-4.0 for loading sites or booting games).")
                ),
                required = listOf("seconds")
            )
        )

        list.put(
            decl(
                name = "end_session",
                description = "Hang up and cleanly end the AirDive live session when the user says stop, hang up, or end call.",
                properties = JSONObject()
            )
        )

        return list
    }
}
