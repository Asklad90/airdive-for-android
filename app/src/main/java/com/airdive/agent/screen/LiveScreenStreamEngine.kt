package com.airdive.agent.screen

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import com.airdive.agent.core.EditorGuard
import com.airdive.agent.core.VisualScreenDiff
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin pending-frame throttle gate (Phase 1.1).
 * Guarantees that:
 * 1. `publishedFrameAtMs` ONLY advances after real pixels are decoded.
 * 2. A frame arriving within [minDecodeIntervalMs] of the previous decode is NEVER silently
 *    dropped with a fake timestamp — it marks `hasPendingFrame = true` and schedules a trailing
 *    decode so the final settled screen is ALWAYS captured even if the screen goes still.
 */
class PendingFrameGate(private val minDecodeIntervalMs: Long = 250L) {
    var lastDecodeAtMs: Long = 0L
        private set
    var publishedFrameAtMs: Long = 0L
        private set
    var hasPendingFrame: Boolean = false
        private set

    enum class Decision { DECODE_NOW, SCHEDULE_TRAILING }

    @Synchronized
    fun onFrameArrived(nowMs: Long, hasExistingBitmap: Boolean): Pair<Decision, Long> {
        val elapsed = nowMs - lastDecodeAtMs
        if (!hasExistingBitmap || elapsed >= minDecodeIntervalMs) {
            hasPendingFrame = false
            return Decision.DECODE_NOW to 0L
        }
        hasPendingFrame = true
        val waitMs = (minDecodeIntervalMs - elapsed).coerceAtLeast(16L)
        return Decision.SCHEDULE_TRAILING to waitMs
    }

    @Synchronized
    fun onDecodePublished(nowMs: Long) {
        lastDecodeAtMs = nowMs
        publishedFrameAtMs = nowMs
        hasPendingFrame = false
    }

    @Synchronized
    fun reset() {
        lastDecodeAtMs = 0L
        publishedFrameAtMs = 0L
        hasPendingFrame = false
    }
}

/**
 * Hardware-accelerated live screen stream backed by Android MediaProjection + VirtualDisplay + ImageReader.
 *
 * v5.0.0 upgrades:
 * - Phase 1.1: PendingFrameGate ensures `lastFrameAtMs` only advances after pixels are decoded,
 *   with a trailing decode timer so late UI changes on a still screen are never missed.
 * - Phase 1.5: Masks sensitive password/PIN input regions before JPEG encoding.
 * - Phase 1.7: `reconfigure(...)` resizes ImageReader & VirtualDisplay cleanly on device rotation.
 * - Phase 2.3/2.4: Optional direct Bitmap passthrough for zero-redecode OCR + bulk `getPixels()` outline.
 */
class LiveScreenStreamEngine(
    private val context: Context
) {
    data class LiveFrame(
        val jpegBase64: String?,
        val visualOutline: ByteArray,
        val capturedAtMs: Long,
        val bitmapCopy: Bitmap? = null
    )

    private val active = AtomicBoolean(false)
    private val gate = PendingFrameGate(minDecodeIntervalMs = 180L)
    private val trailingScheduled = AtomicBoolean(false)
    private val frameLock = Any()
    private val pendingLock = Any()

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var pendingImage: android.media.Image? = null

    @Volatile
    private var captureW = 540

    @Volatile
    private var captureH = 1200

    @Volatile
    private var latestBitmap: Bitmap? = null

    @Volatile
    private var latestOutline: ByteArray? = null

    @Volatile
    private var onStoppedCallback: (() -> Unit)? = null

    private val trailingDecodeRunnable = Runnable {
        trailingScheduled.set(false)
        if (active.get()) {
            decodePendingOrLatestImage(imageReader)
        }
    }

    private val maskPaint = Paint().apply {
        color = Color.parseColor("#111114")
        style = Paint.Style.FILL
    }

    fun isActive(): Boolean = active.get()

    fun getLastFrameTimestampMs(): Long = gate.publishedFrameAtMs

    fun getLatestVisualOutline(): ByteArray? = latestOutline

    /**
     * Starts live VirtualDisplay streaming. Must be called AFTER the foreground service has
     * entered FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION on Android 14+ (API 34+).
     */
    fun start(
        resultCode: Int,
        data: Intent,
        screenWidth: Int,
        screenHeight: Int,
        densityDpi: Int,
        onStreamStopped: () -> Unit = {}
    ): Boolean {
        stop()
        return try {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mgr.getMediaProjection(resultCode, data) ?: return false

            val (tw, th) = EditorGuard.captureDimensions(screenWidth, screenHeight)
            captureW = tw.coerceAtLeast(240)
            captureH = th.coerceAtLeast(240)

            val thread = HandlerThread("airdive-live-screen").apply { start() }
            val handler = Handler(thread.looper)

            onStoppedCallback = onStreamStopped
            // Required on Android 14+ (API 34+): register callback BEFORE createVirtualDisplay
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    val cb = onStoppedCallback
                    stop()
                    cb?.invoke()
                }
            }, handler)

            val reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 3)
            reader.setOnImageAvailableListener({ r ->
                consumeNextImage(r)
            }, handler)

            val vd = mp.createVirtualDisplay(
                "AirDiveLiveScreen",
                captureW,
                captureH,
                densityDpi.coerceAtLeast(160),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )

            workerThread = thread
            workerHandler = handler
            projection = mp
            imageReader = reader
            virtualDisplay = vd
            gate.reset()
            trailingScheduled.set(false)
            active.set(true)
            true
        } catch (_: Throwable) {
            stop()
            false
        }
    }

    /**
     * Phase 1.7: Resizes VirtualDisplay and ImageReader cleanly when the phone rotates so
     * landscape/portrait captures never become letterboxed against stale geometry.
     */
    fun reconfigure(screenWidth: Int, screenHeight: Int, densityDpi: Int) {
        if (!active.get()) return
        val handler = workerHandler ?: return
        val (tw, th) = EditorGuard.captureDimensions(screenWidth, screenHeight)
        val nextW = tw.coerceAtLeast(240)
        val nextH = th.coerceAtLeast(240)
        if (nextW == captureW && nextH == captureH) return

        handler.post {
            if (!active.get()) return@post
            try {
                handler.removeCallbacks(trailingDecodeRunnable)
                trailingScheduled.set(false)
                clearPendingImage()
                val oldReader = imageReader
                val vd = virtualDisplay ?: return@post
                captureW = nextW
                captureH = nextH
                val newReader = ImageReader.newInstance(nextW, nextH, PixelFormat.RGBA_8888, 3)
                newReader.setOnImageAvailableListener({ r ->
                    consumeNextImage(r)
                }, handler)
                vd.resize(nextW, nextH, densityDpi.coerceAtLeast(160))
                vd.surface = newReader.surface
                imageReader = newReader
                try { oldReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
                try { oldReader?.close() } catch (_: Throwable) {}
                synchronized(frameLock) {
                    latestBitmap?.let { if (!it.isRecycled) it.recycle() }
                    latestBitmap = null
                    latestOutline = null
                }
                gate.reset()
            } catch (_: Throwable) {
            }
        }
    }

    private fun clearPendingImage() {
        synchronized(pendingLock) {
            try {
                pendingImage?.close()
            } catch (_: Throwable) {
            }
            pendingImage = null
        }
    }

    private fun consumeNextImage(reader: ImageReader) {
        if (!active.get()) return
        val now = System.currentTimeMillis()
        val (decision, waitMs) = gate.onFrameArrived(now, hasExistingBitmap = latestBitmap != null)

        val newest = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return

        if (decision == PendingFrameGate.Decision.SCHEDULE_TRAILING) {
            // Drain older frames immediately into our single pending slot (1 of 3 buffers) so
            // SurfaceFlinger NEVER stalls, while preserving the genuine newest frame!
            synchronized(pendingLock) {
                try { pendingImage?.close() } catch (_: Throwable) {}
                pendingImage = newest
            }
            if (trailingScheduled.compareAndSet(false, true)) {
                workerHandler?.postDelayed(trailingDecodeRunnable, waitMs)
            }
            return
        }

        clearPendingImage()
        decodeAndPublishImage(newest)
    }

    private fun decodePendingOrLatestImage(reader: ImageReader?) {
        if (!active.get()) return
        val img = synchronized(pendingLock) {
            val held = pendingImage
            pendingImage = null
            held
        } ?: try {
            reader?.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return
        decodeAndPublishImage(img)
    }

    private fun decodeAndPublishImage(image: android.media.Image) {
        try {
            val w = captureW
            val h = captureH
            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer ?: return
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || rowStride < pixelStride * w) return

            val rowPadding = rowStride - pixelStride * w
            val paddedW = w + rowPadding / pixelStride
            val requiredBytes = paddedW.toLong() * h.toLong() * 4L
            if (buffer.remaining().toLong() < requiredBytes) return

            val paddedBmp = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888)
            paddedBmp.copyPixelsFromBuffer(buffer)

            val cleanBmp = if (paddedW != w) {
                Bitmap.createBitmap(paddedBmp, 0, 0, w, h).also { paddedBmp.recycle() }
            } else {
                paddedBmp
            }

            val outline = extractOutlineBulk(cleanBmp)
            val publishedAt = System.currentTimeMillis()
            synchronized(frameLock) {
                val old = latestBitmap
                latestBitmap = cleanBmp
                latestOutline = outline
                gate.onDecodePublished(publishedAt)
                if (old != null && old !== cleanBmp && !old.isRecycled) {
                    old.recycle()
                }
            }
        } catch (_: Throwable) {
            // Never allow OOM or compositor resize mismatch to crash the process
        } finally {
            try {
                image.close()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Grabs the most recent decoded frame on demand (~10-15ms):
     * - Immediately decodes any held `pendingImage` on demand so callers never wait on the throttle timer.
     * - Masks any [sensitiveRects] (password/PIN fields) before JPEG encoding (Phase 1.5).
     * - Optionally skips JPEG encoding (`encodeJpeg = false`) and/or returns a `Bitmap` copy
     *   for zero-redecode on-device OCR (Phase 2.3/2.4). Caller must recycle `bitmapCopy` if non-null!
     */
    fun grabLatestFrame(
        jpegQuality: Int = 74,
        encodeJpeg: Boolean = true,
        keepBitmap: Boolean = false,
        sensitiveRects: List<Rect> = emptyList(),
        screenWidth: Int = 0,
        screenHeight: Int = 0
    ): LiveFrame? {
        if (!active.get()) return null
        if (gate.hasPendingFrame) {
            decodePendingOrLatestImage(null)
        }
        var workingBmp: Bitmap? = null
        return try {
            val outline: ByteArray
            val ts: Long
            synchronized(frameLock) {
                val cur = latestBitmap ?: return null
                if (cur.isRecycled) return null
                workingBmp = cur.copy(Bitmap.Config.ARGB_8888, sensitiveRects.isNotEmpty())
                outline = latestOutline ?: extractOutlineBulk(workingBmp!!)
                ts = gate.publishedFrameAtMs
            }
            val bmp = workingBmp ?: return null
            if (sensitiveRects.isNotEmpty() && screenWidth > 0 && screenHeight > 0) {
                maskSensitiveRegions(bmp, sensitiveRects, screenWidth, screenHeight, maskPaint)
            }
            val b64 = if (encodeJpeg) {
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            } else null

            val returnedBmp = if (keepBitmap) {
                workingBmp = null // ownership transfers to caller
                bmp
            } else null

            LiveFrame(b64, outline, ts, returnedBmp)
        } catch (_: Throwable) {
            null
        } finally {
            workingBmp?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun stop() {
        active.set(false)
        onStoppedCallback = null
        trailingScheduled.set(false)
        try { workerHandler?.removeCallbacks(trailingDecodeRunnable) } catch (_: Exception) {}
        clearPendingImage()
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { workerThread?.quitSafely() } catch (_: Exception) {}
        workerThread = null
        workerHandler = null
        gate.reset()
        synchronized(frameLock) {
            latestBitmap?.let { if (!it.isRecycled) it.recycle() }
            latestBitmap = null
            latestOutline = null
        }
    }

    companion object {
        /**
         * Phase 2.4: Fast bulk `getPixels()` luma outline (1 native call instead of 4,608 getPixel calls).
         */
        fun extractOutlineBulk(bmp: Bitmap): ByteArray {
            val gw = VisualScreenDiff.GRID_W
            val gh = VisualScreenDiff.GRID_H
            val out = ByteArray(gw * gh)
            val bw = bmp.width
            val bh = bmp.height
            if (bw <= 0 || bh <= 0) return out
            val topSkip = (bh * 0.07f).toInt().coerceIn(0, (bh - 1).coerceAtLeast(0))
            val usableH = (bh - topSkip).coerceAtLeast(1)
            val cropped = try {
                Bitmap.createBitmap(bmp, 0, topSkip, bw, usableH)
            } catch (_: Throwable) {
                return out
            }
            val scaled = try {
                Bitmap.createScaledBitmap(cropped, gw, gh, false)
            } catch (_: Throwable) {
                if (cropped !== bmp) cropped.recycle()
                return out
            }
            try {
                val pixels = IntArray(gw * gh)
                scaled.getPixels(pixels, 0, gw, 0, 0, gw, gh)
                for (i in pixels.indices) {
                    val p = pixels[i]
                    val r = (p ushr 16) and 0xFF
                    val g = (p ushr 8) and 0xFF
                    val b = p and 0xFF
                    out[i] = ((r * 77 + g * 150 + b * 29) ushr 8).toByte()
                }
            } finally {
                if (scaled !== cropped && !scaled.isRecycled) scaled.recycle()
                if (cropped !== bmp && !cropped.isRecycled) cropped.recycle()
            }
            return out
        }

        /** Phase 1.5: Redacts password/PIN field rectangles directly on the outgoing mutable Bitmap. */
        fun maskSensitiveRegions(
            bmp: Bitmap,
            sensitiveRects: List<Rect>,
            screenWidth: Int,
            screenHeight: Int,
            paint: Paint
        ) {
            if (sensitiveRects.isEmpty() || screenWidth <= 0 || screenHeight <= 0 || !bmp.isMutable) return
            val sx = bmp.width.toFloat() / screenWidth.toFloat()
            val sy = bmp.height.toFloat() / screenHeight.toFloat()
            val canvas = Canvas(bmp)
            for (r in sensitiveRects) {
                val left = (r.left * sx).coerceIn(0f, bmp.width.toFloat())
                val top = (r.top * sy).coerceIn(0f, bmp.height.toFloat())
                val right = (r.right * sx).coerceIn(left, bmp.width.toFloat())
                val bottom = (r.bottom * sy).coerceIn(top, bmp.height.toFloat())
                if (right > left && bottom > top) {
                    canvas.drawRect(left, top, right, bottom, paint)
                }
            }
        }
    }
}
