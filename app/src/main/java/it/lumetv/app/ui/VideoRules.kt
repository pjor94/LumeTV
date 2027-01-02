package it.lumetv.app.ui

import android.content.SharedPreferences
import it.lumetv.app.data.*
import it.lumetv.core.VodKind
import org.json.JSONArray
import org.json.JSONObject

/** Persist the rule, never the materialised results or any playback credentials. */
internal data class VideoRule(val name:String, val query:VideoQuery)

internal object VideoRules {
    private const val KEY="vod14.collections"
    private const val HISTORY="vod14.search"
    private const val BLOCKED="vod14.hidden"
    private const val LAYOUT="vod14.layout"
    private const val SERVICES="video.catalog.sources"
    private const val CATALOG_ORDER = "video.catalog.order."
    const val PERSONAL = "personal"

    fun unifiedOrder(prefs: SharedPreferences, section: String): VideoOrder {
        val saved = prefs.getString(CATALOG_ORDER + section, null)
        return unifiedOrders.firstOrNull { it.name == saved } ?: VideoOrder.PLAYLIST
    }

    fun rememberUnifiedOrder(prefs: SharedPreferences, section: String, order: VideoOrder, search: String = "") {
        if (search.isNotBlank() || order !in unifiedOrders) return
        val saved = order.takeUnless { it == VideoOrder.PLAYLIST }?.name
        prefs.edit().putString(CATALOG_ORDER + section, saved).apply()
    }

    // An absent preference follows all available sources, including future additions.
    // A named subset survives temporary logouts without widening the user's filter.
    fun services(prefs: SharedPreferences): Set<String>? =
        prefs.getStringSet(SERVICES, null)?.toSet()

    fun setServices(prefs: SharedPreferences, selection: Set<String>?) {
        require(selection == null || selection.isNotEmpty())
        prefs.edit().putStringSet(SERVICES, selection?.toSet()).apply()
    }

    fun encode(q:VideoQuery)=JSONObject().apply {
        put("source",q.source); put("group",q.group); put("text",q.text); put("genre",q.genre)
        put("kind",q.kind?.name); put("order",q.order.name); put("shelf",q.shelf.name)
        put("groupAliases",JSONArray(q.groupAliases)); put("savedOnly",q.savedOnly)
        put("yearFrom",q.yearFrom); put("yearTo",q.yearTo); put("unknownYear",q.unknownYear)
        put("minMinutes",q.minMinutes); put("maxMinutes",q.maxMinutes); put("maxRemainingMinutes",q.maxRemainingMinutes)
        put("unknownDuration", q.unknownDuration)
        put("quality",q.quality); put("language",q.language); put("minRating",q.minRating)
        put("watchState",q.watchState?.name); put("person",q.person); put("personId",q.personId)
        put("collectionId",q.collectionId); put("tmdbIds",JSONArray(q.tmdbIds))
        put("series",q.series); put("season",q.season); put("collapseSeries",q.collapseSeries)
        put("versionKey",q.versionKey); put("episodeFavoritesOnly",q.episodeFavoritesOnly)
        put("hiddenOnly",q.hiddenOnly); put("includeHidden",q.includeHidden)
    }

    private inline fun <reified E:Enum<E>> JSONObject.enum(key:String):E? =
        optString(key).takeIf {it.isNotBlank()}?.let {enumValueOf<E>(it)}

    fun decode(json:JSONObject):VideoQuery=with(json) {
        fun str(key:String)=(opt(key) as? String)?.takeIf {it.isNotBlank()}?.take(512)
        fun number(key:String)=optInt(key,-1).takeIf {it>=0}
        val ids=optJSONArray("tmdbIds")
        VideoQuery(source=str("source"),group=str("group"),text=str("text").orEmpty().take(300),genre=str("genre"),
            kind=enum<VodKind>("kind"),order=enum<VideoOrder>("order") ?: VideoOrder.PLAYLIST,
            shelf=enum<VideoShelf>("shelf") ?: VideoShelf.ALL,details=false,
            groupAliases=strings(optJSONArray("groupAliases"),256),savedOnly=optBoolean("savedOnly"),
            yearFrom=number("yearFrom"),yearTo=number("yearTo"),unknownYear=optBoolean("unknownYear"),
            minMinutes=number("minMinutes"),maxMinutes=number("maxMinutes"),maxRemainingMinutes=number("maxRemainingMinutes"),
            unknownDuration=optBoolean("unknownDuration"),
            quality=str("quality"),language=str("language"),minRating=optDouble("minRating").takeIf {it in 0.0..10.0},
            watchState=enum<VideoWatchState>("watchState"),person=str("person"),personId=number("personId"),
            collectionId=number("collectionId"),tmdbIds=List(minOf(ids?.length() ?: 0,100)) {ids!!.getInt(it)}.filter {it>0},
            series=str("series"),season=number("season"),collapseSeries=optBoolean("collapseSeries",true),versionKey=str("versionKey"),episodeFavoritesOnly=optBoolean("episodeFavoritesOnly"),
            hiddenOnly=optBoolean("hiddenOnly"),includeHidden=optBoolean("includeHidden"))
    }

    private fun array(p:SharedPreferences,key:String)=runCatching {JSONArray(p.getString(key,"[]"))}.getOrDefault(JSONArray())
    private fun strings(a:JSONArray?,limit:Int)=List(minOf(a?.length() ?: 0,limit)) {a!!.optString(it).take(512)}.filter(String::isNotBlank)
    fun collections(p:SharedPreferences):List<VideoRule> {
        val array=array(p,KEY)
        return (0 until minOf(array.length(),24)).mapNotNull {i->
            runCatching {
                val row=array.getJSONObject(i)
                VideoRule(row.getString("name").trim().take(60),decode(row.getJSONObject("query")))
            }.getOrNull()?.takeIf {it.name.isNotBlank()}
        }.distinctBy {it.name}
    }
    fun save(p:SharedPreferences,values:List<VideoRule>) {
        val data=JSONArray()
        values.distinctBy {it.name}.take(24).forEach {
            data.put(JSONObject().put("name",it.name).put("query",encode(it.query)))
        }
        p.edit().putString(KEY,data.toString()).apply()
    }
    fun history(p:SharedPreferences)=strings(array(p,HISTORY),10)
    fun remember(p:SharedPreferences,text:String) {
        if(text.isBlank())return
        p.edit().putString(HISTORY,JSONArray((listOf(text.trim().take(300))+history(p)).distinct().take(10)).toString()).apply()
    }
    fun clearHistory(p:SharedPreferences){p.edit().remove(HISTORY).apply()}
    fun hidden(p:SharedPreferences)=p.getStringSet(BLOCKED, emptySet()).orEmpty()
    fun layout(p:SharedPreferences)=strings(array(p,LAYOUT),64)
    fun setLayout(p:SharedPreferences,order:List<String>,hidden:Set<String>) {
        p.edit().putStringSet(BLOCKED,hidden.toSet()).putString(LAYOUT,JSONArray(order).toString()).apply()
    }
    private fun key(q:VideoQuery)="vod14.order."+when {
        q.shelf==VideoShelf.SAVED || q.savedOnly->"saved"
        q.shelf==VideoShelf.CONTINUE->"continue"
        q.kind==VodKind.MOVIE->"movies"
        q.kind==VodKind.EPISODE->"series"
        else->"all"
    }
    fun preferred(p:SharedPreferences,q:VideoQuery):VideoQuery {
        if(q.text.isNotBlank() || q.shelf==VideoShelf.NEXT)return q
        val initial=if(q.order in listOf(VideoOrder.CUSTOM,VideoOrder.SAVED_AT) && !q.usesFavorites)
            q.copy(order=VideoOrder.PLAYLIST) else q
        val order=p.getString(key(q),null)?.let {runCatching {VideoOrder.valueOf(it)}.getOrNull()} ?: return initial
        return q.copy(order=order)
    }
    fun rememberOrder(p:SharedPreferences,q:VideoQuery) {
        if(q.text.isBlank() && q.shelf!=VideoShelf.NEXT)p.edit().putString(key(q),q.order.name).apply()
    }
}

internal fun VideoOrder.label(query:VideoQuery)=when(this) {
    VideoOrder.PLAYLIST->when {
        query.text.isNotBlank()->"Pertinenza"
        query.shelf==VideoShelf.CONTINUE || query.shelf==VideoShelf.NEXT->"Ultima visione"
        else->"Ordine della lista"
    }
    VideoOrder.TITLE->"Titolo A–Z"
    VideoOrder.TITLE_DESC->"Titolo Z–A"
    VideoOrder.YEAR_DESC->"Anno · più recenti"
    VideoOrder.YEAR_ASC->"Anno · meno recenti"
    VideoOrder.ADDED->"Aggiunti di recente"
    VideoOrder.DURATION_ASC->"Durata · più brevi"
    VideoOrder.DURATION_DESC->"Durata · più lunghi"
    VideoOrder.RATING->"Valutazione più alta"
    VideoOrder.POPULARITY->"Popolarità"
    VideoOrder.LAST_WATCHED->"Ultima visione"
    VideoOrder.CUSTOM->"Ordine personale"
    VideoOrder.SAVED_AT->"Salvati di recente"
}

internal fun VideoWatchState.label()=when(this) {
    VideoWatchState.UNWATCHED->"Da iniziare"
    VideoWatchState.IN_PROGRESS->"In corso"
    VideoWatchState.WATCHED->"Visti"
}

internal fun VideoQuery.periodLabel()=when {
    unknownYear->"Senza anno"
    yearFrom==null && yearTo==null->null
    yearFrom==yearTo->yearFrom.toString()
    yearFrom==null->"Fino al $yearTo"
    yearTo==null->"Dal $yearFrom"
    else->"$yearFrom–$yearTo"
}

internal fun VideoQuery.durationLabel()=when {
    unknownDuration->"Senza durata"
    maxRemainingMinutes!=null->"Restano al massimo $maxRemainingMinutes min"
    minMinutes==null && maxMinutes==null->null
    minMinutes==null->"Entro $maxMinutes min"
    maxMinutes==null->"Da $minMinutes min"
    else->"$minMinutes–$maxMinutes min"
}
