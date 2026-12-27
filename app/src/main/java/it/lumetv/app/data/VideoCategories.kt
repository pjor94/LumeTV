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
    return if (q.usesHistory || online)
        "g.position IN (SELECT m.position FROM ${from("main", source)} WHERE ${conditions("main", source)})"
    else conditions("main", source, position = "g.position")
}

internal fun PersonalPlaylistStore.videoCategories(
    sources: List<VideoSource>, query: VideoQuery, genres: Boolean, watch: File,
    favorites: Set<String>, savedSeries: Set<String>, signal: CancellationSignal,
    rememberKind: (VodKind, List<VideoCategory>) -> Unit = { _, _ -> }
): List<VideoCategory> {
    // All constraints except the one currently being replaced apply to every alternative.
    val q = when {
        genres -> query.copy(genre = null)
        query.shelf == VideoShelf.ARRIVALS -> query.copy(group = null, groupAliases = emptyList(), shelf = VideoShelf.ALL, kind = VodKind.MOVIE)
        else -> query.copy(group = null, groupAliases = emptyList())
    }
    val fast = !genres && !q.filtersYear && VideoFilter(q,sources).static && q.series == null
    fun open(source: VideoSource, read: (SQLiteDatabase, VideoFilter) -> Unit) {
        signal.throwIfCanceled()
        SQLiteDatabase.openDatabase(file(source.id).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            if (!fast) db.execSQL("PRAGMA temp_store=FILE")
            val filter = VideoFilter(q, listOf(source), facets = genres)
            db.prepareVideoSelection(filter,watch,favorites,savedSeries,signal)
            read(db, filter)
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
            val table = when {
                genres && filter.online -> db.genresWithOnlineFacts(source,signal)
                genres -> "video_genre_items g"
                else -> "record_groups g NOT INDEXED"
            }
            val name = if (genres) "g.genre" else "g.group_name"
            "SELECT $name,m.kind,${filter.count} FROM $table CROSS JOIN video_items m ON g.position=m.position " +
                "WHERE ${filter.categoryConditions(source)} GROUP BY $name,m.kind"
        }
        db.rawQuery(sql, filter.args.toTypedArray(), signal).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0)
                if (name.isNotBlank() && (genres || source.allowedGroups == null || name in source.allowedGroups)) slices += CategorySlice(source.id, name, cursor.getString(1), cursor.getInt(2))
            }
        }
    }

    // A single, unambiguous entry per name needs no alias merging or overlap query.
    // Share the sorted home choices with Film/Serie instead of reopening the same database.
    // A mixed category or technical prefix still takes the full reconciliation path below.
    if (fast && sources.size == 1 && slices.none { it.name.startsWith("VOD · ") }) {
        if (q.kind != null) return slices.map { it.single() }.sortedWith(alphabetical)
        if (slices.size <= 3000 && query.shelf == VideoShelf.ALL) {
            val kinds = slices.associate { it.name to it.kind }
            if (kinds.size == slices.size) {
                val choices = slices.map { it.single() }.sortedWith(alphabetical)
                for (kind in listOf(VodKind.MOVIE, VodKind.EPISODE)) {
                    rememberKind(kind, choices.filter { kinds[it.name] == kind.name })
                }
                return choices
            }
        }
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
        // Keep per-source origin counts. Shared movie editions are reconciled after merging names.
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
                val kind = q.kind?.let { " AND t.kind=${source.index.titleKind(it)}" }.orEmpty()
                // Single films omit the repeated ID in v7. Their unique integer
                // positions cannot collide with text keys for series and versions.
                "SELECT a.category,COUNT(DISTINCT COALESCE(t.display_key,t.position)) FROM merged a CROSS JOIN video_groups g ON g.name=a.name " +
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
    editionOverlaps(sources,q,genres,categories,watch,favorites,savedSeries,signal) {id,n->
        val index=id.toInt()
        categories[index]=categories[index].copy(count=categories[index].count-n)
    }
    categories.sortWith(alphabetical)
    return categories
}

/** Enrich only attributed titles. Avoid turning a metadata cache hit into a network request. */
private fun SQLiteDatabase.genresWithOnlineFacts(source:VideoSource,signal:CancellationSignal,schema:String="main"):String {
    execSQL("CREATE TEMP TABLE online_genre_$schema(genre TEXT COLLATE NOCASE,position INTEGER,PRIMARY KEY(genre,position)) WITHOUT ROWID")
    for ((prefix,column) in listOf("i:" to "id","s:" to "series_key")) {
        compileStatement("INSERT OR IGNORE INTO online_genre_$schema SELECT ?,position FROM $schema.video_metadata WHERE $column=?").use {insert->
            for ((key,fact) in source.facts) if(key.startsWith(prefix)) {
                signal.throwIfCanceled()
                insert.bindString(2,key.drop(2))
                for (genre in fact.genres) {
                    insert.bindString(1,genre)
                    insert.executeInsert()
                }
            }
        }
    }
    return "(SELECT genre,position FROM $schema.video_genre_items UNION SELECT genre,position FROM online_genre_$schema) g"
}

internal enum class VideoFacet { YEAR, LANGUAGE, QUALITY }

internal fun PersonalPlaylistStore.videoOptions(
    sources:List<VideoSource>, query:VideoQuery, facet:VideoFacet, watch:File,
    favorites:Set<String>, savedSeries:Set<String>,signal:CancellationSignal
):Map<String,Int> {
    val result=mutableMapOf<String,Int>()
    for(source in sources) {
        signal.throwIfCanceled()
        val filter=VideoFilter(query.copy(order=VideoOrder.PLAYLIST),listOf(source),facets=facet==VideoFacet.YEAR)
        SQLiteDatabase.openDatabase(file(source.id).path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
            db.prepareVideoSelection(filter,watch,favorites,savedSeries,signal)
            val sql=if(facet==VideoFacet.YEAR && filter.static) {
                "SELECT t.catalog_year,COUNT(*) FROM video_titles t INDEXED BY video_title_year WHERE "+
                    filter.titleConditions("main",source)+" GROUP BY t.catalog_year"
            } else {
                val column=when(facet){
                    VideoFacet.YEAR->filter.year
                    VideoFacet.QUALITY->"m.quality"
                    VideoFacet.LANGUAGE->"m.language"
                }
                val from=filter.from("main",source)
                val where=filter.conditions("main",source)
                if(facet==VideoFacet.YEAR)"SELECT $column,${filter.count} FROM $from WHERE $where GROUP BY $column"
                else "SELECT DISTINCT $column,1 FROM $from WHERE $where AND $column<>''"
            }
            db.rawQuery(sql,filter.args.toTypedArray(),signal).use {c->while(c.moveToNext()) {
                val key=c.getString(0).orEmpty()
                result[key]=result.getOrDefault(key,0)+c.getInt(1)
            }}
        }
    }
    if(facet==VideoFacet.YEAR)editionOverlaps(sources,query,false,null,watch,favorites,savedSeries,signal) {year,n->
        result[year]=result.getValue(year)-n
    }
    return result
}

/** Only sources with explicit edition IDs can overlap. Count each provider once for
 * every edition in a facet, even when a provider labels it with several aliases.
 * No list of movie IDs is retained on the application heap. */
private fun PersonalPlaylistStore.editionOverlaps(
    sources:List<VideoSource>, query:VideoQuery, genres:Boolean, categories:List<VideoCategory>?,
    watch:File, favorites:Set<String>, savedSeries:Set<String>, signal:CancellationSignal,
    subtract:(String,Int)->Unit
) {
    val identified=sources.filter {it.index.versions}
    if(identified.size<2 || categories?.none {entry->entry.origins.map {it.source}.distinct().size>1}==true)return
    val filter=VideoFilter(query.copy(order=VideoOrder.PLAYLIST),identified,facets=genres || categories==null)
    if(!filter.versions)return
    SQLiteDatabase.openDatabase(file(identified.first().id).path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
        db.execSQL("PRAGMA temp_store=FILE")
        val schemas=identified.mapIndexed {index,source->if(index==0)"main" else "video$index".also {
            db.execSQL("ATTACH DATABASE ? AS $it",arrayOf(file(source.id).path))
        }}
        db.prepareVideoSelection(filter,watch,favorites,savedSeries,signal,schemas)
        if(categories!=null) {
            val collation=if(genres)"NOCASE" else "BINARY"
            db.execSQL("CREATE TEMP TABLE labels(source TEXT,name TEXT COLLATE $collation,facet INTEGER,PRIMARY KEY(source,name)) WITHOUT ROWID")
            db.compileStatement("INSERT OR IGNORE INTO labels VALUES(?,?,?)").use {insert->
                categories.forEachIndexed {index,entry->
                    if(entry.origins.size<2)return@forEachIndexed
                    signal.throwIfCanceled()
                    insert.bindLong(3,index.toLong())
                    for(origin in entry.origins) {
                        insert.bindString(1,origin.source)
                        insert.bindString(2,origin.name)
                        insert.executeInsert()
                    }
                }
            }
        }
        val union=identified.mapIndexed {index,source->
            val schema=schemas[index]
            val where=filter.conditions(schema,source)
            val from=filter.from(schema,source)
            val field=if(categories==null)"COALESCE(CAST(${filter.year} AS TEXT),'')" else "l.facet"
            val join=if(categories==null)"" else {
                val table=when {
                    genres && filter.online -> db.genresWithOnlineFacts(source,signal,schema)
                    genres -> "$schema.video_genre_items g"
                    else -> "$schema.record_groups g"
                }
                val name=if(genres)"g.genre" else "g.group_name"
                " JOIN $table ON g.position=m.position JOIN labels l ON l.source='${source.id}' AND l.name=$name"
            }
            "SELECT DISTINCT $field AS facet,m.version_key AS edition FROM $from$join WHERE m.version_key IS NOT NULL AND $where"
        }.joinToString(" UNION ALL ")
        val sql="""SELECT facet,SUM(n-1) FROM
            (SELECT facet,edition,COUNT(*) AS n FROM ($union) GROUP BY facet,edition HAVING COUNT(*)>1)
            GROUP BY facet"""
        db.rawQuery(sql,filter.args.toTypedArray(),signal).use {c->while(c.moveToNext())subtract(c.getString(0),c.getInt(1))}
    }
}
