// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.data

import it.lumetv.app.data.JustWatchVod.Companion.EPISODE
import it.lumetv.app.data.JustWatchVod.Companion.MOVIE
import it.lumetv.app.data.JustWatchVod.Companion.NAME
import it.lumetv.app.data.JustWatchVod.Companion.OFFERS
import it.lumetv.app.data.JustWatchVod.Companion.TERMS
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** All searches stay on device. No offer identifiers, guest sessions or streaming fields in this feed. */
internal class JustWatchCatalog(
    private val request: suspend (String, JSONObject) -> JSONObject,
    private val now: () -> Long
) {
    private data class Season(val number: Int, val item: NativeSeason, val episodes: List<NativeEpisode>)
    private data class Guide(val series: String, val at: Long, val seasons: List<Season>)
    private data class Snapshot(val at: Long, val revision: Long, val items: List<NativeTitle>)

    private val lock = Mutex()
    private val seriesLock = Mutex()
    private var cache: Snapshot? = null
    private var revision = 0L
    private var guide: Guide? = null

    suspend fun invalidate() {
        lock.withLock { cache = null }
        seriesLock.withLock { guide = null }
    }

    suspend fun page(type: VodMediaType?, query: String, page: Int, collection: VodCollection?): NativePage =
        publicVodRequest(NAME) {
            require(page in 1..512)
            if (collection == VodCollection.RECENT) return@publicVodRequest NativePage(emptyList())
            val snapshot = lock.withLock {
                cache?.takeIf { now() - it.at in 0 until TTL } ?: load().also { cache = it }
            }
            val words = VodTitleMatcher.fold(query.take(200)).split(' ')
            val rows = snapshot.items.filter { item ->
                (type == null || item.type == type) &&
                    (collection == null || item.genres.any(collection::matchesCategory)) &&
                    (query.isBlank() || words.all(VodTitleMatcher.fold(item.title)::contains))
            }
            val start = (page - 1) * PAGE
            NativePage(rows.drop(start).take(PAGE), start + PAGE < rows.size, revision = snapshot.revision)
        }

    /** Do not replace a good local index with a short, duplicated or mixed set of remote pages. */
    private suspend fun load(): Snapshot {
        val at = now()
        val seen = hashSetOf<String>()
        val items = mutableListOf<NativeTitle>()
        var total = -1
        do {
            val result = request(LIST, JSONObject().put("offset", seen.size)).getJSONObject("popularTitles")
            if (total == -1) total = result.getInt("totalCount")
            require(total in 1..3_000 && result.getInt("totalCount") == total)
            val edges = result.getJSONArray("edges")
            require(edges.length() == minOf(BATCH, total - seen.size))
            for (i in 0 until edges.length()) {
                val node = edges.getJSONObject(i).getJSONObject("node")
                val id = node.getString("id")
                val movie = node.getString("objectType") == "MOVIE"
                require(seen.add(id) && if (movie) MOVIE.matches(id)
                    else node.opt("objectType") == "SHOW" && SHOW.matches(id))
                require(node.has("offers") && node.optJSONArray("offers") != null)
                val offer = node.italianEdition(at) ?: continue
                // A series-level language is insufficient. Verify the actual episode offers too.
                if (!movie && loadSeasons(id).isEmpty()) continue
                items += title(id, movie, node.getJSONObject("content"), offer)
            }
            require(result.getJSONObject("pageInfo").getBoolean("hasNextPage") == (seen.size < total))
        } while (seen.size < total)
        require(items.isNotEmpty())
        return Snapshot(at, ++revision, items)
    }

    private fun title(id: String, movie: Boolean, info: JSONObject, offer: JSONObject): NativeTitle {
        val name = (info.opt("title") as? String)?.trim()?.take(300)
        require(!name.isNullOrBlank())
        val image = info.optString("posterUrl").takeIf(POSTER::matches)?.let {
            "https://images.justwatch.com" + it.replace("{profile}", "s332").replace("{format}", "jpg")
        }.orEmpty()
        val score = info.optJSONObject("scoring")
        val rating = score?.optDouble("imdbScore")?.takeIf { it > 0 && it <= 10 }
        val minutes = info.optInt("runtime")
        return NativeTitle(id, if (movie) VodMediaType.MOVIE else VodMediaType.TV, name,
            year = info.optInt("originalReleaseYear").takeIf { it in 1800..2100 },
            description = (info.opt("shortDescription") as? String).orEmpty().trim().take(1200),
            poster = image, genres = info.vodGenres(), expiresAt = offer.justWatchExpiry(),
            facts = NativeFacts(
                seconds = if (movie) nativeSeconds(minutes * 60L) else null,
                languages = offer.vodLanguages("audioLanguages"), subtitles = offer.vodLanguages("subtitleLanguages"),
                countries = info.vodLabels("productionCountries"), people = info.vodLabels("credits"),
                certificate = nativeCertificate((info.opt("ageCertification") as? String).orEmpty()),
                score = rating, scoreSource = if (rating != null) "IMDb" else "",
                votes = score?.optInt("imdbVotes")?.takeIf { rating != null && it > 0 }
            ))
    }

    suspend fun seasons(series: String) = guide(series).map { it.item }
    suspend fun episodes(series: String, season: String) =
        guide(series).singleOrNull { it.item.id == season }?.episodes.orEmpty()

    private suspend fun guide(series: String) = publicVodRequest(NAME) {
        require(SHOW.matches(series))
        seriesLock.withLock {
            guide?.takeIf { it.series == series && now() - it.at in 0 until TTL }?.seasons
                ?: loadSeasons(series).also { guide = Guide(series, now(), it) }
        }
    }

    private suspend fun loadSeasons(series: String): List<Season> {
        val node = request(SERIES, JSONObject().put("id", series)).getJSONObject("node")
        require(node.opt("id") == series)
        val seen = hashSetOf<String>()
        val seasons = node.getJSONArray("seasons")
        require(seasons.length() <= 150)
        return (0 until seasons.length()).mapNotNull { index ->
            val season = seasons.getJSONObject(index)
            val number = season.getJSONObject("content").getInt("seasonNumber")
            val id = season.getString("id")
            require(number in 0..999 && SEASON.matches(id) && seen.add(id))
            val episodes = season.getJSONArray("episodes")
            require(episodes.length() <= 2_000)
            val rows = (0 until episodes.length()).mapNotNull episode@{ i ->
                val row = episodes.getJSONObject(i)
                val code = row.getString("id")
                require(EPISODE.matches(code) && seen.add(code))
                row.getJSONArray("offers")
                if (row.italianEdition(now()) == null) return@episode null
                val info = row.getJSONObject("content")
                val n = info.getInt("episodeNumber")
                require(info.getInt("seasonNumber") == number && n in 1..9999)
                val name = (info.opt("title") as? String)?.trim()?.take(280).orEmpty()
                n to NativeEpisode(code, if (name.isBlank()) "Episodio $n" else "$n · $name",
                    (info.opt("shortDescription") as? String).orEmpty().trim().take(1200))
            }.sortedBy { it.first }.map { it.second }
            if (rows.isEmpty()) null else Season(number,
                NativeSeason(id, if (number == 0) "Speciali" else "Stagione $number"), rows)
        }.sortedBy { it.number }
    }

    private companion object {
        const val PAGE = 24
        const val BATCH = 100
        const val TTL = 15 * 60_000L
        val SHOW = Regex("ts[0-9]{1,14}")
        val SEASON = Regex("tss[0-9]{1,14}")
        val POSTER = Regex("""/poster/[0-9]+/\{profile\}/[a-zA-Z0-9_-]+\.\{format\}""")
        const val LIST = """
            query LumeTitles(${'$'}offset: Int!) {
              popularTitles(country:IT,first:$BATCH,offset:${'$'}offset,sortBy:POPULAR,
                            filter:{objectTypes:[MOVIE,SHOW],packages:["jwt"]}) {
                totalCount pageInfo { hasNextPage }
                edges { node {
                  id objectType
                  content(country:IT,language:it) {
                    title originalReleaseYear shortDescription posterUrl runtime
                    genres { name:translation(language:it) } productionCountries ageCertification
                    credits(role:DIRECTOR) { name } scoring { imdbScore imdbVotes }
                  }
                  $OFFERS { $TERMS subtitleLanguages }
                } }
              }
            }"""
        const val SERIES = """
            query LumeShow(${'$'}id: ID!) {
              node(id:${'$'}id) { id ... on Show {
                seasons { id content(country:IT,language:it) { seasonNumber }
                  episodes { id
                    content(language:it,country:IT) { title shortDescription episodeNumber seasonNumber }
                    $OFFERS { $TERMS }
                  }
                }
              } }
            }"""
    }
}
