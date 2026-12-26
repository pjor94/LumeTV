package it.lumetv.core

import java.util.Locale

/** Interpret only explicit attributes and unambiguous title markers. Never change identity. */
internal object VodCatalogFields {
    private val bracket = Regex("""(?:\((\d{4})\)|\[(\d{4})])""")
    private val resolution = Regex("""(?i)(?<![\p{L}\p{N}])(2160p?|4k|uhd|1080p?|fhd|720p?|hd|576p?|480p?|sd)(?![\p{L}\p{N}])""")
    private val languageCode = Regex("[a-z]{2,3}")
    private val imdb = Regex("tt[0-9]{7,10}")

    fun year(title: String, vararg fields: String?): Int? {
        var result: Int? = null
        for (field in fields) {
            val value = field?.trim()?.toIntOrNull()?.takeIf { it in 1888..2100 } ?: continue
            if (result != null && result != value) return null
            result = value
        }
        if ('(' in title || '[' in title) for (match in bracket.findAll(title)) {
            val value = match.value.substring(1,5).toInt()
            if (value !in 1888..2100 || title.trim() == match.value) continue
            if (result != null && result != value) return null
            result = value
        }
        return result
    }

    fun quality(raw: String, title: String): String {
        val token = resolution.find(raw) ?: resolution.findAll(title).firstOrNull { !it.value.last().isDigit() } ?: return ""
        return when (token.value.lowercase(Locale.ROOT).removeSuffix("p")) {
            "2160", "4k", "uhd" -> "4K"
            "1080", "fhd" -> "FHD"
            "720", "hd" -> "HD"
            else -> "SD"
        }
    }

    fun language(raw: String): String = when (val code = raw.lowercase(Locale.ROOT).substringBefore('-').substringBefore('_').trim()) {
        "ita", "italiano", "italian" -> "it"
        "eng", "inglese", "english" -> "en"
        "fra", "fre", "francese", "french" -> "fr"
        "spa", "spagnolo", "spanish" -> "es"
        "deu", "ger", "tedesco", "german" -> "de"
        "por", "portoghese", "portuguese" -> "pt"
        else -> code.takeIf(languageCode::matches).orEmpty()
    }

    fun edition(kind: VodKind, tmdb: Int?, imdbId: String): String = when {
        kind != VodKind.MOVIE -> ""
        tmdb != null -> "tmdb:$tmdb"
        imdb.matches(imdbId) -> "imdb:$imdbId"
        else -> ""
    }
}
