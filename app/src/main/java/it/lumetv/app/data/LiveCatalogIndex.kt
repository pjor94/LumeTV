package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.system.Os
import it.lumetv.core.PlaylistContentKind
import java.io.File
import java.io.IOException

/**
 * A derived projection of active television rows only. A draft can still reconcile its
 * public IDs after this step: SQLite rowids stay unchanged until the next import.
 * The player always resolves media and permissions against the original records.
 */
internal object LiveCatalogIndex {
    const val UNNUMBERED = 1_000_000
    private const val VERSION = "live-1"
    private const val RESERVE = 32L * 1024 * 1024

    private fun mode(override:PlaylistContentKind?) = "$VERSION:${override?.name.orEmpty()}"
    private fun eligible(override:PlaylistContentKind?) = when(override) {
        PlaylistContentKind.LIVE -> "active=1 AND kind='TV'"
        null -> "active=1 AND kind='TV' AND content='LIVE'"
        else -> "0"
    }
    private fun exists(db:SQLiteDatabase) = db.rawQuery(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='live_format'",null).use {it.moveToFirst()}

    private fun ready(db:SQLiteDatabase,key:String)=exists(db) &&
        db.rawQuery("SELECT 1 FROM live_format WHERE signature=?",arrayOf(key)).use {it.moveToFirst()}

    private fun clear(db:SQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS live_names")
        db.execSQL("DROP TABLE IF EXISTS live_groups")
        db.execSQL("DROP TABLE IF EXISTS live_format")
    }

    /** Called in the same transaction as changes to the content override. */
    fun verifyOverride(db:SQLiteDatabase,override:PlaylistContentKind?) {
        if(exists(db) && !ready(db,mode(override)))clear(db)
    }

    /** Do not let an optional index displace a large playlist or its existing video index. */
    fun populate(db:SQLiteDatabase,checkActive:()->Unit={},override:PlaylistContentKind?=null) {
        if(exists(db))clear(db)
        val filter=eligible(override)
        if(filter=="0")return
        val count=db.rawQuery("SELECT COUNT(*) FROM records WHERE $filter",null).use {it.moveToFirst();it.getLong(0)}
        if(count==0L)return
        val reserve=RESERVE+count*256
        val file=File(db.path)
        val pages=db.rawQuery("PRAGMA page_count",null).use {it.moveToFirst();it.getLong(0)}
        val size=pages*db.pageSize
        if(size+reserve>PersonalPlaylistStore.MAX_DATABASE || file.usableSpace<reserve)return
        val existing=file.parentFile?.listFiles().orEmpty().filter {
            it!=file && it.name.endsWith(".sqlite") && !it.name.startsWith(".")
        }.sumOf {it.length()}
        if(existing+size+reserve>PersonalPlaylistStore.MAX_DISK)return
        build(db,db,filter,mode(override),checkActive,null)
    }

    private const val COLUMNS="(rid INTEGER PRIMARY KEY,pos INTEGER NOT NULL,num INTEGER NOT NULL,title TEXT NOT NULL)"
    private const val NON_ASCII_NAME="name GLOB '*[^a-zA-Z0-9 ]*'"

    /** One SQLite copy for the common case. A leading blank (impossible in a compact key)
     * marks names that need Kotlin's full Unicode normalizer. The legacy database is attached
     * only for the read statement, before starting the private index transaction. */
    private fun copyNames(source:SQLiteDatabase,dest:SQLiteDatabase,filter:String) {
        dest.execSQL("CREATE TABLE live_names$COLUMNS")
        val sourceTable=if(source===dest)"records" else {
            dest.execSQL("ATTACH DATABASE ? AS playlist",arrayOf(source.path))
            "playlist.records"
        }
        try {
            dest.execSQL("""INSERT INTO live_names
                SELECT rowid,position,COALESCE(number,$UNNUMBERED),
                CASE WHEN $NON_ASCII_NAME THEN ' '||name ELSE lower(replace(name,' ','')) END
                FROM $sourceTable WHERE $filter""")
        } finally {if(source!==dest)dest.execSQL("DETACH DATABASE playlist")}
    }

    private fun build(source:SQLiteDatabase,dest:SQLiteDatabase,filter:String,key:String,check:()->Unit,
                      signal:CancellationSignal?) {
        if(source===dest)copyNames(source,dest,filter)
        dest.execSQL("CREATE TABLE live_groups(name TEXT PRIMARY KEY,label TEXT NOT NULL,n INTEGER NOT NULL)")
        dest.compileStatement("UPDATE live_names SET title=? WHERE rid=?").use {update->
            var last=0L
            do {
                check()
                val batch=dest.rawQuery("SELECT rid,title FROM live_names WHERE rid>? AND title GLOB ' *' ORDER BY rid LIMIT 256",
                    arrayOf(last.toString()),signal).use {c->buildList {
                    while(c.moveToNext())add(c.getLong(0) to c.getString(1))
                }}
                for((id,title) in batch) {
                    update.bindString(1,compact(title));update.bindLong(2,id);update.executeUpdateDelete()
                    last=id
                }
            }while(batch.size==256)
        }
        check()
        dest.execSQL("CREATE INDEX live_pos ON live_names(pos)")
        dest.execSQL("CREATE INDEX live_num ON live_names(num,pos)")
        dest.execSQL("CREATE INDEX live_title ON live_names(title,pos)")
        check()
        val positions=if(dest===source)"live_names t ON t.pos=g.position"
            else "(SELECT position FROM records WHERE $filter) t ON t.position=g.position"
        dest.compileStatement("INSERT INTO live_groups VALUES(?,?,?)").use {insert->
            source.rawQuery("SELECT g.group_name,COUNT(*) FROM record_groups g JOIN $positions GROUP BY g.group_name",null,signal).use {c->
                while(c.moveToNext()) {
                    if(c.position%256==0)check()
                    val group=c.getString(0)
                    insert.bindString(1,group);insert.bindString(2,LiveNames.normalize(group))
                    insert.bindLong(3,c.getLong(1));insert.executeInsert()
                }
            }
        }
        dest.execSQL("CREATE INDEX live_group_label ON live_groups(label,name)")
        dest.execSQL("CREATE TABLE live_format(signature TEXT NOT NULL)")
        dest.execSQL("INSERT INTO live_format VALUES(?)",arrayOf(key))
    }

    // Most large provider lists use ASCII. Avoid allocating Unicode normalizers for that common case.
    fun compact(name:String):String {
        if(name.any {it.code>127})return LiveNames.normalize(name).replace(" ","")
        return buildString(name.length) {
            for(ch in name)when(ch) {
                in 'A'..'Z' -> append(ch.lowercaseChar())
                in 'a'..'z',in '0'..'9' -> append(ch)
                else -> Unit
            }
        }
    }

    /** Existing 0.14 snapshots remain readable while a requested sort/search is prepared.
     * Cache eviction is harmless. No upgrade or exclusive lock runs on the initial catalog path. */
    class Legacy(private val folder:File) {
        private val locks=Array(16){Any()}
        private fun lock(id:String)=locks[id.hashCode() and 15]
        private fun file(id:String)=File(folder,"$id.sqlite")
        fun remove(id:String)=synchronized(lock(id)) {SQLiteDatabase.deleteDatabase(file(id))}

        /** During migration, a selective search need not wait for sorting and group indexes.
         * Never discard an accented, punctuated or otherwise non-ASCII candidate. Broad queries
         * fall through to the shared index instead of making a second full copy. */
        fun matches(db:SQLiteDatabase,stored:PlaylistStored,text:String,signal:CancellationSignal):Boolean {
            val words=LiveNames.normalize(text.take(300))
            val longest=words.split(' ').maxByOrNull(String::length)?.takeIf {it.length>=2} ?: return false
            val number=words.toIntOrNull() ?: -1
            val sql="""SELECT rowid,position,number,name FROM records
                WHERE ${eligible(stored.settings.contentOverride)}
                AND (number=? OR $NON_ASCII_NAME OR instr(lower(replace(name,' ','')),?)>0)
                LIMIT 4097"""
            db.rawQuery(sql,arrayOf(number.toString(),longest),signal).use {c->
                if(c.count>4096)return false
                db.execSQL("CREATE TEMP TABLE live_names$COLUMNS")
                db.compileStatement("INSERT INTO live_names VALUES(?,?,?,?)").use {insert->
                    while(c.moveToNext()) {
                        signal.throwIfCanceled()
                        insert.bindLong(1,c.getLong(0));insert.bindLong(2,c.getLong(1))
                        insert.bindLong(3,if(c.isNull(2))UNNUMBERED.toLong() else c.getLong(2))
                        insert.bindString(4,compact(c.getString(3)));insert.executeInsert()
                    }
                }
            }
            return true
        }

        private fun signature(db:SQLiteDatabase,stored:PlaylistStored):String {
            val source=stored.source
            return "${mode(stored.settings.contentOverride)}:${Os.stat(db.path).st_ino}:${source.updated}:${source.revision}:${stored.classificationVersion}"
        }

        /** The immutable sidecar is renamed only once fully built. Reads never wait on the builder. */
        fun available(db:SQLiteDatabase,stored:PlaylistStored):Boolean {
            if(ready(db,mode(stored.settings.contentOverride)))return true
            val path=file(stored.source.id)
            if(!path.isFile)return false
            return try {
                db.execSQL("ATTACH DATABASE ? AS live_cache",arrayOf(path.path))
                val valid=db.rawQuery("SELECT 1 FROM live_cache.live_format WHERE signature=?",
                    arrayOf(signature(db,stored))).use {it.moveToFirst()}
                if(!valid)db.execSQL("DETACH DATABASE live_cache")
                valid
            }catch(_:android.database.sqlite.SQLiteException) {
                runCatching {db.execSQL("DETACH DATABASE live_cache")}
                false
            }
        }

        fun attach(db:SQLiteDatabase,stored:PlaylistStored,signal:CancellationSignal) {
            val id=stored.source.id
            val path=file(id)
            val override=stored.settings.contentOverride
            val key=signature(db,stored)
            synchronized(lock(id)) {
                signal.throwIfCanceled()
                if(path.isFile && !runCatching {
                        SQLiteDatabase.openDatabase(path.path,null,SQLiteDatabase.OPEN_READONLY).use {ready(it,key)}
                    }.getOrDefault(false))SQLiteDatabase.deleteDatabase(path)
                if(!path.isFile) {
                    folder.mkdirs()
                    val draft=File.createTempFile("live-",".db",folder)
                    try {
                        SQLiteDatabase.openOrCreateDatabase(draft,null).use {temp->
                            temp.execSQL("PRAGMA temp_store=FILE")
                            copyNames(db,temp,eligible(override))
                            temp.beginTransaction()
                            try {
                                build(db,temp,eligible(override),key,signal::throwIfCanceled,signal)
                                temp.setTransactionSuccessful()
                            }finally {temp.endTransaction()}
                        }
                        if(!draft.renameTo(path))throw IOException("Impossibile aggiornare la ricerca dei canali.")
                    } finally {SQLiteDatabase.deleteDatabase(draft)}
                }
                db.execSQL("ATTACH DATABASE ? AS live_cache",arrayOf(path.path))
            }
        }
    }
}
