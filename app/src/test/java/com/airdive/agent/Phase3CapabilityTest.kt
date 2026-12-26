package com.airdive.agent

import com.airdive.agent.core.LocalFastPath
import com.airdive.agent.core.PersistentTaskRules
import com.airdive.agent.core.SessionBudget
import com.airdive.agent.data.AppQuirksStore
import com.airdive.agent.data.RecipeStore
import com.airdive.agent.data.TaskStateStore
import com.airdive.agent.turn.SmartTurnClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * AirDive v5.1.0 Phase 3 unit tests:
 * 3.1 RecipeStore, 3.2 TaskStateStore, 3.3 Watch-only notify mode, 3.4 Show-me intent,
 * 3.5 AppQuirksStore, 3.6 SessionBudget + cheap-model routing, 3.8 Paraphrase-proof LocalFastPath.
 */
class Phase3CapabilityTest {

    @Test
    fun recipeStore_savesReplaysAcrossReloadsAndSelfHealsAfterTwoFailures() {
        val dir = Files.createTempDirectory("airdive-recipe-test").toFile()
        try {
            val file = File(dir, "recipes.json")
            val store = RecipeStore(file)
            val steps = listOf(
                RecipeStore.RecipeStep("open_app", """{"app_name":"Chrome"}""", "com.android.chrome"),
                RecipeStore.RecipeStep("tap_and_type", """{"target_label":"Search","text":"spiderman"}""", "com.android.chrome")
            )
            assertTrue(store.saveSuccessfulRun("Please open Chrome and search Spiderman!", "com.launcher", steps))

            // Reload from disk in a fresh instance and match paraphrased polite goal from any package (starts with open_app)
            val reloaded = RecipeStore(file)
            val matched = reloaded.findMatch("Hey AirDive, open chrome and search spiderman", "com.other.app")
            assertNotNull(matched)
            assertEquals(2, matched!!.steps.size)

            // 1st failure keeps recipe; 2nd consecutive failure evicts stale recipe
            reloaded.recordReplayOutcome(matched, succeeded = false)
            assertNotNull(reloaded.findMatch("open chrome and search spiderman", "com.launcher"))
            reloaded.recordReplayOutcome(matched, succeeded = false)
            assertNull(reloaded.findMatch("open chrome and search spiderman", "com.launcher"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun taskStateStore_persistsAndExpiresCheckpoints() {
        val dir = Files.createTempDirectory("airdive-task-test").toFile()
        try {
            val file = File(dir, "task.json")
            val store = TaskStateStore(file)
            store.save(
                TaskStateStore.TaskCheckpoint(
                    goal = "Download Spiderman image",
                    plan = listOf("step 1: open Chrome", "step 2: long press preview"),
                    stepIndex = 4,
                    lastScreenSignature = 99123,
                    lastPackageName = "com.android.chrome",
                    pauseReason = "step_limit",
                    updatedAtMs = 1_000_000L
                )
            )

            // Valid within max age
            val loaded = TaskStateStore(file).load(nowMs = 1_100_000L, maxAgeMs = 500_000L)
            assertNotNull(loaded)
            assertEquals("Download Spiderman image", loaded!!.goal)
            assertEquals(2, loaded.plan.size)
            assertEquals(4, loaded.stepIndex)

            // Expired checkpoint auto-clears
            val expired = TaskStateStore(file).load(nowMs = 2_000_000L, maxAgeMs = 500_000L)
            assertNull(expired)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun persistentTaskRules_parsesWatchOnlyNotifyAndShowMeIntents() {
        val notifySpec = PersistentTaskRules.parseQuickMonitor(
            "Let me know when Download complete appears without tapping"
        )
        assertNotNull(notifySpec)
        assertTrue(notifySpec!!.notifyOnly)
        assertEquals(1, notifySpec.maxHits)
        assertTrue(notifySpec.timeoutMs > 0L)
        assertTrue(notifySpec.targets.any { it.equals("Download complete", ignoreCase = true) })

        val tapSpec = PersistentTaskRules.parseQuickMonitor(
            "Monitor my screen and keep clicking OK whenever it pops up"
        )
        assertNotNull(tapSpec)
        assertFalse(tapSpec!!.notifyOnly)
        assertEquals(listOf("OK"), tapSpec.targets)

        assertTrue(PersistentTaskRules.isShowMeIntent("Show me where the download button is"))
        assertTrue(PersistentTaskRules.isShowMeIntent("Highlight the settings icon"))
        assertFalse(PersistentTaskRules.isShowMeIntent("Open Chrome and search Spiderman"))
    }

    @Test
    fun appQuirksStore_learnsAndPersistsPackageHints() {
        val dir = Files.createTempDirectory("airdive-quirks-test").toFile()
        try {
            val file = File(dir, "quirks.json")
            val store = AppQuirksStore(file)
            store.recordOutcome("com.example.shop", "tap", ok = true, screenChanged = false)
            store.recordOutcome("com.example.shop", "tap", ok = true, screenChanged = false)
            store.recordOutcome("com.example.shop", "scroll", ok = false, screenChanged = false)
            store.recordOutcome("com.example.shop", "scroll", ok = true, screenChanged = false, keyboardTopY = 640)

            val hint = AppQuirksStore(file).promptHintFor("com.example.shop")
            assertTrue(hint.contains("prefer tap_element/tap_text"))
            assertTrue(hint.contains("targeted swipe"))
            assertTrue(hint.contains("y >= 640"))
            assertEquals("", store.promptHintFor("com.clean.app"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sessionBudget_enforcesCapExtendsAndRoutesCheapModels() {
        val budget = SessionBudget(initialLimit = 10)
        repeat(10) {
            assertTrue(budget.canSpendModelCall())
            budget.recordModelCall(withImage = it < 3)
        }
        assertFalse(budget.canSpendModelCall())
        assertEquals(0, budget.remainingCalls())
        assertEquals(3, budget.visionCallCount())

        budget.extend(20)
        assertTrue(budget.canSpendModelCall())
        assertEquals(30, budget.currentLimit())

        // Fast-first routing: routine steps (tree-only, continuous, AND normal vision) use Flash-Lite;
        // escalate to heavier Flash only when a previous step failed/no-oped!
        assertTrue(SessionBudget.shouldPreferLiteModel(hasScreenshot = false, continuousMode = false))
        assertTrue(SessionBudget.shouldPreferLiteModel(hasScreenshot = true, continuousMode = true))
        assertTrue(SessionBudget.shouldPreferLiteModel(hasScreenshot = true, continuousMode = false, escalateFromFailure = false))
        assertFalse(SessionBudget.shouldPreferLiteModel(hasScreenshot = true, continuousMode = false, escalateFromFailure = true))

        assertTrue(SmartTurnClient.orderedPoolFor(preferLite = true).first().contains("lite"))
        assertFalse(SmartTurnClient.orderedPoolFor(preferLite = false).first().contains("lite"))
    }

    @Test
    fun localFastPath_handlesNaturalParaphrasesWithoutBreakingMultiStep() {
        assertEquals(
            LocalFastPath.Action.SystemControl("flashlight_on"),
            LocalFastPath.match("throw on the torch")
        )
        assertEquals(
            LocalFastPath.Action.SystemControl("flashlight_off"),
            LocalFastPath.match("kill the flashlight")
        )
        assertEquals(
            LocalFastPath.Action.SystemControl("volume_up"),
            LocalFastPath.match("crank up the volume")
        )
        assertEquals(
            LocalFastPath.Action.SystemControl("brightness_down"),
            LocalFastPath.match("dim the screen")
        )
        assertEquals(
            LocalFastPath.Action.SystemControl("take_screenshot"),
            LocalFastPath.match("snap the screen")
        )
        assertEquals(
            LocalFastPath.Action.PressKey("home"),
            LocalFastPath.match("head home")
        )
        assertEquals(
            LocalFastPath.Action.PressKey("back"),
            LocalFastPath.match("jump back")
        )
        assertEquals(
            LocalFastPath.Action.OpenApp("spotify"),
            LocalFastPath.match("fire up spotify")
        )
        // Multi-step must still return null so it routes to the planner / recipe engine
        assertNull(LocalFastPath.match("fire up chrome and search spiderman"))
    }
}
