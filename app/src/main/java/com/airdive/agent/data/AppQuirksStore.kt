package com.airdive.agent.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Phase 3.5 — Learned Per-App Quirks.
 *
 * Remembers lightweight per-package interaction hints observed at runtime (e.g., raw coordinate
 * taps failing while node clicks work, scroll no-ops requiring targeted swipes, or IME keyboard
 * height) so AirDive avoids repeating the same failure across future tasks in that app.
 */
class AppQuirksStore(private val storageFile: File) {

    data class AppQuirk(
        val packageName: String,
        val coordTapFails: Int = 0,
        val nodeClickWins: Int = 0,
        val scrollFails: Int = 0,
        val observedKeyboardTopY: Int = 0,
        val updatedAtMs: Long = 0L
    )

    private val lock = Any()
    private val quirks = LinkedHashMap<String, AppQuirk>()
    private var loaded = false

    fun recordOutcome(
        packageName: String,
        toolName: String,
        ok: Boolean,
        screenChanged: Boolean,
        keyboardTopY: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || pkg == "unknown") return
        ensureLoaded()
        val prev = quirks[pkg] ?: AppQuirk(pkg)
        var coordFails = prev.coordTapFails
        var nodeWins = prev.nodeClickWins
        var scrollFails = prev.scrollFails
        var kbTop = prev.observedKeyboardTopY

        when (toolName) {
            "tap", "double_tap" -> {
                if (!ok || !screenChanged) coordFails = (coordFails + 1).coerceAtMost(20)
            }
            "tap_element", "tap_text" -> {
                if (ok && screenChanged) nodeWins = (nodeWins + 1).coerceAtMost(20)
            }
            "scroll" -> {
                if (!ok || !screenChanged) scrollFails = (scrollFails + 1).coerceAtMost(20)
            }
        }
        if (keyboardTopY in 350..900) {
            kbTop = if (kbTop == 0) keyboardTopY else (kbTop + keyboardTopY) / 2
        }

        val updated = prev.copy(
            coordTapFails = coordFails,
            nodeClickWins = nodeWins,
            scrollFails = scrollFails,
            observedKeyboardTopY = kbTop,
            updatedAtMs = nowMs
        )
        if (updated != prev) {
            quirks.remove(pkg)
            quirks[pkg] = updated
            while (quirks.size > MAX_PACKAGES) {
                val oldest = quirks.keys.firstOrNull() ?: break
                quirks.remove(oldest)
            }
            persistLocked()
        }
    }

    /** Returns a compact 1-line hint block for the prompt, or empty string if nothing notable learned. */
    fun promptHintFor(packageName: String): String = synchronized(lock) {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return ""
        ensureLoaded()
        val q = quirks[pkg] ?: return ""
        val hints = mutableListOf<String>()
        if (q.coordTapFails >= 2) {
            hints.add("prefer tap_element/tap_text over raw (x,y) coords")
        }
        if (q.scrollFails >= 2) {
            hints.add("scroll often hits edges — use targeted swipe inside the list/sheet")
        }
        if (q.observedKeyboardTopY in 350..900) {
            hints.add("keyboard covers y >= ${q.observedKeyboardTopY}")
        }
        if (hints.isEmpty()) "" else "[App Quirks for $pkg]: ${hints.joinToString("; ")}"
    }

    fun clear() = synchronized(lock) {
        quirks.clear()
        loaded = true
        try {
            storageFile.delete()
        } catch (_: Exception) {
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!storageFile.exists()) return
        try {
            val arr = JSONArray(storageFile.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val pkg = o.optString("packageName").trim()
                if (pkg.isEmpty()) continue
                quirks[pkg] = AppQuirk(
                    packageName = pkg,
                    coordTapFails = o.optInt("coordTapFails", 0),
                    nodeClickWins = o.optInt("nodeClickWins", 0),
                    scrollFails = o.optInt("scrollFails", 0),
                    observedKeyboardTopY = o.optInt("observedKeyboardTopY", 0),
                    updatedAtMs = o.optLong("updatedAtMs", 0L)
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun persistLocked() {
        try {
            storageFile.parentFile?.mkdirs()
            val arr = JSONArray()
            for (q in quirks.values) {
                arr.put(
                    JSONObject()
                        .put("packageName", q.packageName)
                        .put("coordTapFails", q.coordTapFails)
                        .put("nodeClickWins", q.nodeClickWins)
                        .put("scrollFails", q.scrollFails)
                        .put("observedKeyboardTopY", q.observedKeyboardTopY)
                        .put("updatedAtMs", q.updatedAtMs)
                )
            }
            storageFile.writeText(arr.toString())
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val MAX_PACKAGES = 60
    }
}
