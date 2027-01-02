package com.airdive.agent.data

import android.content.Context
import android.content.SharedPreferences

class PrefsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var apiKey: String
        get() {
            val raw = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty()
            if (raw.isEmpty()) return ""
            val plain = DeviceCrypto.decryptPref(raw).trim()
            // Transparently migrate legacy plaintext key to Keystore AES-GCM
            if (plain.isNotEmpty() && !DeviceCrypto.isEncrypted(raw)) {
                prefs.edit().putString(KEY_API_KEY, DeviceCrypto.encryptPref(plain)).apply()
            }
            return plain
        }
        set(value) {
            val clean = value.trim()
            prefs.edit().putString(KEY_API_KEY, if (clean.isEmpty()) "" else DeviceCrypto.encryptPref(clean)).apply()
        }

    var modelId: String
        get() = prefs.getString(KEY_MODEL_ID, DEFAULT_MODEL_ID)?.trim().orEmpty()
            .ifEmpty { DEFAULT_MODEL_ID }
        set(value) = prefs.edit().putString(KEY_MODEL_ID, value.trim().ifEmpty { DEFAULT_MODEL_ID }).apply()

    var voiceName: String
        get() = prefs.getString(KEY_VOICE_NAME, DEFAULT_VOICE)?.trim().orEmpty()
            .ifEmpty { DEFAULT_VOICE }
        set(value) = prefs.edit().putString(KEY_VOICE_NAME, value.trim().ifEmpty { DEFAULT_VOICE }).apply()

    var thinkingLevel: String
        get() = prefs.getString(KEY_THINKING_LEVEL, DEFAULT_THINKING_LEVEL)?.trim().orEmpty()
            .ifEmpty { DEFAULT_THINKING_LEVEL }
        set(value) = prefs.edit().putString(KEY_THINKING_LEVEL, value.trim().ifEmpty { DEFAULT_THINKING_LEVEL }).apply()

    var frameIntervalMs: Long
        get() = prefs.getLong(KEY_FRAME_INTERVAL_MS, DEFAULT_FRAME_INTERVAL_MS)
        set(value) = prefs.edit().putLong(KEY_FRAME_INTERVAL_MS, value.coerceIn(1200L, 4000L)).apply()

    var requireSafetyConfirm: Boolean
        get() = !allowAllCommands && prefs.getBoolean(KEY_SAFETY_CONFIRM, true)
        set(value) {
            prefs.edit()
                .putBoolean(KEY_SAFETY_CONFIRM, value)
                .apply { if (value) putBoolean(KEY_ALLOW_ALL_COMMANDS, false) }
                .apply()
        }

    /**
     * When enabled, AirDive executes every requested command immediately without pausing for
     * on-screen Allow/Cancel prompts or verbal confirmation.
     */
    var allowAllCommands: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_ALL_COMMANDS, false)
        set(value) {
            prefs.edit()
                .putBoolean(KEY_ALLOW_ALL_COMMANDS, value)
                .putBoolean(KEY_SAFETY_CONFIRM, !value)
                .apply()
        }

    var showAnnotations: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ANNOTATIONS, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_ANNOTATIONS, value).apply()

    /**
     * Silent text-only Skydive mode by default (false = zero audio playback lag, pure action + text pill).
     * Users can toggle Spoken Replies ON in Preferences anytime.
     */
    var spokenRepliesEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPOKEN_REPLIES, false)
        set(value) = prefs.edit().putBoolean(KEY_SPOKEN_REPLIES, value).apply()

    /**
     * JoyRide-style zero-orb mode: hides the touchable floating orb completely so nothing sits on
     * top of apps; control via voice ("stop AirDive"), Quick Settings tile, or notification.
     */
    var minimalHudNoOrb: Boolean
        get() = prefs.getBoolean(KEY_MINIMAL_HUD_NO_ORB, false)
        set(value) = prefs.edit().putBoolean(KEY_MINIMAL_HUD_NO_ORB, value).apply()

    /**
     * Execution engine mode:
     * - "AUTO" (default): Uses Gemini Live, and automatically switches to Smart Turn (on-device voice
     *   + Gemini Flash/Flash-Lite REST, 0 idle burn, 250K TPM) if Live hits its free-tier quota!
     * - "SMART_TURN": Max Free Quota mode — skips Live WebSocket completely; 0 idle token burn.
     * - "LIVE_ONLY": Classic Gemini Live WebSocket only.
     */
    var engineMode: String
        get() = prefs.getString(KEY_ENGINE_MODE, DEFAULT_ENGINE_MODE)?.trim().orEmpty()
            .ifEmpty { DEFAULT_ENGINE_MODE }
        set(value) = prefs.edit().putString(KEY_ENGINE_MODE, value.trim().ifEmpty { DEFAULT_ENGINE_MODE }).apply()

    /**
     * Optional free backup OpenAI-compatible provider (e.g., OpenRouter `:free` or Groq) used
     * automatically if all Gemini free-tier models hit quota.
     */
    var backupApiKey: String
        get() {
            val raw = prefs.getString(KEY_BACKUP_API_KEY, "")?.trim().orEmpty()
            if (raw.isEmpty()) return ""
            val plain = DeviceCrypto.decryptPref(raw).trim()
            if (plain.isNotEmpty() && !DeviceCrypto.isEncrypted(raw)) {
                prefs.edit().putString(KEY_BACKUP_API_KEY, DeviceCrypto.encryptPref(plain)).apply()
            }
            return plain
        }
        set(value) {
            val clean = value.trim()
            prefs.edit().putString(KEY_BACKUP_API_KEY, if (clean.isEmpty()) "" else DeviceCrypto.encryptPref(clean)).apply()
        }

    var backupBaseUrl: String
        get() = prefs.getString(KEY_BACKUP_BASE_URL, DEFAULT_BACKUP_BASE_URL)?.trim().orEmpty()
            .ifEmpty { DEFAULT_BACKUP_BASE_URL }
        set(value) = prefs.edit().putString(KEY_BACKUP_BASE_URL, value.trim().ifEmpty { DEFAULT_BACKUP_BASE_URL }).apply()

    var backupModelId: String
        get() = prefs.getString(KEY_BACKUP_MODEL_ID, DEFAULT_BACKUP_MODEL_ID)?.trim().orEmpty()
            .ifEmpty { DEFAULT_BACKUP_MODEL_ID }
        set(value) = prefs.edit().putString(KEY_BACKUP_MODEL_ID, value.trim().ifEmpty { DEFAULT_BACKUP_MODEL_ID }).apply()

    companion object {
        private const val PREFS_NAME = "airdive_prefs"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL_ID = "model_id"
        private const val KEY_VOICE_NAME = "voice_name"
        private const val KEY_THINKING_LEVEL = "thinking_level"
        private const val KEY_FRAME_INTERVAL_MS = "frame_interval_ms"
        private const val KEY_SAFETY_CONFIRM = "safety_confirm"
        private const val KEY_ALLOW_ALL_COMMANDS = "allow_all_commands"
        private const val KEY_SHOW_ANNOTATIONS = "show_annotations"
        private const val KEY_SPOKEN_REPLIES = "spoken_replies_enabled"
        private const val KEY_MINIMAL_HUD_NO_ORB = "minimal_hud_no_orb"
        private const val KEY_ENGINE_MODE = "engine_mode"
        private const val KEY_BACKUP_API_KEY = "backup_api_key"
        private const val KEY_BACKUP_BASE_URL = "backup_base_url"
        private const val KEY_BACKUP_MODEL_ID = "backup_model_id"

        const val ENGINE_AUTO = "AUTO"
        const val ENGINE_SMART_TURN = "SMART_TURN"
        const val ENGINE_LIVE_ONLY = "LIVE_ONLY"

        const val DEFAULT_ENGINE_MODE = ENGINE_AUTO
        // gemini-4-live is Stable GA on BOTH Free and Paid API keys (gemini-live-1 requires Paid tier)
        const val DEFAULT_MODEL_ID = "gemini-4-live"
        const val DEFAULT_VOICE = "Aoede"
        // MINIMAL uses Gemini Live's fast direct path (~0.4s latency) without multi-second background thinking lag
        const val DEFAULT_THINKING_LEVEL = "MINIMAL"
        const val DEFAULT_FRAME_INTERVAL_MS = 3500L

        const val DEFAULT_BACKUP_BASE_URL = "https://openrouter.ai/api/v1/chat/completions"
        const val DEFAULT_BACKUP_MODEL_ID = "google/gemma-4-31b-it:free"

        val PRESET_MODELS = listOf(
            "gemini-4-live",
            "gemini-live-1",
            "gemini-3.8-live"
        )

        val PRESET_VOICES = listOf(
            "Aoede",
            "Puck",
            "Charon",
            "Kore",
            "Fenrir",
            "Zephyr"
        )

        val THINKING_LEVELS = listOf(
            "MINIMAL",
            "LOW",
            "MEDIUM"
        )
    }
}
