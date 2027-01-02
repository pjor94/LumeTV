package it.lumetv.app.ui

import it.lumetv.app.data.*

/**
 * Merge a local service-index snapshot with a paged playlist query. Each input must
 * already be ordered and filtered. Do not fetch a whole playlist or sort one screen at
 * a time. next() is immutable so cancelling a prefetch cannot consume any cursors.
 */
internal class OrderedVideoPages(
    private val order: VideoOrder,
    private val online: List<OnlineTitle>,
    private val read: (suspend (Int, Int) -> VideoPage?)?,
    private val remoteAt: Int = 0,
    private val localAt: Int = 0,
    private val buffered: List<VideoItem> = emptyList(),
    private val preferPersonal: Boolean = true
) {
    val moreRemote get() = remoteAt < online.size
    val moreLocal get() = buffered.isNotEmpty() || read != null

    data class Batch(val cards: List<VideoEntry.Card>, val cursor: OrderedVideoPages, val failed: Boolean)

    suspend fun next(size: Int): Batch {
        require(size > 0)
        var reader = read
        var rows = buffered
        var at = 0
        var offset = localAt
        var remote = remoteAt
        var personalFirst = preferPersonal
        var failed = false
        val cards = ArrayList<VideoEntry.Card>(size)
        while (cards.size < size) {
            if (at == rows.size && reader != null) {
                val page = reader(offset, size)
                failed = page == null
                rows = page?.rows.orEmpty()
                at = 0
                offset += rows.size
                if (rows.isEmpty() || offset >= (page?.total ?: 0)) reader = null
            }
            val local = rows.getOrNull(at)
            val service = online.getOrNull(remote)
            if (local == null && service == null) break
            val takeLocal = when {
                local == null -> false
                service == null -> true
                else -> compare(local, service).let { it < 0 || it == 0 && personalFirst }
            }
            if (takeLocal) cards.add(VideoEntry.Card(personal = listOf(rows[at++])))
            else {
                val item = online[remote++]
                cards.add(VideoEntry.Card(online = item, point = item.catalogProgress))
            }
            personalFirst = !takeLocal
        }
        return Batch(cards, OrderedVideoPages(order, online, reader, remote, offset, rows.drop(at), personalFirst), failed)
    }

    private fun compare(local: VideoItem, service: OnlineTitle): Int = when (order) {
        VideoOrder.TITLE -> compareCatalogTitles(local.displayTitle, service.title)
        VideoOrder.TITLE_DESC -> compareCatalogTitles(service.title, local.displayTitle)
        VideoOrder.YEAR_ASC, VideoOrder.YEAR_DESC ->
            knownFirst(local.year, service.catalogYear, order == VideoOrder.YEAR_DESC)
        VideoOrder.DURATION_ASC, VideoOrder.DURATION_DESC ->
            knownFirst(local.duration.takeIf { it > 0 }, service.catalogDuration.takeIf { it > 0 },
                order == VideoOrder.DURATION_DESC)
        VideoOrder.RATING -> knownFirst(local.rating, service.catalogRating, true)
        VideoOrder.POPULARITY -> knownFirst(local.popularity, service.catalogPopularity, true)
        VideoOrder.SAVED_AT -> knownFirst(local.catalogRank.takeIf { it > 0 }, service.catalogSavedAt, true)
        VideoOrder.LAST_WATCHED -> knownFirst(local.catalogRank.takeIf { it > 0 }, service.catalogProgress?.timestamp, true)
        // The service index has neither a genuine date of import nor a personal playlist rank.
        VideoOrder.ADDED, VideoOrder.CUSTOM -> knownFirst(local.catalogRank.takeIf { it > 0 }, null, true)
        VideoOrder.PLAYLIST -> 0
    }

    private fun <T : Comparable<T>> knownFirst(a: T?, b: T?, descending: Boolean): Int = when {
        a == null -> if (b == null) 0 else 1
        b == null -> -1
        descending -> b.compareTo(a)
        else -> a.compareTo(b)
    }
}
