package com.airdive.agent

import com.airdive.agent.audio.VoiceTurnCapture
import com.airdive.agent.core.SafetyGuard
import com.airdive.agent.core.SessionBus
import com.airdive.agent.core.SessionState
import com.airdive.agent.core.VisionGate
import com.airdive.agent.data.DeviceCrypto
import com.airdive.agent.screen.PendingFrameGate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AirDive v5.0.0 regression tests covering Phase 0 (Trust), Phase 1 (Freshness),
 * Phase 2 (Cost & Feel), and Phase 4 (Keystore API key protection).
 */
class V5TrustAndFreshnessTest {

    @Test
    fun staleFrameRegression_buttonAppears100msAfterCaptureThenScreenGoesStill() {
        val gate = PendingFrameGate(minDecodeIntervalMs = 250L)

        // Frame 1 at t=1000ms decodes immediately and publishes pixels
        val (d1, wait1) = gate.onFrameArrived(nowMs = 1000L, hasExistingBitmap = false)
        assertEquals(PendingFrameGate.Decision.DECODE_NOW, d1)
        assertEquals(0L, wait1)
        gate.onDecodePublished(1000L)
        assertEquals(1000L, gate.publishedFrameAtMs)
        assertFalse(gate.hasPendingFrame)

        // Frame 2 (new button appears) arrives 100ms later, then screen stays still.
        // MUST schedule a trailing decode and MUST NOT fake-advance publishedFrameAtMs!
        val (d2, wait2) = gate.onFrameArrived(nowMs = 1100L, hasExistingBitmap = true)
        assertEquals(PendingFrameGate.Decision.SCHEDULE_TRAILING, d2)
        assertEquals(150L, wait2)
        assertEquals(1000L, gate.publishedFrameAtMs)
        assertTrue(gate.hasPendingFrame)

        // Trailing timer fires at t=1250ms — decodes and publishes the real new frame
        val (d3, _) = gate.onFrameArrived(nowMs = 1250L, hasExistingBitmap = true)
        assertEquals(PendingFrameGate.Decision.DECODE_NOW, d3)
        gate.onDecodePublished(1250L)
        assertEquals(1250L, gate.publishedFrameAtMs)
        assertFalse(gate.hasPendingFrame)
    }

    @Test
    fun voiceTurnCapture_rearmsDuringContinuousVoiceRun() {
        // During a continuous/game run started by voice, busy stays false so "stop" is heard
        assertTrue(VoiceTurnCapture.shouldRearmAfterResult(running = true, muted = false, busy = false))
        // Must not re-arm when stopped, muted, or busy in a one-shot turn
        assertFalse(VoiceTurnCapture.shouldRearmAfterResult(running = false, muted = false, busy = false))
        assertFalse(VoiceTurnCapture.shouldRearmAfterResult(running = true, muted = true, busy = false))
        assertFalse(VoiceTurnCapture.shouldRearmAfterResult(running = true, muted = false, busy = true))
    }

    @Test
    fun safetyGuard_coversEnterToSendDoubleTapWatchScreenAndRepeatAction() {
        assertTrue(SafetyGuard.evaluate("press_key", "Send").requiresConfirmation)
        assertTrue(SafetyGuard.evaluate("double_tap", "Pay Now").requiresConfirmation)
        assertTrue(SafetyGuard.evaluate("repeat_action", "Delete item").requiresConfirmation)
        assertTrue(SafetyGuard.evaluateTargets(listOf("OK", "Confirm Order")).requiresConfirmation)

        // Benign popup targets in watch_screen pass without friction
        assertFalse(SafetyGuard.evaluateTargets(listOf("OK", "Skip", "Claim", "Retry")).requiresConfirmation)
    }

    @Test
    fun visionGate_usesTreeOnlyOnRichFollowupStepsAndAttachesWhenNeeded() {
        // Rich screen on step 2 after a successful step -> tree-only (0 image tokens!)
        assertFalse(
            VisionGate.shouldAttachScreenshot(
                stepIndex = 2,
                interactiveCount = 12,
                continuousMode = false,
                lastStepFailedOrUnchanged = false,
                forceLook = false,
                hasOverlayOrDialog = false
            )
        )

        // Step 1 without goal attaches conservatively; rich native app goal skips image upload on Step 1!
        assertTrue(VisionGate.shouldAttachScreenshot(1, 12, false, false, false, false))
        assertFalse(
            VisionGate.shouldAttachScreenshot(
                stepIndex = 1,
                interactiveCount = 10,
                continuousMode = false,
                lastStepFailedOrUnchanged = false,
                forceLook = false,
                hasOverlayOrDialog = false,
                userGoal = "Open Settings, go to Display, and turn on Dark theme"
            )
        )
        // Step 1 on visual/browser tasks still attaches screenshot
        assertTrue(
            VisionGate.shouldAttachScreenshot(
                stepIndex = 1,
                interactiveCount = 10,
                continuousMode = false,
                lastStepFailedOrUnchanged = false,
                forceLook = false,
                hasOverlayOrDialog = false,
                userGoal = "Open Chrome, search Spiderman, and go to Images"
            )
        )
        // Sparse canvas / WebGL / game always attaches
        assertTrue(VisionGate.shouldAttachScreenshot(3, 3, false, false, false, false))
        // Continuous / game mode always attaches
        assertTrue(VisionGate.shouldAttachScreenshot(4, 15, true, false, false, false))
        // Previous step failed or screen unchanged -> attach to inspect visually
        assertTrue(VisionGate.shouldAttachScreenshot(3, 12, false, true, false, false))
        // Explicit `look` tool -> attach
        assertTrue(VisionGate.shouldAttachScreenshot(3, 12, false, false, true, false))
        // Dialog / popup overlay -> attach
        assertTrue(VisionGate.shouldAttachScreenshot(3, 12, false, false, false, true))
    }

    @Test
    fun v52_lowLatencyConfigs_thinkingMinimalClientContentAndPartialRescue() {
        // 1. Default Live model is Free+Paid GA gemini-4-live (avoiding Paid-only gemini-live-1 startup stalls)
        assertEquals("gemini-4-live", com.airdive.agent.data.PrefsManager.DEFAULT_MODEL_ID)

        // 2. Live typed commands send clientContent with turnComplete=true for instant execution without VAD lag
        val textMsg = JSONObject(com.airdive.agent.live.GeminiLiveProtocol.buildTextInputMessage("open settings"))
        val cc = textMsg.getJSONObject("clientContent")
        assertTrue(cc.getBoolean("turnComplete"))
        assertEquals("open settings", cc.getJSONArray("turns").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))

        // 3. SmartTurnClient explicitly disables multi-second dynamic thinking by default
        val g3Cfg = com.airdive.agent.turn.SmartTurnClient.buildFastGenerationConfig("gemini-3.5-flash-lite", escalateReasoning = false)
        assertEquals("MINIMAL", g3Cfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertEquals(1024, g3Cfg.getInt("maxOutputTokens"))

        val g3PreviewCfg = com.airdive.agent.turn.SmartTurnClient.buildFastGenerationConfig("gemini-3-flash-preview", escalateReasoning = false)
        assertEquals("MINIMAL", g3PreviewCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))

        val g25Cfg = com.airdive.agent.turn.SmartTurnClient.buildFastGenerationConfig("gemini-2.5-flash", escalateReasoning = false)
        assertEquals(0, g25Cfg.getJSONObject("thinkingConfig").getInt("thinkingBudget"))

        // 4. Non-thought part extractor skips `"thought": true` parts and grabs the real JSON decision
        val rawWithThought = JSONObject().put(
            "candidates",
            org.json.JSONArray().put(
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "parts",
                        org.json.JSONArray()
                            .put(JSONObject().put("thought", true).put("text", "Let me inspect the UI tree..."))
                            .put(JSONObject().put("text", """{"tool":"tap_element","args":{"element_id":3,"label":"Display"}}"""))
                    )
                )
            )
        ).toString()
        val extracted = com.airdive.agent.turn.SmartTurnClient.extractNonThoughtCandidateText(rawWithThought)
        assertTrue(extracted.startsWith("{\"tool\":\"tap_element\""))

        // 5. VoiceTurnCapture partial rescue accepts clear commands and rejects stray single filler syllables
        assertTrue(VoiceTurnCapture.isActionablePartial("stop"))
        assertTrue(VoiceTurnCapture.isActionablePartial("open chrome and search spiderman"))
        assertFalse(VoiceTurnCapture.isActionablePartial("uh"))
    }

    @Test
    fun visionGate_redactsTypedTextAndSecretsFromActivityLogs() {
        val typed = VisionGate.redactToolArgs(
            "tap_and_type",
            JSONObject().put("target_label", "Search").put("text", "my private query")
        )
        assertFalse(typed.contains("my private query"))
        assertTrue(typed.contains("[16 chars]"))

        val secret = VisionGate.redactToolArgs(
            "type_text",
            JSONObject().put("text", "{{secret:bank_pin}}")
        )
        assertFalse(secret.contains("bank_pin"))
        assertTrue(secret.contains("[secret]"))

        val tap = VisionGate.redactToolArgs(
            "tap_element",
            JSONObject().put("element_id", 7).put("label", "Images")
        )
        assertTrue(tap.contains("Images"))
    }

    @Test
    fun sessionBus_decouplesMicLevelAndLogsFromCoreSnapshot() {
        SessionBus.clearLogs()
        SessionBus.update { it.copy(state = SessionState.LISTENING, statusText = "Smart Turn") }
        val beforeSnap = SessionBus.snapshot.value

        // Updating micLevel at 10 Hz must not mutate the core SessionSnapshot object
        SessionBus.setMicLevel(0.75f)
        assertEquals(0.75f, SessionBus.micLevel.value, 0.001f)
        assertEquals(beforeSnap, SessionBus.snapshot.value)

        // Logging writes into the dedicated logs flow without mutating SessionSnapshot
        SessionBus.log("v5 test entry")
        assertTrue(SessionBus.logs.value.any { it.contains("v5 test entry") })
        assertEquals(beforeSnap, SessionBus.snapshot.value)
        SessionBus.setMicLevel(0f)
    }

    @Test
    fun deviceCrypto_recognizesEncryptedPrefix() {
        assertTrue(DeviceCrypto.isEncrypted("enc:v1:abc123"))
        assertFalse(DeviceCrypto.isEncrypted("AIzaSyLegacyPlaintextKey"))
        assertFalse(DeviceCrypto.isEncrypted(""))
    }
}
