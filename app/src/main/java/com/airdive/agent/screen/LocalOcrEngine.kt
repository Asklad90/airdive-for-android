package com.airdive.agent.screen

import android.graphics.BitmapFactory
import android.util.Base64
import com.airdive.agent.core.OcrScreenMerger
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Fast, 100% offline on-device OCR powered by bundled ML Kit Latin Text Recognition (~40-80ms).
 * Used automatically when Android's Accessibility tree is sparse (Unity/OpenGL games, WebGL,
 * custom canvases) to extract exact text coordinates, detect canvas loading bars ("Loading 42%"),
 * and power zero-API-call `watch_screen` inside games.
 */
class LocalOcrEngine {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun recognizeFromJpegBase64(
        jpegBase64: String?,
        timeoutMs: Long = 1200L
    ): List<OcrScreenMerger.OcrItem> {
        if (jpegBase64.isNullOrBlank()) return emptyList()
        val bytes = try {
            Base64.decode(jpegBase64, Base64.DEFAULT)
        } catch (_: Throwable) {
            return emptyList()
        }
        val bmp = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            null
        } ?: return emptyList()

        val w = bmp.width.coerceAtLeast(1)
        val h = bmp.height.coerceAtLeast(1)
        return try {
            val image = InputImage.fromBitmap(bmp, 0)
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    recognizer.process(image)
                        .addOnSuccessListener { result ->
                            val items = mutableListOf<OcrScreenMerger.OcrItem>()
                            for (block in result.textBlocks) {
                                for (line in block.lines) {
                                    val box = line.boundingBox ?: continue
                                    val txt = line.text.trim()
                                    if (txt.isEmpty()) continue
                                    val nx = ((box.exactCenterX() / w) * 1000f).toInt().coerceIn(0, 1000)
                                    val ny = ((box.exactCenterY() / h) * 1000f).toInt().coerceIn(0, 1000)
                                    items.add(OcrScreenMerger.OcrItem(txt, nx, ny))
                                }
                            }
                            if (cont.isActive) cont.resume(items)
                        }
                        .addOnFailureListener {
                            if (cont.isActive) cont.resume(emptyList())
                        }
                }
            } ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        } finally {
            try {
                bmp.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    fun close() {
        try {
            recognizer.close()
        } catch (_: Throwable) {
        }
    }
}
