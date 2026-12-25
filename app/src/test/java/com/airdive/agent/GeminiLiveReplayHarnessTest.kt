package com.airdive.agent

import com.airdive.agent.live.GeminiLiveClient
import com.airdive.agent.live.GeminiLiveProtocol
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Live end-to-end replay harness running AirDive's ACTUAL [GeminiLiveClient] and
 * [GeminiLiveProtocol] against real Gemini Live API WebSocket endpoints.
 *
 * Skips automatically during offline unit builds when `GEMINI_API_KEY` is unset.
 * Run with: `gradle testDebugUnitTest --tests "com.airdive.agent.GeminiLiveReplayHarnessTest" --info`
 */
class GeminiLiveReplayHarnessTest {

    private fun requireApiKey(): String {
        val key = System.getenv("GEMINI_API_KEY")?.trim().orEmpty()
        assumeTrue("Skipping live harness: GEMINI_API_KEY not set", key.isNotEmpty())
        return key
    }

    private class LiveSessionProbe(
        private val apiKey: String,
        private val config: GeminiLiveProtocol.SetupConfig
    ) {
        val setupLatch = CountDownLatch(1)
        val toolCalls = LinkedBlockingQueue<GeminiLiveProtocol.FunctionCall>()
        val closedReason = StringBuilder()
        val failureReason = StringBuilder()
        var setupMs: Long = -1L

        val client = GeminiLiveClient(object : GeminiLiveClient.Listener {
            override fun onConnected() = Unit

            override fun onSetupComplete() {
                setupMs = System.currentTimeMillis() - connectStartMs
                setupLatch.countDown()
            }

            override fun onEvent(event: GeminiLiveProtocol.ServerEvent) {
                if (event is GeminiLiveProtocol.ServerEvent.ToolCalls) {
                    event.calls.forEach { toolCalls.offer(it) }
                }
            }

            override fun onClosed(code: Int, reason: String) {
                closedReason.append("code=$code reason=$reason")
                setupLatch.countDown()
            }

            override fun onFailure(error: Throwable, detail: String, httpCode: Int?) {
                failureReason.append("http=$httpCode detail=$detail")
                setupLatch.countDown()
            }
        })

        private var connectStartMs = 0L

        fun connectAndAwaitSetup(timeoutSec: Long = 15L): Boolean {
            connectStartMs = System.currentTimeMillis()
            client.connect(apiKey, config)
            val completed = setupLatch.await(timeoutSec, TimeUnit.SECONDS)
            return completed && client.isSessionReady()
        }

        fun awaitToolCall(timeoutSec: Long = 15L): GeminiLiveProtocol.FunctionCall? =
            toolCalls.poll(timeoutSec, TimeUnit.SECONDS)

        fun close() = client.disconnect()
    }

    private fun loadMockScreenJpeg(filename: String): String {
        val stream = requireNotNull(javaClass.getResourceAsStream("/mock_screens/$filename")) {
            "Missing test fixture /mock_screens/$filename"
        }
        return stream.use { Base64.getEncoder().encodeToString(it.readBytes()) }
    }

    @Test
    fun liveHandshake_allThreeModels_connectCleanly() {
        val key = requireApiKey()
        val matrix = listOf(
            "gemini-live-1" to "LOW",
            "gemini-live-1" to "MINIMAL",
            "gemini-4-live" to "LOW",
            "gemini-4-live" to "MINIMAL",
            "gemini-3.8-live" to "LOW"
        )
        val failures = mutableListOf<String>()
        for ((model, thinking) in matrix) {
            val probe = LiveSessionProbe(
                key,
                GeminiLiveProtocol.SetupConfig(
                    modelId = model,
                    thinkingLevel = thinking,
                    spokenReplies = false,
                    allowAllCommands = true
                )
            )
            try {
                val ok = probe.connectAndAwaitSetup(15L)
                println(
                    "[LIVE HARNESS] Handshake model=$model mode=$thinking -> ok=$ok (${probe.setupMs}ms) " +
                        "closed='${probe.closedReason}' failure='${probe.failureReason}'"
                )
                if (!ok) {
                    failures.add("$model/$thinking failed: closed=${probe.closedReason} failure=${probe.failureReason}")
                }
            } finally {
                probe.close()
            }
        }
        assertTrue("Some model handshakes failed:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    @Test
    fun liveScenario_takeScreenshot_callsSystemControlDirectly() {
        val key = requireApiKey()
        val probe = LiveSessionProbe(
            key,
            GeminiLiveProtocol.SetupConfig(
                modelId = "gemini-live-1",
                thinkingLevel = "LOW",
                spokenReplies = false,
                allowAllCommands = true
            )
        )
        try {
            assertTrue("Setup failed: ${probe.closedReason} ${probe.failureReason}", probe.connectAndAwaitSetup())
            val frame = loadMockScreenJpeg("home.jpg")
            probe.client.sendVideoFrame(frame, priority = true)
            val t0 = System.currentTimeMillis()
            probe.client.sendText("Take a screenshot right now")

            val call = probe.awaitToolCall(18L)
            val dt = System.currentTimeMillis() - t0
            println("[LIVE HARNESS] Screenshot scenario -> tool=${call?.name} args=${call?.args} (${dt}ms)")
            assertTrue("Expected system_control tool call, got ${call?.name}", call?.name == "system_control")
            assertTrue(
                "Expected take_screenshot action, got ${call?.args}",
                call?.args?.optString("action") == "take_screenshot"
            )
        } finally {
            probe.close()
        }
    }

    @Test
    fun liveScenario_googleDriveDownload_staysInDriveAndReachesDownload() {
        val key = requireApiKey()
        val probe = LiveSessionProbe(
            key,
            GeminiLiveProtocol.SetupConfig(
                modelId = "gemini-live-1",
                thinkingLevel = "LOW",
                spokenReplies = false,
                allowAllCommands = true
            )
        )
        try {
            assertTrue("Setup failed: ${probe.closedReason} ${probe.failureReason}", probe.connectAndAwaitSetup())

            val homeFrame = loadMockScreenJpeg("home.jpg")
            val driveListFrame = loadMockScreenJpeg("drive_list.jpg")
            val sheetTopFrame = loadMockScreenJpeg("drive_sheet_top.jpg")
            val sheetScrolledFrame = loadMockScreenJpeg("drive_sheet_scrolled.jpg")

            val driveListTree = """
                Active app: com.google.android.apps.docs | Screen: "Drive" | Scrollable: yes
                Visible elements ([tap]=button, [field]=text box, [text]=label; @(x,y) is 0..1000 center):
                #1 [field] "Search in Drive" @(460,82)
                #28 [tap] "AirDive-v3.8.0.apk · Modified 5:30 PM" @(430,340)
                #29 [tap] "More actions for AirDive-v3.8.0.apk" @(920,340)
            """.trimIndent()

            val sheetTopTree = """
                Active app: com.google.android.apps.docs | Screen: "More actions" | Overlay/Dialog: ACTIVE | Scrollable: yes
                Visible elements ([tap]=button, [field]=text box, [text]=label; @(x,y) is 0..1000 center):
                #1 [tap] "Share" @(450,620)
                #2 [tap] "Manage access" @(450,710)
                #3 [tap] "Copy link" @(450,800)
                #4 [tap] "Add to Starred" @(450,890)
            """.trimIndent()

            val sheetScrolledTree = """
                Active app: com.google.android.apps.docs | Screen: "More actions" | Overlay/Dialog: ACTIVE | Scrollable: yes
                Visible elements ([tap]=button, [field]=text box, [text]=label; @(x,y) is 0..1000 center):
                #11 [tap] "Make available offline" @(450,560)
                #12 [tap] "Copy link" @(450,650)
                #13 [tap] "Make a copy" @(450,740)
                #14 [tap] "Download" @(450,830)
            """.trimIndent()

            probe.client.sendVideoFrame(homeFrame, priority = true)
            probe.client.sendText("Open Google Drive and download AirDive-v3.8.0.apk")

            var stage = 0 // 0=home, 1=driveList, 2=sheetTop, 3=sheetScrolled, 4=downloaded
            var wanderedToWrongApp = false
            var inventedUrl = false

            for (step in 1..7) {
                val call = probe.awaitToolCall(18L) ?: break
                println("[LIVE HARNESS] Drive step $step (stage=$stage) -> ${call.name}(${call.args})")

                if (call.name == "open_url") inventedUrl = true
                if (call.name == "open_app") {
                    val app = call.args.optString("app_name").lowercase()
                    if ("drive" !in app) wanderedToWrongApp = true
                }

                val resp = JSONObject().put("ok", true)
                when {
                    stage == 0 && call.name == "open_app" && "drive" in call.args.optString("app_name").lowercase() -> {
                        stage = 1
                        probe.client.sendVideoFrame(driveListFrame, priority = true)
                        resp.put("active_app", "com.google.android.apps.docs")
                            .put("screen_changed", true)
                            .put("screen_elements", driveListTree)
                    }
                    stage == 1 && (call.name == "tap_element" || call.name == "tap" || call.name == "tap_text") -> {
                        stage = 2
                        probe.client.sendVideoFrame(sheetTopFrame, priority = true)
                        resp.put("active_app", "com.google.android.apps.docs")
                            .put("screen_changed", true)
                            .put("screen_elements", sheetTopTree)
                    }
                    stage == 2 && (call.name == "scroll" || call.name == "swipe") -> {
                        stage = 3
                        probe.client.sendVideoFrame(sheetScrolledFrame, priority = true)
                        resp.put("active_app", "com.google.android.apps.docs")
                            .put("screen_changed", true)
                            .put("screen_elements", sheetScrolledTree)
                    }
                    stage == 3 && (call.name == "tap_element" || call.name == "tap_text" || call.name == "tap") -> {
                        val txt = (call.args.optString("label") + " " + call.args.optString("text")).lowercase()
                        val id = call.args.optInt("element_id", -1)
                        if (id == 14 || "download" in txt) {
                            stage = 4
                            resp.put("active_app", "com.google.android.apps.docs")
                                .put("screen_changed", true)
                                .put("detail", "Downloading AirDive-v3.8.0.apk")
                            probe.client.sendToolResponse(call.id, call.name, resp)
                            break
                        } else {
                            resp.put("active_app", "com.google.android.apps.docs")
                                .put("screen_changed", false)
                                .put("screen_elements", sheetScrolledTree)
                        }
                    }
                    else -> {
                        resp.put("active_app", "com.google.android.apps.docs")
                            .put("screen_changed", false)
                            .put("screen_elements", when (stage) {
                                1 -> driveListTree
                                2 -> sheetTopTree
                                3 -> sheetScrolledTree
                                else -> "Active app: com.android.launcher"
                            })
                    }
                }
                probe.client.sendToolResponse(call.id, call.name, resp)
            }

            println("[LIVE HARNESS] Drive replay final stage=$stage wandered=$wanderedToWrongApp inventedUrl=$inventedUrl")
            assertFalse("AirDive wandered to an unrelated app!", wanderedToWrongApp)
            assertFalse("AirDive invented a fake URL!", inventedUrl)
            assertTrue("Expected Drive replay to reach Download (stage 4), stopped at stage $stage", stage == 4)
        } finally {
            probe.close()
        }
    }
}
