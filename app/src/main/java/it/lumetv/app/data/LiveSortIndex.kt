package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.system.Os
import java.io.File
import java.io.IOException

/**
 * Optional, rebuildable keys for the more expensive orders. Opening Canali in its normal
 * order, changing the custom position or entering a number never requires this database.
 * Older installations and backup restores work without rewriting the playlist.
 */
internal class LiveSortIndex(private val directory:File) {
    private val locks=Array(8) {Any()}
    private fun path(id:String)=File(directory,"$id.sqlite")
    private fun lock(id:String)=locks[id.hashCode() and 7]
    fun remove(id:String)=synchronized(lock(id)) {
        SQLiteDatabase.deleteDatabase(path(id))
        SQLiteDatabase.deleteDatabase(path("$id-labels"))
    }

    fun attach(db:SQLiteDatabase,stored:PlaylistStored,signal:CancellationSignal,labelsOnly:Boolean) {
        val id=stored.source.id
        val file=path(if(labelsOnly)"$id-labels" else id)
        val stamp="2:${Os.stat(db.path).st_ino}:${stored.source.revision}:${stored.source.updated}:${stored.settings.contentOverride}:${stored.classificationVersion}"
        synchronized(lock(id)) {
            signal.throwIfCanceled()
            val valid=file.isFile && runCatching {
                SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READONLY).use {cache->
                    cache.rawQuery("SELECT 1 FROM ready WHERE signature=?",arrayOf(stamp)).use {it.moveToFirst()}
                }
            }.getOrDefault(false)
            if(!valid) {
                directory.mkdirs()
                val draft=File.createTempFile("sorting-",".db",directory)
                try {
                    SQLiteDatabase.openOrCreateDatabase(draft,null).use { dest->
                        dest.execSQL("PRAGMA temp_store=FILE")
                        dest.execSQL("PRAGMA cache_size=-2048")
                        if(labelsOnly) {
                            // Use the physical source regardless of whether a 0.14 sidecar
                            // supplies the normalized keys or they're already in the playlist.
                            val path=db.rawQuery("PRAGMA database_list",null,signal).use {c->
                                var file=db.path
                                while(c.moveToNext())if(c.getString(1)=="live_cache")file=c.getString(2)
                                file
                            }
                            dest.execSQL("ATTACH DATABASE ? AS normalized",arrayOf(path))
                        }
                        dest.beginTransactionNonExclusive()
                        try {
                            if(labelsOnly)buildLabels(dest,signal) else build(db,dest,signal)
                            dest.execSQL("CREATE TABLE ready(signature TEXT)")
                            dest.execSQL("INSERT INTO ready VALUES(?)",arrayOf(stamp))
                            dest.setTransactionSuccessful()
                        }finally {dest.endTransaction()}
                    }
                    signal.throwIfCanceled()
                    if(!draft.renameTo(file))throw IOException("Non riesco a preparare l’ordinamento dei canali.")
                }finally {SQLiteDatabase.deleteDatabase(draft)}
            }
            db.execSQL("ATTACH DATABASE ? AS sorting",arrayOf(file.path))
        }
    }

    /** Copy ordinary names and trailing channel numbers entirely inside SQLite. Only
     * numbers embedded in a name need the general text tokenizer. The generated key
     * is identical to LiveNames.natural and can be compared with renamed channels. */
    private fun buildLabels(dest:SQLiteDatabase,signal:CancellationSignal) {
        dest.execSQL("CREATE TABLE details(rid INTEGER PRIMARY KEY,pos INTEGER NOT NULL,natural_key TEXT NOT NULL)")
        dest.execSQL("""INSERT INTO details SELECT rid,pos,CASE
            WHEN stem=title AND stem NOT GLOB '*[0-9]*' THEN title
            WHEN stem GLOB '*[0-9]*' THEN ' '||title
            ELSE stem||'0'||char(256+length(digits))||digits END
            FROM (SELECT rid,pos,title,stem,COALESCE(NULLIF(ltrim(substr(title,length(stem)+1),'0'),''),'0') AS digits
                  FROM (SELECT rid,pos,title,rtrim(title,'0123456789') AS stem FROM normalized.live_names))""")
        dest.compileStatement("UPDATE details SET natural_key=? WHERE rid=?").use {update->
            var last=0L
            do {
                signal.throwIfCanceled()
                val batch=dest.rawQuery("SELECT rid,natural_key FROM details WHERE rid>? AND natural_key GLOB ' *' ORDER BY rid LIMIT 256",
                    arrayOf(last.toString()),signal).use {c->buildList {
                    while(c.moveToNext())add(c.getLong(0) to c.getString(1).substring(1))
                }}
                for((id,title) in batch) {
                    update.bindString(1,LiveNames.natural(title))
                    update.bindLong(2,id)
                    update.executeUpdateDelete()
                    last=id
                }
            }while(batch.size==256)
        }
        signal.throwIfCanceled()
        dest.execSQL("CREATE INDEX alphabetical ON details(natural_key,pos)")
    }

    private fun build(source:SQLiteDatabase,dest:SQLiteDatabase,signal:CancellationSignal) {
        dest.execSQL("""CREATE TABLE details(rid INTEGER PRIMARY KEY,pos INTEGER NOT NULL,
            natural_key TEXT NOT NULL,quality INTEGER NOT NULL,market TEXT,base TEXT NOT NULL)""")
        // Android can replay the query from the first row when refilling a CursorWindow.
        // Bound each read and resume at the next rowid instead, even for long names.
        val sql="""SELECT c.rid,c.pos,c.title,r.name FROM live_names c CROSS JOIN records r
            ON r.rowid=c.rid WHERE c.rid>? ORDER BY c.rid LIMIT 512"""
        dest.compileStatement("INSERT INTO details VALUES(?,?,?,?,?,?)").use {insert->
            var last=0L
            do {
                signal.throwIfCanceled()
                val count=source.rawQuery(sql,arrayOf(last.toString()),signal).use {cur->
                    while(cur.moveToNext()){
                        if(cur.position%256==0)signal.throwIfCanceled()
                        last=cur.getLong(0)
                        val title=cur.getString(2)
                        val name=cur.getString(3)
                        val market=LiveMatching.market(name)
                        insert.bindLong(1,last)
                        insert.bindLong(2,cur.getLong(1))
                        insert.bindString(3,LiveNames.natural(title))
                        insert.bindLong(4,LiveMatching.quality(name).toLong())
                        if(market==null)insert.bindNull(5) else insert.bindString(5,market)
                        insert.bindString(6,LiveMatching.base(name))
                        insert.executeInsert()
                    }
                    cur.count
                }
            }while(count==512)
        }
        signal.throwIfCanceled()
        dest.execSQL("CREATE INDEX alphabetical ON details(natural_key,pos)")
        dest.execSQL("CREATE INDEX quality ON details(quality DESC,pos)")
        signal.throwIfCanceled()
        dest.execSQL("CREATE INDEX variants ON details(base)")
        dest.execSQL("CREATE INDEX country ON details(market,pos)")
    }
}
