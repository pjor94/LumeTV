package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteFullException
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException

/**
 * Dropping a large, already populated catalog can hold an EXCLUSIVE rollback-journal
 * lock for seconds. Keep playback and channel lookup on the published file until the
 * replacement has closed. The caller serializes source writes except at checkpoints.
 */
internal object VideoIndexMigration {
    private const val TOKEN = "video-migration"
    private const val SPACE = "Spazio insufficiente per aggiornare i video. La lista salvata resta disponibile."

    private fun SQLiteDatabase.value(key:String):String? =
        rawQuery("SELECT value FROM metadata WHERE key=?",arrayOf(key)).use {if(it.moveToFirst())it.getString(0) else null}

    private fun File.removeDraft() {
        delete()
        for(suffix in listOf("-journal","-shm","-wal"))File(path+suffix).delete()
    }

    /** Return null for first imports, small archives and current indexes. */
    fun migrate(store:PersonalPlaylistStore, stored:PlaylistStored, checkActive:()->Unit,
                progress:(String,Int,Int)->Unit, betweenChunks:()->Unit,
                onStart:(SQLiteDatabase)->Unit):VideoIndexInfo? {
        if(stored.source.count<2048)return null
        val id=stored.source.id
        val live=store.file(id)
        val token=SQLiteDatabase.openDatabase(live.path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
            val old=db.value("video-index") ?: return null
            if(old==VideoCatalogIndex.VERSION)return null
            checkActive()
            // A reimport gets its own database with a different token, even if name, id,
            // size and timestamps happen to be identical. A process restart can resume.
            val marker=db.value(TOKEN)?.takeIf {Regex("[0-9a-f-]{36}").matches(it)}
                ?: UUID.randomUUID().toString().also {
                    db.execSQL("INSERT OR REPLACE INTO metadata VALUES(?,?)",arrayOf(TOKEN,it))
                }
            onStart(db)
            marker
        }
        val draft=File(store.directory,".draft-video-$id-$token.sqlite")
        val copying=File(draft.path+".part")
        fun lowSpace()=store.directory.usableSpace in 1 until (live.length()+16L*1024*1024)
        try {
            if(!draft.exists()) {
                copying.removeDraft()
                if(lowSpace())throw IOException(SPACE)
                // No writer is admitted until the copy is complete. SQLite has recovered
                // any hot journal on open, and stored playlists use rollback journals.
                live.inputStream().use {input->copying.outputStream().use {output->
                    val buffer=ByteArray(256*1024)
                    while(true) {
                        checkActive()
                        val size=input.read(buffer)
                        if(size<0)break
                        output.write(buffer,0,size)
                    }
                    output.fd.sync()
                }}
                if(!copying.renameTo(draft))throw IOException("Copia temporanea dei video non disponibile.")
            }
            val result=VideoCatalogIndex.build(store,stored,draft,checkActive,progress,betweenChunks=betweenChunks)
            checkActive()
            // Metadata-only refreshes may have committed between chunks. Carry the exact
            // latest JSON forward, including settings, HTTP validators and retry state.
            val current=SQLiteDatabase.openDatabase(live.path,null,SQLiteDatabase.OPEN_READONLY).use {db->
                if(db.value(TOKEN)!=token || db.value("video-index")==null)throw CancellationException("Video source changed")
                requireNotNull(db.value("source"))
            }
            SQLiteDatabase.openDatabase(draft.path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
                if(db.value(TOKEN)!=token)throw IOException("Copia dei video non valida.")
                db.beginTransaction()
                try {
                    db.execSQL("UPDATE metadata SET value=? WHERE key='source'",arrayOf(current))
                    db.execSQL("DELETE FROM metadata WHERE key=?",arrayOf(TOKEN))
                    db.setTransactionSuccessful()
                }finally {db.endTransaction()}
            }
            checkActive()
            store.commit(draft,id)
            return result
        } catch(e:Exception) {
            // Normal cancellation (delete, source replacement) must never resurrect
            // the old list. Only a killed process leaves an eligible checkpoint.
            draft.removeDraft()
            if(e is SQLiteFullException || e is IOException && lowSpace())throw IOException(SPACE,e)
            throw e
        } finally {copying.removeDraft()}
    }
}
