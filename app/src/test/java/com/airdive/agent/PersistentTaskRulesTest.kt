package com.airdive.agent

import com.airdive.agent.core.PersistentTaskRules
import com.airdive.agent.live.GeminiLiveProtocol
import com.airdive.agent.turn.SmartTurnClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistentTaskRulesTest {

    @Test
    fun parsesMonitorPopupOkRepeatCommand() {
        val spec = PersistentTaskRules.parseQuickMonitor(
            "monitor my screen, a pop up would come up click OK and keep clicking ok if it comes back"
        )
        assertNotNull(spec)
        assertEquals(listOf("OK"), spec!!.targets)
        assertEquals(0, spec.maxHits)
    }

    @Test
    fun parsesMultipleWatchedPopupLabels() {
        val spec = PersistentTaskRules.parseQuickMonitor(
            "watch my screen and keep tapping Skip or Close whenever it pops up"
        )
        assertNotNull(spec)
        assertEquals(listOf("Skip", "Close"), spec!!.targets)
    }

    @Test
    fun defersMonitorWithOpenAppToAiPlanner() {
        val spec = PersistentTaskRules.parseQuickMonitor(
            "open Chrome and keep clicking OK"
        )
        assertNull(spec)
    }

    @Test
    fun parsesQuickRepeatScrollAndSwipe() {
        val scroll = PersistentTaskRules.parseQuickRepeat("keep scrolling down")
        assertNotNull(scroll)
        assertEquals("scroll", scroll!!.actionType)
        assertEquals("down", scroll.direction)

        val swipe = PersistentTaskRules.parseQuickRepeat("keep swiping up")
        assertNotNull(swipe)
        assertEquals("swipe", swipe!!.actionType)
    }

    @Test
    fun detectsGameAndContinuousGoalsWithoutFalsePositiveOnMusic() {
        assertTrue(PersistentTaskRules.isContinuousOrGameGoal("open Subway Surfers and play it"))
        assertTrue(PersistentTaskRules.isContinuousOrGameGoal("play 2048"))
        assertTrue(PersistentTaskRules.isContinuousOrGameGoal("keep running forward"))
        assertTrue(PersistentTaskRules.isContinuousOrGameGoal("monitor my screen and click OK"))
        assertFalse(PersistentTaskRules.isContinuousOrGameGoal("play music on Spotify"))
        assertFalse(PersistentTaskRules.isContinuousOrGameGoal("open Chrome and search spiderman"))
    }

    @Test
    fun stopTaskCommandDistinguishesActiveTaskVsIdle() {
        assertTrue(PersistentTaskRules.isStopTaskCommand("stop monitoring", hasActiveTask = false))
        assertTrue(PersistentTaskRules.isStopTaskCommand("stop playing", hasActiveTask = false))
        assertTrue(PersistentTaskRules.isStopTaskCommand("stop", hasActiveTask = true))
        assertFalse(PersistentTaskRules.isStopTaskCommand("stop", hasActiveTask = false))
    }

    @Test
    fun liveAndSmartTurnExposePersistentAndGameTools() {
        val setup = JSONObject(GeminiLiveProtocol.buildSetupMessage(GeminiLiveProtocol.SetupConfig()))
            .getJSONObject("setup")
        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }.toSet()
        assertTrue(names.contains("watch_screen"))
        assertTrue(names.contains("repeat_action"))
        assertTrue(names.contains("stop_task"))
        assertTrue(names.contains("swipe"))

        val smartPrompt = SmartTurnClient.buildSystemPrompt(allowAllCommands = false)
        assertTrue(smartPrompt.contains("watch_screen"))
        assertTrue(smartPrompt.contains("repeat_action"))
        assertTrue(smartPrompt.contains("stop_task"))
        assertTrue(smartPrompt.contains("swipe {start_x"))
    }
}
