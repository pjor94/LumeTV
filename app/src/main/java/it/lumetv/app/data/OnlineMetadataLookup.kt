package it.lumetv.app.data

import android.content.SharedPreferences
import it.lumetv.core.VodLookupQuery
import it.lumetv.core.VodTitleMatcher
import java.security.MessageDigest

/** Only the public query goes to TMDB. Per-edition corrections live in the active profile. */
internal class OnlineMetadataLookup private constructor(
    val query: VodLookupQuery,
    private val keys: List<String>
) {
    // Keep public cache rows out of playlist namespaces and backup associations. Explicit choices
    // use a separate details key so they never replace the automatic result for a namesake.
    fun cacheKey(choice: Int?): VideoLookup {
        val key = if (choice == null) "query/${query.fingerprint}" else "details/${query.type.name}/$choice"
        return VideoLookup("@online-tmdb", key, 0L, query)
    }

    fun choice(prefs: SharedPreferences): Int? = choice(keys, prefs)

    fun match(store: VideoMetadataStore, choice: Int?): VideoStoredMatch? {
        if (choice == null) return store.match(cacheKey(null))
        return VideoStoredMatch(choice.takeIf { it > 0 }, emptyList(), true, choice == EXCLUDED, Long.MAX_VALUE)
    }

    fun choose(prefs: SharedPreferences, id: Int?) {
        val editor = prefs.edit()
        keys.forEach { editor.putInt(it, id ?: EXCLUDED) }
        editor.apply()
    }

    companion object {
        const val PREFIX = "online.tmdb."
        private const val EXCLUDED = 0
        private const val CONFLICT = -1
        private val privateData = Regex(
            """(?i)(://|www\.|\S+@\S+|[?&][\w.-]+=|\bbearer\s+|\b(?:token|secret|password|authorization|username|api[_-]?key)\s*[:=]|(?:^|\s)[\w.-]+\.(?:com|org|net|tv|it|io)\b)"""
        )

        fun safeTitle(value: String): String? {
            if (value.length > 300 || value.any(Char::isISOControl) || privateData.containsMatchIn(value)) return null
            return VodTitleMatcher.clean(value).takeIf { VodTitleMatcher.fold(it).isNotBlank() }
        }

        fun from(title: OnlineTitle): OnlineMetadataLookup? {
            if (!title.validEntry()) return null
            val name = safeTitle(title.title) ?: return null
            val query = VodLookupQuery(name, title.type, title.year?.takeIf { it in 1888..2100 },
                tmdbId = title.id.takeIf { it > 0 })
            return OnlineMetadataLookup(query, references(title, query.fingerprint))
        }

        /** The index has already validated and folded the query at publication time. */
        fun choice(title: OnlineTitle, fingerprint: String, prefs: SharedPreferences): Int? =
            choice(references(title, fingerprint), prefs)

        private fun choice(keys: List<String>, prefs: SharedPreferences): Int? {
            val values = keys.mapNotNull { key -> prefs.getInt(key, -1).takeIf { it >= 0 } }.distinct()
            return when {
                values.isEmpty() -> null
                EXCLUDED in values -> EXCLUDED
                else -> values.singleOrNull() ?: CONFLICT
            }
        }

        private fun references(title: OnlineTitle, fingerprint: String) =
            title.sources.map { source ->
                // Native IDs can be reused. Include the query fingerprint as well as type and provider.
                val ref = title.nativeIds[source] ?: title.officialUrl ?: title.id.toString()
                val bytes = "${source.name}|$ref|$fingerprint".toByteArray()
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                PREFIX + android.util.Base64.encodeToString(hash, android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)
            }
    }
}
