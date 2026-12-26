package com.airdive.agent

import com.airdive.agent.core.CoordinateMapper
import com.airdive.agent.core.CursorIdleMath
import com.airdive.agent.core.EditorGuard
import com.airdive.agent.core.SafetyGuard
import com.airdive.agent.core.TargetResolver
import com.airdive.agent.live.GeminiLiveProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirDiveUnitTest {

    @Test
    fun coordinateMapper_normToPixel_andRoundTrip() {
        val center = CoordinateMapper.normToPixel(500f, 500f, 1080, 2400)
        assertEquals(539.5f, center.x, 1.0f)
        assertEquals(1199.5f, center.y, 1.0f)

        val clamped = CoordinateMapper.normToPixel(1500f, -50f, 1080, 2400)
        assertEquals(1079f, clamped.x, 0.5f)
        assertEquals(0f, clamped.y, 0.5f)

        val back = CoordinateMapper.pixelToNorm(540f, 1200f, 1080, 2400)
        assertEquals(500, back.x)
        assertEquals(500, back.y)
    }

    @Test
    fun coordinateMapper_scrollDown_dragsFingerUpward() {
        val swipe = CoordinateMapper.scrollSwipePixels("down", 1080, 2400)
        assertTrue("Scrolling down should drag from lower Y to upper Y", swipe.startY > swipe.endY)
    }

    @Test
    fun safetyGuard_flagsPaySendDelete_andAllowsSafeNavigation() {
        assertTrue(SafetyGuard.evaluate("tap", "Pay Now").requiresConfirmation)
        assertTrue(SafetyGuard.evaluate("tap_element", "Send message").requiresConfirmation)
        assertTrue(SafetyGuard.evaluate("tap_text", "Delete Account").requiresConfirmation)
        assertTrue(SafetyGuard.evaluate("tap_and_type", "Send", "hello").requiresConfirmation)

        assertFalse(SafetyGuard.evaluate("tap", "Search").requiresConfirmation)
        assertFalse(SafetyGuard.evaluate("tap_text", "Search GitHub").requiresConfirmation)
        assertFalse(SafetyGuard.evaluate("scroll", "down").requiresConfirmation)
        assertFalse(SafetyGuard.evaluate("open_app", "YouTube").requiresConfirmation)
    }

    @Test
    fun geminiLiveProtocol_setupMessage_enablesLowThinkingWithNonBlockingTools() {
        val json = GeminiLiveProtocol.buildSetupMessage(
            GeminiLiveProtocol.SetupConfig(
                modelId = "gemini-live-1",
                voiceName = "Aoede",
                thinkingLevel = "LOW"
            )
        )
        val root = JSONObject(json)
        val setup = root.getJSONObject("setup")
        assertEquals("models/gemini-live-1", setup.getString("model"))

        val genCfg = setup.getJSONObject("generationConfig")
        assertEquals("LOW", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))

        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertTrue(decls.length() >= 10)
        // Official Gemini Live API spec requires NON_BLOCKING declarations when thinkingLevel is LOW/MEDIUM/HIGH
        for (i in 0 until decls.length()) {
            assertEquals("NON_BLOCKING", decls.getJSONObject(i).getString("behavior"))
        }
    }

    @Test
    fun geminiLiveProtocol_setupMessage_omitsThinkingForMinimal() {
        val json = GeminiLiveProtocol.buildSetupMessage(
            GeminiLiveProtocol.SetupConfig(
                modelId = "gemini-live-1",
                voiceName = "Puck",
                thinkingLevel = "MINIMAL"
            )
        )
        val setup = JSONObject(json).getJSONObject("setup")
        assertFalse(setup.getJSONObject("generationConfig").has("thinkingConfig"))
        val firstDecl = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0)
        assertFalse(firstDecl.has("behavior"))
    }

    @Test
    fun geminiLiveProtocol_parsesToolCallsAndBargeIn() {
        val toolMsg = """
            {
              "toolCall": {
                "functionCalls": [
                  {"id": "call-42", "name": "tap", "args": {"x": 250, "y": 800, "label": "Next"}}
                ]
              }
            }
        """.trimIndent()

        val events = GeminiLiveProtocol.parseServerMessage(toolMsg)
        assertEquals(1, events.size)
        val tc = events.first() as GeminiLiveProtocol.ServerEvent.ToolCalls
        assertEquals("call-42", tc.calls.first().id)
        assertEquals("tap", tc.calls.first().name)
        assertEquals(250, tc.calls.first().args.getInt("x"))

        val bargeMsg = """{"serverContent": {"interrupted": true, "turnComplete": false}}"""
        val bargeEvents = GeminiLiveProtocol.parseServerMessage(bargeMsg)
        val ts = bargeEvents.first() as GeminiLiveProtocol.ServerEvent.TurnState
        assertTrue(ts.interrupted)
    }

    @Test
    fun geminiLiveProtocol_includesCompressionAndSessionResumption() {
        val json = GeminiLiveProtocol.buildSetupMessage(
            GeminiLiveProtocol.SetupConfig(
                modelId = "gemini-live-1",
                resumptionHandle = "resume-tok-123"
            )
        )
        val setup = JSONObject(json).getJSONObject("setup")
        assertTrue(setup.getJSONObject("contextWindowCompression").has("slidingWindow"))
        assertEquals("resume-tok-123", setup.getJSONObject("sessionResumption").getString("handle"))

        val updateMsg = """{"sessionResumptionUpdate": {"newHandle": "resume-tok-456", "resumable": true}}"""
        val events = GeminiLiveProtocol.parseServerMessage(updateMsg)
        val upd = events.first() as GeminiLiveProtocol.ServerEvent.SessionResumptionUpdate
        assertEquals("resume-tok-456", upd.newHandle)
        assertTrue(upd.resumable)
    }

    @Test
    fun geminiLiveProtocol_silentSkydiveDefault_configuresSnappyVadProactiveAndTools() {
        val silentJson = GeminiLiveProtocol.buildSetupMessage(
            GeminiLiveProtocol.SetupConfig(modelId = "gemini-live-1")
        )
        val setup = JSONObject(silentJson).getJSONObject("setup")

        // 1. Default prompt is Silent Skydive Mode
        val promptText = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertTrue(promptText.contains("SILENT ACTION-FIRST RULE"))

        // 2. Snappy VAD + Proactive Audio configured
        val rtInput = setup.getJSONObject("realtimeInputConfig")
        val aad = rtInput.getJSONObject("automaticActivityDetection")
        assertEquals(320, aad.getInt("silenceDurationMs"))
        assertEquals("END_SENSITIVITY_HIGH", aad.getString("endOfSpeechSensitivity"))
        assertTrue(setup.getJSONObject("proactivity").getBoolean("proactiveAudio"))

        // 3. New Skydive tools declared and tap_element requires both element_id & label
        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }.toSet()
        assertTrue(names.contains("show_message"))
        assertTrue(names.contains("clear_message"))
        assertTrue(names.contains("end_session"))

        val tapElementDecl = (0 until decls.length())
            .map { decls.getJSONObject(it) }
            .first { it.getString("name") == "tap_element" }
        val reqArr = tapElementDecl.getJSONObject("parameters").getJSONArray("required")
        val reqSet = (0 until reqArr.length()).map { reqArr.getString(it) }.toSet()
        assertTrue(reqSet.contains("element_id") && reqSet.contains("label"))

        // 4. Spoken replies opt-in switches prompt cleanly
        val spokenJson = GeminiLiveProtocol.buildSetupMessage(
            GeminiLiveProtocol.SetupConfig(modelId = "gemini-live-1", spokenReplies = true)
        )
        val spokenPrompt = JSONObject(spokenJson).getJSONObject("setup")
            .getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertFalse(spokenPrompt.contains("SILENT ACTION-FIRST RULE"))
    }

    @Test
    fun targetResolver_exactMatchBeatsContains_andPrefersEditable() {
        val targets = listOf(
            TargetResolver.Target(1, "Search history: kotlin coroutines", 0, 200, 1080, 320, clickable = true, editable = false),
            TargetResolver.Target(2, "Search", 860, 2180, 1060, 2360, clickable = true, editable = false),
            TargetResolver.Target(3, "Search GitHub", 80, 120, 1000, 220, clickable = true, editable = true)
        )
        val tabHit = TargetResolver.bestTextMatch("Search", targets.take(2), preferEditable = false)
        assertNotNull(tabHit)
        assertEquals(2, tabHit!!.id)

        val fieldHit = TargetResolver.bestTextMatch("Search", targets, preferEditable = true)
        assertNotNull(fieldHit)
        assertEquals(3, fieldHit!!.id)
    }

    @Test
    fun targetResolver_labelsAgree_guardsStaleElementIds() {
        assertTrue(TargetResolver.labelsAgree("Search", "Search GitHub"))
        assertTrue(TargetResolver.labelsAgree("Repositories", "Repositories"))
        assertTrue(TargetResolver.labelsAgree("System · Languages, gestures, time, backup", "System · Languages"))
        assertTrue(TargetResolver.labelsAgree(null, "Anything"))
        assertFalse(TargetResolver.labelsAgree("Search", "Notifications"))
        assertFalse(TargetResolver.labelsAgree("Explore", "Sign out"))
        // Real-device v5.1.2 regression: subtitle word "gestures" inside "System · ..." must NEVER match "Gestures"
        assertFalse(TargetResolver.labelsAgree("System · Languages, gestures, time, backup", "Gestures"))
        assertFalse(TargetResolver.labelsAgree("Display · Dark theme, font size", "Dark theme"))
        val systemSubPage = listOf(
            TargetResolver.Target(3, "Languages · System languages", 0, 200, 1080, 320, clickable = true, editable = false),
            TargetResolver.Target(7, "Gestures", 0, 500, 1080, 620, clickable = true, editable = false)
        )
        assertNull(TargetResolver.bestTextMatch("System · Languages, gestures, time, backup", systemSubPage))
    }

    @Test
    fun actionLoopGuard_blocksTwoStepOscillationEvenWhenScreenChanges() {
        val guard = com.airdive.agent.core.ActionLoopGuard()
        val tapSearch = com.airdive.agent.core.ActionLoopGuard.Attempt("tap", screenSig = 1, normX = 350f, normY = 100f)
        val typeQuery = com.airdive.agent.core.ActionLoopGuard.Attempt("type_text", screenSig = 2, targetKey = "type:123")

        // Cycle 1: A -> B (screenChanged=true because cursor/IME flickered)
        assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.ALLOW, guard.checkBeforeAction(tapSearch))
        guard.recordAfterAction(tapSearch, screenChanged = true)
        assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.ALLOW, guard.checkBeforeAction(typeQuery))
        guard.recordAfterAction(typeQuery, screenChanged = true)

        // Cycle 2: A -> B
        assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.ALLOW, guard.checkBeforeAction(tapSearch))
        guard.recordAfterAction(tapSearch, screenChanged = true)
        assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.ALLOW, guard.checkBeforeAction(typeQuery))
        guard.recordAfterAction(typeQuery, screenChanged = true)

        // Cycle 3: A -> BLOCKED!
        assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.BLOCK_LOOP, guard.checkBeforeAction(tapSearch))

        // Meanwhile, repeated identical taps on changing screens (A -> A -> A) remain ALLOWED
        guard.reset()
        repeat(4) { idx ->
            val nextTap = com.airdive.agent.core.ActionLoopGuard.Attempt("tap", screenSig = idx + 10, normX = 500f, normY = 500f)
            assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.ALLOW, guard.checkBeforeAction(nextTap))
            guard.recordAfterAction(nextTap, screenChanged = true)
        }
    }

    @Test
    fun targetResolver_snapPoint_picksSmallestContainingOrNearestWithinRadius() {
        val outerCard = TargetResolver.Target(1, "Repo card", 40, 400, 1040, 800, clickable = true, editable = false)
        val starBtn = TargetResolver.Target(2, "Star", 880, 430, 1000, 520, clickable = true, editable = false)
        val searchTab = TargetResolver.Target(3, "Search", 440, 2220, 640, 2360, clickable = true, editable = false)
        val plainHeader = TargetResolver.Target(4, "Home", 40, 80, 300, 160, clickable = false, editable = false)
        val targets = listOf(outerCard, starBtn, searchTab, plainHeader)

        // Inside nested button -> picks smallest interactive element (Star, not outer Repo card)
        val insideNested = TargetResolver.snapPoint(920f, 470f, targets, radiusPx = 48f)
        assertEquals(2, insideNested?.id)

        // Slightly off the edge of Search tab -> snaps to Search tab
        val nearEdge = TargetResolver.snapPoint(415f, 2280f, targets, radiusPx = 48f)
        assertEquals(3, nearEdge?.id)

        // Far from any interactive button (even on plain text) -> returns null so raw point is used
        val farPoint = TargetResolver.snapPoint(120f, 120f, targets, radiusPx = 48f)
        assertNull(farPoint)
    }

    @Test
    fun editorGuard_blocksPasswordsAndPermissionDialogs_andResolvesImeActions() {
        assertTrue(EditorGuard.isSensitiveInputType(0x81)) // textPassword
        assertTrue(EditorGuard.isSensitiveInputType(0x91)) // textVisiblePassword
        assertTrue(EditorGuard.isSensitiveInputType(0xe1)) // textWebPassword
        assertTrue(EditorGuard.isSensitiveInputType(0x12)) // numberPassword
        assertFalse(EditorGuard.isSensitiveInputType(0x01)) // plain text

        assertTrue(EditorGuard.isBlockedSystemPackage("com.google.android.permissioncontroller"))
        assertTrue(EditorGuard.isBlockedSystemPackage("com.android.packageinstaller"))
        assertFalse(EditorGuard.isBlockedSystemPackage("com.github.android"))

        assertEquals(EditorGuard.IME_ACTION_SEARCH, EditorGuard.resolveImeSubmitAction(EditorGuard.IME_ACTION_SEARCH))
        assertNull(EditorGuard.resolveImeSubmitAction(EditorGuard.IME_ACTION_SEARCH or EditorGuard.IME_FLAG_NO_ENTER_ACTION))
        assertEquals(EditorGuard.IME_ACTION_NEXT, EditorGuard.resolveTabNavigationAction(EditorGuard.IME_FLAG_NAVIGATE_NEXT))

        // 540px short edge preserves orientation and produces even dimensions
        val (pw, ph) = EditorGuard.captureDimensions(1080, 2400)
        assertEquals(540, pw)
        assertEquals(1200, ph)
        val (lw, lh) = EditorGuard.captureDimensions(2400, 1080)
        assertEquals(1200, lw)
        assertEquals(540, lh)
    }

    @Test
    fun cursorIdleMath_dampsDuringMovement_andRocksSmoothlyAtRest() {
        val idle = CursorIdleMath()
        idle.onMove(nowMs = 1000L, durationMs = 100L)
        // Immediately after fade-out (150ms) while still in rest window, rocking angle is 0
        assertEquals(0f, idle.angleDegrees(1200L), 0.01f)
        // After rest (1340ms) + fade-in (480ms), rocking is smoothly active within +/- 4.5 deg
        val restingAngle = idle.angleDegrees(2200L)
        assertTrue("Expected non-zero smooth idle rock", kotlin.math.abs(restingAngle) > 0.1f)
        assertTrue("Idle rock should stay subtle", kotlin.math.abs(restingAngle) <= 4.5f)
    }

    @Test
    fun geminiLiveProtocol_declaresDoubleTapAndEditorKeys() {
        val json = GeminiLiveProtocol.buildSetupMessage(GeminiLiveProtocol.SetupConfig(modelId = "gemini-live-1"))
        val decls = JSONObject(json).getJSONObject("setup")
            .getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val byName = (0 until decls.length()).associate {
            val d = decls.getJSONObject(it)
            d.getString("name") to d
        }
        assertNotNull(byName["double_tap"])
        val keyEnum = byName["press_key"]!!
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("key")
            .getJSONArray("enum")
        val keys = (0 until keyEnum.length()).map { keyEnum.getString(it) }.toSet()
        assertTrue(keys.containsAll(setOf("back", "home", "enter", "backspace", "select_all", "app_drawer")))
    }

    @Test
    fun geminiLiveProtocol_allowAllCommands_enablesUnrestrictedAutoExecution() {
        val autoJson = GeminiLiveProtocol.buildSetupMessage(
            GeminiLiveProtocol.SetupConfig(modelId = "gemini-live-1", allowAllCommands = true)
        )
        val autoPrompt = JSONObject(autoJson).getJSONObject("setup")
            .getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(autoPrompt.contains("AUTO-EXECUTE ALL COMMANDS"))
        assertFalse(autoPrompt.contains("SAFETY RULES"))

        val defaultJson = GeminiLiveProtocol.buildSetupMessage(
            GeminiLiveProtocol.SetupConfig(modelId = "gemini-live-1", allowAllCommands = false)
        )
        val defaultPrompt = JSONObject(defaultJson).getJSONObject("setup")
            .getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(defaultPrompt.contains("SAFETY RULES"))
        assertFalse(defaultPrompt.contains("AUTO-EXECUTE ALL COMMANDS"))
    }

    @Test
    fun geminiLiveProtocol_declaresNativeSystemControls() {
        val json = GeminiLiveProtocol.buildSetupMessage(GeminiLiveProtocol.SetupConfig(modelId = "gemini-live-1"))
        val decls = JSONObject(json).getJSONObject("setup")
            .getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val sysDecl = (0 until decls.length())
            .map { decls.getJSONObject(it) }
            .firstOrNull { it.getString("name") == "system_control" }
        assertNotNull(sysDecl)
        val actionEnum = sysDecl!!
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("action")
            .getJSONArray("enum")
        val actions = (0 until actionEnum.length()).map { actionEnum.getString(it) }.toSet()
        assertTrue(
            actions.containsAll(
                setOf(
                    "take_screenshot", "lock_screen", "flashlight_on", "flashlight_off",
                    "volume_up", "volume_set", "brightness_set", "media_play_pause",
                    "open_panel", "set_timer", "set_alarm"
                )
            )
        )
    }

    @Test
    fun actionLoopGuard_stopsRepeatedNoEffectTaps_andResetsOnScreenChange() {
        val guard = com.airdive.agent.core.ActionLoopGuard()
        val a1 = com.airdive.agent.core.ActionLoopGuard.Attempt("tap", screenSig = 999, normX = 945f, normY = 529f)
        val a2 = com.airdive.agent.core.ActionLoopGuard.Attempt("tap", screenSig = 999, normX = 953f, normY = 529f)
        val a3 = com.airdive.agent.core.ActionLoopGuard.Attempt("tap", screenSig = 999, normX = 950f, normY = 525f)

        assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.ALLOW, guard.checkBeforeAction(a1))
        guard.recordAfterAction(a1, screenChanged = false)

        assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.RETRY_WITH_FALLBACK, guard.checkBeforeAction(a2))
        guard.recordAfterAction(a2, screenChanged = false)

        // Third tap on the exact same spot with unchanged screen MUST be blocked
        assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.BLOCK_LOOP, guard.checkBeforeAction(a3))

        // As soon as the screen changes, the guard resets cleanly
        guard.recordAfterAction(a3, screenChanged = true)
        assertEquals(com.airdive.agent.core.ActionLoopGuard.Decision.ALLOW, guard.checkBeforeAction(a1))
    }

    @Test
    fun elementLabeler_humanizesResourceIds_andDropsGenericIds() {
        assertEquals("Send Message", com.airdive.agent.core.ElementLabeler.humanizeResourceId("com.whatsapp:id/btn_send_message"))
        assertEquals("Back Arrow", com.airdive.agent.core.ElementLabeler.humanizeResourceId("com.app:id/ivBackArrow"))
        assertEquals("Compose", com.airdive.agent.core.ElementLabeler.humanizeResourceId("com.app:id/fabCompose"))
        assertEquals("Search", com.airdive.agent.core.ElementLabeler.humanizeResourceId("id/action_search"))
        assertEquals("QR Code", com.airdive.agent.core.ElementLabeler.humanizeResourceId("id/btn_qr_code"))
        assertEquals("", com.airdive.agent.core.ElementLabeler.humanizeResourceId("com.app:id/container"))
        assertEquals("", com.airdive.agent.core.ElementLabeler.humanizeResourceId("com.app:id/image_button"))
        assertEquals("", com.airdive.agent.core.ElementLabeler.humanizeResourceId("com.app:id/ic_24"))
    }

    @Test
    fun elementLabeler_infersNeighborAndSpatialHints_andFormatsStateTags() {
        assertEquals(
            "Icon right of \"Message\" field",
            com.airdive.agent.core.ElementLabeler.inferUnlabeledHint(
                role = "ImageButton",
                normX = 940,
                normY = 585,
                nearbyFieldLabel = "Message",
                nearbyFieldX = 430
            )
        )
        assertEquals(
            "Toggle for \"Dark Mode\"",
            com.airdive.agent.core.ElementLabeler.inferUnlabeledHint(
                role = "Switch",
                normX = 890,
                normY = 300,
                checkable = true,
                nearbyTextLabel = "Dark Mode"
            )
        )
        assertEquals(
            "Top-left icon",
            com.airdive.agent.core.ElementLabeler.inferUnlabeledHint(
                role = "ImageView",
                normX = 68,
                normY = 72
            )
        )
        assertEquals(
            "[disabled][focused][checked][selected]",
            com.airdive.agent.core.ElementLabeler.formatStateTags(
                label = "Send",
                enabled = false,
                checked = true,
                checkable = true,
                selected = true,
                focused = true,
                stateDescription = ""
            )
        )
    }

    @Test
    fun geminiLiveProtocol_adaptsThinkingAndToolBehaviorPerModel() {
        // 1. gemini-4-live + LOW thinking MUST set NON_BLOCKING on tools
        val g4Setup = JSONObject(
            GeminiLiveProtocol.buildSetupMessage(
                GeminiLiveProtocol.SetupConfig(modelId = "gemini-4-live", thinkingLevel = "LOW")
            )
        ).getJSONObject("setup")
        assertEquals(
            "LOW",
            g4Setup.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )
        val g4FirstTool = g4Setup.getJSONArray("tools").getJSONObject(0)
            .getJSONArray("functionDeclarations").getJSONObject(0)
        assertEquals("NON_BLOCKING", g4FirstTool.getString("behavior"))

        // 2. gemini-3.8-live does NOT support thinkingConfig and must omit it
        val g38Setup = JSONObject(
            GeminiLiveProtocol.buildSetupMessage(
                GeminiLiveProtocol.SetupConfig(modelId = "gemini-3.8-live", thinkingLevel = "LOW")
            )
        ).getJSONObject("setup")
        assertFalse(g38Setup.getJSONObject("generationConfig").has("thinkingConfig"))
        val g38FirstTool = g38Setup.getJSONArray("tools").getJSONObject(0)
            .getJSONArray("functionDeclarations").getJSONObject(0)
        assertFalse(g38FirstTool.has("behavior"))

        // 3. gemini-live-1 + MINIMAL omits thinkingConfig and keeps blocking tools
        val g1Minimal = JSONObject(
            GeminiLiveProtocol.buildSetupMessage(
                GeminiLiveProtocol.SetupConfig(modelId = "gemini-live-1", thinkingLevel = "MINIMAL")
            )
        ).getJSONObject("setup")
        assertFalse(g1Minimal.getJSONObject("generationConfig").has("thinkingConfig"))
        val g1FirstTool = g1Minimal.getJSONArray("tools").getJSONObject(0)
            .getJSONArray("functionDeclarations").getJSONObject(0)
        assertFalse(g1FirstTool.has("behavior"))
    }

    @Test
    fun appMatcher_resolvesGoogleDriveAndCommonAliases() {
        val installed = listOf(
            com.airdive.agent.core.AppMatcher.InstalledApp("Drive", "com.google.android.apps.docs"),
            com.airdive.agent.core.AppMatcher.InstalledApp("Files", "com.google.android.apps.nbu.files"),
            com.airdive.agent.core.AppMatcher.InstalledApp("Chrome", "com.android.chrome"),
            com.airdive.agent.core.AppMatcher.InstalledApp("Google Play Store", "com.android.vending")
        )
        assertEquals(
            "com.google.android.apps.docs",
            com.airdive.agent.core.AppMatcher.findBestMatch("Google Drive", installed)?.packageName
        )
        assertEquals(
            "com.google.android.apps.nbu.files",
            com.airdive.agent.core.AppMatcher.findBestMatch("My Files", installed)?.packageName
        )
        assertEquals(
            "com.android.chrome",
            com.airdive.agent.core.AppMatcher.findBestMatch("Google Chrome", installed)?.packageName
        )
        assertEquals(
            "com.android.vending",
            com.airdive.agent.core.AppMatcher.findBestMatch("Play Store", installed)?.packageName
        )
    }

    @Test
    fun sessionBus_exportTraceText_capturesMetaLogsAndTraces() {
        com.airdive.agent.core.SessionBus.clearLogs()
        com.airdive.agent.core.SessionBus.setSessionMeta("AirDive v3.9 | model=gemini-live-1")
        com.airdive.agent.core.SessionBus.log("Action -> open_app(Drive)")
        com.airdive.agent.core.SessionBus.trace("Screen: Active app: com.google.android.apps.docs")

        val exported = com.airdive.agent.core.SessionBus.exportTraceText()
        assertTrue(exported.contains("AirDive Diagnostic Trace"))
        assertTrue(exported.contains("model=gemini-live-1"))
        assertTrue(exported.contains("Action -> open_app(Drive)"))
        assertTrue(exported.contains("Screen: Active app: com.google.android.apps.docs"))
    }

    @Test
    fun voiceFastPath_preOpensAppsMidSentence_andGuardsAccidentalEndSession() {
        // Mid-sentence speculative pre-open
        assertEquals("github", com.airdive.agent.core.VoiceFastPath.detectPreOpenApp("Open GitHub and search JoyRide"))
        assertEquals("google drive", com.airdive.agent.core.VoiceFastPath.detectPreOpenApp("Please open Google Drive, then install APK"))
        assertEquals("spotify", com.airdive.agent.core.VoiceFastPath.detectPreOpenApp("In Spotify, play jazz"))
        // Incomplete partial phrase before delimiter must wait
        assertNull(com.airdive.agent.core.VoiceFastPath.detectPreOpenApp("Open Goog", isFinal = false))
        // Standalone final phrase works when isFinal = true
        assertEquals("drive", com.airdive.agent.core.VoiceFastPath.detectPreOpenApp("Open my Drive app", isFinal = true))

        // Farewell guard blocks non-farewells and allows explicit stop/goodbye
        assertTrue(com.airdive.agent.core.VoiceFastPath.isValidFarewell("Stop AirDive"))
        assertTrue(com.airdive.agent.core.VoiceFastPath.isValidFarewell("hang up please"))
        assertTrue(com.airdive.agent.core.VoiceFastPath.isValidFarewell("goodbye"))
        assertTrue(com.airdive.agent.core.VoiceFastPath.isValidFarewell("stop"))
        assertFalse(com.airdive.agent.core.VoiceFastPath.isValidFarewell("Open GitHub and search for mobile dive"))
        assertFalse(com.airdive.agent.core.VoiceFastPath.isValidFarewell("Thanks, now check my email"))
        assertFalse(com.airdive.agent.core.VoiceFastPath.isValidFarewell(""))
    }

    @Test
    fun visualScreenDiff_ignoresBlinkingCaret_andDetectsRealCanvasChanges() {
        val base = ByteArray(com.airdive.agent.core.VisualScreenDiff.GRID_SIZE) { 40.toByte() }
        val caretBlink = base.copyOf()
        caretBlink[500] = 220.toByte()
        caretBlink[501] = 220.toByte()
        // Only 2 cells changed -> blinking caret ignored
        assertFalse(com.airdive.agent.core.VisualScreenDiff.outlineDiffers(base, caretBlink))

        val uiUpdated = base.copyOf()
        // Simulate a button/dialog appearing around screen center (500, 500) -> grid (24, 48)
        for (y in 46..50) {
            for (x in 22..26) {
                uiUpdated[y * com.airdive.agent.core.VisualScreenDiff.GRID_W + x] = 200.toByte()
            }
        }
        assertTrue(com.airdive.agent.core.VisualScreenDiff.outlineDiffers(base, uiUpdated))
        val centerScore = com.airdive.agent.core.VisualScreenDiff.patchChangeScore(base, uiUpdated, 500f, 500f)
        val cornerScore = com.airdive.agent.core.VisualScreenDiff.patchChangeScore(base, uiUpdated, 50f, 50f)
        assertTrue("Center patch should register strong visual delta (was $centerScore)", centerScore > 40.0)
        assertEquals(0.0, cornerScore, 0.01)
    }

    @Test
    fun geminiLiveProtocol_declaresMultiTapAndAnchoredAmountScroll() {
        val json = GeminiLiveProtocol.buildSetupMessage(GeminiLiveProtocol.SetupConfig(modelId = "gemini-live-1"))
        val decls = JSONObject(json).getJSONObject("setup")
            .getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val byName = (0 until decls.length()).associate {
            val d = decls.getJSONObject(it)
            d.getString("name") to d
        }

        val tapProps = byName["tap"]!!.getJSONObject("parameters").getJSONObject("properties")
        assertTrue("tap should support optional 'then' array", tapProps.has("then"))
        assertEquals("ARRAY", tapProps.getJSONObject("then").getString("type"))

        val scrollProps = byName["scroll"]!!.getJSONObject("parameters").getJSONObject("properties")
        assertTrue("scroll should support amount", scrollProps.has("amount"))
        assertTrue("scroll should support optional anchor x", scrollProps.has("x"))
        assertTrue("scroll should support optional anchor y", scrollProps.has("y"))
        val amounts = scrollProps.getJSONObject("amount").getJSONArray("enum")
        val amountSet = (0 until amounts.length()).map { amounts.getString(it) }.toSet()
        assertEquals(setOf("little", "normal", "page"), amountSet)
    }

    @Test
    fun localFastPath_handlesZeroLlmCommands_andSkipsMultiStepRequests() {
        assertEquals(
            com.airdive.agent.core.LocalFastPath.Action.SystemControl("take_screenshot"),
            com.airdive.agent.core.LocalFastPath.match("Take a screenshot please")
        )
        assertEquals(
            com.airdive.agent.core.LocalFastPath.Action.SystemControl("flashlight_on"),
            com.airdive.agent.core.LocalFastPath.match("turn on the flashlight")
        )
        assertEquals(
            com.airdive.agent.core.LocalFastPath.Action.SystemControl("volume_set", level = 65),
            com.airdive.agent.core.LocalFastPath.match("set volume to 65%")
        )
        assertEquals(
            com.airdive.agent.core.LocalFastPath.Action.SystemControl("set_timer", seconds = 300, label = "AirDive Timer"),
            com.airdive.agent.core.LocalFastPath.match("set a timer for 5 minutes")
        )
        assertEquals(
            com.airdive.agent.core.LocalFastPath.Action.Scroll("down", "little"),
            com.airdive.agent.core.LocalFastPath.match("scroll down a little")
        )
        assertEquals(
            com.airdive.agent.core.LocalFastPath.Action.OpenApp("spotify"),
            com.airdive.agent.core.LocalFastPath.match("Open Spotify")
        )
        assertEquals(
            com.airdive.agent.core.LocalFastPath.Action.EndSession,
            com.airdive.agent.core.LocalFastPath.match("Stop AirDive")
        )
        // Multi-step commands MUST return null so they go to the AI vision loop
        assertNull(com.airdive.agent.core.LocalFastPath.match("Open pump.fun app go to my wallet and take a screenshot"))
        assertNull(com.airdive.agent.core.LocalFastPath.match("Open GitHub and search JoyRide"))
    }

    @Test
    fun smartTurnClient_parsesPlainAndFencedJsonDecisions_andHasFreeModelPool() {
        assertTrue(com.airdive.agent.turn.SmartTurnClient.GEMINI_FREE_POOL.size >= 4)

        val plain = com.airdive.agent.turn.SmartTurnClient.parseDecisionJson(
            """{"tool":"tap_element","args":{"element_id":7,"label":"Wallet"},"say":"Opening wallet"}""",
            modelUsed = "gemini-3.5-flash-lite"
        )
        assertTrue(plain.ok)
        assertEquals("tap_element", plain.tool)
        assertEquals(7, plain.args.getInt("element_id"))
        assertEquals("Opening wallet", plain.message)

        val fenced = com.airdive.agent.turn.SmartTurnClient.parseDecisionJson(
            "```json\n{\"tool\":\"done\",\"args\":{\"summary\":\"Screenshot saved\"}}\n```",
            modelUsed = "google/gemma-4-31b-it:free"
        )
        assertTrue(fenced.ok)
        assertEquals("done", fenced.tool)
        assertEquals("Screenshot saved", fenced.message)

        val prompt = com.airdive.agent.turn.SmartTurnClient.buildSystemPrompt(allowAllCommands = true)
        assertTrue(prompt.contains("long_press"))
        assertTrue(prompt.contains("Download image"))
    }

    @Test
    fun sessionBus_persistsPastSessionsToDisk() {
        val dir = java.nio.file.Files.createTempDirectory("airdive-history-test").toFile()
        try {
            com.airdive.agent.core.SessionBus.initStorage(dir)
            com.airdive.agent.core.SessionBus.clearLogs()
            com.airdive.agent.core.SessionBus.setSessionMeta("AirDive v4.2.1 | session-1")
            com.airdive.agent.core.SessionBus.log("Action -> long_press(500, 500)")
            com.airdive.agent.core.SessionBus.flushSync()

            val savedFile = java.io.File(dir, "airdive_activity_history.log")
            assertTrue("History file should exist on disk", savedFile.exists())
            val content = savedFile.readText()
            assertTrue(content.contains("SESSION START: AirDive v4.2.1 | session-1"))
            assertTrue(content.contains("Action -> long_press(500, 500)"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun actionResolution_disambiguatesDuplicateLabels_andParsesStructuredPlan() {
        val tags = com.airdive.agent.core.ElementLabeler.computeDuplicateRankTags(
            listOf("Search", "Image", "image", "More", "Image")
        )
        assertEquals(listOf("", "[1/3]", "[2/3]", "", "[3/3]"), tags)

        val planned = com.airdive.agent.turn.SmartTurnClient.parseDecisionJson(
            """{"action":"tap_element","target":{"element_id":6,"label":"Image"},"success_criterion":"Image preview opens","plan":["step 1: open preview","step 2: long_press image","step 3: tap Download image"]}""",
            modelUsed = "nvidia/nemotron-3.5-super-vl:free"
        )
        assertTrue(planned.ok)
        assertEquals("tap_element", planned.tool)
        assertEquals(6, planned.args.getInt("element_id"))
        assertEquals("Image preview opens", planned.successCriterion)
        assertEquals(3, planned.plan.size)
    }

    @Test
    fun artemisFlash_detectsOverlappedNodes_scrubsOlderFrames_andFormatsClock() {
        // 1. Overlap detection: background button covered by later-drawn bottom sheet is flagged
        val boxes = listOf(
            com.airdive.agent.core.ElementLabeler.Box(left = 100, top = 1600, right = 900, bottom = 1750, drawOrder = 5),  // bg button
            com.airdive.agent.core.ElementLabeler.Box(left = 40, top = 1200, right = 1040, bottom = 2200, drawOrder = 40), // bottom sheet
            com.airdive.agent.core.ElementLabeler.Box(left = 100, top = 150, right = 400, bottom = 260, drawOrder = 8)     // top header (uncovered)
        )
        val overlapped = com.airdive.agent.core.ElementLabeler.detectOverlappedIndices(boxes, 1080, 2400)
        assertEquals(setOf(0), overlapped)

        // 2. Scrub-Edge compressor keeps only latest 1 historical image while preserving all turn records
        val turns = listOf(
            com.airdive.agent.turn.SmartTurnClient.TurnRecord(1, "T+00:01", "App A", "img1", "{}", "ok"),
            com.airdive.agent.turn.SmartTurnClient.TurnRecord(2, "T+00:04", "App B", "img2", "{}", "ok"),
            com.airdive.agent.turn.SmartTurnClient.TurnRecord(3, "T+00:08", "App C", "img3", "{}", "ok")
        )
        val scrubbed = com.airdive.agent.turn.SmartTurnClient.scrubHistoryTurns(turns, maxImagesToKeep = 1)
        assertNull(scrubbed[0].screenshotBase64)
        assertNull(scrubbed[1].screenshotBase64)
        assertEquals("img3", scrubbed[2].screenshotBase64)

        // 3. Session clock formatting
        assertEquals("T+00:00", com.airdive.agent.turn.SmartTurnClient.formatSessionClock(0L))
        assertEquals("T+01:15", com.airdive.agent.turn.SmartTurnClient.formatSessionClock(75_400L))
    }
}
