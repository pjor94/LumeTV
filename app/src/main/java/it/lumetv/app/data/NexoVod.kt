// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.data

import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

/** Guest catalogue. Only public metadata and the slug-to-asset mapping survive the request. */
internal class NexoVod(
    private val http: Transport = HttpClient(HttpClient().client.newBuilder()
        .followRedirects(false).followSslRedirects(false).build()),
    private val now: () -> Long = System::currentTimeMillis
) : NativeVod {
    private val lock = Mutex()
    private var cached: Library? = null

    override suspend fun invalidateCatalog() = lock.withLock { cached = null }

    private class Library(
        val loaded: Long,
        val day: LocalDate,
        titles: List<NativeTitle>,
        documentaries: List<NativeTitle>,
        recent: List<NativeTitle>,
        val episodes: Map<String, Map<Int, List<NativeEpisode>>>,
        val playable: Map<String, String>,
        val hasEditorialIndex: Boolean
    ) {
        private fun index(rows: List<NativeTitle>) = PublicVodIndex(listOf("library")) { _, _ -> PublicVodFeed(rows) }
        val catalog = index(titles)
        val docs = index(documentaries)
        val arrivals = index(recent)
    }

    override suspend fun browse(type: VodMediaType?, query: String, page: Int) =
        publicVodRequest(NAME) { library().catalog.browse(type, query, page) }

    override suspend fun collection(collection: VodCollection, query: String, page: Int) = publicVodRequest(NAME) {
        val library = library()
        val index = when (collection) {
            VodCollection.DOCUMENTARIES -> library.docs
            VodCollection.RECENT -> library.arrivals
        }
        val result = index.browse(null, query, page)
        if (collection == VodCollection.RECENT && !library.hasEditorialIndex) result.copy(complete = false)
        else result
    }

    override suspend fun seasons(seriesId: String) = publicVodRequest(NAME) {
        library().episodes[seriesId].orEmpty().keys.sorted().map { n ->
            NativeSeason(n.toString(), if (n == 0) "Speciali" else "Stagione $n")
        }
    }

    override suspend fun episodes(seriesId: String, seasonId: String) = publicVodRequest(NAME) {
        val number = seasonId.toIntOrNull() ?: return@publicVodRequest emptyList()
        library().episodes[seriesId]?.get(number).orEmpty()
    }

    override suspend fun resolve(id: String) = publicVodRequest(NAME) {
        require(SLUG.matches(id))
        val assetId = requireNotNull(library().playable[id])
        // The catalogue can contain obsolete preview addresses. Request a new session on every start.
        val asset = JSONObject(http.get(API + "playback/" + id)).getJSONObject("asset")
        val returned = asset.text("assetId")
        require(returned == id || returned == assetId)
        val master = requireNotNull(trusted(asset.text("hlsMasterUrl"), STREAM_HOSTS))
        require(master.encodedPath.endsWith(".m3u8", ignoreCase = true))
        ResolvedStream(master.toString(), "application/x-mpegURL")
    }

    private suspend fun library(): Library = lock.withLock {
        val time = now()
        val day = Instant.ofEpochMilli(time).atZone(ROME).toLocalDate()
        cached?.takeIf { time - it.loaded in 0 until 15 * 60_000L && it.day == day }?.let { return it }
        val data = JSONArray(http.get(API + "library"))
        require(data.length() in 1..5_000)
        // The editorial index is optional. Its absence must not disable browsing or playback.
        val page = try {
            JSONObject(http.get(API + "pages?page=playeravod"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val rows = data.objects()
        require(rows.size == data.length())
        buildLibrary(rows, page, time, day).also { cached = it }
    }

    private data class EpisodeKey(val series: String, val season: Int, val number: Int)
    private fun buildLibrary(rows: List<JSONObject>, page: JSONObject?, time: Long, day: LocalDate): Library {
        val featured = linkedSetOf<String>()
        val arrivals = linkedSetOf<String>()
        var hasEditorialIndex = false
        fun references(items: JSONArray?): List<String> = items?.objects().orEmpty()
            .filter { it.text("type") == "movie" || it.text("type") == "series" }
            .map { it.text("id") }
        featured += references(page?.optJSONArray("hero_items"))
        for (section in page?.optJSONArray("sections")?.objects().orEmpty()) {
            val refs = references(section.optJSONArray("items"))
            featured += refs
            if (VodTitleMatcher.fold(section.text("title")) == "nuovi arrivi" && section.optJSONArray("items") != null) {
                hasEditorialIndex = true
                arrivals += refs
            }
        }

        // Join by asset_id. The slug used for playback is not always derived from it.
        val parents = mutableSetOf<String>()
        val nested = mutableMapOf<String, EpisodeKey>()
        for (row in rows) {
            val seasons = row.optJSONObject("series")?.optJSONArray("seasons")?.objects().orEmpty()
            if (seasons.isEmpty()) continue
            val series = row.text("slug")
            parents += series
            for (season in seasons) {
                val n = season.optInt("season_number", -1)
                if (n < 0) continue
                for (ep in season.optJSONArray("episodes")?.objects().orEmpty()) {
                    val number = ep.optInt("episode_number")
                    val assetId = ep.text("asset_id")
                    if (number > 0 && assetId.isNotBlank()) nested[assetId] = EpisodeKey(series, n, number)
                }
            }
        }
        val eligible = rows.filter { it.available(day) }.associateBy { it.text("slug") }
        val cards = linkedMapOf<String, NativeTitle>()
        val playable = mutableMapOf<String, String>()
        val episodeIds = linkedMapOf<EpisodeKey, String>()
        val parentOf = mutableMapOf<String, String>()
        val docs = mutableSetOf<String>()
        for ((slug, row) in eligible) {
            if (slug in parents) continue
            val assetId = row.text("asset_id")
            val key = nested[assetId] ?: extraEpisode(row.text("title"))
            if (key != null) {
                if (key.series !in parents || key.series !in eligible) continue
                parentOf[slug] = key.series
                // Alternate editions of a numbered episode share one position in the season.
                if (slug in featured || key !in episodeIds) episodeIds[key] = slug
                continue
            }
            cards[slug] = row.title(VodMediaType.MOVIE)
            playable[slug] = assetId
            val genres = row.optJSONArray("genres")
            if (row.text("content_type") == "documentary" || genres != null &&
                (0 until genres.length()).any { VodCollection.DOCUMENTARIES.matchesCategory(genres.optString(it)) }
            ) docs += slug
        }

        val episodes = episodeIds.entries.groupBy { it.key.series }.mapValues { (series, entries) ->
            // A series remains available until its parent or its last eligible episode expires.
            val parent = eligible.getValue(series).title(VodMediaType.TV)
            val lastEpisode = entries.maxOf { eligible.getValue(it.value).expiry() ?: Long.MAX_VALUE }
            val end = minOf(parent.expiresAt ?: Long.MAX_VALUE, lastEpisode)
            cards[series] = parent.copy(expiresAt = end.takeUnless { it == Long.MAX_VALUE })
            entries.groupBy { it.key.season }.mapValues { (_, season) ->
                season.sortedBy { it.key.number }.map { (_, slug) ->
                    val row = eligible.getValue(slug)
                    playable[slug] = row.text("asset_id")
                    NativeEpisode(slug, row.text("title").take(300), row.description())
                }
            }
        }
        fun ordered(ids: Iterable<String>) = ids.mapNotNull { cards[parentOf[it] ?: it] }.distinctBy { it.id }
        val all = ordered(featured + cards.keys)
        return Library(time, day, all, all.filter { it.id in docs }, ordered(arrivals), episodes, playable,
            hasEditorialIndex)
    }

    private fun JSONObject.available(day: LocalDate): Boolean {
        val slug = text("slug")
        val label = text("title")
        if (!SLUG.matches(slug) || slug.endsWith("_filler") || label.isBlank() ||
            text("asset_id").isEmpty() || label.equals(text("asset_id"), true) ||
            text("content_type") !in TYPES || !optBoolean("vod_available")) return false
        val access = optJSONObject("availability") ?: return false
        val platforms = access.optJSONArray("platforms") ?: return false
        if ((0 until platforms.length()).none { platforms.optString(it) == "android" } ||
            access.text("status") !in STATES || !access.optBoolean("is_public") ||
            access.optBoolean("requires_login", true)) return false
        val offer = access.optJSONObject("monetization") ?: return false
        if (!offer.optBoolean("is_vod") || !offer.optBoolean("is_avod") || offer.optBoolean("is_svod") ||
            offer.has("is_free") && !offer.optBoolean("is_free")) return false
        // Unknown territory and scheduling constraints are not part of the public guest index.
        val geo = access.optJSONObject("geo") ?: return false
        if (geo.text("mode") != "allowlist" || geo.optJSONArray("countries")?.length() != 0) return false
        val schedule = access.optJSONObject("schedule") ?: return false
        if (!schedule.isNull("publish_at") || !schedule.isNull("unpublish_at")) return false
        val rights = optJSONObject("license") ?: return true
        val from = rights.text("start_date")
        val until = rights.text("end_date")
        return try {
            (from.isEmpty() || date(from) <= day) && (until.isEmpty() || date(until) >= day)
        } catch (_: DateTimeParseException) {
            false
        }
    }

    // The service's end_date includes that entire Italian calendar day, including DST changes.
    private fun JSONObject.expiry(): Long? = optJSONObject("license")?.text("end_date")
        ?.takeIf { it.isNotEmpty() }?.let { date(it).plusDays(1).atStartOfDay(ROME).toInstant().toEpochMilli() }

    private fun JSONObject.title(type: VodMediaType): NativeTitle {
        val language = optJSONObject("language")
        val runtime = optJSONObject("media")?.optJSONObject("runtime")
        return NativeTitle(
            text("slug"), type, text("title").take(300),
            optJSONObject("release")?.optInt("year")?.takeIf { it in 1800..2099 },
            description(), image(text("poster_url")), image(text("backdrop_url")), vodGenres(), expiry(),
            facts = NativeFacts(
                seconds = if (type == VodMediaType.MOVIE) runtime?.optLong("duration_sec")?.let(::nativeSeconds) else null,
                people = optJSONObject("people")?.vodLabels("directors", "cast").orEmpty(),
                languages = language?.vodLanguages("available_audio").orEmpty(),
                subtitles = language?.vodLanguages("available_subtitles").orEmpty(),
                certificate = nativeCertificate(optJSONObject("rating")?.text("value").orEmpty())
            )
        )
    }

    private fun JSONObject.description(): String = text("description").ifEmpty {
        val descriptions = optJSONObject("descriptions")
        descriptions?.text("long").orEmpty().ifEmpty { descriptions?.text("short").orEmpty() }
    }.take(1500)

    private fun JSONObject.text(key: String) = (opt(key) as? String)?.trim().orEmpty()

    companion object {
        private const val NAME = "Nexo TV"
        private const val API = "https://play.nexotv.it/api/"
        private val STREAM_HOSTS = setOf("streamer.nexotv.it", "streamer.d-dr.com", "nexostudios.tv.it")
        val ARTWORK_HOSTS = STREAM_HOSTS + setOf("nexoapp.d-dr.com", "nexo.gotraxx.com", "play.nexotv.it")
        private val TYPES = setOf("movie", "documentary", "series")
        private val STATES = setOf("ready", "published")
        private val SLUG = Regex("[A-Za-z0-9_-]{1,128}")
        private val ROME = ZoneId.of("Europe/Rome")
        private val US_DATE = DateTimeFormatter.ofPattern("MM/dd/uuuu", Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)
        private fun date(value: String) = LocalDate.parse(value,
            if ('/' in value) US_DATE else DateTimeFormatter.ISO_LOCAL_DATE)

        // Nexo omits season three and alternate editions of Hannibal from its nested episode list.
        private val HANNIBAL = Regex("""^Hannibal (III|II|I)\b.*?\bep\.?\s*(\d+)\b""", RegexOption.IGNORE_CASE)
        private fun extraEpisode(title: String): EpisodeKey? {
            val match = HANNIBAL.find(title) ?: return null
            val episode = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
            return EpisodeKey("nuova-serie", match.groupValues[1].length, episode)
        }

        private fun trusted(value: String, hosts: Set<String>) = value.takeIf {
            it.length <= 16_384 && it.startsWith("https://") && it.none { c -> c <= ' ' || c == '\\' }
        }?.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.port == 443 && it.host in hosts && it.username.isEmpty() &&
                it.password.isEmpty() && it.fragment == null
        }

        private val POSTER = Regex("""public/posters/[A-Za-z0-9_-]+\.(?:png|jpe?g|webp)""", RegexOption.IGNORE_CASE)

        private fun image(value: String): String {
            if (value.isBlank() || value.length > 2048) return ""
            val path = value.removePrefix("/")
            val absolute = if (path.startsWith("public/posters/")) "https://play.nexotv.it/$path" else value
            val url = trusted(absolute, ARTWORK_HOSTS) ?: return ""
            // Bookmarks store only the public poster, never the thumbnail query or session data.
            if (url.host == "nexostudios.tv.it" && url.encodedPath == "/nexo-app/thumb.php") {
                val src = url.queryParameter("src")?.takeIf(POSTER::matches) ?: return ""
                return "https://nexostudios.tv.it/nexo-app/$src"
            }
            return url.newBuilder().query(null).build().toString()
        }

        // The original PNG can exceed LogoPolicy.MAX_BYTES. Request the service's small rendition.
        fun thumbnail(url: HttpUrl): HttpUrl {
            if (url.host != "nexostudios.tv.it" || !url.encodedPath.startsWith("/nexo-app/")) return url
            val src = url.encodedPath.removePrefix("/nexo-app/")
            if (!POSTER.matches(src)) return url
            return url.newBuilder().encodedPath("/nexo-app/thumb.php").query(null)
                .addQueryParameter("w", "400").addQueryParameter("src", src).build()
        }
    }
}
