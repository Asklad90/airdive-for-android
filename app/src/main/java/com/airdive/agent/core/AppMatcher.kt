package com.airdive.agent.core

/**
 * Pure-Kotlin app-name resolver so `open_app("Google Drive")`, `open_app("My Files")`,
 * `open_app("Play Store")`, etc. match installed launcher apps reliably.
 */
object AppMatcher {

    data class InstalledApp(
        val label: String,
        val packageName: String
    )

    private val STRIP_PREFIXES = listOf("google ", "samsung ", "my ", "android ")

    private val KNOWN_PACKAGE_ALIASES: Map<String, List<String>> = mapOf(
        "drive" to listOf("com.google.android.apps.docs"),
        "google drive" to listOf("com.google.android.apps.docs"),
        "docs" to listOf("com.google.android.apps.docs.editors.docs"),
        "sheets" to listOf("com.google.android.apps.docs.editors.sheets"),
        "slides" to listOf("com.google.android.apps.docs.editors.slides"),
        "files" to listOf(
            "com.google.android.apps.nbu.files",
            "com.sec.android.app.myfiles",
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.mi.android.globalfileexplorer",
            "com.coloros.filemanager"
        ),
        "my files" to listOf(
            "com.sec.android.app.myfiles",
            "com.google.android.apps.nbu.files",
            "com.android.documentsui",
            "com.google.android.documentsui"
        ),
        "file manager" to listOf(
            "com.google.android.apps.nbu.files",
            "com.sec.android.app.myfiles",
            "com.android.documentsui",
            "com.google.android.documentsui"
        ),
        "play store" to listOf("com.android.vending"),
        "google play" to listOf("com.android.vending"),
        "gmail" to listOf("com.google.android.gm"),
        "youtube" to listOf("com.google.android.youtube"),
        "chrome" to listOf("com.android.chrome"),
        "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "maps" to listOf("com.google.android.apps.maps"),
        "photos" to listOf("com.google.android.apps.photos"),
        "settings" to listOf("com.android.settings")
    )

    fun findBestMatch(query: String, apps: List<InstalledApp>): InstalledApp? {
        val q = query.trim().lowercase()
        if (q.isEmpty() || apps.isEmpty()) return null

        val stripped = stripBrandPrefix(q)
        val compactQ = q.replace(" ", "")
        val compactStripped = stripped.replace(" ", "")

        // 1. Exact label or package match
        apps.firstOrNull { app ->
            val lbl = app.label.trim().lowercase()
            val pkg = app.packageName.lowercase()
            lbl == q || pkg == q || (stripped != q && lbl == stripped)
        }?.let { return it }

        // 2. Known Android package aliases (e.g. "Google Drive" -> com.google.android.apps.docs)
        val aliasPkgs = KNOWN_PACKAGE_ALIASES[q] ?: KNOWN_PACKAGE_ALIASES[stripped]
        if (aliasPkgs != null) {
            for (pkg in aliasPkgs) {
                apps.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }?.let { return it }
            }
        }

        // 3. Prefix match on label
        apps.firstOrNull { app ->
            val lbl = app.label.trim().lowercase()
            lbl.startsWith(q) || (stripped.length >= 3 && lbl.startsWith(stripped))
        }?.let { return it }

        // 4. Label contains query, or package contains compact query
        apps.firstOrNull { app ->
            val lbl = app.label.trim().lowercase()
            val pkg = app.packageName.lowercase()
            lbl.contains(q) ||
                (stripped.length >= 3 && lbl.contains(stripped)) ||
                pkg.contains(compactQ) ||
                (compactStripped.length >= 4 && pkg.contains(compactStripped))
        }?.let { return it }

        // 5. Bidirectional containment: query contains app label (e.g. "open google drive" -> "Drive")
        return apps
            .filter { app ->
                val lbl = app.label.trim().lowercase()
                lbl.length >= 4 && q.contains(lbl)
            }
            .maxByOrNull { it.label.length }
    }

    private fun stripBrandPrefix(q: String): String {
        for (prefix in STRIP_PREFIXES) {
            if (q.startsWith(prefix) && q.length > prefix.length + 2) {
                return q.removePrefix(prefix).trim()
            }
        }
        return q
    }
}
