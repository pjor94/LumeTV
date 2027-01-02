package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

internal fun OnlineSource.supports(collection: VodCollection?) = collection != VodCollection.RECENT ||
    this == OnlineSource.PLUTO || this == OnlineSource.RAKUTEN || this == OnlineSource.NEXO

/**
 * One coordinator per application. Browsing never drives the network cursor. A source
 * publishes its library and each editorial collection in independent transactions.
 */
internal class OnlineIndex(
    context: Context,
    private val settings: OnlineSettings,
    val store: OnlineIndexStore = OnlineIndexStore(context),
    private val provider: (OnlineSource) -> NativeVod = settings::provider,
    private val now: () -> Long = System::currentTimeMillis,
    private val pauseMs: Long = 75L
) {
    companion object {
        const val INTERVAL = 6 * 60 * 60_000L
        private val rome = ZoneId.of("Europe/Rome")
        private fun day(time: Long) = Instant.ofEpochMilli(time).atZone(rome).toLocalDate()
    }

    private data class Shelf(val source: OnlineSource, val collection: VodCollection?)
    private val profiles = VideoProfiles.get(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = Semaphore(2)
    private val running = mutableMapOf<OnlineSource, Job>()
    private val retryAfter = ConcurrentHashMap<OnlineSource, Long>()
    private val limited = ConcurrentHashMap<OnlineSource, Long>()
    private val partial = ConcurrentHashMap<Shelf, List<NativeTitle>>()
    private val failed = java.util.Collections.newSetFromMap(ConcurrentHashMap<Shelf, Boolean>())
    private val loading = MutableStateFlow<Set<OnlineSource>>(emptySet())
    val indexing = loading.asStateFlow()
    private val version = MutableStateFlow(0L)
    val updates = version.asStateFlow()
    private var notification: Job? = null
    private var clearing = false
    private var previousAccess = emptySet<OnlineSource>()

    /** Avoid a UI rebuild for each of the hundreds of pages of a cold catalogue. */
    @Synchronized private fun changed() {
        if (notification?.isActive == true) return
        notification = scope.launch {
            delay(350)
            synchronized(this@OnlineIndex) {
                notification = null
                version.update { it + 1 }
            }
        }
    }

    @Synchronized fun disable(source: OnlineSource) {
        running.remove(source)?.cancel()
        loading.update { it - source }
        partial.keys.filter { it.source == source }.forEach { partial.remove(it) }
        failed.removeAll { it.source == source }
        retryAfter.remove(source)
        changed()
    }

    val visit get() = profiles.selection
    fun active() = settings.enabled.value.filterTo(linkedSetOf(), settings::active)
    fun allowed(source: OnlineSource) = settings.active(source)
    fun hasError(source: OnlineSource, collection: VodCollection?) = Shelf(source, collection) in failed

    /** A session can expire while Video is open, without changing the saved settings. */
    @Synchronized fun checkAccess(): Set<OnlineSource> {
        val wanted = active()
        (previousAccess - wanted).forEach(::disable)
        previousAccess = wanted
        return wanted
    }

    /** Called on the storage panel's IO dispatcher, only after an explicit cache reset. */
    suspend fun clearCache(): Boolean {
        val tasks = synchronized(this) {
            if (clearing) return false
            clearing = true
            running.values.toList().also { tasks -> tasks.forEach { it.cancel() } }
        }
        try {
            tasks.joinAll()
            partial.clear()
            failed.clear()
            retryAfter.clear()
            store.clear()
            return store.compact()
        } finally {
            synchronized(this) { clearing = false }
            changed()
        }
    }

    /** JobService may own a scan. Stopping it cancels only work launched on its behalf. */
    @Synchronized fun request(
        force: Boolean = false,
        sources: Set<OnlineSource> = settings.enabled.value,
        owner: CoroutineScope = scope
    ): List<Job> {
        if (clearing) return emptyList()
        val wanted = checkAccess()
        return sources.intersect(wanted).mapNotNull { source ->
            running[source]?.let { return@mapNotNull it }
            val time = now()
            if (time < (limited[source] ?: 0L) || !force && time < (retryAfter[source] ?: 0L))
                return@mapNotNull null
            val task = owner.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    refresh(source, force)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // An unavailable cache or adapter must not cancel another service.
                    retryAfter[source] = now() + 15 * 60_000L
                    failed.add(Shelf(source, null))
                    changed()
                }
            }
            running[source] = task
            task.invokeOnCompletion {
                synchronized(this) {
                    if (running[source] === task) {
                        running.remove(source)
                        loading.update { it - source }
                    }
                }
            }
            task.start()
            task
        }
    }

    private suspend fun refresh(source: OnlineSource, force: Boolean) {
        val time = now()
        val visit = profiles.selection
        val job = currentCoroutineContext().job
        fun valid() = job.isActive && profiles.selection == visit && settings.active(source)
        val shelves = (listOf(null) + VodCollection.entries).filter(source::supports).map { Shelf(source, it) }
        val due = shelves.mapNotNull { shelf ->
            val stamp = store.stamp(source, shelf.collection)
            val fresh = stamp != null && !stamp.legacy && stamp.updated > 0 && time - stamp.updated in 0 until INTERVAL &&
                (source != OnlineSource.NEXO || day(time) == day(stamp.updated))
            if (!force && fresh && shelf !in failed) null else shelf to (stamp == null)
        }
        if (due.isEmpty() || !valid()) return
        loading.update { it + source }
        val adapter = provider(source)
        adapter.invalidateCatalog()
        for ((shelf, cold) in due) {
            if (!valid()) return
            try {
                val complete = scan(shelf, adapter, cold, ::valid)
                if (complete) {
                    partial.remove(shelf)
                    failed.remove(shelf)
                } else if (valid()) {
                    failed.add(shelf)
                }
                changed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!valid()) return
                failed.add(shelf)
                if (e is SourceException && e.status == 429) limited[source] = now() + 30 * 60_000L
                changed()
                // If the service is unreachable, do not immediately retry the same host for its shelves.
                if (shelf.collection == null || e is SourceException && e.status in setOf(401, 403, 429, 451)) {
                    due.forEach { (other, missing) -> if (missing && partial[other] == null) failed.add(other) }
                    break
                }
            }
        }
        if (!valid()) return
        // The browsing cursor can hold thousands of rows. Nexo shares its cache with playback.
        if (source != OnlineSource.NEXO) adapter.invalidateCatalog()
        if (shelves.any { it in failed }) retryAfter[source] = now() + 15 * 60_000L
        else retryAfter.remove(source)
    }

    private suspend fun scan(shelf: Shelf, adapter: NativeVod, cold: Boolean, valid: () -> Boolean): Boolean {
        val rows = linkedMapOf<Pair<VodMediaType, String>, NativeTitle>()
        var revision: Long? = null
        var reliable = true
        var stalled = 0
        var lastDelivery = 0L
        for (page in 1..512) {
            if (!valid()) return false
            val result = requests.withPermit {
                if (!valid()) return false
                adapter.scanPage(shelf.collection, page)
            }
            if (!valid() || revision != null && result.revision != revision) return false
            revision = result.revision
            reliable = reliable && result.complete
            val before = rows.size
            for (row in result.items) {
                if (row.title.isBlank() || !validVodId(row.id)) { reliable = false; continue }
                val key = row.type to row.id
                val previous = rows[key]
                if (previous != null) {
                    rows[key] = previous.copy(genres = (previous.genres + row.genres).distinct(),
                        facts = previous.facts.withFallback(row.facts))
                    continue
                }
                if (rows.size >= 10_000) return false
                rows[key] = row
            }
            stalled = if (rows.size == before) stalled + 1 else 0
            // Feed budgets can legitimately produce empty pages. Bound broken repeat cursors.
            if (result.more && stalled >= 16) return false
            if (cold && rows.isNotEmpty() && (lastDelivery == 0L || now() - lastDelivery >= 2_500L || !result.more)) {
                val progress = rows.values.toList()
                synchronized(this) {
                    if (!valid()) return false
                    partial[shelf] = progress
                }
                lastDelivery = now()
                changed()
            }
            if (!result.more) {
                if (!valid()) return false
                val genres = if (shelf.collection == null) adapter.catalogGenres() else emptyMap()
                val facts = if (shelf.collection == null) adapter.catalogFacts() else emptyMap()
                val titles = rows.map { (id, row) ->
                    val all = genres[id]
                    val extra = facts[id]
                    if (all.isNullOrEmpty() && extra == null) row else row.copy(
                        genres = (row.genres + all.orEmpty()).distinct(),
                        facts = if (extra == null) row.facts else row.facts.withFallback(extra))
                }
                if (!reliable) {
                    if (store.supplement(shelf.source, shelf.collection, titles, valid)) partial.remove(shelf)
                    return false
                }
                return store.publish(shelf.source, shelf.collection, titles, complete = true, stillValid = valid)
            }
            if (pauseMs > 0) delay(pauseMs) else yield()
        }
        return false
    }

    /** Before the first commit, search the rows received so far. A progress event
     * extends even a query that currently has no hits, without sending the user's words. */
    fun page(source: OnlineSource, type: VodMediaType?, text: String, page: Int,
             collection: VodCollection?, genre: String? = null): NativePage {
        if (!allowed(source)) return NativePage(emptyList())
        val shelf = Shelf(source, collection)
        val pending = partial[shelf]
        store.page(source, type, text, page, collection, genre)?.let { return it }
        val words = VodTitleMatcher.fold(text).split(' ').filter(String::isNotBlank)
        val hits = pending.orEmpty().asSequence().filter { row ->
            (type == null || type == row.type) &&
                (genre == null || row.genres.any { it.equals(genre, true) }) &&
                (words.isEmpty() || words.all(onlineSearchKey(row.title, row.facts.people)::contains)) &&
                (row.expiresAt == null || row.expiresAt > now())
        }.drop((page - 1) * 24).take(25).toList()
        return NativePage(hits.take(24), hits.size > 24)
    }

    fun editions(sources: Set<OnlineSource>, type: VodMediaType?, collection: VodCollection?,
                 query: VideoQuery, withLanguages: Boolean = false, checkActive: () -> Unit): List<OnlineEdition> {
        val pending = sources.mapNotNull { source -> partial[Shelf(source, collection)]?.let { source to it } }
        val saved = store.editions(sources, type, collection, query, withLanguages, checkActive)
        if (pending.isEmpty()) return saved
        val time = now()
        return buildList {
            addAll(saved)
            for ((source, rows) in pending) {
                if (saved.any { source in it.title.sources }) continue
                rows.forEach { row ->
                    if ((type == null || type == row.type) && (row.expiresAt == null || row.expiresAt > time))
                        add(OnlineEdition(row.online(mapOf(source to row.id))))
                }
            }
        }
    }
}
