package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import it.lumetv.core.VodKind
import it.lumetv.core.VodMetadata
import org.json.JSONObject
import java.io.File

enum class VideoShelf { ALL, CONTINUE, SAVED, ADDED, ARRIVALS, NEXT }
enum class VideoOrder { PLAYLIST, TITLE, ADDED, TITLE_DESC, YEAR_DESC, YEAR_ASC, DURATION_ASC, DURATION_DESC, RATING, POPULARITY, LAST_WATCHED, CUSTOM, SAVED_AT }
enum class VideoWatchState { UNWATCHED, IN_PROGRESS, WATCHED }
data class VideoYearCount(val year: Int?, val count: Int)
internal data class VideoCatalogFact(
    val key: String, val year: Int?, val duration: Long, val rating: Double?, val popularity: Double?,
    val people: List<String>, val genres: List<String>, val tmdbId: Int?,
    val collectionId: Int? = null, val peopleIds: List<Int> = emptyList(), val type: String = ""
)
internal const val VIDEO_ARRIVALS_GROUP = "VOD · Film · Nuovi arrivi"
data class VideoQuery(val source:String?=null,val group:String?=null,val text:String="",val kind:VodKind?=null,
    val shelf:VideoShelf=VideoShelf.ALL,val order:VideoOrder=VideoOrder.PLAYLIST,val series:String?=null,val season:Int?=null,
    val collapseSeries:Boolean=true,val offset:Int=0,val limit:Int=50,val id:String?=null,val details:Boolean=true,
    val genre:String?=null,val groupAliases:List<String> = emptyList(),
    val yearFrom:Int?=null,val yearTo:Int?=null,val unknownYear:Boolean=false,
    val minMinutes:Int?=null,val maxMinutes:Int?=null,val maxRemainingMinutes:Int?=null,
    val quality:String?=null,val language:String?=null,val minRating:Double?=null,
    val watchState:VideoWatchState?=null,val person:String?=null,val versionKey:String?=null,
    val personId:Int?=null,val collectionId:Int?=null,val tmdbIds:List<Int> = emptyList(),
    val savedOnly:Boolean=false,val episodeFavoritesOnly:Boolean=false,val includeHidden:Boolean=false,val hiddenOnly:Boolean=false,
    val documentaries:Boolean=false,val unknownDuration:Boolean=false,val unified:Boolean=false,
    // Optional source bounds are intersections, never fallbacks. An empty set deliberately matches nothing.
    val sources:Set<String>?=null, val services:Set<String>?=null) {
    internal fun allowsList(id:String) = (source==null || source==id) && (sources==null || id in sources)
}
/** Display-only rows. Artwork references, headers and stream configuration remain private. */
data class VideoItem(val id:String,val source:String,val title:String,val kind:VodKind,val series:String="",val seriesTitle:String="",
    val season:Int?=null,val episode:Int?=null,val year:Int?=null,val duration:Long=0,val description:String="",
    val genres:List<String> = emptyList(),val groups:List<String> = emptyList(),val added:Long=0,
    val position:Long=0,val watchedDuration:Long=0,val completed:Boolean=false,val saved:Boolean=false,val episodes:Int=1,
    val detailsLoaded:Boolean=true,val hiddenFromContinue:Boolean=false,val seriesId:String=series,
    val quality:String="",val language:String="",val rating:Double?=null,val popularity:Double?=null,
    val versionKey:String="",val versions:Int=1,val seriesSaved:Boolean=false,val episodeSaved:Boolean=false,
    // Value used by the local ORDER BY for dates and profile-specific ordering, including grouped cards.
    val catalogRank:Long=0) {
    val isSeries get()=series.isNotBlank()
    val displayTitle get()=if(isSeries)seriesTitle else title
    val resume get()=if(completed || position<5000)0 else position
    val key get()=source+":"+if(isSeries)series else id
}
/** Previews explicitly omit the expensive exact count. Collection pages always have countKnown=true. */
data class VideoPage(val rows:List<VideoItem>,val total:Int,val countKnown:Boolean=true)
internal data class VideoIndexInfo(val allScope:Int,val versions:Boolean=false,val compact:Boolean=true) {
    val titleTie get()=if(compact)"id_order" else "id"
    /** Stable v7 storage codes. Only called for enum values, never user-supplied SQL. */
    fun titleKind(kind:VodKind):String=if(!compact)"'${kind.name}'" else when(kind) {
        VodKind.VIDEO -> "0"
        VodKind.MOVIE -> "1"
        VodKind.EPISODE -> "2"
    }
}
internal data class VideoSource(val stored:PlaylistStored,val index:VideoIndexInfo,val allowedGroups:Set<String>?=null,
    val facts:Map<String,VideoCatalogFact> = emptyMap(),val hidden:Set<String> = emptySet(),
    val saveRanks:Map<String,Long> = emptyMap()) {
    val id get()=stored.source.id
    val scope get()=if(stored.settings.contentOverride==null)0 else index.allScope
}

private data class VideoPointer(val source:String,val position:Int,val count:Int,
                                val year:Int?=null,val duration:Long?=null,val rating:Double?=null,
                                val popularity:Double?=null,val rank:Long=0)

/** Keep the deep OFFSET inside the covering year index. SQLite on older TVs cannot use
 * NULLS LAST, so ascending pages read the undated tail separately when needed. */
private fun SQLiteDatabase.yearWindow(filter:VideoFilter,source:VideoSource,where:String,offset:Int,
                                      limit:Int,signal:CancellationSignal):List<VideoPointer> {
    val result=mutableListOf<VideoPointer>()
    val args=filter.args.toTypedArray()
    fun read(condition:String,direction:String,start:Int) {
        val sql="""SELECT t.position,t.episodes FROM (
            SELECT position,catalog_year,group_id FROM video_titles t INDEXED BY video_title_year
            WHERE $where $condition ORDER BY catalog_year $direction,position $direction LIMIT ${limit-result.size} OFFSET $start
            ) w CROSS JOIN video_titles t ON t.scope=${source.scope} AND t.group_id=w.group_id
            AND t.position=w.position ORDER BY w.catalog_year $direction,w.position $direction"""
        rawQuery(sql,args,signal).use {c->while(c.moveToNext())result+=VideoPointer(source.id,c.getInt(0),c.getInt(1))}
    }
    when {
        filter.q.order==VideoOrder.YEAR_DESC -> read("","DESC",offset)
        filter.q.unknownYear || filter.q.filtersYear -> read("","ASC",offset)
        else -> {
            read("AND t.catalog_year IS NOT NULL","ASC",offset)
            if(result.size<limit) {
                val skip=if(result.isNotEmpty() || offset==0)0 else {
                    val known=rawQuery("SELECT COUNT(*) FROM video_titles t WHERE $where AND t.catalog_year IS NOT NULL",args,signal)
                        .use {it.moveToFirst();it.getInt(0)}
                    (offset-known).coerceAtLeast(0)
                }
                read("AND t.catalog_year IS NULL","ASC",skip)
            }
        }
    }
    return result
}

private fun VideoFilter.order(single:Boolean):String {
    val order=when {
        q.series!=null && !collapsed && q.shelf!=VideoShelf.CONTINUE ->
            "CASE WHEN season>0 AND episode>0 THEN 0 ELSE 1 END,"+
            "CASE WHEN season>0 AND episode>0 THEN season END,CASE WHEN season>0 AND episode>0 THEN episode END,first_position"
        q.ordersSaves -> "watched DESC,source,first_position"
        q.order==VideoOrder.TITLE -> "sort_title COLLATE NOCASE"
        q.order==VideoOrder.TITLE_DESC -> "sort_title COLLATE NOCASE DESC"
        q.order==VideoOrder.YEAR_ASC -> "release IS NULL,release ASC,first_position"
        q.order==VideoOrder.YEAR_DESC -> "release DESC,first_position DESC"
        q.order==VideoOrder.DURATION_ASC -> "runtime<=0,runtime"
        q.order==VideoOrder.DURATION_DESC -> "runtime DESC"
        q.order==VideoOrder.RATING -> "score DESC"
        q.order==VideoOrder.POPULARITY -> "popular DESC"
        q.order==VideoOrder.ADDED -> "added DESC"
        q.order==VideoOrder.LAST_WATCHED || q.shelf==VideoShelf.CONTINUE || q.shelf==VideoShelf.NEXT -> "watched DESC"
        q.shelf==VideoShelf.ADDED -> "added DESC"
        single -> "first_position"
        else -> "source,first_position"
    }
    val priority=if(ranked)"relevance," else ""
    val tie=if(single || order.startsWith("source,"))"id" else "source,id"
    return "$priority$order,$tie"
}

/** Return one narrow row per matching title. Fetch descriptions and group JSON only after paging. */
private fun VideoFilter.candidates(schema:String,source:VideoSource,where:String,armLimit:Long?):String {
    val prefix="SELECT '${source.id}' AS source,"
    if(static) {
        val hint=when {
            q.series!=null -> " INDEXED BY video_title_key"
            q.order==VideoOrder.TITLE || q.order==VideoOrder.TITLE_DESC -> " INDEXED BY video_title_title"
            orderYear || q.filtersYear -> " INDEXED BY video_title_year"
            q.order==VideoOrder.ADDED -> " INDEXED BY video_title_added"
            q.kind!=null -> " INDEXED BY video_title_kind"
            else -> ""
        }
        val rows="$prefix t.${source.index.titleTie} AS id,t.position AS first_position,t.episodes,t.sort_title,t.added,0 AS season,0 AS episode,"+
            "0 AS watched,0 AS relevance,t.catalog_year AS release,0 AS runtime,NULL AS score,NULL AS popular,t.version_key "+
            "FROM $schema.video_titles t$hint WHERE $where"
        return if(armLimit==null)rows else "SELECT * FROM ($rows ORDER BY first_position,id LIMIT $armLimit)"
    }
    val joined=from(schema,source)
    val rank=rank()
    val watched=sortTime(source)
    val numbers="COALESCE(m.season,0) AS season,COALESCE(m.episode,0) AS episode"
    if(grouped) {
        return """$prefix m.id,m.position AS first_position,x.episodes,m.sort_title,x.latest AS added,$numbers,
            x.watched,x.relevance,x.release,x.runtime,x.score,x.popular,m.version_key
            FROM (SELECT MIN(m.position) AS first_position,COUNT(*) AS episodes,MIN($rank) AS relevance,
                MAX($watched) AS watched,MAX($year) AS release,MAX($duration) AS runtime,
                MAX($rating) AS score,MAX($popularity) AS popular,MAX(m.added) AS latest
                FROM $joined WHERE $where GROUP BY $itemKey) x
            JOIN $schema.video_items m ON m.position=x.first_position"""
    }
    return "$prefix m.id,m.position AS first_position,1 AS episodes,m.title AS sort_title,m.added,$numbers,"+
        "$watched AS watched,$rank AS relevance,$year AS release,$duration AS runtime,$rating AS score,"+
        "$popularity AS popular,m.version_key FROM $joined WHERE $where"
}

/** Group only explicitly identified movie editions. A series always belongs to its source.
 * SQLite's single MIN aggregate selects all bare columns from the same representative row. */
private fun mergedCandidates(sql:String) = """
    SELECT source,id,first_position,SUM(episodes) AS episodes,sort_title,added,season,episode,watched,
        relevance,release,runtime,score,popular,version_key,MIN(source) AS representative
    FROM ($sql) GROUP BY COALESCE(version_key,source||':'||id)"""

internal fun PersonalPlaylistStore.videoPage(sources:List<VideoSource>,query:VideoQuery,watch:File,
    favorites:Set<String>,savedSeries:Set<String>,signal:CancellationSignal,knownCount:Int?=null,preview:Boolean=false):VideoPage {
    if(sources.isEmpty())return VideoPage(emptyList(),0,!preview)
    val filter=VideoFilter(query,sources)
    val q=filter.q
    val limit=q.limit.coerceIn(1,200)
    val offset=q.offset.coerceAtLeast(0)
    return SQLiteDatabase.openDatabase(file(sources.first().id).path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
        db.execSQL("PRAGMA temp_store=FILE")
        val schemas=sources.mapIndexed {index,source->if(index==0)"main" else "video$index".also {
            db.execSQL("ATTACH DATABASE ? AS $it",arrayOf(file(source.id).path))
        }}
        db.prepareVideoSelection(filter,watch,favorites,savedSeries,signal,schemas)
        val merge=filter.versions && sources.count {it.index.versions}>1
        val counts=mutableListOf<String>()
        val conditions=sources.mapIndexed {index,source->
            val schema=schemas[index]
            if(filter.static) {
                val where=filter.titleConditions(schema,source)
                counts+="SELECT COUNT(*) AS n FROM $schema.video_titles t WHERE $where"
                where
            } else {
                val where=filter.conditions(schema,source)
                counts+="SELECT ${filter.count} AS n FROM ${filter.from(schema,source)} WHERE $where"
                where
            }
        }
        val countArgs=filter.args.toTypedArray()
        val armLimit=if(!merge && sources.size>1 && filter.static && q.order==VideoOrder.PLAYLIST && q.series==null)
            offset.toLong()+limit else null
        val candidate by lazy {
            val sql=sources.mapIndexed {i,source->filter.candidates(schemas[i],source,conditions[i],armLimit)}.joinToString(" UNION ALL ")
            if(merge)mergedCandidates(sql) else sql
        }
        fun countTitles()=VideoPerformance.measure("count") {
            val sql=if(merge)"SELECT COUNT(*) FROM ($candidate)" else "SELECT SUM(n) FROM (${counts.joinToString(" UNION ALL ")})"
            db.rawQuery(sql,if(merge)filter.args.toTypedArray() else countArgs,signal).use {it.moveToFirst();it.getInt(0)}
        }
        val pointers=VideoPerformance.measure("page") {
            if(filter.static && filter.orderYear && sources.size==1)
                db.yearWindow(filter,sources.first(),conditions.first(),offset,limit,signal)
            else {
                val sql="SELECT * FROM ($candidate) ORDER BY ${filter.order(sources.size==1)} LIMIT $limit OFFSET $offset"
                db.rawQuery(sql,filter.args.toTypedArray(),signal).use {c->buildList {
                    // Merge by exactly the same values used in ORDER BY, including grouped editions
                    // and local metadata. A representative record may have different (or missing) fields.
                    val project=q.unified && !filter.static
                    val year=if(project)c.getColumnIndexOrThrow("release") else -1
                    val duration=if(project)c.getColumnIndexOrThrow("runtime") else -1
                    val score=if(project)c.getColumnIndexOrThrow("score") else -1
                    val popular=if(project)c.getColumnIndexOrThrow("popular") else -1
                    val rank=if(!q.unified)-1 else when(q.order) {
                        VideoOrder.ADDED -> c.getColumnIndexOrThrow("added")
                        VideoOrder.LAST_WATCHED,VideoOrder.CUSTOM,VideoOrder.SAVED_AT -> c.getColumnIndexOrThrow("watched")
                        else -> -1
                    }
                    while(c.moveToNext()) add(VideoPointer(c.getString(0),c.getInt(2),c.getInt(3),
                        if(project && !c.isNull(year))c.getInt(year) else null,
                        if(project)c.getLong(duration) else null,
                        if(project && !c.isNull(score))c.getDouble(score) else null,
                        if(project && !c.isNull(popular))c.getDouble(popular) else null,
                        if(rank>=0)c.getLong(rank) else 0))
                }}
            }
        }
        // An incomplete first search page already contains every match, including zero.
        // Count full windows and later offsets normally, even if the offset is out of range.
        val total=when {
            preview -> pointers.size
            knownCount!=null -> knownCount
            offset==0 && q.text.isNotBlank() && pointers.size<limit -> pointers.size
            else -> countTitles()
        }
        val result=VideoPerformance.measure("rows") {
            val loaded=hashMapOf<Pair<String,Int>,VideoItem>()
            pointers.groupBy {it.source}.forEach {(source,window)->
                signal.throwIfCanceled()
                val index=sources.indexOfFirst {it.id==source}
                val schema=schemas[index]
                val allowed=sources[index].allowedGroups
                val positions=window.map {it.position.toString()}
                val placeholders=positions.joinToString(","){"?"}
                val byPosition=window.associateBy {it.position}
                // Source-local positions are integer primary keys in both v6 and v7.
                // Only detail requests touch records, in one bounded JOIN for the final
                // page. Sorting, search and ordinary shelves never decompress any payload.
                val payload=if(q.details)"r.payload" else "NULL"
                val join=if(q.details)"JOIN $schema.records r ON r.id=m.id" else ""
                val localYear=if(filter.collapsed)"catalog_year" else "year"
                val sql="""SELECT m.id,m.title,m.kind,m.series_key,m.series_title,m.season,m.episode,m.$localYear,
                    m.duration,m.added,m.position,$payload,m.quality,m.language,m.rating,m.popularity,m.version_key
                    FROM $schema.video_metadata m $join WHERE m.position IN ($placeholders)"""
                db.rawQuery(sql,positions.toTypedArray(),signal).use {c->while(c.moveToNext()) {
                    fun number(i:Int)=if(c.isNull(i))null else c.getInt(i)
                    fun decimal(i:Int)=if(c.isNull(i))null else c.getDouble(i)
                    val id=c.getString(0)
                    val position=c.getInt(10)
                    val entry=if(q.details) {
                        signal.throwIfCanceled()
                        decodeEntry(JSONObject(PlaylistPayload.read(c,11)),sources[index].stored.descriptor)
                    } else null
                    val details=entry?.let(VodMetadata::details)
                    val groups=entry?.groups.orEmpty()
                    val kind=VodKind.valueOf(c.getString(2))
                    val key=c.getString(3)
                    val series=if(filter.collapsed)key else ""
                    val followed=key.isNotEmpty() && "$source:$key" in savedSeries
                    val edition=c.getString(16).orEmpty()
                    val fact=sources[index].facts[if(key.isEmpty())"i:$id" else "s:$key"]
                    val pointer=byPosition.getValue(position)
                    val count=pointer.count
                    loaded[source to position]=VideoItem(id,source,c.getString(1),kind,series,c.getString(4),
                        number(5),number(6),pointer.year ?: number(7) ?: fact?.year?.takeIf {series.isNotBlank() || kind==VodKind.MOVIE},
                        pointer.duration ?: if(q.unified && series.isNotEmpty())0L else c.getLong(8),
                        details?.first.orEmpty(),if(details!=null)(details.second+fact?.genres.orEmpty()).distinct() else emptyList(),
                        if(allowed==null)groups else groups.filter {it in allowed},c.getLong(9),saved=if(series.isNotEmpty())followed else id in favorites,
                        episodes=if(series.isNotEmpty())count else 1,detailsLoaded=q.details,seriesId=key,
                        quality=c.getString(12),language=c.getString(13),rating=pointer.rating ?: decimal(14) ?: fact?.rating,
                        popularity=pointer.popularity ?: decimal(15) ?: fact?.popularity,catalogRank=pointer.rank,versionKey=edition,versions=if(edition.isEmpty())1 else count,
                        seriesSaved=followed,episodeSaved=series.isEmpty() && kind==VodKind.EPISODE && id in favorites)
                }}
            }
            pointers.map {loaded.getValue(it.source to it.position)}
        }
        VideoPage(result,total,!preview)
    }
}
