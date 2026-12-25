package com.airdive.agent.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min

/**
 * Full-duplex PCM audio engine tailored for Gemini Live API:
 * - Captures 16 kHz, 16-bit mono PCM with hardware AEC (Acoustic Echo Canceler) & Noise Suppressor.
 * - Plays back 24 kHz, 16-bit mono PCM with instant barge-in buffer flushing.
 */
class LiveAudioEngine(
    private val playbackEnabled: Boolean = false,
    private val onAudioChunkBase64: (String) -> Unit,
    private val onMicLevel: (Float) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)

    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioTrack: AudioTrack? = null

    private val playbackQueue = LinkedBlockingQueue<ByteArray>(160)
    private var recordThread: Thread? = null
    private var playThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running.getAndSet(true)) return true

        val recMinBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(INPUT_CHUNK_BYTES * 2)

        // In silent mode (default), VOICE_RECOGNITION avoids VoIP call routing so Spotify/YouTube
        // and Bluetooth stereo keep playing smoothly; spoken replies use VOICE_COMMUNICATION for AEC.
        val audioSource = if (playbackEnabled) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val recorder = try {
            AudioRecord(
                audioSource,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                recMinBuf
            )
        } catch (_: Exception) {
            running.set(false)
            return false
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            running.set(false)
            return false
        }

        val sessionId = recorder.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
        }
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
        }

        audioRecord = recorder
        recorder.startRecording()

        recordThread = Thread({ captureLoop(recorder) }, "AirDive-MicCapture").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        if (playbackEnabled) {
            val playMinBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(OUTPUT_SAMPLE_RATE / 5 * 2)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(playMinBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setSessionId(sessionId)
                .build()

            audioTrack = track
            track.play()

            playThread = Thread({ playbackLoop(track) }, "AirDive-AudioPlayback").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        }

        return true
    }

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
        if (isMuted) {
            onMicLevel(0f)
        }
    }

    fun enqueuePcm24kBase64(base64Data: String) {
        if (!playbackEnabled || !running.get()) return
        try {
            val bytes = Base64.decode(base64Data, Base64.DEFAULT)
            if (bytes.isNotEmpty()) {
                if (!playbackQueue.offer(bytes)) {
                    playbackQueue.poll()
                    playbackQueue.offer(bytes)
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Immediately flushes buffered agent speech when the user interrupts (barge-in).
     */
    fun clearPlaybackBuffer() {
        playbackQueue.clear()
        try {
            audioTrack?.let { track ->
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                    track.play()
                }
            }
        } catch (_: Exception) {
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        playbackQueue.clear()

        try {
            recordThread?.interrupt()
            playThread?.interrupt()
        } catch (_: Exception) {
        }
        recordThread = null
        playThread = null

        try {
            echoCanceler?.release()
        } catch (_: Exception) {
        }
        echoCanceler = null

        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {
        }
        noiseSuppressor = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
        onMicLevel(0f)
    }

    private fun captureLoop(recorder: AudioRecord) {
        val buffer = ByteArray(INPUT_CHUNK_BYTES)
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val read = recorder.read(buffer, 0, buffer.size)
            if (read <= 0) continue
            if (muted.get()) continue

            // Calculate normalized peak amplitude for HUD orb animation
            var peak = 0
            var i = 0
            while (i + 1 < read) {
                val sample = ((buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xFF)).toShort().toInt()
                val mag = abs(sample)
                if (mag > peak) peak = mag
                i += 2
            }
            onMicLevel(min(1f, peak / 14000f))

            val chunk = if (read == buffer.size) buffer else buffer.copyOf(read)
            val b64 = Base64.encodeToString(chunk, Base64.NO_WRAP)
            onAudioChunkBase64(b64)
        }
    }

    private fun playbackLoop(track: AudioTrack) {
        while (running.get() && !Thread.currentThread().isInterrupted) {
            try {
                val pcm = playbackQueue.take()
                if (!running.get()) break
                track.write(pcm, 0, pcm.size)
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val INPUT_SAMPLE_RATE = 16000
        private const val OUTPUT_SAMPLE_RATE = 24000
        // 100ms of 16kHz 16-bit mono PCM = 1600 samples * 2 bytes = 3200 bytes
        private const val INPUT_CHUNK_BYTES = 3200
    }
}
