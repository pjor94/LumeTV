package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import java.io.File

// Extras come after all numbered episodes and keep their original playlist order.
private const val NUMBERED="(COALESCE(m.season,0)>0 AND COALESCE(m.episode,0)>0)"
private const val EPISODE_ORDER="CASE WHEN $NUMBERED THEN 0 ELSE 1 END,"+
    "CASE WHEN $NUMBERED THEN m.season END,CASE WHEN $NUMBERED THEN m.episode END,m.position,m.id"

/** Neighbor lookups read indexed display identities, never a complete series or playback credentials. */
internal fun PersonalPlaylistStore.nextEpisodeId(stored:PlaylistStored,id:String,signal:CancellationSignal):String? =
    SQLiteDatabase.openDatabase(file(stored.source.id).path,null,SQLiteDatabase.OPEN_READONLY).use {db->
        db.execSQL("PRAGMA temp_store=FILE")
        val content=if(stored.settings.contentOverride==null)" AND content='VOD'" else ""
        val current=db.rawQuery("SELECT series_key,season,episode,position FROM video_items WHERE id=? AND kind='EPISODE'$content",arrayOf(id),signal).use {c->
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

internal fun PersonalPlaylistStore.seriesPlaybackId(stored:PlaylistStored,series:String,watch:File,signal:CancellationSignal):String? =
    SQLiteDatabase.openDatabase(file(stored.source.id).path,null,SQLiteDatabase.OPEN_READONLY).use {db->
        db.execSQL("PRAGMA temp_store=FILE")
        db.execSQL("ATTACH DATABASE ? AS history",arrayOf(watch.path))
        val content=if(stored.settings.contentOverride==null)" AND m.content='VOD'" else ""
        // Same visibility and tie-break as Continue. If everything was watched, offer a replay from the beginning.
        val inProgress="w.position>=5000 AND w.completed=0 AND w.hidden=0"
        db.rawQuery("SELECT m.id FROM video_items m LEFT JOIN history.watch w ON w.channel=m.id AND w.source=? AND w.mode='VOD' AND w.event='' "+
            "WHERE m.series_key=? AND m.kind='EPISODE'$content "+
            "ORDER BY CASE WHEN $inProgress THEN w.updated END DESC,CASE WHEN $inProgress THEN m.id END,"+
            "COALESCE(w.completed,0),$EPISODE_ORDER LIMIT 1",arrayOf(stored.source.id,series),signal).use {c->if(c.moveToFirst())c.getString(0) else null}
    }
