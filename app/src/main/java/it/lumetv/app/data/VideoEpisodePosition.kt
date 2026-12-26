package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal

/** Index of the selected episode within a season, without allocating a row per episode. */
internal fun PersonalPlaylistStore.episodePosition(
    stored:PlaylistStored, item:VideoItem, season:Int?, signal:CancellationSignal,
    allowedGroups:Set<String>?=null
):Int {
    if(item.isSeries || item.seriesId.isBlank() || item.source!=stored.source.id ||
        (season!=null && season!=(item.season ?: 0)) || allowedGroups?.isEmpty()==true)return 0
    return SQLiteDatabase.openDatabase(file(item.source).path,null,SQLiteDatabase.OPEN_READWRITE).use { db->
        if(allowedGroups!=null)db.preparePermittedGroups(item.source,allowedGroups,signal)
        val filters=buildList {
            add("m.series_key=t.series_key")
            add("m.kind='EPISODE'")
            if(stored.settings.contentOverride==null)add("m.content='VOD'")
            if(season!=null)add("COALESCE(m.season,0)=$season")
            if(allowedGroups!=null) {
                add(permittedPositions("main",item.source,"m"))
                add(permittedPositions("main",item.source,"t"))
            }
        }
        // Keep the exact numerical order and playlist tie-break of videoPage, including extras.
        val known="(COALESCE(m.season,0)>0 AND COALESCE(m.episode,0)>0)"
        val before=if((item.season ?: 0)>0 && (item.episode ?: 0)>0)
            "$known AND (m.season<t.season OR (m.season=t.season AND (m.episode<t.episode OR (m.episode=t.episode AND m.position<t.position))))"
        else "($known OR m.position<t.position)"
        db.rawQuery("SELECT COUNT(*) FROM video_items t CROSS JOIN video_items m "+
            "WHERE t.id=? AND t.series_key=? AND ${filters.joinToString(" AND ")} AND $before",
            arrayOf(item.id,item.seriesId),signal).use {cursor->if(cursor.moveToFirst())cursor.getInt(0) else 0}
    }
}
