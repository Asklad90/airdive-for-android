package com.airdive.agent.screen

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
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
 * Hardware-accelerated live screen stream backed by Android MediaProjection + VirtualDisplay + ImageReader.
 *
 * Eliminates AccessibilityService.takeScreenshot()'s 1.03s hardware rate limit so AirDive can grab
 * live frames in ~15ms right after any tap/scroll and stream smooth continuous updates to Gemini Live.
 */
class LiveScreenStreamEngine(
    private val context: Context
) {
    data class LiveFrame(
        val jpegBase64: String,
        val visualOutline: ByteArray,
        val capturedAtMs: Long
    )

    private val active = AtomicBoolean(false)
    private val lastFrameAtMs = AtomicLong(0L)
    private val lastDecodeAtMs = AtomicLong(0L)
    private val frameLock = Any()

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var captureW = 540
    private var captureH = 1200

    @Volatile
    private var latestBitmap: Bitmap? = null

    @Volatile
    private var latestOutline: ByteArray? = null

    @Volatile
    private var onStoppedCallback: (() -> Unit)? = null

    fun isActive(): Boolean = active.get()

    fun getLastFrameTimestampMs(): Long = lastFrameAtMs.get()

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

            val reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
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
            lastDecodeAtMs.set(0L)
            active.set(true)
            true
        } catch (_: Throwable) {
            stop()
            false
        }
    }

    private fun consumeNextImage(reader: ImageReader) {
        if (!active.get()) return
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return

        try {
            val now = System.currentTimeMillis()
            // Throttle bitmap decoding to max ~4 FPS (250ms) so 60-120Hz animations never cause OOM
            if (latestBitmap != null && (now - lastDecodeAtMs.get()) < 250L) {
                lastFrameAtMs.set(now)
                return
            }

            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer ?: return
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || rowStride < pixelStride * captureW) return

            val rowPadding = rowStride - pixelStride * captureW
            val paddedW = captureW + rowPadding / pixelStride
            val requiredBytes = paddedW.toLong() * captureH.toLong() * 4L
            if (buffer.remaining().toLong() < requiredBytes) return

            val paddedBmp = Bitmap.createBitmap(paddedW, captureH, Bitmap.Config.ARGB_8888)
            paddedBmp.copyPixelsFromBuffer(buffer)

            val cleanBmp = if (paddedW != captureW) {
                Bitmap.createBitmap(paddedBmp, 0, 0, captureW, captureH).also { paddedBmp.recycle() }
            } else {
                paddedBmp
            }

            val outline = extractOutline(cleanBmp)
            synchronized(frameLock) {
                val old = latestBitmap
                latestBitmap = cleanBmp
                latestOutline = outline
                lastDecodeAtMs.set(now)
                lastFrameAtMs.set(now)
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
     * Encodes the most recent live VirtualDisplay frame as a compact JPEG (~12-15ms, zero 1s throttle).
     */
    fun grabLatestFrame(jpegQuality: Int = 74): LiveFrame? {
        if (!active.get()) return null
        var snapshot: Bitmap? = null
        return try {
            val outline: ByteArray
            val ts: Long
            synchronized(frameLock) {
                val cur = latestBitmap ?: return null
                if (cur.isRecycled) return null
                snapshot = cur.copy(Bitmap.Config.ARGB_8888, false)
                outline = latestOutline ?: extractOutline(snapshot!!)
                ts = lastFrameAtMs.get()
            }
            val bmp = snapshot ?: return null
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            LiveFrame(b64, outline, ts)
        } catch (_: Throwable) {
            null
        } finally {
            snapshot?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun stop() {
        active.set(false)
        onStoppedCallback = null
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
        synchronized(frameLock) {
            latestBitmap?.let { if (!it.isRecycled) it.recycle() }
            latestBitmap = null
            latestOutline = null
        }
    }

    private fun extractOutline(bmp: Bitmap): ByteArray {
        val gw = VisualScreenDiff.GRID_W
        val gh = VisualScreenDiff.GRID_H
        val out = ByteArray(gw * gh)
        val bw = bmp.width
        val bh = bmp.height
        if (bw <= 0 || bh <= 0) return out
        val topSkip = (bh * 0.07f).toInt()
        val usableH = (bh - topSkip).coerceAtLeast(1)
        var idx = 0
        for (gy in 0 until gh) {
            val py = (topSkip + ((gy + 0.5f) / gh) * usableH).toInt().coerceIn(0, bh - 1)
            for (gx in 0 until gw) {
                val px = (((gx + 0.5f) / gw) * bw).toInt().coerceIn(0, bw - 1)
                val p = bmp.getPixel(px, py)
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                out[idx++] = ((r * 77 + g * 150 + b * 29) ushr 8).toByte()
            }
        }
        return out
    }
}
