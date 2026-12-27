package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import org.json.JSONArray
import org.json.JSONObject

/** The provider's channel ID remains the identity used for playback, guide and refresh. */
data class LiveEdit(
    val name: String? = null,
    val number: Int? = null,
    val variant: String? = null,
    val hiddenVariant: Boolean = false,
    val groups: Set<String> = emptySet(),
)

internal data class LiveLayout(
    val entries: Map<String,LiveEdit> = emptyMap(),
    val moves: Map<String,Map<String,Int>> = emptyMap(),
    val merged: Map<String,Set<String>> = emptyMap(),
    val aliases: Map<String,String> = emptyMap(),
    val orders: Map<String,LiveOrder> = emptyMap(),
) {
    val groups = merged + aliases.entries.associate { it.value to setOf(it.key) }
    val hidden = entries.filterValues { it.hiddenVariant }.keys
    val numbers = entries.mapNotNull { (id,e) -> e.number?.let { it to id } }.toMap()
    fun apply(channel: Channel):Channel {
        if(channel.isVod || channel.isRadio) return channel
        val edit=entries[channel.id]
        if(edit==null && groups.isEmpty())return channel
        val original=channel.groups
        val assigned=if(edit?.groups.isNullOrEmpty() && groups.isEmpty())original else buildSet {
            original.forEach { add(aliases[it] ?: it) }
            merged.forEach { (name,includes) ->
                if(original.any { it in includes } || !channel.isPersonal && channel.family in includes)add(name)
            }
            addAll(edit?.groups.orEmpty())
        }.toList()
        return channel.copy(name=edit?.name ?: channel.name,number=edit?.number ?: channel.number,
            numberKnown=edit?.number!=null || channel.numberKnown,groups=assigned,
            group=if(assigned!=original && assigned.isNotEmpty())assigned.joinToString(" · ") else channel.group)
    }
    fun slots(group: String?)=moves[group.orEmpty()] ?: moves[""].orEmpty()

    fun write():String {
        if(this==EMPTY)return ""
        val root=JSONObject()
        root.put("channels",JSONObject().also { rows->
            entries.forEach {(id,e)->
                val item=JSONObject().put("name",e.name).put("number",e.number).put("variant",e.variant)
                if(e.hiddenVariant)item.put("hidden",true)
                if(e.groups.isNotEmpty())item.put("groups",JSONArray(e.groups))
                rows.put(id,item)
            }
        })
        root.put("moves",JSONObject(moves))
        root.put("groups",JSONObject().also { g->merged.forEach {(name,parts)->g.put(name,JSONArray(parts))} })
        root.put("aliases",JSONObject(aliases))
        root.put("orders",JSONObject(orders.mapValues { it.value.name }))
        return root.toString()
    }
    companion object {
        val EMPTY=LiveLayout()
        fun read(raw:String):LiveLayout {
            if(raw.isBlank())return EMPTY
            require(raw.length<=16*1024*1024)
            val root=JSONObject(raw)
            fun String.checked(max:Int=512)=also {require(isNotBlank() && length<=max && '\u0000' !in this)}
            fun JSONArray?.names()=if(this==null)emptySet() else buildSet {
                for(i in 0 until length())add(getString(i).checked())
            }
            fun <V> JSONObject.mapping(key:String,transform:(JSONObject,String)->V):Map<String,V> {
                val rows=optJSONObject(key) ?: return emptyMap()
                return rows.keys().asSequence().associateWith { k->
                    if(k.isNotEmpty() || key!="moves")k.checked()
                    transform(rows,k)
                }
            }
            return LiveLayout(
                root.mapping("channels") {rows,id->
                    val e=rows.getJSONObject(id)
                    LiveEdit(if(e.has("name"))e.getString("name").checked(160) else null,
                        if(e.has("number"))e.getInt("number").also {require(it in 1..999999)} else null,
                        if(e.has("variant"))e.getString("variant").checked() else null,
                        e.optBoolean("hidden"),e.optJSONArray("groups").names())
                },
                root.mapping("moves") {rows,g->rows.mapping(g) { positions,id->
                    positions.getInt(id).also { require(it in 1..1_000_000) }
                }},
                root.mapping("groups") {g,name->g.getJSONArray(name).names()},
                root.mapping("aliases") {a,name->a.getString(name).checked()},
                root.mapping("orders") {o,name->LiveOrder.valueOf(o.getString(name))}
            )
        }
    }
}

/** A one-based block insertion. Work only on changed slots, never build the provider sequence. */
internal class LiveInsertion(val origins:Map<String,Int>,val first:Int) {
    private val removed=origins.values.sorted()
    init {
        require(first>=1 && first+origins.size-1<=1_000_000 && origins.isNotEmpty())
        require(removed.first()>=1 && removed.toSet().size==origins.size)
    }

    /** Index to read in the old sequence for a neighbour, or null inside the selected block. */
    fun previousPosition(position:Int):Int? {
        if(position in first until first+origins.size)return null
        var index=if(position<first)position else position-origins.size
        for(slot in removed)if(slot<=index)index++ else break
        return index
    }

    fun slots(previous:Map<String,Int>):Map<String,Int> = buildMap {
        for((id,old) in previous)if(id !in origins) {
            val rank=removed.binarySearch(old)
            val unshifted=old-(if(rank<0)-rank-1 else rank)
            put(id,(if(unshifted>=first)unshifted+origins.size else unshifted).coerceIn(1,1_000_000))
        }
        origins.keys.forEachIndexed { index,id->put(id,first+index) }
    }
}

/** Only editor fields are undoable. Viewing history, PIN grants and other sections stay untouched. */
internal data class LiveEditCheckpoint(val values:Map<String,Any?>)

/** Sparse changes only. A 200k-entry playlist with three moved channels stores three positions. */
class LiveEdits(context:Context) {
    private val prefs=context.applicationContext.getSharedPreferences("live_channels",Context.MODE_PRIVATE)
    private fun key(source:String)=if(source==BUILTIN_TV_SOURCE)"builtin" else source
    private val cached=mutableMapOf<String,Pair<String,LiveLayout>>()
    fun export(source:String)=prefs.getString(key(source)+"/edits",null).orEmpty()
    internal fun layout(source:String)=snapshot(source).second
    /** Cache keys and rows must refer to the same revision even if an edit is saved mid-query. */
    internal fun snapshot(source:String):Pair<String,LiveLayout> = synchronized(lock) {
        val value=export(source)
        if(value.isEmpty())return@synchronized emptySnapshot
        cached[key(source)]?.takeIf { it.first==value } ?: (value to runCatching { LiveLayout.read(value) }
            .getOrDefault(LiveLayout.EMPTY)).also { cached[key(source)]=it }
    }
    private fun write(source:String,layout:LiveLayout,order:LiveOrder?=null,reset:Boolean=false) {
        val k=key(source)
        val raw=layout.write()
        require(raw.length<=16*1024*1024) // Keep every saved layout within the reader's limit.
        val editor=prefs.edit().putString("$k/edits",raw.ifBlank { null })
        if(order!=null)editor.putString("$k/order",order.name)
        if(reset)listOf("group","zap_group","zap_ranks","zap_enabled","pins","groups","hidden","market","quality","tv_group_slots").forEach {editor.remove("$k/$it")}
        editor.apply()
        cached[k]=raw to layout
    }
    fun restore(source:String,value:String)=synchronized(lock) { write(source,LiveLayout.read(value)) }
    internal fun checkpoint(source:String):LiveEditCheckpoint = synchronized(lock) {
        val prefix=key(source)+"/"
        val fields=listOf("edits","order","group","zap_group","zap_ranks","pins","groups","hidden","market","tv_group_slots")
        val rows=fields.associateWithTo(mutableMapOf<String,Any?>()) {prefs.getString(prefix+it,null)}
        rows["quality"]=prefs.getInt(prefix+"quality",-1)
        rows["zap_enabled"]=prefs.getBoolean(prefix+"zap_enabled",true)
        LiveEditCheckpoint(rows)
    }
    internal fun undo(source:String,before:LiveEditCheckpoint,after:LiveEditCheckpoint)=synchronized(lock) {
        val current=checkpoint(source)
        val changed=after.values.filter { (k,value)->value!=before.values[k] }
        if(changed.any { (k,value)->current.values[k]!=value })return@synchronized false
        val editor=prefs.edit()
        for(field in changed.keys) {
            val name=key(source)+"/"+field
            when(val value=before.values[field]) {
                is Boolean -> editor.putBoolean(name,value)
                is Int -> editor.putInt(name,value)
                else -> editor.putString(name,value as String?)
            }
        }
        editor.apply()
        cached.remove(key(source))
        true
    }
    fun apply(channel:Channel):Channel=if(channel.isRadio || channel.isVod)channel else layout(channel.sourceId).apply(channel)
    fun entries(source:String)=layout(source).entries
    fun entry(source:String,id:String)=entries(source)[id] ?: LiveEdit()
    fun groups(source:String)=layout(source).groups
    fun aliases(source:String)=layout(source).aliases
    fun position(source:String,id:String,group:String?=null)=layout(source).slots(group)[id]
    fun set(source:String,id:String,entry:LiveEdit)=setAll(source,mapOf(id to entry))
    fun setAll(source:String,entries:Map<String,LiveEdit>,newGroup:String?=null)=synchronized(lock) {
        val current=layout(source)
        val values=current.entries.toMutableMap()
        for((id,e) in entries){
            require(id.isNotBlank() && (e.number==null || e.number in 1..999999))
            val clean=e.copy(name=e.name?.trim()?.take(160)?.takeIf(String::isNotEmpty))
            if(clean==LiveEdit())values.remove(id) else values[id]=clean
        }
        val groups=if(newGroup==null)current.merged else {
            require(newGroup.isNotBlank() && newGroup !in current.groups)
            current.merged+(newGroup to emptySet<String>())
        }
        write(source,current.copy(entries=values,merged=groups))
    }
    fun move(source:String,id:String,position:Int,group:String?=null,previous:Int?=null)=synchronized(lock) {
        val current=layout(source)
        val target=position.coerceIn(1,1_000_000)
        val slots=current.slots(group)
        val before=slots[id] ?: previous
        val shifted=slots.filterKeys { it!=id }.mapValues { (_,p)->
            when {
                before!=null && p>before && p<=target -> p-1
                p>=target && (before==null || p<before) -> (p+1).coerceAtMost(1_000_000)
                else -> p
            }
        }+(id to target)
        write(source,current.copy(moves=current.moves+(group.orEmpty() to shifted),
            orders=if(group==null)current.orders else current.orders+(group to LiveOrder.CUSTOM)),
            if(group==null)LiveOrder.CUSTOM else null)
    }
    internal fun insert(source:String,group:String?,plan:LiveInsertion,visibleSlots:Map<String,Int>)=synchronized(lock) {
        val current=layout(source)
        // Keep unavailable variants' old positions, but move only the visible subset.
        // A group inheriting the global order gets its own, group-relative subset.
        val saved=current.moves[group.orEmpty()].orEmpty()
        val slots=(saved-visibleSlots.keys)+plan.slots(visibleSlots)
        write(source,current.copy(moves=current.moves+(group.orEmpty() to slots),
            orders=if(group==null)current.orders else current.orders+(group to LiveOrder.CUSTOM)),
            if(group==null)LiveOrder.CUSTOM else null)
    }
    fun reset(source:String,id:String)=synchronized(lock) {
        val current=layout(source)
        write(source,current.copy(entries=(current.entries-id).mapValues {(_,e)->
            if(e.variant==id)e.copy(hiddenVariant=false,variant=null) else e
        }.filterValues { it!=LiveEdit() },moves=current.moves.mapValues {it.value-id}.filterValues { it.isNotEmpty() }))
    }
    fun reset(source:String)=synchronized(lock) { write(source,LiveLayout.EMPTY,LiveOrder.ORIGINAL,true) }
    fun setGroupOrder(source:String,group:String,order:LiveOrder?)=synchronized(lock) {
        val current=layout(source)
        write(source,current.copy(orders=if(order==null)current.orders-group else current.orders+(group to order)))
    }
    fun group(source:String,name:String,includes:Set<String> = emptySet())=synchronized(lock) {
        val current=layout(source)
        val parts=includes.flatMapTo(linkedSetOf()) {current.groups[it] ?: setOf(it)}
        write(source,current.copy(merged=current.merged+(name to parts)))
    }
    fun removeGroup(source:String,name:String)=rename(source,name,null)
    fun renameGroup(source:String,old:String,new:String)=rename(source,old,new)
    private fun rename(source:String,old:String,new:String?)=synchronized(lock) {
        if(old==new)return@synchronized
        val current=layout(source)
        val orig=current.aliases.entries.firstOrNull { it.value==old }?.key ?: old
        fun <V> Map<String,V>.changed(): Map<String,V> = if(old !in this)this
            else if(new==null)this-old else this-old+(new to getValue(old))
        val aliases=if(old in current.merged)current.aliases else if(new==null || new==orig)current.aliases-orig
            else current.aliases+(orig to new)
        val entries=current.entries.mapValues {(_,e)->
            if(old !in e.groups)e else e.copy(groups=(e.groups-old)+listOfNotNull(new))
        }.filterValues {it!=LiveEdit()}
        write(source,current.copy(entries=entries,moves=current.moves.changed(),merged=current.merged.changed(),
            aliases=aliases,orders=current.orders.changed()))
        val k=key(source)
        val editor=prefs.edit()
        for(field in listOf("group","zap_group"))if(prefs.getString("$k/$field",null)==old)editor.putString("$k/$field",new)
        for(field in listOf("groups","pins","hidden")){
            val raw=prefs.getString("$k/$field",null) ?: continue
            val previous=runCatching {JSONArray(raw)}.getOrNull() ?: continue
            val names=(0 until previous.length()).mapNotNull {previous.optString(it).let {name->if(name==old)new else name}}
            editor.putString("$k/$field",JSONArray(names.distinct()).toString())
        }
        prefs.getString("$k/tv_group_slots",null)?.let { raw ->
            val slots=runCatching {JSONObject(raw)}.getOrNull() ?: return@let
            val position=slots.remove(old) ?: return@let
            if(new!=null)slots.put(new,position)
            editor.putString("$k/tv_group_slots",if(slots.length()==0)null else slots.toString())
        }
        editor.apply()
    }
    companion object {
        private val lock=Any()
        private val emptySnapshot="" to LiveLayout.EMPTY
    }
}

/** Resolve clamped/duplicate target slots once per edited list page. */
internal fun customSlots(positions: Map<String,Int>,total:Int):Map<Int,String> {
    var last=total
    val result=linkedMapOf<Int,String>()
    val ordered=positions.entries.sortedBy { it.value }
    for(index in ordered.indices.reversed()) {
        val (id,n)=ordered[index]
        val at=minOf(last-1,maxOf(index,n-1))
        if(at>=0)result[at]=id
        last=at
    }
    return result
}

/** If the provider removes a preferred stream, do not hide the remaining alternatives. */
internal fun LiveLayout.hiddenOn(db:android.database.sqlite.SQLiteDatabase,stored:PlaylistStored,
                                 signal:android.os.CancellationSignal,excluded:Set<String>):Set<String> {
    if(hidden.isEmpty())return emptySet()
    val content=if(stored.settings.contentOverride==null)" AND content='LIVE'" else ""
    val active=hashMapOf<String,Boolean>()
    return hidden.filterTo(hashSetOf()) { id->
        val preferred=entries[id]?.variant
        preferred==null || preferred !in excluded && active.getOrPut(preferred) {
            db.rawQuery("SELECT 1 FROM records WHERE active=1 AND kind='TV' AND id=?$content",
                arrayOf(preferred),signal).use {it.moveToFirst()}
        }
    }
}
