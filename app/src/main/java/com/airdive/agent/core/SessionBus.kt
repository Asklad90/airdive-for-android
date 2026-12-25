package com.airdive.agent.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class SessionState {
    IDLE,
    CONNECTING,
    LISTENING,
    THINKING,
    ACTING,
    SPEAKING,
    PAUSED,
    ERROR
}

/**
 * Core session state snapshot. High-frequency `micLevel` (10 Hz) and growing `logs` live on
 * their own dedicated StateFlows in [SessionBus] so audio pulses never trigger log TextView
 * rebuilds or caption redraws on the main thread (Phase 2.2).
 */
data class SessionSnapshot(
    val state: SessionState = SessionState.IDLE,
    val statusText: String = "Ready",
    val userCaption: String = "",
    val agentCaption: String = "",
    val isMuted: Boolean = false
)

object SessionBus {
    private val _snapshot = MutableStateFlow(SessionSnapshot())
    val snapshot: StateFlow<SessionSnapshot> = _snapshot.asStateFlow()

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    private val traceLock = Any()
    private val traceEntries = ArrayDeque<String>()
    private val pendingDiskLines = ArrayDeque<String>()
    private val flushScheduled = AtomicBoolean(false)
    private val crashHandlerInstalled = AtomicBoolean(false)

    private val diskWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "airdive-log-writer").apply { isDaemon = true }
    }

    @Volatile
    private var historyFile: File? = null

    @Volatile
    private var sessionMeta: String = "AirDive (no active session yet)"

    /**
     * Attaches a persistent local history file so Activity & Copy Trace preserve past sessions
     * across app restarts and crashes. Safe to call multiple times.
     */
    fun initStorage(storageDir: File) {
        val target = File(storageDir, HISTORY_FILE_NAME)
        synchronized(traceLock) {
            if (historyFile?.absolutePath == target.absolutePath) return
            historyFile = target
            if (target.exists()) {
                try {
                    val savedLines = target.readLines().takeLast(MAX_TRACE_ENTRIES)
                    traceEntries.clear()
                    savedLines.forEach { traceEntries.addLast(it) }
                    val visibleLogs = savedLines
                        .filter { !it.contains("]   Screen:") && !it.contains("]   TopUI:") }
                        .takeLast(MAX_UI_LOGS)
                    _logs.value = visibleLogs
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Installs a process-wide uncaught exception hook that flushes crash details synchronously
     * into the persistent Activity log before Android terminates the process.
     */
    fun installCrashLogger() {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val topFrames = throwable.stackTrace.take(5).joinToString(" <- ") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                }
                val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
                val entry = "[$stamp] CRASH on ${thread.name}: ${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()} [$topFrames]"
                synchronized(traceLock) {
                    traceEntries.addLast(entry)
                    while (traceEntries.size > MAX_TRACE_ENTRIES) traceEntries.removeFirst()
                    pendingDiskLines.addLast(entry)
                }
                flushPendingToDiskSync()
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Atomic compare-and-set update so concurrent coroutines never drop state transitions. */
    fun update(transform: (SessionSnapshot) -> SessionSnapshot) {
        _snapshot.update(transform)
    }

    /** High-frequency 10 Hz mic pulse on its own isolated flow (never rebuilds UI logs). */
    fun setMicLevel(level: Float) {
        _micLevel.value = level.coerceIn(0f, 1f)
    }

    fun setSessionMeta(meta: String) {
        sessionMeta = meta
        log("=== SESSION START: $meta ===")
    }

    fun log(message: String) {
        val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val entry = "[$stamp] $message"
        _logs.update { cur -> (cur + entry).takeLast(MAX_UI_LOGS) }
        enqueueHistory(entry)
    }

    /** Appends richer diagnostic detail (screen header, timings, warnings) to the exportable trace only. */
    fun trace(detail: String) {
        val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val entry = "[$stamp]   $detail"
        enqueueHistory(entry)
    }

    private fun enqueueHistory(entry: String) {
        synchronized(traceLock) {
            traceEntries.addLast(entry)
            while (traceEntries.size > MAX_TRACE_ENTRIES) traceEntries.removeFirst()
            pendingDiskLines.addLast(entry)
        }
        if (flushScheduled.compareAndSet(false, true)) {
            try {
                diskWriter.execute {
                    flushScheduled.set(false)
                    flushPendingToDiskSync()
                }
            } catch (_: Exception) {
                flushScheduled.set(false)
            }
        }
    }

    /** Synchronously flushes any queued log lines to disk (used on service stop, crash, and tests). */
    fun flushSync() {
        try {
            diskWriter.submit { flushPendingToDiskSync() }.get()
        } catch (_: Exception) {
            flushPendingToDiskSync()
        }
    }

    private fun flushPendingToDiskSync() {
        val batch: String
        val file: File
        val allSnapshot: List<String>?
        synchronized(traceLock) {
            file = historyFile ?: run {
                pendingDiskLines.clear()
                return
            }
            if (pendingDiskLines.isEmpty()) return
            val sb = StringBuilder()
            while (pendingDiskLines.isNotEmpty()) {
                sb.append(pendingDiskLines.removeFirst()).append('\n')
            }
            batch = sb.toString()
            allSnapshot = if (file.exists() && file.length() + batch.length > MAX_HISTORY_BYTES) {
                traceEntries.toList()
            } else null
        }
        try {
            file.parentFile?.mkdirs()
            if (allSnapshot != null) {
                file.writeText(allSnapshot.joinToString("\n") + "\n")
            } else {
                file.appendText(batch)
            }
        } catch (_: Exception) {
        }
    }

    fun exportTraceText(): String {
        val lines = synchronized(traceLock) { traceEntries.toList() }
        return buildString {
            appendLine("AirDive Diagnostic Trace (Includes Past Sessions)")
            appendLine("Meta: $sessionMeta")
            appendLine("---")
            if (lines.isEmpty()) {
                appendLine("(No session events recorded yet.)")
            } else {
                for (line in lines) appendLine(line)
            }
        }.trim()
    }

    fun clearLogs() {
        _logs.value = emptyList()
        synchronized(traceLock) {
            traceEntries.clear()
            pendingDiskLines.clear()
            try {
                historyFile?.delete()
            } catch (_: Exception) {
            }
        }
    }

    private const val HISTORY_FILE_NAME = "airdive_activity_history.log"
    private const val MAX_UI_LOGS = 150
    private const val MAX_TRACE_ENTRIES = 600
    private const val MAX_HISTORY_BYTES = 180_000L
}
