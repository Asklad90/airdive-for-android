package com.airdive.agent.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

data class SessionSnapshot(
    val state: SessionState = SessionState.IDLE,
    val statusText: String = "Ready",
    val userCaption: String = "",
    val agentCaption: String = "",
    val isMuted: Boolean = false,
    val micLevel: Float = 0f,
    val logs: List<String> = emptyList()
)

object SessionBus {
    private val _snapshot = MutableStateFlow(SessionSnapshot())
    val snapshot: StateFlow<SessionSnapshot> = _snapshot.asStateFlow()

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    private val traceLock = Any()
    private val traceEntries = ArrayDeque<String>()
    private val crashHandlerInstalled = AtomicBoolean(false)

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
                    _snapshot.value = _snapshot.value.copy(logs = visibleLogs)
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Installs a process-wide uncaught exception hook that writes crash details synchronously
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
                log("CRASH on ${thread.name}: ${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()} [$topFrames]")
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun update(transform: (SessionSnapshot) -> SessionSnapshot) {
        _snapshot.value = transform(_snapshot.value)
    }

    fun setSessionMeta(meta: String) {
        sessionMeta = meta
        log("=== SESSION START: $meta ===")
    }

    fun log(message: String) {
        val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val entry = "[$stamp] $message"
        _snapshot.value = _snapshot.value.let { cur ->
            val updated = (cur.logs + entry).takeLast(MAX_UI_LOGS)
            cur.copy(logs = updated)
        }
        appendToHistory(entry)
    }

    /** Appends richer diagnostic detail (screen header, timings, warnings) to the exportable trace only. */
    fun trace(detail: String) {
        val stamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val entry = "[$stamp]   $detail"
        appendToHistory(entry)
    }

    private fun appendToHistory(entry: String) {
        synchronized(traceLock) {
            traceEntries.addLast(entry)
            while (traceEntries.size > MAX_TRACE_ENTRIES) traceEntries.removeFirst()
            val file = historyFile ?: return
            try {
                file.parentFile?.mkdirs()
                file.appendText(entry + "\n")
                if (file.length() > MAX_HISTORY_BYTES) {
                    val trimmed = traceEntries.joinToString("\n") + "\n"
                    file.writeText(trimmed)
                }
            } catch (_: Exception) {
            }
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
        _snapshot.value = _snapshot.value.copy(logs = emptyList())
        synchronized(traceLock) {
            traceEntries.clear()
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
