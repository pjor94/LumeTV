package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import java.io.File

// Extras come after all numbered episodes and keep their original playlist order.
private const val NUMBERED="(COALESCE(m.season,0)>0 AND COALESCE(m.episode,0)>0)"
private const val EPISODE_ORDER="CASE WHEN $NUMBERED THEN 0 ELSE 1 END,"+
    "CASE WHEN $NUMBERED THEN m.season END,CASE WHEN $NUMBERED THEN m.episode END,m.position,m.id"

/** Neighbor lookups read indexed display identities, never a complete series or playback credentials. */
internal fun PersonalPlaylistStore.nextEpisodeId(stored:PlaylistStored,id:String,signal:CancellationSignal,allowedGroups:Set<String>?=null):String? =
    SQLiteDatabase.openDatabase(file(stored.source.id).path,null,if(allowedGroups==null)SQLiteDatabase.OPEN_READONLY else SQLiteDatabase.OPEN_READWRITE).use {db->
        db.execSQL("PRAGMA temp_store=FILE")
        allowedGroups?.let {db.preparePermittedGroups(stored.source.id,it,signal)}
        val content=(if(stored.settings.contentOverride==null)" AND m.content='VOD'" else "")+
            if(allowedGroups!=null)" AND "+permittedPositions("main",stored.source.id,"m") else ""
        val current=db.rawQuery("SELECT series_key,season,episode,position FROM video_items m WHERE id=? AND kind='EPISODE'$content",arrayOf(id),signal).use {c->
            if(!c.moveToFirst() || c.getString(0).isBlank())return@use null
            EpisodePoint(c.getString(0),if(c.isNull(1))null else c.getInt(1),if(c.isNull(2))null else c.getInt(2),c.getInt(3))
        } ?: return@use null
        val known=(current.season ?: 0)>0 && (current.episode ?: 0)>0
        val after=if(known)"(NOT $NUMBERED OR m.season>? OR (m.season=? AND m.episode>?))"
            else "(NOT $NUMBERED AND m.position>?)"
        val args=if(known)arrayOf(current.series,current.season.toString(),current.season.toString(),current.episode.toString())
            else arrayOf(current.series,current.position.toString())
        db.rawQuery("SELECT m.id FROM video_items m WHERE m.series_key=? AND m.kind='EPISODE'$content AND $after "+
            "ORDER BY $EPISODE_ORDER LIMIT 1",args,signal).use {c->if(c.moveToFirst())c.getString(0) else null}
    }

private data class EpisodePoint(val series:String,val season:Int?,val episode:Int?,val position:Int)

internal fun PersonalPlaylistStore.seriesPlaybackId(stored:PlaylistStored,series:String,watch:File,signal:CancellationSignal,allowedGroups:Set<String>?=null):String? =
    SQLiteDatabase.openDatabase(file(stored.source.id).path,null,if(allowedGroups==null)SQLiteDatabase.OPEN_READONLY else SQLiteDatabase.OPEN_READWRITE).use {db->
        db.execSQL("PRAGMA temp_store=FILE")
        db.execSQL("ATTACH DATABASE ? AS history",arrayOf(watch.path))
        allowedGroups?.let {db.preparePermittedGroups(stored.source.id,it,signal)}
        val content=(if(stored.settings.contentOverride==null)" AND m.content='VOD'" else "")+
            if(allowedGroups!=null)" AND "+permittedPositions("main",stored.source.id,"m") else ""
        // Same visibility and tie-break as Continue. If everything was watched, offer a replay from the beginning.
        val inProgress="w.position>=5000 AND w.completed=0 AND w.hidden=0"
        db.rawQuery("SELECT m.id FROM video_items m LEFT JOIN history.watch w ON w.channel=m.id AND w.source=? AND w.mode='VOD' AND w.event='' "+
            "WHERE m.series_key=? AND m.kind='EPISODE'$content "+
            "ORDER BY CASE WHEN $inProgress THEN w.updated END DESC,CASE WHEN $inProgress THEN m.id END,"+
            "COALESCE(w.completed,0),$EPISODE_ORDER LIMIT 1",arrayOf(stored.source.id,series),signal).use {c->if(c.moveToFirst())c.getString(0) else null}
    }

/** One invitation per started series. An in-progress or explicitly hidden episode wins
 * over a suggestion. Resolve the successor only among visible numbered episodes. */
internal fun SQLiteDatabase.prepareNextEpisodes(schema: String, source: VideoSource, signal: CancellationSignal) {
    val permitted = if (source.allowedGroups == null) "" else " AND " + permittedPositions(schema, source.id, "m")
    val rows = """SELECT m.series_key,m.season,m.episode,w.updated,w.completed,w.hidden,w.position
        FROM history.watch w CROSS JOIN $schema.video_metadata m ON m.id=w.channel
        WHERE w.source=? AND w.mode='VOD' AND w.event='' AND m.series_key<>'' AND $NUMBERED $permitted
        ORDER BY w.updated DESC,m.season DESC,m.episode DESC"""
    data class Point(val season:Int,val episode:Int,val time:Long)
    val latest = linkedMapOf<String,Point>()
    val blocked = hashSetOf<String>()
    rawQuery(rows, arrayOf(source.id), signal).use { c ->
        while (c.moveToNext()) {
            val series = c.getString(0)
            if (c.getInt(4) == 1) {
                if (series !in latest) latest[series] = Point(c.getInt(1), c.getInt(2), c.getLong(3))
            } else if (c.getLong(6) >= 5000 || c.getInt(5) == 1) blocked += series
        }
    }
    val sql = """INSERT OR IGNORE INTO next_video
        SELECT ?,m.id,? FROM $schema.video_metadata m
        LEFT JOIN history.watch w ON w.source=? AND w.channel=m.id AND w.mode='VOD' AND w.event=''
        WHERE m.series_key=? AND $NUMBERED AND (m.season>? OR (m.season=? AND m.episode>?))
        AND COALESCE(w.completed,0)=0 AND COALESCE(w.hidden,0)=0 $permitted
        ORDER BY m.season,m.episode,m.position LIMIT 1"""
    compileStatement(sql).use { insert ->
        for ((key, point) in latest) {
            if (key in blocked) continue
            signal.throwIfCanceled()
            insert.bindString(1,source.id)
            insert.bindLong(2,point.time)
            insert.bindString(3,source.id)
            insert.bindString(4,key)
            insert.bindLong(5,point.season.toLong())
            insert.bindLong(6,point.season.toLong())
            insert.bindLong(7,point.episode.toLong())
            insert.executeInsert()
        }
    }
}
