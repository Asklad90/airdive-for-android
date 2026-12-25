package com.airdive.agent.audio

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class VoiceTurnCapture(
    private val appContext: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onLevel: (Float) -> Unit
) {
    private val ui = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private var engine: SpeechRecognizer? = null

    private val restartTask = Runnable { beginCycle() }

    fun start(): Boolean {
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) return false
        running.set(true)
        ui.post { beginCycle() }
        return true
    }

    fun setMuted(flag: Boolean) {
        muted.set(flag)
        ui.post {
            if (flag) {
                ui.removeCallbacks(restartTask)
                try { engine?.cancel() } catch (_: Exception) {}
            } else if (running.get() && !busy.get()) {
                scheduleNext(150L)
            }
        }
    }

    fun setBusy(flag: Boolean) {
        busy.set(flag)
        ui.post {
            if (flag) {
                ui.removeCallbacks(restartTask)
                try { engine?.cancel() } catch (_: Exception) {}
            } else if (running.get() && !muted.get()) {
                scheduleNext(220L)
            }
        }
    }

    fun stop() {
        running.set(false)
        ui.post {
            ui.removeCallbacks(restartTask)
            try { engine?.destroy() } catch (_: Exception) {}
            engine = null
        }
    }

    private fun scheduleNext(waitMs: Long) {
        ui.removeCallbacks(restartTask)
        if (running.get() && !muted.get() && !busy.get()) {
            ui.postDelayed(restartTask, waitMs)
        }
    }

    private fun beginCycle() {
        if (!running.get() || muted.get() || busy.get()) return
        try {
            if (engine == null) {
                engine = SpeechRecognizer.createSpeechRecognizer(appContext).also { sr ->
                    sr.setRecognitionListener(listener)
                }
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            engine?.startListening(intent)
        } catch (_: Exception) {
            scheduleNext(900L)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() { onLevel(0f) }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onRmsChanged(rmsdB: Float) {
            onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val txt = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
            if (txt.isNotEmpty()) onPartial(txt)
        }

        override fun onResults(results: Bundle?) {
            onLevel(0f)
            val txt = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
            if (txt.isNotEmpty()) {
                onFinal(txt)
            }
            // Always re-arm when not busy/muted so continuous & game runs keep hearing "stop"!
            scheduleNext(260L)
        }

        override fun onError(error: Int) {
            onLevel(0f)
            val delayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 700L else 360L
            scheduleNext(delayMs)
        }
    }

    companion object {
        /** Pure re-arm decision predicate for unit testing Phase 0.2. */
        fun shouldRearmAfterResult(running: Boolean, muted: Boolean, busy: Boolean): Boolean =
            running && !muted && !busy
    }
}
