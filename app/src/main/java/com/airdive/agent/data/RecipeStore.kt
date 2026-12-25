package com.airdive.agent.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Phase 3.1 — Replayable Action Recipes.
 *
 * After a successful Smart Turn run, persists the verified tool sequence keyed by normalized
 * goal + starting package. On future repeats of the same goal, AirDive replays each step locally
 * with 0 API calls (verifying `ok && screenChanged` on each step) and only calls the model if a
 * verification check fails.
 */
class RecipeStore(private val storageFile: File) {

    data class RecipeStep(
        val tool: String,
        val argsJson: String,
        val expectedPackage: String = "",
        val expectScreenChange: Boolean = true
    )

    data class ActionRecipe(
        val goalKey: String,
        val displayGoal: String,
        val startPackage: String,
        val steps: List<RecipeStep>,
        val successCount: Int = 1,
        val consecutiveFailures: Int = 0,
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    private val lock = Any()
    private val cache = LinkedHashMap<String, ActionRecipe>()
    private var loaded = false

    fun findMatch(goal: String, currentPackage: String): ActionRecipe? = synchronized(lock) {
        ensureLoaded()
        val key = normalizeGoal(goal)
        if (key.isBlank()) return null

        // 1. Exact (goalKey, startPackage) match
        val exact = cache[compositeKey(key, currentPackage)]
        if (exact != null && exact.steps.isNotEmpty()) return exact

        // 2. Package-independent match if the recipe starts by opening an app or URL
        val global = cache.values
            .filter { it.goalKey == key && it.steps.isNotEmpty() }
            .maxByOrNull { it.updatedAtMs }
        if (global != null) {
            val firstTool = global.steps.first().tool
            if (firstTool in setOf("open_app", "open_url", "system_control") ||
                global.startPackage.isBlank() ||
                global.startPackage == currentPackage
            ) {
                return global
            }
        }
        return null
    }

    fun saveSuccessfulRun(
        goal: String,
        startPackage: String,
        steps: List<RecipeStep>,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = synchronized(lock) {
        ensureLoaded()
        val key = normalizeGoal(goal)
        if (key.isBlank() || steps.isEmpty() || steps.size > MAX_STEPS_PER_RECIPE) return false
        val replayableSteps = steps.filter { it.tool in REPLAYABLE_TOOLS }
        if (replayableSteps.isEmpty() || replayableSteps.size != steps.size) return false

        val mapKey = compositeKey(key, startPackage)
        val existing = cache[mapKey]
        val updated = ActionRecipe(
            goalKey = key,
            displayGoal = goal.trim().take(120),
            startPackage = startPackage,
            steps = replayableSteps,
            successCount = (existing?.successCount ?: 0) + 1,
            consecutiveFailures = 0,
            updatedAtMs = nowMs
        )
        cache.remove(mapKey)
        cache[mapKey] = updated
        while (cache.size > MAX_RECIPES) {
            val oldest = cache.keys.firstOrNull() ?: break
            cache.remove(oldest)
        }
        persistLocked()
        true
    }

    fun recordReplayOutcome(recipe: ActionRecipe, succeeded: Boolean, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ensureLoaded()
            val mapKey = compositeKey(recipe.goalKey, recipe.startPackage)
            val current = cache[mapKey] ?: return
            if (succeeded) {
                cache[mapKey] = current.copy(
                    successCount = current.successCount + 1,
                    consecutiveFailures = 0,
                    updatedAtMs = nowMs
                )
            } else {
                val fails = current.consecutiveFailures + 1
                if (fails >= 2) {
                    // Self-heal: evict stale recipe after 2 failed replays so the model re-learns it
                    cache.remove(mapKey)
                } else {
                    cache[mapKey] = current.copy(consecutiveFailures = fails, updatedAtMs = nowMs)
                }
            }
            persistLocked()
        }
    }

    fun allRecipes(): List<ActionRecipe> = synchronized(lock) {
        ensureLoaded()
        cache.values.sortedByDescending { it.updatedAtMs }
    }

    fun clear() = synchronized(lock) {
        cache.clear()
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
                val obj = arr.optJSONObject(i) ?: continue
                val goalKey = obj.optString("goalKey").trim()
                if (goalKey.isEmpty()) continue
                val startPkg = obj.optString("startPackage")
                val stepsArr = obj.optJSONArray("steps") ?: continue
                val steps = mutableListOf<RecipeStep>()
                for (j in 0 until stepsArr.length()) {
                    val s = stepsArr.optJSONObject(j) ?: continue
                    val tool = s.optString("tool").trim()
                    if (tool.isEmpty()) continue
                    steps.add(
                        RecipeStep(
                            tool = tool,
                            argsJson = s.optString("argsJson", "{}"),
                            expectedPackage = s.optString("expectedPackage"),
                            expectScreenChange = s.optBoolean("expectScreenChange", true)
                        )
                    )
                }
                if (steps.isNotEmpty()) {
                    cache[compositeKey(goalKey, startPkg)] = ActionRecipe(
                        goalKey = goalKey,
                        displayGoal = obj.optString("displayGoal", goalKey),
                        startPackage = startPkg,
                        steps = steps,
                        successCount = obj.optInt("successCount", 1),
                        consecutiveFailures = obj.optInt("consecutiveFailures", 0),
                        updatedAtMs = obj.optLong("updatedAtMs", 0L)
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun persistLocked() {
        try {
            storageFile.parentFile?.mkdirs()
            val arr = JSONArray()
            for (r in cache.values) {
                val stepsArr = JSONArray()
                for (s in r.steps) {
                    stepsArr.put(
                        JSONObject()
                            .put("tool", s.tool)
                            .put("argsJson", s.argsJson)
                            .put("expectedPackage", s.expectedPackage)
                            .put("expectScreenChange", s.expectScreenChange)
                    )
                }
                arr.put(
                    JSONObject()
                        .put("goalKey", r.goalKey)
                        .put("displayGoal", r.displayGoal)
                        .put("startPackage", r.startPackage)
                        .put("successCount", r.successCount)
                        .put("consecutiveFailures", r.consecutiveFailures)
                        .put("updatedAtMs", r.updatedAtMs)
                        .put("steps", stepsArr)
                )
            }
            storageFile.writeText(arr.toString())
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val MAX_RECIPES = 40
        private const val MAX_STEPS_PER_RECIPE = 12

        private val REPLAYABLE_TOOLS = setOf(
            "open_app", "open_url", "tap_element", "tap_text", "tap_and_type",
            "tap", "double_tap", "long_press", "swipe", "scroll",
            "type_text", "enter_secret_keypad", "press_key", "system_control", "wait"
        )

        private val POLITE_PREFIXES = listOf(
            "please ", "hey airdive ", "airdive ", "can you ", "could you ",
            "okay ", "ok ", "just ", "now "
        )

        fun normalizeGoal(raw: String): String {
            var s = raw.lowercase()
                .replace(Regex("""[^a-z0-9\s]+"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            var stripped = true
            while (stripped) {
                stripped = false
                for (p in POLITE_PREFIXES) {
                    if (s.startsWith(p)) {
                        s = s.removePrefix(p).trimStart()
                        stripped = true
                    }
                }
            }
            return s.take(120)
        }

        private fun compositeKey(goalKey: String, startPackage: String): String =
            "$goalKey||$startPackage"
    }
}
