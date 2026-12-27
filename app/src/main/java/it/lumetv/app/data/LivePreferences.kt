package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import it.lumetv.core.PlaylistContentKind
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

enum class LiveOrder(val label: String) {
    ORIGINAL("Ordine della lista"), NUMBER("Numero canale"), AZ("Nome A–Z"), ZA("Nome Z–A"),
    POPULAR("Più guardati"), RECENT("Ultimi guardati"), CUSTOM("Personalizzato"),
    QUALITY("Qualità migliore"), FAVORITES("Preferiti in cima"), NEWEST("Aggiunti di recente"),
    RECOMMENDED("Consigliati per te")
}

/** Identical spelling rules for the small built-in catalogue and the TV-only SQLite index. */
object LiveNames {
    private val accents = Regex("\\p{M}+")
    private val gaps = Regex("[^\\p{L}\\p{N}]+")
    fun normalize(text: String): String {
        if (text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it==' ' } && "  " !in text)
            return text.trim().lowercase(Locale.ROOT)
        val plain = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return gaps.replace(accents.replace(plain, ""), " ").trim()
    }
    /** Lexical key with each run of digits ordered by its significant length, then value. */
    fun natural(compact:String):String {
        if(compact.none { it in '0'..'9' })return compact
        return buildString(compact.length+6) {
            var i=0
            while(i<compact.length) {
                if(compact[i] !in '0'..'9') {append(compact[i++]);continue}
                var start=i
                while(i<compact.length && compact[i] in '0'..'9')i++
                while(start<i-1 && compact[start]=='0')start++
                append('0');append((0x100+i-start).toChar());append(compact,start,i)
            }
        }
    }
    fun rank(name: String, number: Int?, text: String): Int {
        val query = normalize(text)
        if (query.isEmpty()) return 0
        if (number != null && query.toIntOrNull() == number) return 0
        val normalized = normalize(name)
        val needle = query.replace(" ", "")
        val title = normalized.replace(" ", "")
        return when {
            title == needle -> 1
            title.startsWith(needle) -> 2
            needle in title -> 3
            query.split(' ').all { it in normalized } -> 4
            else -> -1
        }
    }
}

/** Preferences are local to live television, including the numeric and text search history. */
class LivePreferences(context: Context) {
    // Browser, picker and playback can use separate LivePreferences instances. Scope the
    // temporary search override to this playback session. Never write it to preferences.
    private val app=context.applicationContext
    private companion object {
        val unfiltered=java.util.WeakHashMap<Context,Pair<String,String?>>()
    }
    private fun skipZapFilters(source:String,group:String?)=synchronized(unfiltered) {
        unfiltered[app]==(key(source,"zap_group") to group)
    }
    private fun clearZapOverride(source:String)=synchronized(unfiltered) {
        if(unfiltered[app]?.first==key(source,"zap_group"))unfiltered.remove(app)
        Unit
    }

    val edits=LiveEdits(context)
    private val preferences by lazy {ChannelPersonalization.get(context.applicationContext)}
    private val favorites=context.applicationContext.getSharedPreferences("lume",Context.MODE_PRIVATE)
    private val prefs = context.applicationContext.getSharedPreferences("live_channels", Context.MODE_PRIVATE)
    private fun key(source: String, field: String) = (if (source == BUILTIN_TV_SOURCE) "builtin" else source) + "/" + field
    private fun list(source: String, field: String): List<String> = runCatching {
        val values = JSONArray(prefs.getString(key(source, field), null) ?: "[]")
        List(values.length()) { values.getString(it) }
    }.getOrDefault(emptyList())
    private fun save(source: String, field: String, values: List<String>) {
        prefs.edit().putString(key(source, field), JSONArray(values).toString()).apply()
    }
    fun order(source: String, group:String?=null) = group?.let { edits.layout(source).orders[it] }
        ?: LiveOrder.entries.firstOrNull { it.name == prefs.getString(key(source, "order"), null) } ?: LiveOrder.ORIGINAL
    fun quality(source:String) = prefs.getInt(key(source,"quality"),-1).takeIf { it>=0 }
    fun market(source:String) = prefs.getString(key(source,"market"),null)
    fun setFilters(source:String,quality:Int?,market:String?) {
        clearZapOverride(source)
        prefs.edit().putInt(key(source,"quality"),quality ?: -1).putString(key(source,"market"),market).apply()
    }
    fun setOrder(source: String, value: LiveOrder,group:String?=null) {
        if(group!=null){
            edits.setGroupOrder(source,group,value)
            prefs.edit().remove(key(source, "zap_ranks")).apply()
            return
        }
        prefs.edit().putString(key(source, "order"), value.name).remove(key(source, "zap_ranks")).apply()
    }
    fun group(source: String): String? = prefs.getString(key(source, "group"), null)
    fun setGroup(source: String, group: String?) {
        val selected = group?.takeIf(String::isNotBlank)
        prefs.edit().putString(key(source,"group"),selected).apply()
        if (selected != null) save(source, "groups", (listOf(selected) + recentGroups(source)).distinct().take(10))
    }
    fun pinned(source: String) = list(source, "pins")
    internal fun recentGroups(source: String) = list(source, "groups")
    internal fun hidden(source: String) = list(source, "hidden")
    /** Only explicit moves, relative to the first unpinned group. Never snapshot the provider list. */
    internal fun tvGroupSlots(source: String): Map<String, Int> {
        val raw = prefs.getString(key(source, "tv_group_slots"), null) ?: return emptyMap()
        return runCatching {
            val json = JSONObject(raw)
            json.keys().asSequence().associateWith { json.getInt(it) }.filterValues { it in 1..1_000_000 }
        }.getOrDefault(emptyMap())
    }
    internal fun saveTvGroupSlots(source: String, positions: Map<String, Int>) {
        prefs.edit().putString(key(source, "tv_group_slots"),
            positions.takeIf { it.isNotEmpty() }?.let { JSONObject(it).toString() }).apply()
    }
    internal fun savePins(source: String, names: List<String>) = save(source, "pins", names.distinct().take(50))
    internal fun hide(source: String, name: String, hide: Boolean) {
        val old = hidden(source)
        save(source, "hidden", if (hide) (old + name).distinct() else old - name)
        if (hide) {
            savePins(source,pinned(source) - name)
            save(source, "groups", recentGroups(source) - name)
            if (group(source) == name) setGroup(source, null)
            if (zapGroup(source) == name) selectGroupForZap(source, null)
        }
    }
    fun history(source: String) = list(source, "history")
    fun remember(source: String, text: String) {
        val term = text.trim().take(300)
        if (term.isNotEmpty()) save(source, "history", (listOf(term) + history(source)).distinctBy { it.lowercase(Locale.ROOT) }.take(12))
    }
    fun clearHistory(source: String) { prefs.edit().remove(key(source, "history")).apply() }
    fun selectGroupForZap(source: String, group: String?, ignoreFilters:Boolean=false) {
        synchronized(unfiltered) {
            if(ignoreFilters)unfiltered[app]=key(source,"zap_group") to group
            else unfiltered.remove(app)
        }
        // Freeze dynamic orders for the lifetime of a zapping session. Recording a new
        // channel must not move it to the front and bounce CH+ between two neighbours.
        prefs.edit().putString(key(source,"zap_ranks"), JSONArray(ranks(source,order(source,group))).toString())
            .putString(key(source,"zap_group"), group?.takeIf(String::isNotBlank))
            .putBoolean(key(source,"zap_enabled"), !group.isNullOrBlank()).apply()
    }
    /** Numeric tuning and "previous channel" can leave a group without touching the browser. */
    fun validateZap(channel:Channel):String? {
        if(channel.isVod || channel.isRadio) return null
        val group=activeZapGroup(channel.sourceId) ?: return null
        if(group in edits.apply(channel).groups || !channel.isPersonal && channel.family==group) return group
        selectGroupForZap(channel.sourceId,null)
        return null
    }
    fun zapGroup(source: String): String? = prefs.getString(key(source,"zap_group"),null)
    fun setZapGroupEnabled(source: String, enabled: Boolean) {
        if(!enabled)clearZapOverride(source)
        prefs.edit().putBoolean(key(source,"zap_enabled"),enabled).apply()
    }
    fun activeZapGroup(source: String) = zapGroup(source)?.takeIf { prefs.getBoolean(key(source,"zap_enabled"),true) }
    fun zapFavorites(source: String, default: Boolean) = prefs.getBoolean(key(source,"zap_favorites"), default)
    fun setZapFavorites(source: String, value: Boolean) {
        prefs.edit().putBoolean(key(source,"zap_favorites"),value).apply()
    }
    internal fun resetZapFavorites() {
        prefs.edit().also { edit -> prefs.all.keys.filter { it.endsWith("/zap_favorites") }.forEach { edit.remove(it) } }.apply()
    }
    internal fun remove(source: String) {
        prefs.edit().also { edit -> prefs.all.keys.filter { it.startsWith(key(source, "")) }.forEach { edit.remove(it) } }.apply()
    }
    /** Keep the score of every channel actually watched. Only the displayed ranking is capped.
     * Each item decays with a 30-day half life, so a new habit can replace an old one. */
    internal fun played(channel:Channel)=watched(channel,15)
    internal fun watched(channel:Channel,seconds:Long,now:Long=System.currentTimeMillis()) {
        if(channel.isRadio || channel.isVod || seconds<=0)return
        val source=channel.sourceId
        val id=channel.id
        val scoreKey=key(source,"time/$id")
        val stampKey=key(source,"seen/$id")
        val old=runCatching {JSONObject(prefs.getString(key(source,"plays"),"{}") ?: "{}")}.getOrDefault(JSONObject())
        fun score(item:String):Double {
            val value=prefs.getLong(key(source,"time/$item"),old.optLong(item,0)*15_000)
            val delta=(now-prefs.getLong(key(source,"seen/$item"),now)).coerceAtLeast(0)
            return value*Math.pow(0.5,delta/(30.0*86_400_000))
        }
        val fresh=(score(id)+seconds*1000.0).toLong()
        val previous=list(source,"top")
        val weights=previous.associateWith(::score)
        val popular=(listOf(id)+previous).distinct().sortedByDescending {if(it==id)fresh.toDouble() else weights[it] ?: 0.0}
        val recent=(listOf(id)+list(source,"last")).distinct().take(40)
        prefs.edit().putLong(scoreKey,fresh).putLong(stampKey,now)
            .putString(key(source,"last"),JSONArray(recent).toString())
            .putString(key(source,"top"),JSONArray(popular.take(100)).toString()).apply()
    }
    private fun ranks(source: String, order: LiveOrder) = when (order) {
        LiveOrder.POPULAR -> list(source, "top")
        LiveOrder.RECENT -> list(source, "last")
        LiveOrder.FAVORITES -> {
            val ids=favorites.getStringSet("favorites",emptySet()).orEmpty()
            (preferences.order.filter {it in ids}+ids).distinct()
        }
        LiveOrder.RECOMMENDED -> {
            // Keep the first screen familiar and mix in current, on-device interests.
            val favorite=favorites.getStringSet("favorites",emptySet()).orEmpty()
            val top=list(source,"top")
            val recent=list(source,"last")
            (top+recent).distinct().sortedByDescending {
                (if(it in favorite)60 else 0)+top.indexOf(it).let { i->if(i<0)0 else 100-i }+
                    recent.indexOf(it).let { i->if(i<0)0 else 80-i*2 }
            }.take(100)
        }
        else -> emptyList()
    }
    fun query(q: PersonalCatalogQuery): PersonalCatalogQuery {
        if (q.kind != MediaKind.TV || q.content != PlaylistContentKind.LIVE || q.source == null || q.favoriteOrder || q.ids != null) return q
        val order = order(q.source,q.group)
        return q.copy(order=order, popular=ranks(q.source, order),editsKey=edits.export(q.source),
            quality=q.quality ?: quality(q.source),market=q.market ?: market(q.source))
    }
    private fun sessionRanks(source:String,order:LiveOrder):List<String> {
        val key=key(source,"zap_ranks")
        if (!prefs.contains(key)) save(source,"zap_ranks",ranks(source,order))
        return list(source,"zap_ranks")
    }
    fun zapQuery(q:PersonalCatalogQuery):PersonalCatalogQuery {
        val source=q.source ?: return query(q)
        val request=searchRequest(q,skipZapFilters(source,q.group))
        if(request.order !in setOf(LiveOrder.RECENT,LiveOrder.POPULAR,LiveOrder.RECOMMENDED)) return request
        return request.copy(popular=sessionRanks(source,request.order))
    }
    fun zapRows(rows:List<Channel>,source:String):List<Channel> {
        val group=activeZapGroup(source)
        return if(skipZapFilters(source,group))rows(rows,source,session=true,group=group,quality=null,market=null)
            else rows(rows,source,session=true,group=group)
    }
    fun rows(rows: List<Channel>, source: String, text: String = "",session:Boolean=false,
             group:String?=null,exactNumeric:Boolean=true,quality:Int?=quality(source),
             market:String?=market(source),order:LiveOrder=order(source,group)): List<Channel> {
        val state=edits.layout(source)
        val present=if(state.hidden.isEmpty())emptySet() else rows.mapTo(hashSetOf()) { it.id }
        val filtered=rows.asSequence().filter {
            val variant=state.entries[it.id]?.variant
            val hide=it.id in state.hidden && (variant==null || variant in present)
            !hide && (quality==null || LiveMatching.quality(it.name)==quality) &&
                (market==null || LiveMatching.market(it.name)==market)
        }.map(state::apply).filter {group==null || group in it.groups || !it.isPersonal && it.family==group}.toList()
        val sorted = when (order) {
            LiveOrder.ORIGINAL, LiveOrder.NEWEST -> filtered
            LiveOrder.NUMBER -> filtered.sortedWith(compareBy<Channel> { it.displayNumber ?: Int.MAX_VALUE }
                .thenBy { state.entries[it.id]?.number==null })
            LiveOrder.QUALITY -> filtered.sortedByDescending { LiveMatching.quality(it.name) }
            LiveOrder.AZ, LiveOrder.ZA -> {
                val keys = filtered.associate { it.id to LiveNames.natural(LiveCatalogIndex.compact(it.name)) }
                if (order==LiveOrder.AZ) filtered.sortedBy { keys[it.id] } else filtered.sortedByDescending { keys[it.id] }
            }
            LiveOrder.CUSTOM -> {
                val ids=filtered.associateBy { it.id }
                val occupied=customSlots(state.slots(group).filterKeys { it in ids },ids.size)
                val moved=occupied.values.toSet()
                val remaining=filtered.filterNot {it.id in moved}.iterator()
                filtered.indices.map {i->occupied[i]?.let(ids::getValue) ?: remaining.next()}
            }
            else -> {
                val ids=if(session && order!=LiveOrder.FAVORITES)sessionRanks(source,order) else ranks(source, order)
                val ranks = ids.withIndex().associate { it.value to it.index }
                filtered.sortedBy { ranks[it.id] ?: Int.MAX_VALUE }
            }
        }
        if (text.isBlank()) return sorted
        val number=text.trim().toIntOrNull()
        if(exactNumeric && number!=null){
            val exact=sorted.filter { it.displayNumber==number }
            if(exact.isNotEmpty())return exact.sortedBy { state.entries[it.id]?.number==null }
        }
        return sorted.map { it to LiveNames.rank(it.name,it.displayNumber,text) }
            .filter { it.second >= 0 }.sortedBy { it.second }.map { it.first }
    }
}
