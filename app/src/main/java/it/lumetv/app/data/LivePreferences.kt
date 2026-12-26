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
    POPULAR("Più guardati"), RECENT("Ultimi guardati")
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
    private val prefs = context.applicationContext.getSharedPreferences("live_channels", Context.MODE_PRIVATE)
    private fun key(source: String, field: String) = (if (source == BUILTIN_TV_SOURCE) "builtin" else source) + "/" + field
    private fun list(source: String, field: String): List<String> = runCatching {
        val values = JSONArray(prefs.getString(key(source, field), null) ?: "[]")
        List(values.length()) { values.getString(it) }
    }.getOrDefault(emptyList())
    private fun save(source: String, field: String, values: List<String>) {
        prefs.edit().putString(key(source, field), JSONArray(values).toString()).apply()
    }
    fun order(source: String) = LiveOrder.entries.firstOrNull { it.name == prefs.getString(key(source, "order"), null) } ?: LiveOrder.ORIGINAL
    fun setOrder(source: String, value: LiveOrder) {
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
    fun selectGroupForZap(source: String, group: String?) {
        // Freeze dynamic orders for the lifetime of a zapping session. Recording a new
        // channel must not move it to the front and bounce CH+ between two neighbours.
        prefs.edit().putString(key(source,"zap_ranks"), JSONArray(ranks(source,order(source))).toString())
            .putString(key(source,"zap_group"), group?.takeIf(String::isNotBlank))
            .putBoolean(key(source,"zap_enabled"), !group.isNullOrBlank()).apply()
    }
    /** Numeric tuning and "previous channel" can leave a group without touching the browser. */
    fun validateZap(channel:Channel):String? {
        if(channel.isVod || channel.isRadio) return null
        val group=activeZapGroup(channel.sourceId) ?: return null
        if(group in channel.groups || !channel.isPersonal && channel.family==group) return group
        selectGroupForZap(channel.sourceId,null)
        return null
    }
    fun zapGroup(source: String): String? = prefs.getString(key(source,"zap_group"),null)
    fun setZapGroupEnabled(source: String, enabled: Boolean) {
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
    internal fun played(channel: Channel) {
        if (channel.isRadio || channel.isVod) return
        val source = channel.sourceId
        val k = key(source, "plays")
        val plays = runCatching { JSONObject(prefs.getString(k, null) ?: "{}") }.getOrDefault(JSONObject())
        plays.put(channel.id, plays.optLong(channel.id) + 1)
        val recent = (listOf(channel.id) + list(source, "last")).distinct().take(40)
        val popular = (listOf(channel.id) + list(source, "top")).distinct().sortedByDescending { plays.optLong(it) }
        popular.drop(100).forEach { plays.remove(it) }
        prefs.edit().putString(k, plays.toString()).putString(key(source, "last"), JSONArray(recent).toString())
            .putString(key(source, "top"), JSONArray(popular.take(100)).toString()).apply()
    }
    private fun ranks(source: String, order: LiveOrder) = when (order) {
        LiveOrder.POPULAR -> list(source, "top")
        LiveOrder.RECENT -> list(source, "last")
        else -> emptyList()
    }
    fun query(q: PersonalCatalogQuery): PersonalCatalogQuery {
        if (q.kind != MediaKind.TV || q.content != PlaylistContentKind.LIVE || q.source == null || q.favoriteOrder || q.ids != null) return q
        val order = order(q.source)
        return q.copy(order=order, popular=ranks(q.source, order))
    }
    private fun sessionRanks(source:String,order:LiveOrder):List<String> {
        val key=key(source,"zap_ranks")
        if (!prefs.contains(key)) save(source,"zap_ranks",ranks(source,order))
        return list(source,"zap_ranks")
    }
    fun zapQuery(q:PersonalCatalogQuery):PersonalCatalogQuery {
        val request=query(q)
        val source=q.source ?: return request
        if(request.order!=LiveOrder.RECENT && request.order!=LiveOrder.POPULAR) return request
        return request.copy(popular=sessionRanks(source,request.order))
    }
    fun zapRows(rows:List<Channel>,source:String) = rows(rows,source,session=true)
    fun rows(rows: List<Channel>, source: String, text: String = "",session:Boolean=false): List<Channel> {
        val order = order(source)
        val sorted = when (order) {
            LiveOrder.ORIGINAL -> rows
            LiveOrder.NUMBER -> rows.sortedBy { it.displayNumber ?: Int.MAX_VALUE }
            LiveOrder.AZ, LiveOrder.ZA -> {
                val keys = rows.associate { it.id to LiveNames.normalize(it.name).replace(" ", "") }
                if (order==LiveOrder.AZ) rows.sortedBy { keys[it.id] } else rows.sortedByDescending { keys[it.id] }
            }
            else -> {
                val ranks = (if(session)sessionRanks(source,order) else ranks(source, order)).withIndex().associate { it.value to it.index }
                rows.sortedBy { ranks[it.id] ?: Int.MAX_VALUE }
            }
        }
        if (text.isBlank()) return sorted
        return sorted.map { it to LiveNames.rank(it.name,it.displayNumber,text) }
            .filter { it.second >= 0 }.sortedBy { it.second }.map { it.first }
    }
}
