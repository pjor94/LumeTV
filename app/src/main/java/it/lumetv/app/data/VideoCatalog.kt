package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import it.lumetv.core.VodKind
import org.json.JSONArray
import java.io.File

enum class VideoShelf { ALL, CONTINUE, SAVED, ADDED, ARRIVALS }
enum class VideoOrder { PLAYLIST, TITLE, ADDED }
internal const val VIDEO_ARRIVALS_GROUP = "VOD · Film · Nuovi arrivi"
data class VideoQuery(val source:String?=null,val group:String?=null,val text:String="",val kind:VodKind?=null,
    val shelf:VideoShelf=VideoShelf.ALL,val order:VideoOrder=VideoOrder.PLAYLIST,val series:String?=null,val season:Int?=null,
    val collapseSeries:Boolean=true,val offset:Int=0,val limit:Int=50,val id:String?=null,val details:Boolean=true,
    val genre:String?=null,val groupAliases:List<String> = emptyList())
/** Display-only rows. Artwork references, headers and stream configuration remain private. */
data class VideoItem(val id:String,val source:String,val title:String,val kind:VodKind,val series:String="",val seriesTitle:String="",
    val season:Int?=null,val episode:Int?=null,val year:Int?=null,val duration:Long=0,val description:String="",
    val genres:List<String> = emptyList(),val groups:List<String> = emptyList(),val added:Long=0,
    val position:Long=0,val watchedDuration:Long=0,val completed:Boolean=false,val saved:Boolean=false,val episodes:Int=1,
    val detailsLoaded:Boolean=true,val hiddenFromContinue:Boolean=false,val seriesId:String=series) {
    val isSeries get()=series.isNotBlank()
    val displayTitle get()=if(isSeries)seriesTitle else title
    val resume get()=if(completed || position<5000)0 else position
    val key get()=source+":"+if(isSeries)series else id
}
/** Previews explicitly omit the expensive exact count. Collection pages always have countKnown=true. */
data class VideoPage(val rows:List<VideoItem>,val total:Int,val countKnown:Boolean=true)
internal data class VideoIndexInfo(val allScope:Int)
internal data class VideoSource(val stored:PlaylistStored,val index:VideoIndexInfo) {
    val id get()=stored.source.id
    val scope get()=if(stored.settings.contentOverride==null)0 else index.allScope
}

/** The candidate query stays narrow. Extended metadata is read only for the selected window. */
internal fun PersonalPlaylistStore.videoPage(sources:List<VideoSource>,query:VideoQuery,watch:File,favorites:Set<String>,savedSeries:Set<String>,
    signal:CancellationSignal,knownCount:Int?=null,preview:Boolean=false):VideoPage {
    if(sources.isEmpty())return VideoPage(emptyList(),0,!preview)
    val filter=VideoFilter(query)
    val q=filter.q
    return SQLiteDatabase.openDatabase(file(sources.first().id).path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
        db.execSQL("PRAGMA temp_store=FILE")
        if(q.shelf==VideoShelf.CONTINUE)db.execSQL("ATTACH DATABASE ? AS history",arrayOf(watch.path))
        val schemas=sources.mapIndexed {index,source->if(index==0)"main" else "video$index".also {db.execSQL("ATTACH DATABASE ? AS $it",arrayOf(file(source.id).path))}}
        val collapsed = filter.collapsed
        val saved = q.shelf == VideoShelf.SAVED
        val needsFavorites = saved || filter.groupsSeries
        if (needsFavorites) db.prepareVideoFavorites(favorites, savedSeries, saved, signal)
        val counts = mutableListOf<String>()
        val playlistOrder = !filter.ranked && q.order == VideoOrder.PLAYLIST && q.series == null &&
            q.shelf != VideoShelf.CONTINUE && q.shelf != VideoShelf.ADDED
        // Count and page share the same numbered parameters. Relevance is only needed on the page.
        val conditions = sources.mapIndexed { i, source ->
            val schema = schemas[i]
            if (filter.static) {
                val where = buildList {
                    add("t.scope=${source.scope}")
                    add("t.group_id=(SELECT id FROM $schema.video_groups WHERE name=${filter.bind(q.group.orEmpty())})")
                    q.kind?.let { add("t.kind=${filter.bind(it.name)}") }
                    q.series?.let { add("t.display_key=${filter.bind("s:$it")}") }
                }.joinToString(" AND ")
                counts += "SELECT COUNT(*) AS n FROM $schema.video_titles t WHERE $where"
                where
            } else {
                val where = filter.conditions(schema, source)
                counts += "SELECT ${filter.count} AS n FROM ${filter.from(schema, source)} WHERE $where"
                where
            }
        }
        val total = if (preview) 0 else knownCount ?: VideoPerformance.measure("count") {
            val sql = "SELECT SUM(n) FROM (${counts.joinToString(" UNION ALL ")})"
            db.rawQuery(sql, filter.args.toTypedArray(), signal).use { it.moveToFirst(); it.getInt(0) }
        }
        val rank = filter.rank()
        val limit = q.limit.coerceIn(1, 200)
        val offset = q.offset.coerceAtLeast(0)
        val selects = sources.mapIndexed { i, source ->
            val schema = schemas[i]
            val where = conditions[i]
            val prefix = "SELECT '${source.id}' AS source,"
            if (filter.static) {
                val hint = when {
                    q.series != null -> " INDEXED BY video_title_key"
                    q.order == VideoOrder.TITLE -> " INDEXED BY video_title_title"
                    q.order == VideoOrder.ADDED -> " INDEXED BY video_title_added"
                    q.kind != null -> " INDEXED BY video_title_kind"
                    else -> ""
                }
                val rows = "$prefix t.id,t.position AS first_position,t.episodes,t.sort_title,t.added,0 AS season,0 AS episode,0 AS watched,0 AS relevance " +
                    "FROM $schema.video_titles t$hint WHERE $where"
                // The source is constant in each arm. Bound the work before SQLite merges the arms.
                if (playlistOrder && sources.size > 1)
                    "SELECT * FROM ($rows ORDER BY first_position,id LIMIT ${offset.toLong()+limit})" else rows
            } else {
                val joined = filter.from(schema, source)
                if (filter.groupsSeries) {
                    "$prefix m.id,m.position AS first_position,x.episodes,m.sort_title,m.added,COALESCE(m.season,0) AS season," +
                        "COALESCE(m.episode,0) AS episode,0 AS watched,x.relevance FROM " +
                        "(SELECT MIN(m.position) AS first_position,COUNT(*) AS episodes,MIN($rank) AS relevance FROM $joined " +
                        "WHERE $where GROUP BY ${filter.itemKey}) x JOIN $schema.video_items m ON m.position=x.first_position"
                } else {
                    val watched = if (q.shelf == VideoShelf.CONTINUE) "w.updated" else "0"
                    "$prefix m.id,m.position AS first_position,1 AS episodes,m.title AS sort_title,m.added,COALESCE(m.season,0) AS season," +
                        "COALESCE(m.episode,0) AS episode,$watched AS watched,$rank AS relevance FROM $joined WHERE $where"
                }
            }
        }
        val candidate = selects.joinToString(" UNION ALL ")
        val order = when {
            q.shelf == VideoShelf.CONTINUE -> "watched DESC"
            // Match series playback: numbered episodes first, then extras in playlist order.
            q.series != null && !collapsed -> "CASE WHEN season>0 AND episode>0 THEN 0 ELSE 1 END," +
                "CASE WHEN season>0 AND episode>0 THEN season END,CASE WHEN season>0 AND episode>0 THEN episode END,first_position"
            q.order == VideoOrder.TITLE -> "sort_title COLLATE NOCASE"
            q.shelf == VideoShelf.ADDED || q.order == VideoOrder.ADDED -> "added DESC"
            sources.size == 1 -> "first_position"
            else -> "source,first_position"
        }
        val priority = if (filter.ranked) "relevance," else ""
        val tie = if (sources.size == 1 || order.startsWith("source,")) "id" else "source,id"
        val args = filter.args
        val pointers=VideoPerformance.measure("page") {db.rawQuery("SELECT * FROM ($candidate) ORDER BY $priority$order,$tie LIMIT ? OFFSET ?",(args+limit.toString()+offset.toString()).toTypedArray(),signal).use {c->buildList {
            while(c.moveToNext())add(Triple(c.getString(0),c.getString(1),c.getInt(3)))
        }}}
        val result=VideoPerformance.measure("rows") {
            val loaded=hashMapOf<Pair<String,String>,VideoItem>()
            pointers.groupBy {it.first}.forEach {(source,window)->
                signal.throwIfCanceled();val index=sources.indexOfFirst {it.id==source};val schema=schemas[index]
                val ids=window.map {it.second};val placeholders=ids.joinToString(","){"?"};val episodeCounts=window.associate {it.second to it.third}
                val columns=if(q.details)"d.description,d.genres,m.groups_json" else "'', '[]', '[]'"
                val join=if(q.details)" JOIN $schema.video_metadata d ON d.id=m.id" else ""
                val sourceRows=mutableListOf<VideoItem>()
                db.rawQuery("SELECT m.id,m.title,m.kind,m.series_key,m.series_title,m.season,m.episode,m.year,m.duration,m.added,$columns FROM $schema.video_items m$join WHERE m.id IN ($placeholders)",ids.toTypedArray(),signal).use {c->while(c.moveToNext()) {
                    fun number(i:Int)=if(c.isNull(i))null else c.getInt(i)
                    fun strings(i:Int)=JSONArray(c.getString(i)).let {a->(0 until minOf(a.length(),20)).map {a.getString(it)}}
                    val id=c.getString(0);val series=if(collapsed)c.getString(3) else ""
                    sourceRows+=VideoItem(id,source,c.getString(1),VodKind.valueOf(c.getString(2)),series,c.getString(4),number(5),number(6),number(7),c.getLong(8),c.getString(10),strings(11),strings(12),c.getLong(9),saved=id in favorites || source+":"+c.getString(3) in savedSeries,episodes=episodeCounts.getValue(id),detailsLoaded=q.details,seriesId=c.getString(3))
                }}
                val seriesKeys=sourceRows.map {it.series}.filter(String::isNotBlank).distinct()
                val favoriteSeries=hashSetOf<String>()
                if(favorites.isNotEmpty() && seriesKeys.isNotEmpty()) {
                    val badges = VideoFilter(q)
                    val criteria = badges.conditions(schema, sources[index], saved = false)
                    val keys = seriesKeys.joinToString(",") { badges.bind(it) }
                    val sql = "SELECT DISTINCT m.series_key FROM favorites f CROSS JOIN $schema.video_items m " +
                        "ON m.id=f.id WHERE m.series_key IN ($keys) AND $criteria"
                    db.rawQuery(sql,badges.args.toTypedArray(),signal).use {c->while(c.moveToNext())favoriteSeries+=c.getString(0)}
                }
                sourceRows.forEach {item->loaded[source to item.id]=if(item.series in favoriteSeries)item.copy(saved=true) else item}
            }
            pointers.map {loaded.getValue(it.first to it.second)}
        }
        VideoPage(result,if(preview)result.size else total,!preview)
    }
}
