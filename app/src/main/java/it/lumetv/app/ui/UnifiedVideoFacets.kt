// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.ui

import android.content.Context
import it.lumetv.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Local indexes only. Always keep the draft's tab, terms, source selection and edition constraints. */
internal class UnifiedVideoFacets(
    private val context: Context,
    private val repository: PersonalPlaylistRepository,
    private val services: Set<OnlineSource>,
    private val catalog: OnlineCatalog
) {
    private val profiles = VideoProfiles.get(context)
    private val visit = profiles.selection

    private suspend fun <T> read(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        if (profiles.selection != visit) throw CancellationException()
        val result = block()
        if (profiles.selection != visit) throw CancellationException()
        result
    }

    private fun scoped(query: VideoQuery): VideoQuery {
        val ids = VideoRules.personalSources(query.services) ?: return query
        return query.copy(sources = query.sources?.intersect(ids) ?: ids)
    }

    private fun localCount(q: VideoQuery): Int {
        val profile = profiles.active.value
        return repository.videoSources.value.count {
            q.allowsList(it) && (!profile.kids || !profile.allowedGroups[it].isNullOrEmpty())
        }
    }

    private fun online(q: VideoQuery) = if (profiles.active.value.kids) emptySet()
        else services.filterTo(linkedSetOf()) { q.services?.contains(it.name) != false }

    private fun collection(q: VideoQuery) = when {
        q.documentaries -> VodCollection.DOCUMENTARIES
        q.shelf == VideoShelf.ADDED -> VodCollection.RECENT
        else -> null
    }

    private fun saved(q: VideoQuery) = if (q.usesFavorites) OnlineFavorites.list(context, online(q)) else null

    private suspend fun progress(q: VideoQuery) = if (OnlineSource.RAKUTEN in online(q) &&
        (q.shelf == VideoShelf.CONTINUE || q.watchState == VideoWatchState.IN_PROGRESS || q.maxRemainingMinutes != null))
        RakutenProgress.get(context).recent(200) else emptyList()

    private suspend fun titles(q: VideoQuery) = catalog.ordered(online(q), q, collection(q),
        repository.videoMetadata, saved(q), progress(q))

    private fun incomplete(q: VideoQuery) = online(q).any { it in catalog.indexing.value } ||
        catalog.incomplete(online(q), collection(q)).isNotEmpty()

    /** Exact totals only. A single list uses the existing SQL aggregate. Avoid enumerating
     * an entire imported collection on every key press merely to match editions. */
    suspend fun count(query: VideoQuery): Int? = read {
        val q = scoped(query).copy(offset = 0)
        val n = localCount(q)
        val remote = online(q).isNotEmpty()
        if (remote && incomplete(q)) return@read null
        if (!remote && n == 1) return@read repository.videos(q.copy(limit = 1)).takeIf { it.countKnown }?.total
        val local = if (n == 0) null else repository.videos(q.copy(limit = 36))
        if (local != null && (!local.countKnown || local.total > local.rows.size)) return@read null
        val indexed = if (remote) titles(q) else emptyList()
        if (remote && incomplete(q)) return@read null
        if (local == null || local.rows.isEmpty()) return@read indexed.size
        // Undated editions may be paired by their artwork only once the grid fetches them.
        if (indexed.isNotEmpty() && (local.rows.any { it.year == null } || indexed.any { it.year == null }))
            return@read null
        val merged = UnifiedTitles()
        local.rows.forEach { merged.add(VideoEntry.Card(personal = listOf(it))) }
        indexed.forEach { merged.add(VideoEntry.Card(online = it)) }
        merged.values.size
    }

    suspend fun years(query: VideoQuery): List<VideoYearCount> = read {
        val q = scoped(query).copy(yearFrom = null, yearTo = null, unknownYear = false)
        val n = localCount(q)
        val local = if (n > 0) repository.videoYears(q) else emptyList()
        val indexed = if (online(q).isEmpty()) emptyMap() else titles(q).groupingBy { it.catalogYear }.eachCount()
        val personal = local.associate { it.year to it.count }
        val partial = incomplete(q)
        // Never add overlapping per-source counts. Years without a reliable total remain selectable.
        (personal.keys + indexed.keys).map { year ->
            val total = when {
                n > 1 || year in personal && year in indexed || partial -> -1
                else -> personal[year] ?: indexed.getValue(year)
            }
            VideoYearCount(year, total)
        }.sortedByDescending { it.year }
    }

    suspend fun versions(query: VideoQuery, language: Boolean): List<String> = read {
        val q = scoped(if (language) query.copy(language = null) else query.copy(quality = null))
        val local = when {
            localCount(q) == 0 -> emptyList()
            language -> repository.videoLanguages(q)
            else -> repository.videoQualities(q)
        }
        val indexed = if (language && online(q).isNotEmpty())
            catalog.languages(online(q), q, repository.videoMetadata, saved(q), progress(q)) else emptyList()
        (local + indexed).filter(String::isNotBlank).distinctBy { it.lowercase() }
    }
}
