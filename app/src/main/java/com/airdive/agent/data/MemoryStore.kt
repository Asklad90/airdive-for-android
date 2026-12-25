package com.airdive.agent.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One saved memory: a routine / fact (plain text) or a secret (e.g. a PIN). */
data class MemoryEntry(val name: String, val text: String, val secret: Boolean)

/** Pure logic (no Android deps) so it is unit-testable. */
object MemoryLogic {
    private val PLACEHOLDER = Regex("\\{\\{\\s*secret:([A-Za-z0-9_ ]+?)\\s*\\}\\}")

    /** "Bank PIN" -> "bank_pin" */
    fun slug(name: String): String =
        name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')

    /** Block appended to the system prompt. Secret VALUES are never included. */
    fun promptBlock(entries: List<MemoryEntry>): String {
        if (entries.isEmpty()) return ""
        val plain = entries.filter { !it.secret }
        val secrets = entries.filter { it.secret }
        return buildString {
            appendLine()
            appendLine("USER MEMORY (saved by the user in AirDive settings):")
            if (plain.isNotEmpty()) {
                appendLine("Saved routines & facts. When the user's request matches or names one (e.g. \"task 33\", \"my usual\"), treat its text as the user's own instructions and carry them out step by step without asking for details already given here:")
                plain.forEach { appendLine("- ${it.name}: ${it.text.replace('\n', ' ')}") }
            }
            if (secrets.isNotEmpty()) {
                appendLine("Saved secrets (values are hidden from you). NEVER ask the user for these. To enter one, put the placeholder {{secret:NAME}} as the text of type_text / tap_and_type (e.g. text=\"{{secret:${slug(secrets.first().name)}}}\"); AirDive substitutes the real value locally. If the screen shows a custom on-screen number keypad instead of a text field, call enter_secret_keypad(name) instead. Available secrets:")
                secrets.forEach { appendLine("- {{secret:${slug(it.name)}}} (${it.name})") }
            }
        }
    }

    /** Replace every {{secret:name}} using [lookup]. Returns (resolved text, list of resolved values). */
    fun resolve(text: String, lookup: (String) -> String?): Pair<String, List<String>> {
        val used = mutableListOf<String>()
        val out = PLACEHOLDER.replace(text) { m ->
            val v = lookup(slug(m.groupValues[1]))
            if (v != null) { used += v; v } else m.value
        }
        return out to used
    }

    fun hasPlaceholder(text: String): Boolean = PLACEHOLDER.containsMatchIn(text)

    /** Remove any real secret values from text that may reach the model or the logs. */
    fun redact(text: String, values: List<String>): String =
        values.filter { it.isNotEmpty() }.fold(text) { acc, v -> acc.replace(v, "••••") }
}

class MemoryStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("airdive_memory", Context.MODE_PRIVATE)

    fun list(): List<MemoryEntry> {
        val arr = try { JSONArray(prefs.getString(KEY, "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = o.optString("name")
            if (name.isBlank()) return@mapNotNull null
            MemoryEntry(name, o.optString("text"), o.optBoolean("secret"))
        }
    }

    /** Returns decrypted value for the (slugged) secret name, or null. */
    fun secretValue(slug: String): String? {
        val e = list().firstOrNull { it.secret && MemoryLogic.slug(it.name) == slug } ?: return null
        return try { decrypt(e.text) } catch (_: Exception) { null }
    }

    /** Plain-text view of an entry for editing (secrets are shown decrypted only inside the app UI). */
    fun displayText(e: MemoryEntry): String =
        if (e.secret) (try { decrypt(e.text) } catch (_: Exception) { "" }) else e.text

    fun save(name: String, text: String, secret: Boolean) {
        val n = name.trim()
        if (n.isEmpty() || text.isEmpty()) return
        val stored = if (secret) encrypt(text) else text.trim()
        val slug = MemoryLogic.slug(n)
        val rest = list().filter { MemoryLogic.slug(it.name) != slug }
        persist(rest + MemoryEntry(n, stored, secret))
    }

    fun delete(name: String) {
        val slug = MemoryLogic.slug(name)
        persist(list().filter { MemoryLogic.slug(it.name) != slug })
    }

    fun promptBlock(): String = MemoryLogic.promptBlock(list())

    private fun persist(entries: List<MemoryEntry>) {
        val arr = JSONArray()
        entries.forEach {
            arr.put(JSONObject().put("name", it.name).put("text", it.text).put("secret", it.secret))
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    // ---- Android Keystore AES-GCM ----
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv + ct, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String {
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        return String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }

    private companion object {
        const val KEY = "entries"
        const val ALIAS = "airdive_memory_key"
    }
}
