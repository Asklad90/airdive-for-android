package com.airdive.agent.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Phase 3.2 — Durable Task Checkpoints.
 *
 * Persists the active multi-step task goal, plan, step index, and last verified screen signature
 * to disk so saying "continue" or reconnecting resumes cleanly even across service restarts.
 */
class TaskStateStore(private val storageFile: File) {

    data class TaskCheckpoint(
        val goal: String,
        val plan: List<String>,
        val stepIndex: Int,
        val lastScreenSignature: Int,
        val lastPackageName: String,
        val pauseReason: String = "",
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    private val lock = Any()

    fun save(checkpoint: TaskCheckpoint) = synchronized(lock) {
        try {
            storageFile.parentFile?.mkdirs()
            val obj = JSONObject()
                .put("goal", checkpoint.goal)
                .put("plan", JSONArray(checkpoint.plan))
                .put("stepIndex", checkpoint.stepIndex)
                .put("lastScreenSignature", checkpoint.lastScreenSignature)
                .put("lastPackageName", checkpoint.lastPackageName)
                .put("pauseReason", checkpoint.pauseReason)
                .put("updatedAtMs", checkpoint.updatedAtMs)
            storageFile.writeText(obj.toString())
        } catch (_: Exception) {
        }
    }

    fun load(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = DEFAULT_MAX_AGE_MS): TaskCheckpoint? =
        synchronized(lock) {
            if (!storageFile.exists()) return null
            return try {
                val obj = JSONObject(storageFile.readText())
                val updated = obj.optLong("updatedAtMs", 0L)
                if (updated > 0L && nowMs - updated > maxAgeMs) {
                    clear()
                    return null
                }
                val goal = obj.optString("goal").trim()
                if (goal.isEmpty()) return null
                val planArr = obj.optJSONArray("plan")
                val plan = mutableListOf<String>()
                if (planArr != null) {
                    for (i in 0 until planArr.length()) {
                        val s = planArr.optString(i).trim()
                        if (s.isNotEmpty()) plan.add(s)
                    }
                }
                TaskCheckpoint(
                    goal = goal,
                    plan = plan,
                    stepIndex = obj.optInt("stepIndex", 0),
                    lastScreenSignature = obj.optInt("lastScreenSignature", 0),
                    lastPackageName = obj.optString("lastPackageName"),
                    pauseReason = obj.optString("pauseReason"),
                    updatedAtMs = updated
                )
            } catch (_: Exception) {
                null
            }
        }

    fun clear() = synchronized(lock) {
        try {
            if (storageFile.exists()) storageFile.delete()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 6L * 60L * 60L * 1000L // 6 hours
    }
}
