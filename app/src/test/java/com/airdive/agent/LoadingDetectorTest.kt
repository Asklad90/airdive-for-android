package com.airdive.agent

import com.airdive.agent.core.LoadingDetector
import com.airdive.agent.live.GeminiLiveProtocol
import com.airdive.agent.turn.SmartTurnClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadingDetectorTest {

    @Test
    fun detectsProgressBarAndExcludesSeekBars() {
        assertTrue(LoadingDetector.isProgressClass("android.widget.ProgressBar"))
        assertTrue(LoadingDetector.isProgressClass("com.google.android.material.progressindicator.CircularProgressIndicator"))
        assertTrue(LoadingDetector.isProgressClass("android.view.View", "com.android.chrome:id/page_load_progress"))
        assertFalse(LoadingDetector.isProgressClass("android.widget.SeekBar"))
        assertFalse(LoadingDetector.isProgressClass("android.widget.ProgressBar", "com.youtube:id/video_scrubber"))
    }

    @Test
    fun detectsChromeStopLoadingButton() {
        val sig = LoadingDetector.detect(
            packageName = "com.android.chrome",
            hasVisibleProgressBar = false,
            visibleTexts = listOf("example.com"),
            clickableLabels = listOf("Home", "Stop loading", "Tabs"),
            interactiveCount = 5
        )
        assertTrue(sig.isLoading)
        assertTrue(sig.reason.contains("Browser still loading"))
    }

    @Test
    fun detectsGameAndAppLoadingScreens() {
        val game = LoadingDetector.detect(
            packageName = "com.kiloo.subwaysurf",
            hasVisibleProgressBar = false,
            visibleTexts = listOf("Loading 45%..."),
            clickableLabels = emptyList(),
            interactiveCount = 0
        )
        assertTrue(game.isLoading)

        val processing = LoadingDetector.detect(
            packageName = "com.bank.app",
            hasVisibleProgressBar = false,
            visibleTexts = listOf("Processing transaction..."),
            clickableLabels = listOf("Cancel"),
            interactiveCount = 12
        )
        assertTrue(processing.isLoading)
    }

    @Test
    fun avoidsFalsePositivesOnLoadedPagesAndNormalFeeds() {
        val loadedChrome = LoadingDetector.detect(
            packageName = "com.android.chrome",
            hasVisibleProgressBar = false,
            visibleTexts = listOf("Wikipedia", "Search articles"),
            clickableLabels = listOf("Home", "Refresh", "Tabs", "More options"),
            interactiveCount = 14
        )
        assertFalse(loadedChrome.isLoading)

        val denseFeedWithFooter = LoadingDetector.detect(
            packageName = "com.example.news",
            hasVisibleProgressBar = false,
            visibleTexts = listOf("Breaking News", "Loading more comments..."),
            clickableLabels = List(15) { "Item $it" },
            interactiveCount = 15
        )
        assertFalse(denseFeedWithFooter.isLoading)
    }

    @Test
    fun promptsIncludeHumanPatienceRules() {
        assertTrue(SmartTurnClient.buildSystemPrompt(false).contains("HUMAN PATIENCE & LOADING AWARENESS"))
        assertTrue(GeminiLiveProtocol.SILENT_SKYDIVE_PROMPT.contains("HUMAN PATIENCE & LOADING AWARENESS"))
        assertTrue(GeminiLiveProtocol.SPOKEN_COPILOT_PROMPT.contains("WAIT FOR LOADING LIKE A HUMAN"))
    }
}
