package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import it.lumetv.core.Channel
import java.io.File

/** Query the local XMLTV programme window. Never instantiate all matching Channel objects. */
internal fun PersonalPlaylistStore.nowPlaying(stored:PlaylistStored,guide:File,q:PersonalCatalogQuery,
    text:String,now:Long,signal:CancellationSignal):Pair<List<Pair<Channel,String>>,Int> {
    val source=stored.source.id
    if (!guide.exists() || !stored.settings.guide.enabled) return emptyList<Pair<Channel,String>>() to 0
    return SQLiteDatabase.openDatabase(file(source).path,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
        db.execSQL("ATTACH DATABASE ? AS epg",arrayOf(guide.path))
        prepareHidden(db,q.excluded)
        val (filter,filters)=catalogWhere(stored,q)
        val terms=text.trim().split(Regex("\\s+")).take(10)
        val match=terms.joinToString(" AND ") { "instr(lower(p.title),lower(?))>0" }
        val from="""FROM epg.programmes p JOIN epg.bindings b ON b.feed=p.feed AND b.xml=p.xml
            JOIN records r ON r.id=b.channel WHERE $filter
            AND p.start+b.shift<=CAST(? AS INTEGER) AND p.end+b.shift>CAST(? AS INTEGER)
            AND b.feed=(SELECT min(b2.feed) FROM epg.bindings b2 WHERE b2.channel=b.channel)
            AND $match"""
        val args=(filters+listOf(now.toString(),now.toString())+terms).toTypedArray()
        val total=db.rawQuery("SELECT COUNT(DISTINCT b.channel) $from",args,signal).use {it.moveToFirst();it.getInt(0)}
        val page=db.rawQuery("""SELECT r.id,r.name,r.number,r.kind,r.groups_json,r.position,r.content,p.title,MAX(p.start)
            $from GROUP BY b.channel ORDER BY CASE WHEN lower(p.title)=lower(?) THEN 0
            WHEN instr(lower(p.title),lower(?))=1 THEN 1 ELSE 2 END,r.position,r.id LIMIT 50 OFFSET ?""",
            args+arrayOf(text,text,q.offset.coerceAtLeast(0).toString()),signal).use { c ->
            buildList { while(c.moveToNext()) add(catalogDisplay(c,source,stored.settings.contentOverride) to c.getString(7)) }
        }
        page to total
    }
}
