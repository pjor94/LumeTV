package it.lumetv.app.ui

import android.content.Context
import it.lumetv.app.data.VideoCategory
import it.lumetv.app.data.VideoOrder
import it.lumetv.app.data.VideoQuery
import it.lumetv.app.data.VideoShelf
import it.lumetv.core.VodKind
import org.json.JSONArray

/** The route is the scope. A search refines that route regardless of its entry point. */
internal fun VideoQuery.refine(text: String) = copy(text = text.trim(), offset = 0, details = false)
internal fun VideoQuery.withoutCategory() = copy(group = null, groupAliases = emptyList())
internal fun VideoQuery.inCategory(value: VideoCategory) = copy(group = value.name, groupAliases = value.aliases)
internal fun VideoQuery.inCollection(kind: VodKind?, shelf: VideoShelf = VideoShelf.ALL) =
    copy(kind = kind, shelf = shelf, collapseSeries = shelf != VideoShelf.CONTINUE)
internal fun VideoQuery.toggleSaved():VideoQuery {
    val result=when {
    episodeFavoritesOnly -> copy(shelf=VideoShelf.ALL,savedOnly=false,episodeFavoritesOnly=false,collapseSeries=true)
    shelf==VideoShelf.SAVED -> copy(shelf=VideoShelf.ALL,savedOnly=false)
    shelf==VideoShelf.ALL -> copy(shelf=VideoShelf.SAVED,savedOnly=false)
    else -> copy(savedOnly=!savedOnly)
    }
    return if(!result.savedOnly && result.shelf!=VideoShelf.SAVED && order in listOf(VideoOrder.SAVED_AT,VideoOrder.CUSTOM))
        result.copy(order=VideoOrder.PLAYLIST) else result
}
internal fun VideoQuery.changeType(type:VodKind?):VideoQuery {
    val saved=shelf==VideoShelf.SAVED || savedOnly
    return inCollection(type,if(saved)VideoShelf.SAVED else VideoShelf.ALL)
        .copy(savedOnly=false,episodeFavoritesOnly=false,maxRemainingMinutes=null,offset=0)
}
internal val VideoQuery.withCriteria get()=yearFrom!=null || yearTo!=null || unknownYear || minMinutes!=null ||
    maxMinutes!=null || unknownDuration || maxRemainingMinutes!=null || quality!=null || language!=null || minRating!=null ||
    watchState!=null || person!=null || personId!=null || versionKey!=null || collectionId!=null ||
    tmdbIds.isNotEmpty() || savedOnly || episodeFavoritesOnly || hiddenOnly || includeHidden || series!=null ||
    season!=null || documentaries
internal fun VideoQuery.allVideos() = VideoQuery(text = text, details = false)
internal val VideoQuery.isScoped get() =
    withCriteria || source != null || group != null || genre != null || kind != null || shelf != VideoShelf.ALL
internal val VideoQuery.isHome get() =
    !withCriteria && text.isBlank() && group == null && genre == null && kind == null && shelf == VideoShelf.ALL && order == VideoOrder.PLAYLIST
internal fun videoCount(count: Int) = if (count == 1) "1 titolo" else "$count titoli"

/** Store only a short list of raw category keys. Resolve labels and availability from the current catalog. */
internal class VideoCategoryOrder(context: Context, genres: Boolean = false) {
    private val preferences = context.getSharedPreferences("video-category-order", Context.MODE_PRIVATE)
    private val profile=it.lumetv.app.data.VideoProfiles.get(context).active.value.id
    private val prefix = (if(profile=="default") "" else "$profile.") + if (genres) "genre." else "group."
    private fun read(key: String) = runCatching {
        val array = JSONArray(preferences.getString(prefix + key, "[]") ?: "[]")
        List(array.length().coerceAtMost(24)) { array.getString(it) }
    }.getOrDefault(emptyList())
    private var pinned = read("pinned")
    private var recent = read("recent")
    private fun save(key: String, names: List<String>) {
        preferences.edit().putString(prefix + key, JSONArray(names).toString()).apply()
    }
    fun pinned(name: String) = name in pinned
    fun used(name: String) = name in recent
    fun toggle(name: String) {
        pinned = if (pinned(name)) pinned - name else listOf(name) + pinned.take(23)
        save("pinned", pinned)
    }
    fun visit(name: String) {
        recent = listOf(name) + (recent - name).take(5)
        save("recent", recent)
    }
    private var hidden=preferences.getStringSet(prefix+"hidden",emptySet()).orEmpty().toSet()
    fun hidden(name:String)=name in hidden
    fun hasHidden()=hidden.isNotEmpty()
    fun hide(name:String) {
        hidden=if(name in hidden)hidden-name else hidden+name
        preferences.edit().putStringSet(prefix+"hidden",hidden).apply()
    }
    fun move(name:String,delta:Int) {
        if(name !in pinned)return
        val index=(pinned.indexOf(name)+delta).coerceIn(0,pinned.lastIndex)
        pinned=(pinned-name).toMutableList().apply {add(index,name)}
        save("pinned",pinned)
    }
    fun priority() = (pinned + recent).distinct().filterNot(::hidden)
    fun sorted(values: List<VideoCategory>): List<VideoCategory> {
        val ranks = priority().withIndex().associate { it.value to it.index }
        return if (ranks.isEmpty()) values else values.sortedBy { ranks[it.name] ?: Int.MAX_VALUE }
    }
}
