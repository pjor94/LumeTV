package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.BUILTIN_TV_SOURCE
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Sparse layout only. Never write stream addresses, credentials, viewing history or device PINs. */
internal class LiveLayoutTransfer(private val app:Context) {
    private val live=LivePreferences(app)
    private val prefs=app.getSharedPreferences("live_channels",Context.MODE_PRIVATE)
    private val store=PersonalPlaylistStore(File(app.filesDir,"personal-playlists"))
    private fun source(id:String)=if(id==BUILTIN_TV_SOURCE)"builtin" else id
    private fun LiveLayout.ids()=buildSet {
        addAll(entries.keys)
        entries.values.forEach {it.variant?.let(::add)}
        moves.values.forEach {addAll(it.keys)}
    }
    private fun snapshot(id:String):JSONObject=JSONObject().put("version",1)
        .put("builtin",source(id)=="builtin").put("order",live.order(id).name)
        .put("layout",live.edits.export(id)).put("pins",JSONArray(live.pinned(id)))
        .put("hidden",JSONArray(live.hidden(id)))

    fun backup():JSONObject = JSONObject().also { out->
        prefs.all.keys.asSequence().filter {it.substringAfter('/') in setOf("edits","order","pins","hidden")}
            .map {it.substringBefore('/')}.distinct().filter {it=="builtin" || PersonalPlaylistStore.validId(it)}
            .forEach {out.put(it,snapshot(it))}
    }
    /** Keep existing settings when doing a merge restore. */
    @android.annotation.SuppressLint("UseKtx") // This write participates in backup rollback.
    fun restoreMissing(rows:JSONObject?,sources:Set<String>): () -> Unit {
        if(rows==null)return {}
        val existing=backup()
        val locks=LiveLocks(app)
        val changes=mutableMapOf<String,String>()
        rows.keys().forEach { id->
            if(!existing.has(id) && (id=="builtin" || id in sources) && !locks.hasLocks(id)) {
                val row=rows.getJSONObject(id)
                validate(id,row)
                changes["$id/edits"]=row.getString("layout")
                changes["$id/order"]=row.getString("order")
                changes["$id/pins"]=row.getJSONArray("pins").toString()
                changes["$id/hidden"]=row.getJSONArray("hidden").toString()
            }
        }
        if(changes.isEmpty())return {}
        val undo:()->Unit = {
            val remove=prefs.edit()
            for((key,value) in changes)if(prefs.getString(key,null)==value)remove.remove(key)
            remove.commit()
            Unit
        }
        val editor=prefs.edit()
        changes.forEach { (key,value)->editor.putString(key,value) }
        if(!editor.commit()){
            undo()
            throw java.io.IOException("Impossibile salvare l’ordine dei canali.")
        }
        return undo
    }
    fun export(id:String):JSONObject {
        val row=snapshot(id)
        val links=JSONObject()
        if(source(id)!="builtin") {
            val ids=live.edits.layout(id).ids()
            SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READONLY).use { db->
                val filter=store.liveRecordFilter(db)
                ids.chunked(250).forEach { batch->
                    db.rawQuery("""SELECT id,identity1,identity3 FROM records
                        WHERE id IN (${batch.joinToString(","){"?"}}) AND +active=1 AND $filter""",batch.toTypedArray()).use { c->
                        while(c.moveToNext())links.put(c.getString(0),JSONArray().put(c.getString(1).orEmpty()).put(c.getString(2)))
                    }
                }
            }
        }
        return row.put("keys",links)
    }

    data class Preview(val layout:LiveLayout,val count:Int,val skipped:Int)
    fun preview(id:String,row:JSONObject):Preview {
        val layout=validate(id,row)
        val requested=layout.ids()
        if(source(id)=="builtin" || requested.isEmpty())return Preview(layout,requested.size,0)
        val links=row.getJSONObject("keys")
        val mapped=mutableMapOf<String,String>()
        val used=hashSetOf<String>()
        SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READONLY).use { db->
            val filter=store.liveRecordFilter(db)
            fun unique(field:String,key:String):String? {
                if(key.isEmpty() || key.length>128)return null
                return db.rawQuery("SELECT id FROM records WHERE $field=? AND +active=1 AND $filter LIMIT 2",arrayOf(key))
                    .use {c-> if(c.moveToFirst() && c.count==1)c.getString(0) else null}
            }
            requested.forEach { old->
                val keys=links.optJSONArray(old)
                val match=unique("id",old) ?: unique("identity3",keys?.optString(1).orEmpty())
                    ?: unique("identity1",keys?.optString(0).orEmpty())
                if(match!=null && used.add(match))mapped[old]=match
            }
        }
        require(mapped.isNotEmpty()){"Nessun canale riconosciuto in questa lista."}
        val resolved=layout.copy(
            entries=layout.entries.mapNotNull {(id,edit)->mapped[id]?.let {dest->
                dest to edit.copy(variant=edit.variant?.let(mapped::get),hiddenVariant=edit.hiddenVariant && mapped.size==requested.size)
            }}.toMap(),
            moves=layout.moves.mapValues {(_,values)->values.mapNotNull {(id,n)->mapped[id]?.let {it to n}}.toMap()})
        return Preview(resolved,mapped.size,requested.size-mapped.size)
    }

    fun save(id:String,row:JSONObject,layout:LiveLayout) {
        require(!LiveLocks(app).hasLocks(id))
        validate(id,row)
        val key=source(id)
        live.edits.restore(key,layout.write())
        live.setOrder(key,LiveOrder.valueOf(row.getString("order")))
        prefs.edit().putString("$key/pins",row.getJSONArray("pins").toString())
            .putString("$key/hidden",row.getJSONArray("hidden").toString())
            .remove("$key/group").remove("$key/zap_group").remove("$key/zap_ranks").apply()
    }
    companion object {
        fun validate(id:String,row:JSONObject):LiveLayout {
            val builtin=id=="builtin" || id==BUILTIN_TV_SOURCE
            require((builtin || PersonalPlaylistStore.validId(id)) && row.getBoolean("builtin")==builtin)
            require(row.getInt("version")==1)
            LiveOrder.valueOf(row.getString("order"))
            for(field in listOf("pins","hidden")) {
                val values=row.getJSONArray(field)
                require(values.length()<=if(field=="pins")50 else BackupIO.MAX_ITEMS)
                for(i in 0 until values.length())require(values.getString(i).length in 1..512)
            }
            val layout=LiveLayout.read(row.getString("layout"))
            require(layout.entries.size<=BackupIO.MAX_ITEMS && layout.moves.size<=BackupIO.MAX_ITEMS)
            return layout
        }
    }
}
