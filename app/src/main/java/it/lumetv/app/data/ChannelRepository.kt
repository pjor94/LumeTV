package it.lumetv.app.data

import android.content.Context
import android.util.AtomicFile
import it.lumetv.app.integration.IntegrationStore
import it.lumetv.core.Channel
import it.lumetv.core.ChannelNavigation
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ChannelRepository(context: Context, private val http: Transport) {
    private class BuiltinCache {
        val loading = Mutex()
        val refreshing = Mutex()
        @Volatile var livePage:WarmLive?=null
        @Volatile var channels: List<Channel>? = null
    }
    companion object {
        private val catalogs = java.util.WeakHashMap<Context, BuiltinCache>()
    }
    private val app = context.applicationContext
    private val shared = synchronized(catalogs) { catalogs.getOrPut(app) { BuiltinCache() } }
    private val prefs = app.getSharedPreferences("lume", Context.MODE_PRIVATE)
    private val cache = AtomicFile(File(app.filesDir, "channels.m3u"))
    private val store = object : CatalogStore {
        override var lastSuccess: Long
            get() = prefs.getLong("catalog_updated", 0)
            set(value) { prefs.edit().putLong("catalog_updated", value).apply() }
        override var lastAttempt: Long
            get() = prefs.getLong("catalog_attempted", 0)
            set(value) { prefs.edit().putLong("catalog_attempted", value).apply() }
        override fun read(): String? = synchronized(IntegrationStore.cacheLock) { if (cache.baseFile.exists() || File(cache.baseFile.path + ".bak").exists())
            cache.openRead().bufferedReader().use { it.readText() } else null }
        override fun write(text: String) = synchronized(IntegrationStore.cacheLock) {
            val output = cache.startWrite()
            try { output.write(text.toByteArray(Charsets.UTF_8)); cache.finishWrite(output) }
            catch (error: Exception) { cache.failWrite(output); throw error }
        }
    }
    private val sync = CatalogSync(http, store, { app.assets.open("channels.m3u").bufferedReader().use { it.readText() } })
    private val radios = RadioRepository(app, http)
    val personal = PersonalPlaylistRepository.get(app)
    val live = LivePreferences(app)
    val personalization = ChannelPersonalization.get(app)
    val lastUpdated: Long get() = store.lastSuccess
    // Read only. Every mutation below copies the set before passing it to an editor.
    private val favoriteIds get() = prefs.getStringSet("favorites", emptySet()).orEmpty()
    val recentIds: List<String> get() = prefs.getString("recent_channels", "").orEmpty().split(',').filter { it.isNotEmpty() }
    fun recent(channels: List<Channel>): List<Channel> = recentIds.mapNotNull { id -> channels.firstOrNull { it.id == id } }
    var lastChannelId: String?
        get() = prefs.getString("last_channel", null)
        private set(value) { prefs.edit().putString("last_channel", value).apply() }
    val lastIntegratedChannelId: String? get() = prefs.getString("last_tv_channel", prefs.getString("last_channel", null))

    fun recordPlayback(channel: Channel) {
        synchronized(IntegrationStore.cacheLock) {
            val now = System.currentTimeMillis()
            val editor = prefs.edit()
            if (!channel.isRadio && !channel.isPersonal) editor.putString("last_tv_channel", channel.id).putLong("last_tv_played_at", now)
            else if (channel.isRadio && !channel.isPersonal && !prefs.contains("last_tv_channel")) {
                // Preserve the pre-radio last TV entry when upgrading an existing installation.
                prefs.getString("last_channel", null)?.takeIf { id -> shared.channels.orEmpty().any {it.id==id && !it.isPersonal} }?.let { editor.putString("last_tv_channel", it)
                    .putLong("last_tv_played_at", prefs.getLong("last_played_at", 0)) }
            }
            editor.putString("last_channel", channel.id).putLong("last_played_at", now)
                .putString("recent_channels", (listOf(channel.id) + recentIds.filterNot { it == channel.id }).take(40).joinToString(",")).apply()
        }
        IntegrationStore.changed(app)
    }
    var zapFavoritesOnly: Boolean
        get() = prefs.getBoolean("zap_favorites_only", false)
        set(value) { prefs.edit().putBoolean("zap_favorites_only", value).apply(); live.resetZapFavorites() }

    suspend fun nextChannel(channels: List<Channel>, currentId: String?, direction: Int, current: Channel? = null): Channel? {
        val playing = channels.firstOrNull { it.id == currentId } ?: current
        if (playing != null && !playing.isRadio && !playing.isVod) {
            val source = playing.sourceId
            val favorites = live.zapFavorites(source,zapFavoritesOnly)
            val group = if (favorites) null else live.validateZap(playing)
            val query = live.zapQuery(PersonalCatalogQuery(source=source,kind=playing.kind,group=group))
            if (playing.isPersonal) {
                val next = personal.next(playing,direction,if (favorites) favoriteIds else null,query)
                if (next != null || group == null) return next
                // The selected group may have disappeared in a playlist refresh.
                live.setZapGroupEnabled(source,false)
                return personal.next(playing,direction,null,query.copy(group=null))
            }
            val scope = personalization.visible(channels).filter { !it.isVod && !it.isRadio && it.sourceId==source }
            val rows = if (favorites) personalization.ordered(scope).map(live.edits::apply) else live.zapRows(scope,source)
            return ChannelNavigation.next(rows,currentId,direction,if (favorites) favoriteIds else null)
        }
        if(playing?.isPersonal==true)return personal.next(playing,direction,if(zapFavoritesOnly)favoriteIds else null)
        val scoped = personalization.visible(channels).filter {!it.isVod && (playing==null || it.sourceId==playing.sourceId && it.kind==playing.kind)}
        return ChannelNavigation.next(if(zapFavoritesOnly)personalization.ordered(scoped) else scoped, currentId, direction, if (zapFavoritesOnly) favoriteIds else null)
    }

    suspend fun liveProgrammes(guide:GuideRepository,source:String,group:String?,text:String,offset:Int):Pair<List<Pair<Channel,String>>,Int> {
        if (text.isBlank()) return emptyList<Pair<Channel,String>>() to 0
        val page=liveSchedule(guide,source,group,text,LiveTimeFilter.NOW,System.currentTimeMillis(),offset,50,count=true)
        return page.rows.map { it.channel to it.title } to (page.total ?: page.rows.size)
    }

    suspend fun previousChannel(current: Channel): Channel? {
        for (id in recentIds) {
            if (id == current.id) continue
            val channel = find(id) ?: continue
            if (!channel.isRadio && !channel.isVod) return channel
        }
        return null
    }

    suspend fun find(id:String?):Channel? = id?.let { key -> (builtins().firstOrNull {it.id==key} ?: personal.channel(key))?.takeUnless(personalization::isHidden) }
    fun favorites():Set<String> = favoriteIds.toSet()
    suspend fun catalog(query:PersonalCatalogQuery):PersonalLibraryPage = personal.catalog(query,builtinFor(query))
    suspend fun favoriteSequence(kind:it.lumetv.core.MediaKind,includeHidden:Boolean=false):List<String> {
        val q=PersonalCatalogQuery(kind=kind,ids=favorites(),favoriteOrder=true,includeBuiltin=true,includeHidden=includeHidden)
        return personal.favoriteIds(q,builtinFor(q))
    }
    suspend fun favoriteLocations(kind:it.lumetv.core.MediaKind):Map<String,String> {
        val q=PersonalCatalogQuery(kind=kind,ids=favorites(),favoriteOrder=true,includeBuiltin=true,includeHidden=true)
        return personal.favoriteOwners(q,builtinFor(q))
    }
    private suspend fun builtinFor(query:PersonalCatalogQuery):List<Channel> = if(query.includeBuiltin)builtins() else emptyList()

    private suspend fun builtins(): List<Channel> = shared.channels ?: shared.loading.withLock {
        shared.channels ?: (sync.local() + radios.local()).also { shared.channels = it }
    }
    internal suspend fun backupBuiltins():List<Channel> = builtins()

    private data class WarmLive(val request:PersonalCatalogQuery,val epoch:Long,val revision:Long,val page:PersonalLibraryPage)
    private val firstPageLock=Mutex()

    /** The activity prefetch and the visible pager can arrive in either order. Coalesce
     * only their first page. Never serialize search, zapping, prefetch of later pages or VOD. */
    internal suspend fun warmLivePage(source:String){
        if(!PersonalPlaylistStore.validId(source) || personal.firstLivePage(source)==null)return
        val request=live.query(PersonalCatalogQuery(source=source,kind=it.lumetv.core.MediaKind.TV,group=live.group(source)))
        // Avoid starting a derived index for a speculative launch (e.g. resume playback).
        if(request.order in setOf(LiveOrder.AZ,LiveOrder.ZA,LiveOrder.QUALITY) ||
            request.quality!=null || request.market!=null)return
        try { firstLivePage(request) }
        catch(e:CancellationException){throw e}
        catch(_:Exception){ /* The foreground pager can retry and show its own error. */ }
    }

    private fun cachedLivePage(query:PersonalCatalogQuery):PersonalLibraryPage? {
        val warm=shared.livePage ?: return null
        if(query!=warm.request || warm.epoch!=personal.version.value || warm.revision!=personalization.revision.value ||
            query.source==null || query.editsKey!=live.edits.export(query.source))return null
        return warm.page
    }

    internal fun takeFirstLive(query:PersonalCatalogQuery):Pair<List<Channel>,Int>? =
        cachedLivePage(query)?.let { it.rows to it.total }

    /** At most one page of display rows per process. A change to the source, edits, age
     * restrictions, filters or order must never resurrect the previous view. */
    internal suspend fun firstLivePage(query:PersonalCatalogQuery):PersonalLibraryPage {
        if(!query.liveTv || query.source==null || query.text.isNotBlank() || query.offset!=0 ||
            query.ids!=null || query.includeHidden || query.includeBuiltin || query.favoriteOrder ||
            query.number!=null || query.limit!=200)return catalog(query)
        return firstPageLock.withLock {
            cachedLivePage(query)?.let {return@withLock it}
            val epoch=personal.version.value
            val revision=personalization.revision.value
            val page=personal.catalog(query)
            if(epoch==personal.version.value && revision==personalization.revision.value &&
                query.editsKey==live.edits.export(query.source))shared.livePage=WarmLive(query,epoch,revision,page)
            page
        }
    }

    /** Canali can bind its saved personal page before parsing unrelated built-in catalogues. */
    internal suspend fun savedLivePage(source:String):List<Channel>? {
        if(!PersonalPlaylistStore.validId(source))return null
        return personal.firstLivePage(source)
    }

    suspend fun local(): List<Channel> = (builtins() + personal.local()).also {
        IntegrationStore.catalogChanged(app, it.filter { c -> !c.isRadio && !c.isPersonal }, lastUpdated)
    }
    suspend fun refresh(force: Boolean = false): List<Channel>? = shared.refreshing.withLock {
        var failure: Exception? = null
        suspend fun attempt(block: suspend () -> List<Channel>?): List<Channel>? = try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { failure = error; null }
        val tv = attempt { sync.refresh(force) }
        val radio = attempt { radios.refresh(force) }
        val users = personal.refreshAll(force)
        if (tv == null && radio == null && !users) { failure?.let { throw it }; return@withLock null }
        val previous = builtins()
        val official = (tv ?: previous.filterNot(Channel::isRadio)) + (radio ?: previous.filter(Channel::isRadio))
        shared.channels = official
        (official + personal.local()).also {
            IntegrationStore.catalogChanged(app, it.filter { c -> !c.isRadio && !c.isPersonal }, lastUpdated)
        }
    }

    fun isFavorite(channel: Channel):Boolean {
        if (channel.isOnlineVod) return OnlineSettings.get(app).bookmark(channel)?.let { OnlineFavorites.contains(app, it) } == true
        if(!channel.isVod)return channel.id in favoriteIds
        val profiles=VideoProfiles.get(app)
        return profiles.active.value.allows(channel.sourceId,channel.groups) &&
            channel.id in profiles.prefs.getStringSet("favorites",emptySet()).orEmpty()
    }
    fun toggleFavorite(channel: Channel): Boolean {
        if(channel.isVod)return toggleVideoFavorite(channel)
        val added = synchronized(IntegrationStore.cacheLock) {
        val ids = favoriteIds.toMutableSet()
        val added = if (channel.id in ids) { ids.remove(channel.id); false } else { ids.add(channel.id); true }
        prefs.edit().putStringSet("favorites", ids).apply()
        added
        }
        IntegrationStore.changed(app)
        personalization.favoriteChanged(channel,added)
        return added
    }

    fun toggleVideoFavorite(channel:Channel):Boolean {
        require(channel.isVod)
        if (channel.isOnlineVod) return OnlineSettings.get(app).bookmark(channel)?.let { OnlineFavorites.toggle(app, it) } == true
        val profiles=VideoProfiles.get(app)
        val selection=profiles.selection
        val scoped=profiles.prefs
        if(!profiles.active.value.allows(channel.sourceId,channel.groups))return false
        return synchronized(IntegrationStore.cacheLock) {
            if(selection!=profiles.selection || scoped!==profiles.prefs)return@synchronized false
            val ids=scoped.getStringSet("favorites",emptySet()).orEmpty().toMutableSet()
            val added=if(ids.remove(channel.id))false else ids.add(channel.id)
            val editor=scoped.edit().putStringSet("favorites",ids)
            VideoSaves.change(scoped,editor,channel.sourceId+":"+channel.id,added)
            editor.apply()
            added
        }
    }

}
