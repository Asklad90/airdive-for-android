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
    private var lastPartial: String = ""
    private var cycleDelivered = false

    private val restartTask = Runnable { beginCycle() }
    private val partialCommitTask = Runnable { commitPendingPartial(cancelRecognizer = true) }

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
                ui.removeCallbacks(partialCommitTask)
                lastPartial = ""
                try { engine?.cancel() } catch (_: Exception) {}
            } else if (running.get() && !busy.get()) {
                scheduleNext(120L)
            }
        }
    }

    fun setBusy(flag: Boolean) {
        busy.set(flag)
        ui.post {
            if (flag) {
                ui.removeCallbacks(restartTask)
                ui.removeCallbacks(partialCommitTask)
                lastPartial = ""
                try { engine?.cancel() } catch (_: Exception) {}
            } else if (running.get() && !muted.get()) {
                scheduleNext(160L)
            }
        }
    }

    fun stop() {
        running.set(false)
        ui.post {
            ui.removeCallbacks(restartTask)
            ui.removeCallbacks(partialCommitTask)
            lastPartial = ""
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

    private fun commitPendingPartial(cancelRecognizer: Boolean) {
        ui.removeCallbacks(partialCommitTask)
        val candidate = lastPartial.trim()
        lastPartial = ""
        if (cycleDelivered || candidate.isEmpty() || !running.get() || muted.get()) return
        if (!isActionablePartial(candidate)) return
        cycleDelivered = true
        onLevel(0f)
        if (cancelRecognizer) {
            try { engine?.cancel() } catch (_: Exception) {}
        }
        onFinal(candidate)
        scheduleNext(180L)
    }

    private fun beginCycle() {
        if (!running.get() || muted.get() || busy.get()) return
        try {
            ui.removeCallbacks(partialCommitTask)
            lastPartial = ""
            cycleDelivered = false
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
                // Snappy end-of-speech silence detection (~0.8s instead of 2.5-3.5s OEM defaults)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 350L)
            }
            engine?.startListening(intent)
        } catch (_: Exception) {
            scheduleNext(700L)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            onLevel(0f)
            // If Android already gave us partials and end-of-speech fired, finalize swiftly if onResults lags
            if (lastPartial.isNotBlank() && !cycleDelivered) {
                ui.removeCallbacks(partialCommitTask)
                ui.postDelayed(partialCommitTask, 650L)
            }
        }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onRmsChanged(rmsdB: Float) {
            onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (cycleDelivered) return
            val txt = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
            if (txt.isNotEmpty()) {
                lastPartial = txt
                onPartial(txt)
                ui.removeCallbacks(partialCommitTask)
                ui.postDelayed(partialCommitTask, PARTIAL_STABLE_COMMIT_MS)
            }
        }

        override fun onResults(results: Bundle?) {
            ui.removeCallbacks(partialCommitTask)
            onLevel(0f)
            val txt = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty().trim()
                .ifEmpty { lastPartial.trim() }
            lastPartial = ""
            if (!cycleDelivered && txt.isNotEmpty()) {
                cycleDelivered = true
                onFinal(txt)
            }
            // Always re-arm when not busy/muted so continuous & game runs keep hearing "stop"!
            scheduleNext(180L)
        }

        override fun onError(error: Int) {
            ui.removeCallbacks(partialCommitTask)
            onLevel(0f)
            // Rescue spoken command if SpeechRecognizer captured partials before throwing ERROR_NO_MATCH / network glitch
            if (!cycleDelivered && lastPartial.isNotBlank() && error != SpeechRecognizer.ERROR_CLIENT) {
                commitPendingPartial(cancelRecognizer = false)
                return
            }
            lastPartial = ""
            val delayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 600L else 280L
            scheduleNext(delayMs)
        }
    }

    companion object {
        private const val PARTIAL_STABLE_COMMIT_MS = 1150L
        private val SINGLE_WORD_COMMANDS = setOf(
            "stop", "pause", "resume", "continue", "back", "home", "recents",
            "scroll", "screenshot", "flashlight", "torch", "mute", "unmute", "cancel"
        )

        /** Pure re-arm decision predicate for unit testing Phase 0.2. */
        fun shouldRearmAfterResult(running: Boolean, muted: Boolean, busy: Boolean): Boolean =
            running && !muted && !busy

        /** Guards partial rescue so single stray filler syllables aren't dispatched prematurely. */
        fun isActionablePartial(text: String): Boolean {
            val clean = text.trim().lowercase()
            if (clean.isEmpty()) return false
            if (clean in SINGLE_WORD_COMMANDS) return true
            val words = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
            return words.size >= 2 && clean.length >= 6
        }
    }
}
