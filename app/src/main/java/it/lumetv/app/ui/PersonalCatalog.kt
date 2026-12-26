package it.lumetv.app.ui

import it.lumetv.app.data.PersonalCatalogQuery
import it.lumetv.app.data.PersonalPlaylistRepository
import it.lumetv.core.Channel
import kotlinx.coroutines.CoroutineScope
import androidx.core.view.doOnPreDraw
import kotlin.coroutines.resume

/** Avoid invalidating the first page with logo, guide and unrelated source updates
 * while RecyclerView is measuring and laying out the saved Canali selection. */
internal suspend fun android.view.View.awaitLiveFrame() {
    kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        doOnPreDraw { view ->
            view.postOnAnimation {
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
    }
}

/** Shared lazy catalog for touch and D-pad; it has no pagination controls. */
class PersonalCatalog(scope:CoroutineScope,private val repository:PersonalPlaylistRepository,
    changed:(ContinuousCatalog.Change)->Unit,private val channels:it.lumetv.app.data.ChannelRepository?=null) {
    val data=ContinuousCatalog<Channel>(scope,changed=changed)
    private var restoredPosition:Int?=null
    private var lastQuery:PersonalCatalogQuery?=null
    private val positions=object:LinkedHashMap<PersonalCatalogQuery,Int>(16,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<PersonalCatalogQuery,Int>?)=size>12
    }
    // Recording a play changes the ranking but should not erase the scroll anchor.
    private fun positionKey(query:PersonalCatalogQuery)=query.copy(
        ids=query.ids?.let {emptySet()},popular=emptyList(),
        // Keep only the viewport here. bind() below still keys page data on every edit.
        editsKey=if(query.liveTv)"" else query.editsKey
    )
    val offset get()=data.anchor
    val total get()=data.size
    val rows get()=data.cached
    val loading get()=data.loading
    val error get()=if(data.hasError)"Impossibile caricare la lista. Riprova." else ""
    fun bind(query:PersonalCatalogQuery):Boolean {
        if(query!=lastQuery)lastQuery?.let {positions[positionKey(it)]=data.anchor}
        val position=restoredPosition ?: if(query==lastQuery)data.anchor else positions[positionKey(query)] ?: 0
        val immediate = query.kind==it.lumetv.core.MediaKind.TV && query.content==it.lumetv.core.PlaylistContentKind.LIVE && query.text.isBlank()
        val delay=when {
            immediate -> 0L
            query.liveTv && it.lumetv.app.data.liveNumber(query.text)!=null -> 55L
            else -> 120L
        }
        val reset=data.bind(Triple(query,repository.version.value,channels?.personalization?.revision?.value),
            position,seed=if(immediate && position==0)channels?.takeFirstLive(query) else null,delayMs=delay) {offset->
            val request=query.copy(offset=offset,limit=data.blockSize)
            val page=when {
                channels==null -> repository.catalog(request)
                immediate && offset==0 -> channels.firstLivePage(request)
                else -> channels.catalog(request)
            }
            page.rows to page.total
        }
        if(reset){restoredPosition=null;lastQuery=query}
        return reset
    }
    fun hide()=Unit
    fun restore(value:Int){restoredPosition=value.coerceAtLeast(0)}
    fun resetPosition(){positions.clear();restoredPosition=0;data.close()}
}
