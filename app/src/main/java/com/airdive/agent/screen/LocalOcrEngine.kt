package com.airdive.agent.screen

import android.graphics.Bitmap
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
 * Phase 2.3 upgrade: supports reading directly from an existing in-memory [Bitmap] with zero
 * JPEG encode/decode round-trip.
 */
class LocalOcrEngine {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    /** Direct bitmap OCR — avoids allocating/decoding a JPEG when a Bitmap is already in hand. */
    suspend fun recognizeFromBitmap(
        bitmap: Bitmap?,
        timeoutMs: Long = 1200L
    ): List<OcrScreenMerger.OcrItem> {
        if (bitmap == null || bitmap.isRecycled) return emptyList()
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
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
        }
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
        return try {
            recognizeFromBitmap(bmp, timeoutMs)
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
