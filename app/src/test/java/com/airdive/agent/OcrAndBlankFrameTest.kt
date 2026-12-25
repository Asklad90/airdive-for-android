package com.airdive.agent

import com.airdive.agent.core.LoadingDetector
import com.airdive.agent.core.OcrScreenMerger
import com.airdive.agent.core.VisualScreenDiff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrAndBlankFrameTest {

    @Test
    fun detectsBlackAndSolidWhiteBlankFrames() {
        val black = ByteArray(VisualScreenDiff.GRID_SIZE) { 4 }
        assertTrue(VisualScreenDiff.isUniformOrBlankFrame(black))

        val white = ByteArray(VisualScreenDiff.GRID_SIZE) { 252.toByte() }
        assertTrue(VisualScreenDiff.isUniformOrBlankFrame(white))

        // Real screen with distinct header, cards, and dark text
        val real = ByteArray(VisualScreenDiff.GRID_SIZE) { idx ->
            if ((idx / VisualScreenDiff.GRID_W) % 4 == 0) 30 else 220.toByte()
        }
        assertFalse(VisualScreenDiff.isUniformOrBlankFrame(real))
    }

    @Test
    fun mergesOcrBlockAndGameLoadingBannerCleanly() {
        val items = listOf(
            OcrScreenMerger.OcrItem("Loading 62%...", 500, 820),
            OcrScreenMerger.OcrItem("PLAY", 500, 600),
            OcrScreenMerger.OcrItem("Settings", 900, 90)
        )
        val loading = LoadingDetector.detect(
            packageName = "com.kiloo.subwaysurf",
            hasVisibleProgressBar = false,
            visibleTexts = items.map { it.text },
            clickableLabels = items.map { it.text },
            interactiveCount = 0
        )
        assertTrue(loading.isLoading)

        val merged = OcrScreenMerger.mergeSummary(
            baseSummary = "Active app: com.kiloo.subwaysurf\nNo accessibility elements found.",
            ocrItems = items,
            existingLabels = setOf("Settings"),
            ocrLoadingSignal = loading
        )
        assertTrue(merged.contains("LOADING: ACTIVE (OCR:"))
        assertTrue(merged.contains("[ocr] \"PLAY\" @(500,600)"))
        assertFalse(merged.contains("[ocr] \"Settings\""))
    }

    @Test
    fun matchesWatchedPopupTargetsWithoutShortWordFalsePositives() {
        val items = listOf(
            OcrScreenMerger.OcrItem("Bookstore", 200, 200),
            OcrScreenMerger.OcrItem("Look closer", 500, 300),
            OcrScreenMerger.OcrItem("OK", 500, 720)
        )
        val okHit = OcrScreenMerger.findMatchingTarget(items, listOf("OK"))
        assertNotNull(okHit)
        assertEquals("OK", okHit!!.text)
        assertEquals(720, okHit.normY)

        val noFalseOk = OcrScreenMerger.findMatchingTarget(
            listOf(OcrScreenMerger.OcrItem("Bookstore", 200, 200)),
            listOf("OK")
        )
        assertNull(noFalseOk)

        val claimHit = OcrScreenMerger.findMatchingTarget(
            listOf(OcrScreenMerger.OcrItem("Claim Reward", 500, 680)),
            listOf("Skip", "Claim")
        )
        assertNotNull(claimHit)
        assertEquals("Claim Reward", claimHit!!.text)
    }
}
