package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.PlaylistContentKind
import java.io.File
import java.io.IOException

/** Only a closed, complete replacement is published. Do not copy obsolete video
 * tables or require space for an uncompressed database before starting. */
internal fun markCompact(db: SQLiteDatabase, saver: Boolean, allEntries: Boolean) {
    db.execSQL("INSERT OR REPLACE INTO metadata VALUES('vod-storage',?)",
        arrayOf((if (saver) "1-small" else "1") + if (allEntries) "-all" else ""))
}

internal fun PersonalPlaylistStore.needsCompaction(stored: PlaylistStored, saver: Boolean): Boolean {
    if (stored.source.count == 0 || stored.settings.contentOverride == PlaylistContentKind.LIVE) return false
    val current = file(stored.source.id)
    return SQLiteDatabase.openDatabase(current.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        val marker = db.rawQuery("SELECT value FROM metadata WHERE key='vod-storage'", null)
            .use { if (it.moveToFirst()) it.getString(0) else null }
        val forced = stored.settings.contentOverride == PlaylistContentKind.VOD
        val encoding = marker?.removeSuffix("-all")
        if ((!forced || marker?.endsWith("-all") == true) &&
            (encoding == "1-small" || encoding == "1" && !saver)) return@use false
        val vod = if (forced) "" else " AND content='VOD'"
        db.rawQuery("SELECT 1 FROM records WHERE active=1$vod LIMIT 1",null).use { it.moveToFirst() }
    }
}

/** Preserve *all* entry IDs, SQLite rowids, positions, addition timestamps and
 * recently retired rows. A local compaction is not a new provider revision. */
internal fun PersonalPlaylistStore.copyCompactSource(
    stored: PlaylistStored, draft: File, saver: Boolean, check: () -> Unit,
    progress: (Int, Int) -> Unit
) {
    val live = file(stored.source.id)
    require(draft.parentFile == directory && draft.name.startsWith(".draft-") && !draft.exists())
    val forced = stored.settings.contentOverride == PlaylistContentKind.VOD
    checkSpace(16L * 1024 * 1024)
    check()
    create(draft).use { db ->
        db.execSQL("ATTACH DATABASE ? AS prior", arrayOf(live.path))
        fun has(table: String) = db.rawQuery(
            "SELECT 1 FROM prior.sqlite_master WHERE type='table' AND name=?", arrayOf(table)
        ).use { it.moveToFirst() }
        val count = db.rawQuery("SELECT COUNT(*) FROM prior.records", null)
            .use { it.moveToFirst(); it.getInt(0) }
        val guides = has("entry_guides")
        val total = count.coerceAtLeast(1)
        var copied = 0
        var last = 0L
        db.beginTransactionNonExclusive()
        try {
            // Keep the text columns and matching keys byte-for-byte, also for
            // legacy imports whose original parser defaults no longer exist.
            val sql = """INSERT INTO records(rowid,id,payload,name,number,logo,kind,groups_json,position,active,seen,
                identity1,identity2,identity3,content)
                SELECT rowid,id,?,name,number,logo,kind,groups_json,position,active,seen,
                identity1,identity2,identity3,content FROM prior.records WHERE rowid=?"""
            db.compileStatement(sql).use { insert ->
                while (copied < count) {
                    check()
                    // A mixed list can start with unusually large live entries.
                    // Reserve space as we go instead of projecting those across the catalog.
                    checkSpace(12L * 1024 * 1024 + (count - copied) * 400L)
                    val before = copied
                    db.rawQuery("SELECT rowid,payload,content FROM prior.records WHERE rowid>? ORDER BY rowid LIMIT 512",
                        arrayOf(last.toString())).use { rows ->
                        while (rows.moveToNext()) {
                            last = rows.getLong(0)
                            val text = PlaylistPayload.read(rows,1)
                            PlaylistPayload.bind(insert,1,text,forced || rows.getString(2)=="VOD",saver)
                            insert.bindLong(2,last)
                            check(insert.executeInsert()==last)
                            if (!guides && (text.contains("url-tvg") || text.contains("x-tvg-url"))) {
                                db.execSQL("INSERT OR IGNORE INTO entry_guides VALUES(?)",arrayOf(last))
                            }
                            copied++
                        }
                    }
                    if (copied == before) throw IOException("Archivio della lista incompleto.")
                    progress(copied,total)
                }
            }
            check()
            db.execSQL("INSERT INTO record_groups SELECT group_name,position FROM prior.record_groups NOT INDEXED ORDER BY position")
            if (guides) db.execSQL("INSERT INTO entry_guides SELECT rid FROM prior.entry_guides")
            if (has("live_added")) {
                db.execSQL("CREATE TABLE live_added(rid INTEGER PRIMARY KEY,stamp INTEGER NOT NULL,pos INTEGER NOT NULL)")
                db.execSQL("INSERT INTO live_added SELECT rid,stamp,pos FROM prior.live_added")
                db.execSQL("CREATE INDEX live_added_stamp ON live_added(stamp DESC,pos)")
            }
            db.execSQL("CREATE TABLE video_added(id TEXT PRIMARY KEY,added INTEGER NOT NULL) WITHOUT ROWID")
            if (has("video_added")) db.execSQL("INSERT INTO video_added SELECT id,added FROM prior.video_added")
            db.execSQL("INSERT OR IGNORE INTO video_added SELECT id,0 FROM records")
            db.execSQL("INSERT INTO metadata SELECT key,value FROM prior.metadata WHERE key IN ('source','video-migration')")
            markCompact(db,saver,forced)
            LiveCatalogIndex.populate(db,check,stored.settings.contentOverride)
            check()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}

internal fun PersonalPlaylistStore.buildCompact(
    stored: PlaylistStored, draft: File, saver: Boolean, check: () -> Unit,
    progress: (String) -> Unit
) {
    var last = ""
    fun notify(phase: String, n: Int, total: Int) {
        val label = "$phase ${(n * 100L / total.coerceAtLeast(1)).coerceIn(0,100)}%"
        if (label != last) { last = label; progress(label) }
    }
    copyCompactSource(stored,draft,saver,check) { n,total -> notify("Compressione",n,total) }
    check()
    checkSpace(12L * 1024 * 1024)
    val live = file(stored.source.id)
    val indexed = SQLiteDatabase.openDatabase(live.path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT 1 FROM metadata WHERE key IN ('video-index','video-progress') LIMIT 1",null).use {it.moveToFirst()}
    }
    if (indexed) {
        progress("Preparazione degli indici")
        VideoCatalogIndex.build(this,stored,draft,check,{ _,n,total ->
            if (n<total) notify("Indice video",n,total) else progress("Finalizzazione degli indici")
        },previous=live,identicalSource=true)
    }
    progress("Verifica della lista")
    check()
    SQLiteDatabase.openDatabase(draft.path,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
        db.execSQL("DELETE FROM metadata WHERE key='video-migration'")
        val active=db.rawQuery("SELECT COUNT(*) FROM records WHERE active=1",null)
            .use { it.moveToFirst();it.getInt(0) }
        val valid=db.rawQuery("PRAGMA quick_check(1)",null).use { it.moveToFirst() && it.getString(0)=="ok" }
        if (active!=stored.source.count || !valid) throw IOException("Verifica della lista non riuscita.")
    }
}
