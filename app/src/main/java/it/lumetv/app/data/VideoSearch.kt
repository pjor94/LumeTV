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

    /** Apply the same title/year and episode syntax to an indexed service offer. A series
     * name alone does not establish that a specific episode is available. */
    fun matchesOnline(title: String, release: Int?, native: String, extra: String,
                      point: RakutenProgress.Entry?): Boolean {
        if (specificEpisode && (point?.seasonNumber != season || point?.episodeNumber != episode)) return false
        if (year != null && release != year && fold(title) != fold(raw)) return false
        if (tokens.isEmpty() && !specificEpisode && year == null) return raw in title
        return tokens.all { it in native || it in extra }
    }

    fun conditions(yearColumn: String, bind: (String) -> String): List<String> = buildList {
        if (specificEpisode) {
            add("m.kind='EPISODE'")
            add("m.season=CAST(${bind(season.toString())} AS INTEGER)")
            add("m.episode=CAST(${bind(episode.toString())} AS INTEGER)")
        }
        if (year != null) {
            // A year in the title may itself be part of the name (e.g. Blade Runner 2049).
            add("($yearColumn=CAST(${bind(year.toString())} AS INTEGER) OR instr(m.search_key,${bind("| ${fold(raw)} |")})>0)")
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
        // The last pipe separates title aliases from unstructured genres and credits.
        // A release year in a literal title still wins over interpreting it as a filter.
        val literal = if (year != null) "WHEN ${contains("| ${fold(raw)} |")} THEN -1 " else ""
        // Avoid substring work for broad fragments and the common leading-title match.
        val metadata = if (text.length<3 || text.none(Char::isLetter)) "" else
            "WHEN instr(m.search_key,${bind("| $text")})=1 THEN 1 " +
            "WHEN instr(substr(m.search_key,instr(m.search_key,${bind(tokens.first())})),'|')=0 THEN 5 "
        return "CASE ${literal}WHEN ${contains("| $text |")} THEN 0 ${metadata}WHEN ${contains("| $text")} THEN 1 " +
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
        fun fold(value: String) = if (value.isEmpty() || plain(value)) value.lowercase(Locale.ROOT) else VodTitleMatcher.fold(value)

        /** Delimiters cannot occur in a folded title. No per-token table or duplicated display ID. */
        fun index(title: String, series: String, genres: List<String> = emptyList(), people: String = ""): String {
            if (series.isBlank() && genres.isEmpty() && people.isEmpty() && plain(title)) return "| ${title.lowercase(Locale.ROOT)} |"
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
            val titleKey = keys.joinToString(" | ", "| ", " |")
            return if (genres.isEmpty() && people.isBlank()) titleKey else
                titleKey + " " + fold(genres.joinToString(" ") + " " + people) + " "
        }
    }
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

internal val VideoQuery.usesFavorites get() = savedOnly || episodeFavoritesOnly || shelf == VideoShelf.SAVED
internal val VideoQuery.ordersSaves get() = usesFavorites && (order==VideoOrder.CUSTOM || order==VideoOrder.SAVED_AT)
internal val VideoQuery.usesHistory get() = shelf == VideoShelf.CONTINUE || shelf == VideoShelf.NEXT ||
    watchState != null || order == VideoOrder.LAST_WATCHED || maxRemainingMinutes != null
internal val VideoQuery.filtersYear get() = unknownYear || yearFrom != null || yearTo != null

/** Only operations requiring enriched data before paging need the full local projection.
 * A normal row, the initial shelves and one-title lookup stay on the playlist index.
 * The detail panel observes the single TMDB association independently. */
internal val VideoQuery.needsCatalogFacts get() =
    text.isNotBlank() || documentaries || genre!=null || person!=null || personId!=null || collectionId!=null || tmdbIds.isNotEmpty() ||
    filtersYear || unknownDuration || minMinutes!=null || maxMinutes!=null || maxRemainingMinutes!=null || minRating!=null ||
    when(order) {
        VideoOrder.YEAR_ASC,VideoOrder.YEAR_DESC,VideoOrder.DURATION_ASC,VideoOrder.DURATION_DESC,
        VideoOrder.POPULARITY,VideoOrder.RATING -> true
        else -> false
    }

/** Shared eligibility and sort columns keep the title results and facet counts in sync. */
internal class VideoFilter(query: VideoQuery, val sources: List<VideoSource> = emptyList(), facets: Boolean = false) {
    val q = when {
        query.episodeFavoritesOnly -> query.copy(shelf=VideoShelf.SAVED, kind=VodKind.EPISODE, collapseSeries=false)
        query.shelf == VideoShelf.ARRIVALS -> query.copy(group=VIDEO_ARRIVALS_GROUP, groupAliases=emptyList(), kind=VodKind.MOVIE)
        else -> query
    }
    private val search = VideoSearch.parse(q.text)
    val collapsed = q.collapseSeries && q.shelf != VideoShelf.CONTINUE && q.shelf != VideoShelf.NEXT &&
        q.versionKey == null && search?.specificEpisode != true
    val groupsSeries = collapsed && (q.kind == null || q.kind == VodKind.EPISODE)
    val versions = collapsed && q.id == null && q.series == null && (q.kind == null || q.kind == VodKind.MOVIE) &&
        sources.any { it.index.versions }
    val grouped = groupsSeries || versions
    private val advancedSort = q.order in listOf(VideoOrder.RATING,VideoOrder.POPULARITY,VideoOrder.DURATION_ASC,VideoOrder.DURATION_DESC)
    val orderYear = q.order == VideoOrder.YEAR_ASC || q.order == VideoOrder.YEAR_DESC
    val online = (facets || q.needsCatalogFacts) && sources.any { it.facts.isNotEmpty() }
    val itemKey = when {
        versions -> "CASE WHEN m.version_key IS NOT NULL THEN m.version_key WHEN m.series_key='' THEN m.position ELSE m.series_key END"
        groupsSeries -> "CASE WHEN m.series_key='' THEN m.position ELSE m.series_key END"
        else -> "m.position"
    }
    val count = if (grouped) "COUNT(DISTINCT $itemKey)" else "COUNT(*)"
    val checkHidden = q.hiddenOnly || (!q.includeHidden && sources.any {it.hidden.isNotEmpty()})
    val static = !checkHidden && collapsed && search == null && q.id == null && q.season == null && q.genre == null && !q.documentaries &&
        q.groupAliases.isEmpty() && !q.usesFavorites && q.shelf != VideoShelf.ADDED && !q.usesHistory &&
        !q.unknownDuration && q.minMinutes == null && q.maxMinutes == null && q.quality == null && q.language == null &&
        q.person == null && q.personId == null && q.collectionId == null && q.tmdbIds.isEmpty() &&
        q.minRating == null && !advancedSort && !online && sources.none { it.allowedGroups != null }
    val ranked = search != null && q.order == VideoOrder.PLAYLIST && q.series == null
    val args = mutableListOf<String>()
    private val indices = mutableMapOf<String,String>()
    fun bind(value: String) = indices.getOrPut(value) { args.add(value); "?${args.size}" }
    fun rank() = if (ranked) search!!.rank(::bind) else "0"
    private val localYear = if (collapsed) "m.catalog_year" else "m.year"
    private val eligibleYear = if (collapsed) "m.kind='MOVIE' OR m.series_key<>''" else "m.kind='MOVIE'"
    val year = if (online) "COALESCE($localYear,CASE WHEN $eligibleYear THEN f.year END)" else localYear
    private val itemDuration = if (online) "COALESCE(NULLIF(m.duration,0),CASE WHEN m.kind='MOVIE' THEN f.duration END,0)" else "m.duration"
    // A series card represents a whole work. An individual episode's runtime is not its duration.
    val duration = if (q.unified && groupsSeries) "CASE WHEN m.series_key<>'' THEN 0 ELSE $itemDuration END" else itemDuration
    val rating = if (online) "COALESCE(m.rating,f.rating)" else "m.rating"
    val popularity = if (online) "COALESCE(m.popularity,f.popularity)" else "m.popularity"
    fun sortTime(source: VideoSource) = when {
        q.ordersSaves -> {
            fun score(field:String)="(SELECT score FROM save_order WHERE key='${source.id}:'||m.$field)"
            if(collapsed)"COALESCE(${score("series_key")},${score("id")},0)"
            else "COALESCE(${score("id")},${score("series_key")},0)"
        }
        q.shelf == VideoShelf.NEXT -> "n.updated"
        q.usesHistory -> "COALESCE(w.updated,0)"
        else -> "0"
    }

    fun yearConditions(column: String): List<String> = buildList {
        if (q.unknownYear) add("$column IS NULL") else {
            q.yearFrom?.let { add("$column>=CAST(${bind(it.toString())} AS INTEGER)") }
            q.yearTo?.let { add("$column<=CAST(${bind(it.toString())} AS INTEGER)") }
        }
    }

    fun titleConditions(schema: String, source: VideoSource): String = buildList {
        add("t.scope=${source.scope}")
        add("t.group_id=(SELECT id FROM $schema.video_groups WHERE name=${bind(q.group.orEmpty())})")
        q.kind?.let { add("t.kind=${source.index.titleKind(it)}") }
        q.series?.let {
            // Keep the predicate literal so SQLite can select the partial video_title_key index.
            add("t.kind=${source.index.titleKind(VodKind.EPISODE)}")
            add("t.display_key=${bind("s:$it")}")
        }
        addAll(yearConditions("t.catalog_year"))
    }.joinToString(" AND ")

    fun conditions(schema: String, source: VideoSource, position: String = "m.position"): String = buildList {
        if (source.scope == 0) add("m.content='VOD'")
        if (source.allowedGroups != null) add("$position IN (SELECT position FROM $schema.record_groups WHERE group_name IN (SELECT name FROM permitted WHERE source='${source.id}'))")
        if (checkHidden) {
            val hidden="(m.id IN (SELECT key FROM hidden_titles WHERE source='${source.id}') OR " +
                "(m.series_key<>'' AND m.series_key IN (SELECT key FROM hidden_titles WHERE source='${source.id}')))"
            add(if(q.hiddenOnly)hidden else "NOT $hidden")
        }
        q.id?.let { add("m.id=${bind(it)}") }
        q.versionKey?.let { add("m.version_key=${bind(it)}") }
        q.group?.let {
            val names = (listOf(it) + q.groupAliases).distinct()
                .filter { name -> source.allowedGroups == null || name in source.allowedGroups }
                .joinToString(",") { name -> bind(name) }
            add(if (names.isEmpty()) "0" else "$position IN (SELECT position FROM $schema.record_groups WHERE group_name IN ($names))")
        }
        if (q.documentaries) {
            // Use categories and genres, never guess from a title containing the word "doc".
            val genres = "$position IN (SELECT position FROM $schema.video_genre_items WHERE genre LIKE 'documentar%')"
            val permitted = if (source.allowedGroups == null) "" else
                " AND group_name IN (SELECT name FROM permitted WHERE source='${source.id}')"
            val groups = "$position IN (SELECT position FROM $schema.record_groups WHERE group_name LIKE '%documentar%'$permitted)"
            val metadata = if (online) " OR f.genres LIKE '%|documentar%'" else ""
            add("($genres OR $groups$metadata)")
        }
        q.genre?.let {
            val collation = if (q.unified) " COLLATE NOCASE" else ""
            val local = "$position IN (SELECT position FROM $schema.video_genre_items WHERE genre=${bind(it)}$collation)"
            add(if (online) "($local OR instr(f.genres,${bind("|"+VideoSearch.fold(it)+"|")})>0)" else local)
        }
        search?.let {
            for (clause in it.conditions(year, ::bind)) {
                if (online && clause.startsWith("instr(m.search_key,")) {
                    add("($clause OR ${clause.replace("m.search_key","f.search_key")})")
                } else add(clause)
            }
        }
        addAll(yearConditions(year))
        if (q.unknownDuration) add("($duration)<=0")
        q.minMinutes?.let { add("$duration>0 AND $duration>=${it.toLong()*60000}") }
        q.maxMinutes?.let { add("$duration>0 AND $duration<=${it.toLong()*60000}") }
        q.maxRemainingMinutes?.let {
            val remaining="(COALESCE(NULLIF(w.duration,0),$duration)-w.position)"
            add("w.position>=5000 AND w.completed=0 AND w.hidden=0 AND $remaining BETWEEN 1 AND ${it.toLong()*60000}")
        }
        q.quality?.let { add("m.quality=${bind(it)} COLLATE NOCASE") }
        q.language?.let { add("m.language=${bind(it)} COLLATE NOCASE") }
        q.minRating?.let { add("$rating>=CAST(${bind(it.toString())} AS REAL)") }
        if(q.person!=null || q.personId!=null) {
            val name=q.person?.let {VideoSearch.fold(it)}?.takeIf {it.isNotBlank()}?.let {bind(it)}
            val local=if(name==null)"0" else "instr(m.people,$name)>0"
            when {
                !online -> add(local)
                q.personId!=null -> add("(instr(f.person_ids,${bind("|${q.personId}|")})>0 OR (COALESCE(f.person_ids,'||')='||' AND $local))")
                else -> add("($local OR instr(f.people,$name)>0)")
            }
        }
        q.collectionId?.let { add(if(online)"f.collection_id=$it" else "0") }
        if(q.tmdbIds.isNotEmpty()) {
            val ids=q.tmdbIds.filter {it>0}.take(30).joinToString(",")
            val column=if(online)"COALESCE(m.tmdb_id,f.tmdb_id)" else "m.tmdb_id"
            add(if(ids.isEmpty())"0" else "$column IN ($ids)")
        }
        when(q.watchState) {
            VideoWatchState.UNWATCHED -> add("COALESCE(w.completed,0)=0 AND COALESCE(w.position,0)<5000")
            VideoWatchState.IN_PROGRESS -> add("w.completed=0 AND w.position>=5000")
            VideoWatchState.WATCHED -> add("w.completed=1")
            null -> Unit
        }
        q.kind?.let { add("m.kind=${bind(it.name)}") }
        q.series?.let { add("m.series_key=${bind(it)}") }
        q.season?.let { add("COALESCE(m.season,0)=CAST(${bind(it.toString())} AS INTEGER)") }
        if (q.usesFavorites) {
            val series = if(q.episodeFavoritesOnly) "" else " UNION SELECT position FROM $schema.video_metadata WHERE series_key IN (SELECT series FROM saved_series WHERE source='${source.id}')"
            add("$position IN (SELECT position FROM $schema.video_metadata WHERE id IN (SELECT id FROM favorites)$series)")
        }
        when(q.shelf) {
            VideoShelf.ADDED -> add("m.added>0")
            VideoShelf.CONTINUE -> add("w.position>=5000 AND w.completed=0 AND w.hidden=0")
            else -> Unit
        }
    }.joinToString(" AND ").ifBlank { "1" }

    fun from(schema:String,source:VideoSource):String {
        val history="w.source='${source.id}' AND w.mode='VOD' AND w.event='' AND w.channel=m.id"
        // A completed film can leave NEXT empty. Drive these lookups from the small
        // history or successor table, never by scanning all videos looking for a match.
        val table=when {
            q.shelf==VideoShelf.NEXT ->
                "next_video n CROSS JOIN $schema.video_items m ON m.id=n.id AND n.source='${source.id}' LEFT JOIN history.watch w ON $history"
            q.shelf==VideoShelf.CONTINUE || q.maxRemainingMinutes!=null || q.watchState==VideoWatchState.WATCHED ||
                    q.watchState==VideoWatchState.IN_PROGRESS -> "history.watch w CROSS JOIN $schema.video_items m ON $history"
            q.usesHistory -> "$schema.video_items m LEFT JOIN history.watch w ON $history"
            else -> "$schema.video_items m"
        }
        return if (!online) table else "$table LEFT JOIN catalog_facts f ON f.source='${source.id}' AND f.local_key=(CASE WHEN m.series_key='' THEN 'i:'||m.id ELSE 's:'||m.series_key END)"
    }
}
