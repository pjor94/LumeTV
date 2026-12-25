package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import it.lumetv.core.VodKind
import java.io.File

data class VideoCategoryOrigin(val source: String, val name: String, val count: Int)

/** Only the raw keys are passed back to SQLite. Labels can be shortened or ambiguous. */
data class VideoCategory(
    val name: String, val label: String, val count: Int,
    val aliases: List<String> = emptyList(), val origins: List<VideoCategoryOrigin> = emptyList()
) {
    internal val sortKey = VideoSearch.fold(label)
    private val searchable = if (aliases.isEmpty() && name == label) sortKey
        else VideoSearch.fold((listOf(label, name) + aliases).distinct().joinToString(" "))

    fun matches(text: String) = matching(text)(this)

    companion object {
        /** Prepare the query once, even when the picker contains thousands of categories. */
        fun matching(text: String): (VideoCategory) -> Boolean {
            val words = VideoSearch.fold(text).split(' ').filter(String::isNotBlank)
            if (words.isEmpty()) return { text.isBlank() || text in it.label || text in it.name || it.aliases.any { a -> text in a } }
            return { category -> words.all { it in category.searchable } }
        }
    }
}

private data class CategorySlice(val source: String, val name: String, val kind: String, val count: Int)
private val alphabetical = compareBy<VideoCategory>({ it.sortKey }, { it.name })

private fun CategorySlice.single(label: String = name) =
    VideoCategory(name, label, count, origins = listOf(VideoCategoryOrigin(source, name, count)))

/** SQLite NOCASE on the genre column only folds ASCII. */
private fun genreKey(name: String) = buildString(name.length) {
    for (c in name) append(if (c in 'A'..'Z') c.lowercaseChar() else c)
}

private fun categoryLabel(name: String) =
    name.removePrefix("VOD · Film · ").removePrefix("VOD · ").ifBlank { name }

private fun VideoFilter.categoryConditions(source: VideoSource): String {
    // Test membership against the facet row before fetching a potentially large metadata row.
    // In Continue, resolve the small indexed watch history once, independently of group order.
    return if (q.shelf == VideoShelf.CONTINUE)
        "g.position IN (SELECT m.position FROM ${from("main", source)} WHERE ${conditions("main", source)})"
    else conditions("main", source, position = "g.position")
}

internal fun PersonalPlaylistStore.videoCategories(
    sources: List<VideoSource>, query: VideoQuery, genres: Boolean, watch: File,
    favorites: Set<String>, savedSeries: Set<String>, signal: CancellationSignal
): List<VideoCategory> {
    // All constraints except the one currently being replaced apply to every alternative.
    val q = when {
        genres -> query.copy(genre = null)
        query.shelf == VideoShelf.ARRIVALS -> query.copy(group = null, groupAliases = emptyList(), shelf = VideoShelf.ALL, kind = VodKind.MOVIE)
        else -> query.copy(group = null, groupAliases = emptyList())
    }
    val fast = !genres && VideoFilter(q).static && q.series == null
    fun open(source: VideoSource, read: (SQLiteDatabase, VideoFilter) -> Unit) {
        signal.throwIfCanceled()
        SQLiteDatabase.openDatabase(file(source.id).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            if (!fast) db.execSQL("PRAGMA temp_store=FILE")
            if (q.shelf == VideoShelf.CONTINUE) db.execSQL("ATTACH DATABASE ? AS history", arrayOf(watch.path))
            if (q.shelf == VideoShelf.SAVED) db.prepareVideoFavorites(favorites, savedSeries, true, signal)
            read(db, VideoFilter(q))
        }
    }

    val slices = mutableListOf<CategorySlice>()
    for (source in sources) open(source) { db, filter ->
        val sql = if (fast) {
            val kind = q.kind?.let { " AND c.kind=${filter.bind(it.name)}" }.orEmpty()
            "SELECT g.name,c.kind,c.n FROM video_group_counts c JOIN video_groups g ON g.id=c.group_id WHERE c.scope=${source.scope}$kind"
        } else {
            // record_groups is populated in playlist order. Scanning the name index instead
            // interleaves random lookups across every group in the metadata table.
            val table = if (genres) "video_genre_items g" else "record_groups g NOT INDEXED"
            val name = if (genres) "g.genre" else "g.group_name"
            "SELECT $name,m.kind,${filter.count} FROM $table CROSS JOIN video_items m ON g.position=m.position " +
                "WHERE ${filter.categoryConditions(source)} GROUP BY $name,m.kind"
        }
        db.rawQuery(sql, filter.args.toTypedArray(), signal).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0)
                if (name.isNotBlank()) slices += CategorySlice(source.id, name, cursor.getString(1), cursor.getInt(2))
            }
        }
    }

    // The usual single-source typed picker already has one row per name. Skip grouping
    // and origin maps entirely if no technical prefixes can collide.
    if (fast && sources.size == 1 && q.kind != null && slices.none { it.name.startsWith("VOD · ") }) {
        return slices.map { it.single() }.sortedWith(alphabetical)
    }

    val categories = ArrayList<VideoCategory>(slices.size)
    val overlaps = mutableMapOf<String, MutableList<Int>>()
    for ((key, group) in slices.groupBy { if (genres) genreKey(it.name) else categoryLabel(it.name) }) {
        signal.throwIfCanceled()
        if (group.size == 1) {
            val entry = group.first()
            categories += entry.single(if (genres) entry.name else key)
            continue
        }
        val byName = group.groupBy { it.name }
        val ambiguous = !genres && byName.size > 1 && (group.any { it.kind != group.first().kind } ||
            (group.first().kind != VodKind.MOVIE.name && byName.keys.any { it.startsWith("VOD · Film · ") }))
        // Sources always retain separate title identities. Only merge safe technical prefixes.
        val parts = if (ambiguous) byName.values else listOf(group)
        for (part in parts) {
            val origins = part.groupBy { it.source to it.name }.map { (id, entries) ->
                VideoCategoryOrigin(id.first, id.second, entries.sumOf { it.count })
            }
            val names = origins.map { it.name }.distinct().sortedWith(compareBy({ it.length }, { it }))
            val primary = names.first()
            val label = if (genres || ambiguous) primary else key
            if (!genres && names.size > 1) {
                for ((source, own) in origins.groupBy { it.source }) {
                    if (own.size > 1) overlaps.getOrPut(source) { mutableListOf() } += categories.size
                }
            }
            categories += VideoCategory(primary, label, origins.sumOf { it.count }, names.drop(1), origins)
        }
    }

    // Only merged groups in the same source can double-count a title. Recount all such
    // unions in one pass per affected source, without materializing title IDs in memory.
    for (source in sources) {
        val id = source.id
        val indices = overlaps[id] ?: continue
        open(source) { db, filter ->
            db.execSQL("CREATE TEMP TABLE merged(name TEXT PRIMARY KEY,category INTEGER NOT NULL) WITHOUT ROWID")
            db.compileStatement("INSERT INTO merged VALUES(?,?)").use { insert ->
                for (index in indices) {
                    signal.throwIfCanceled()
                    insert.bindLong(2, index.toLong())
                    for (origin in categories[index].origins) if (origin.source == id) {
                        insert.bindString(1, origin.name)
                        insert.executeInsert()
                    }
                }
            }
            val sql = if (fast) {
                val kind = q.kind?.let { " AND t.kind=${filter.bind(it.name)}" }.orEmpty()
                "SELECT a.category,COUNT(DISTINCT t.display_key) FROM merged a CROSS JOIN video_groups g ON g.name=a.name " +
                    "CROSS JOIN video_titles t ON t.scope=${source.scope} AND t.group_id=g.id$kind GROUP BY a.category"
            } else {
                "SELECT a.category,COUNT(DISTINCT ${filter.itemKey}) FROM merged a CROSS JOIN record_groups g ON g.group_name=a.name " +
                    "CROSS JOIN video_items m ON g.position=m.position WHERE ${filter.categoryConditions(source)} GROUP BY a.category"
            }
            db.rawQuery(sql, filter.args.toTypedArray(), signal).use { cursor ->
                while (cursor.moveToNext()) {
                    val index = cursor.getInt(0)
                    val entry = categories[index]
                    val summed = entry.origins.sumOf { if (it.source == id) it.count else 0 }
                    categories[index] = entry.copy(count = entry.count - summed + cursor.getInt(1))
                }
            }
        }
    }
    categories.sortWith(alphabetical)
    return categories
}
