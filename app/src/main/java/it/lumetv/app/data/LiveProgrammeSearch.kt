package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import java.io.File

private const val QUARTER_HOUR = 900_000L

enum class LiveTimeFilter(val label:String) {
    NOW("In onda"), NEXT("Dopo"), JUST_STARTED("Appena iniziati"), STARTING_SOON("Inizia entro 15 min");

    internal val future get() = this == NEXT || this == STARTING_SOON
    internal fun until(now:Long) = if (this == NEXT) now + 86_400_000 else if (future) now + QUARTER_HOUR else now + 1

    /** Pick the actual current/next entry *before* testing the title, even on overlapping schedules. */
    internal fun pick(programmes:List<Programme>, now:Long):Programme? {
        val valid = programmes.asSequence().filter { it.title.isNotBlank() && it.end > it.start }
        return if (future) valid.filter { it.start > now && it.start <= until(now) }.minByOrNull { it.start }
        else valid.filter { it.start <= now && it.end > now && (this != JUST_STARTED || it.start >= now - QUARTER_HOUR) }
            .maxByOrNull { it.start }
    }
}

internal data class LiveProgrammeHit(val channel:Channel, val title:String, val start:Long, val end:Long)
internal data class LiveSearchSlice<T>(val rows:List<T>, val more:Boolean, val total:Int?=null, val guideAvailable:Boolean=true)

internal suspend fun ChannelRepository.liveSchedule(
    guide:GuideRepository, source:String, group:String?, text:String, time:LiveTimeFilter,
    now:Long, offset:Int, limit:Int, count:Boolean=false, ignoreFilters:Boolean=false,
):LiveSearchSlice<LiveProgrammeHit> {
    val pageSize = limit.coerceIn(1,50)
    val skip = offset.coerceAtLeast(0)
    if (source != "builtin" && source != BUILTIN_TV_SOURCE) {
        val q = PersonalCatalogQuery(source=source, kind=MediaKind.TV, group=group, offset=skip, limit=pageSize)
        return personal.liveSchedule(live.searchRequest(q,ignoreFilters),text,now,time,count)
    }
    val guideRows = guide.window(emptyList(), now, time.until(now) + 1)
    val candidates = searchableBuiltins(group,ignoreFilters).mapNotNull { channel ->
        val event = time.pick(guideRows[channel.epgId].orEmpty(), now) ?: return@mapNotNull null
        val rank = LiveNames.rank(event.title,null,text)
        if (rank < 0) null else rank to LiveProgrammeHit(channel,event.title,event.start,event.end)
    }.sortedWith(compareBy<Pair<Int,LiveProgrammeHit>> { it.first }
        .thenBy { if(time.future) it.second.start else -it.second.start })
    return LiveSearchSlice(candidates.drop(skip).take(pageSize).map { it.second }, skip + pageSize < candidates.size, candidates.size,guideRows.isNotEmpty())
}

/** Personal guides stay in SQLite. Overview queries fetch one extra row instead of counting or
 * materializing every programme. A separate cancellable read lets channel results appear first. */
internal fun PersonalPlaylistStore.searchGuide(
    stored:PlaylistStored, guide:File, q:PersonalCatalogQuery, text:String, now:Long,
    time:LiveTimeFilter, count:Boolean, edits:LiveLayout, signal:CancellationSignal, queries:LiveCatalogQueries,
):LiveSearchSlice<LiveProgrammeHit> {
    val source=stored.source.id
    if (!guide.exists() || !stored.settings.guide.enabled) return LiveSearchSlice(emptyList(),false,0,guideAvailable=false)
    return SQLiteDatabase.openDatabase(file(source).path,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
        db.execSQL("ATTACH DATABASE ? AS epg",arrayOf(guide.path))
        val entries=edits.entries
        val excluded=q.excluded + edits.hiddenOn(db,stored,signal,q.excluded)
        prepareHidden(db,excluded)
        val (filter,filters)=catalogWhere(stored,q.copy(excluded=excluded,group=null))
        val clauses=mutableListOf(filter)
        val args=filters.toMutableList()
        // Filter using the same persisted keys as the grid, before limiting the page.
        // No sort index is opened or generated for unfiltered guide lookups.
        if (q.quality!=null || q.market!=null) {
            queries.attachGuideFilters(db,stored,signal)
            val match=mutableListOf("s.rid=r.rowid")
            q.quality?.let {match+="s.quality=?";args+=it.toString()}
            q.market?.let {match+="s.market=?";args+=it}
            clauses+="EXISTS (SELECT 1 FROM sorting.details s WHERE ${match.joinToString(" AND ")})"
        }
        if (q.group != null) {
            val names=edits.groups[q.group] ?: setOf(q.group)
            val added=entries.filterValues { q.group in it.groups }.keys
            if (names.isEmpty() && added.isEmpty()) return@use LiveSearchSlice(emptyList(),false,0)
            fun insert(table:String,values:Set<String>) {
                db.execSQL("CREATE TEMP TABLE $table(value TEXT PRIMARY KEY)")
                db.compileStatement("INSERT OR IGNORE INTO $table VALUES(?)").use { insert ->
                    for (value in values) {
                        signal.throwIfCanceled()
                        insert.bindString(1,value)
                        insert.executeInsert()
                    }
                }
            }
            insert("guide_groups",names)
            insert("guide_members",added)
            clauses+="""(r.position IN (SELECT position FROM record_groups WHERE group_name IN (SELECT value FROM guide_groups))
                OR r.id IN (SELECT value FROM guide_members))"""
        }
        // Keep start and end unmodified in comparisons, so programme_window(feed,xml,start,end)
        // remains seekable when a source has per-channel time shifts.
        val range=if (time.future)
            "e.start>?-b.shift AND e.start<=?-b.shift"
        else "e.start<=?-b.shift AND e.end>?-b.shift" + if(time==LiveTimeFilter.JUST_STARTED)" AND e.start>=?-b.shift" else ""
        val times=mutableListOf(now.toString(),(if(time.future) time.until(now) else now).toString())
        if(time==LiveTimeFilter.JUST_STARTED) times+=(now-QUARTER_HOUR).toString()
        val words=text.trim().take(300).split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct().take(10)
        words.forEach { clauses+="instr(lower(p.title),lower(?))>0"; args+=it }
        val direction=if(time.future)"ASC" else "DESC"
        val from="""FROM epg.bindings b JOIN epg.programmes p ON p.rowid=(
            SELECT e.rowid FROM epg.programmes e WHERE e.feed=b.feed AND e.xml=b.xml AND $range
            AND e.end>e.start AND trim(e.title)<>'' ORDER BY e.start $direction,e.rowid LIMIT 1)
            JOIN records r ON r.id=b.channel WHERE b.feed=(SELECT min(b2.feed) FROM epg.bindings b2 WHERE b2.channel=b.channel)
            AND ${clauses.joinToString(" AND ")}"""
        val params=times+args
        val total=if (count) db.rawQuery("SELECT COUNT(*) $from",params.toTypedArray(),signal)
            .use { it.moveToFirst();it.getInt(0) } else null
        val size=q.limit.coerceIn(1,50)
        val offset=q.offset.coerceAtLeast(0)
        val priority=if (words.isEmpty()) "" else "CASE WHEN lower(p.title)=lower(?) THEN 0 WHEN instr(lower(p.title),lower(?))=1 THEN 1 ELSE 2 END,"
        val bind=params+(if(words.isEmpty())emptyList() else listOf(text,text))+listOf((size+1).toString(),offset.toString())
        val rows=db.rawQuery("""SELECT r.id,r.name,r.number,r.kind,r.groups_json,r.position,r.content,p.title,p.start+b.shift,p.end+b.shift
            $from ORDER BY $priority p.start+b.shift $direction,r.position,r.id LIMIT ? OFFSET ?""",
            bind.toTypedArray(),signal).use { c ->
            buildList {
                while(c.moveToNext()) {
                    val channel=edits.apply(catalogDisplay(c,source,stored.settings.contentOverride))
                    add(LiveProgrammeHit(channel,c.getString(7),c.getLong(8),c.getLong(9)))
                }
            }
        }
        LiveSearchSlice(rows.take(size),rows.size>size,total)
    }
}
