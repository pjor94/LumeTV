package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import it.lumetv.core.VodKind
import it.lumetv.core.VodTitleMatcher
import java.util.Locale

/** Search is local. The original title, playlist ID and playback target are never changed. */
internal class VideoSearch private constructor(
    private val raw: String,
    private val text: String,
    private val year: Int?,
    private val season: Int?,
    private val episode: Int?
) {
    val specificEpisode get() = episode != null
    private val tokens = text.split(' ').filter(String::isNotBlank).distinct()

    fun conditions(bind: (String) -> String): List<String> = buildList {
        if (specificEpisode) {
            add("m.kind='EPISODE'")
            add("m.season=CAST(${bind(season.toString())} AS INTEGER)")
            add("m.episode=CAST(${bind(episode.toString())} AS INTEGER)")
        }
        if (year != null) {
            // A year in the title may itself be part of the name (e.g. Blade Runner 2049).
            add("(m.year=CAST(${bind(year.toString())} AS INTEGER) OR instr(m.search_key,${bind("| ${fold(raw)} |")})>0)")
        }
        if (tokens.isEmpty() && !specificEpisode && year == null) {
            // Literal punctuation is not a wildcard, nor an empty query.
            add("(instr(m.title,${bind(raw)})>0 OR instr(m.series_title,${bind(raw)})>0)")
        }
        for (word in tokens) {
            // Keep a number such as '0' from matching the middle of every S01E01 code.
            val token = if (tokens.size > 1 && word.all(Char::isDigit)) " $word" else word
            add("instr(m.search_key,${bind(token)})>0")
        }
    }

    /** Smaller numbers sort first, with the original playlist order as the stable final tie. */
    fun rank(bind: (String) -> String): String {
        if (tokens.isEmpty()) return "0"
        fun contains(value: String) = "instr(m.search_key,${bind(value)})>0"
        val words = tokens.joinToString(" AND ") { contains(" $it ") }
        val prefixes = tokens.joinToString(" AND ") { contains(" $it") }
        return "CASE WHEN ${contains("| $text |")} THEN 0 WHEN ${contains("| $text")} THEN 1 " +
            "WHEN $words THEN 2 WHEN $prefixes THEN 3 ELSE 4 END"
    }

    companion object {
        private val episodePattern = Regex("""\b(?:s\s*(\d{1,2})\s*e\s*(\d{1,3})|(\d{1,2})\s*x\s*(\d{1,3}))\b""")

        fun parse(input: String): VideoSearch? {
            val raw = input.trim().take(300)
            if (raw.isBlank()) return null
            val normalized = fold(raw)
            val match = episodePattern.find(normalized)
            val season = match?.let { it.groupValues[1].ifBlank { it.groupValues[3] }.toInt() }
            val episode = match?.let { it.groupValues[2].ifBlank { it.groupValues[4] }.toInt() }
            val words = (match?.let { normalized.removeRange(it.range) } ?: normalized)
                .split(' ').filter(String::isNotBlank).toMutableList()
            val year = if (words.size > 1) words.lastOrNull { it.length == 4 && (it.toIntOrNull() ?: 0) in 1888..2100 } else null
            if (year != null) words.removeAt(words.lastIndexOf(year))
            return VideoSearch(raw, words.joinToString(" "), year?.toInt(), season, episode)
        }

        // Common plain provider names need neither Unicode decomposition nor alias cleaning.
        private fun plain(value: String) = value.isNotEmpty() && value.first() != ' ' && value.last() != ' ' &&
            "  " !in value && value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == ' ' }
        fun fold(value: String) = if (plain(value)) value.lowercase(Locale.ROOT) else VodTitleMatcher.fold(value)

        /** Delimiters cannot occur in a folded title. No per-token table or duplicated display ID. */
        fun index(title: String, series: String): String {
            if (series.isBlank() && plain(title)) return "| ${title.lowercase(Locale.ROOT)} |"
            val keys = linkedSetOf<String>()
            fun alias(value: String) {
                if (value.isBlank()) return
                keys += fold(value)
                if ('|' in value || '(' in value || '[' in value) {
                    val cleaned = VodTitleMatcher.clean(value)
                    if (cleaned.isNotBlank() && cleaned != value) keys += fold(cleaned)
                }
            }
            alias(title)
            alias(series)
            return keys.joinToString(" | ", "| ", " |")
        }
    }
}

/** Shared predicates keep the title results, category counts and favorite badges in sync. */
internal class VideoFilter(query: VideoQuery) {
    val q = if (query.shelf == VideoShelf.ARRIVALS)
        query.copy(group = VIDEO_ARRIVALS_GROUP, groupAliases = emptyList(), kind = VodKind.MOVIE)
    else query
    private val search = VideoSearch.parse(q.text)
    val collapsed = q.collapseSeries && q.shelf != VideoShelf.CONTINUE && search?.specificEpisode != true
    val groupsSeries = collapsed && (q.kind == null || q.kind == VodKind.EPISODE)
    // The integer primary key and a series' text key cannot collide in SQLite GROUP BY.
    // Avoid copying long playlist IDs into the temporary sort for broad searches.
    val itemKey = if (groupsSeries) "CASE WHEN m.series_key='' THEN m.position ELSE m.series_key END" else "m.position"
    val count = if (groupsSeries) "COUNT(DISTINCT $itemKey)" else "COUNT(*)"
    val static = collapsed && search == null && q.id == null && q.season == null && q.genre == null &&
        q.groupAliases.isEmpty() && q.shelf != VideoShelf.SAVED && q.shelf != VideoShelf.ADDED
    val ranked = search != null && q.order == VideoOrder.PLAYLIST && q.series == null
    val args = mutableListOf<String>()
    private val indices = mutableMapOf<String,String>()

    // Keep parameters shared between sources and between the WHERE and ORDER BY expressions.
    fun bind(value: String) = indices.getOrPut(value) { args.add(value); "?${args.size}" }
    fun rank() = if (ranked) search!!.rank(::bind) else "0"

    fun conditions(schema: String, source: VideoSource, saved: Boolean = true, position: String = "m.position"): String = buildList {
        if (source.scope == 0) add("m.content='VOD'")
        q.id?.let { add("m.id=${bind(it)}") }
        q.group?.let {
            val names = (listOf(it) + q.groupAliases).distinct().joinToString(",") { name -> bind(name) }
            add("$position IN (SELECT position FROM $schema.record_groups WHERE group_name IN ($names))")
        }
        q.genre?.let { add("$position IN (SELECT position FROM $schema.video_genre_items WHERE genre=${bind(it)})") }
        search?.let { addAll(it.conditions(::bind)) }
        q.kind?.let { add("m.kind=${bind(it.name)}") }
        q.series?.let { add("m.series_key=${bind(it)}") }
        q.season?.let { add("COALESCE(m.season,0)=CAST(${bind(it.toString())} AS INTEGER)") }
        when (q.shelf) {
            VideoShelf.ADDED -> add("m.added>0")
            VideoShelf.CONTINUE -> add("w.position>=5000 AND w.completed=0 AND w.hidden=0")
            VideoShelf.SAVED -> if (saved) add("$position IN (SELECT position FROM $schema.video_metadata WHERE id IN (SELECT id FROM favorites) " +
                "UNION SELECT position FROM $schema.video_metadata WHERE series_key IN (SELECT series FROM saved_series WHERE source='${source.id}'))")
            else -> Unit
        }
    }.joinToString(" AND ").ifBlank { "1" }

    fun from(schema: String, source: VideoSource): String = if (q.shelf == VideoShelf.CONTINUE)
        "history.watch w JOIN $schema.video_items m ON m.id=w.channel AND w.source='${source.id}' AND w.mode='VOD' AND w.event=''"
    else "$schema.video_items m"
}

internal fun SQLiteDatabase.prepareVideoFavorites(
    favorites: Set<String>, savedSeries: Set<String>, savedMode: Boolean, signal: CancellationSignal
) {
    if (savedMode || favorites.isNotEmpty()) {
        execSQL("CREATE TEMP TABLE favorites(id TEXT PRIMARY KEY)")
        compileStatement("INSERT OR IGNORE INTO favorites VALUES(?)").use { statement ->
            for (id in favorites) {
                signal.throwIfCanceled()
                statement.bindString(1, id)
                statement.executeInsert()
            }
        }
    }
    if (savedMode) {
        execSQL("CREATE TEMP TABLE saved_series(source TEXT NOT NULL,series TEXT NOT NULL,PRIMARY KEY(source,series)) WITHOUT ROWID")
        compileStatement("INSERT OR IGNORE INTO saved_series VALUES(?,?)").use { statement ->
            for (value in savedSeries) {
                signal.throwIfCanceled()
                val separator = value.indexOf(':')
                if (separator <= 0) continue
                statement.bindString(1, value.substring(0, separator))
                statement.bindString(2, value.substring(separator + 1))
                statement.executeInsert()
            }
        }
    }
}
