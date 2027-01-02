// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.data

import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The local seed records verified language decisions, never a playback URL. */
internal class WedoVod(
    private val asset: (String) -> String,
    private val http: Transport = guest(),
    private val now: () -> Long = System::currentTimeMillis
) : NativeVod {
    private data class Entry(val item: NativeTitle, val video: String, val night: Boolean)
    private data class Chapter(val season: Int, val number: Int, val video: String)
    private data class Episode(val chapter: Chapter, val item: NativeEpisode)
    private data class SeasonCache(val at: Long, val slug: String, val episodes: List<Episode>)
    private val mutex = Mutex()
    private val seasonsLock = Mutex()
    private var seasonCache: SeasonCache? = null
    private val known by lazy {
        val a = JSONArray(asset("wedotv-known.json"))
        (0 until a.length()).mapTo(hashSetOf()) { a.getString(it) }
    }
    private val seed by lazy {
        val items = JSONArray(asset("wedotv-it.json")).objects()
        items.associate { row ->
            val slug = row.getString("slug")
            val type = VodMediaType.valueOf(row.getString("type"))
            val key = key(type, row.getString("catalogId"), slug)
            require(key in known && SLUG.matches(slug))
            val night = row.optBoolean("night")
            val item = NativeTitle(slug, type, row.getString("title"),
                row.optInt("year").takeIf { it in 1800..2100 },
                description = if (night) NIGHT else "Audio italiano", poster = poster(row.optString("poster")),
                genres = row.vodGenres(), facts = NativeFacts(
                    seconds = if (type == VodMediaType.MOVIE) nativeSeconds(row.optLong("seconds")) else null,
                    languages = listOf("it"),
                    subtitles = if (row.optBoolean("subtitlesIt")) listOf("it") else emptyList()
                ))
            key to Entry(item, row.optString("videoId"), night)
        }.also { require(it.size == items.size && it.isNotEmpty()) }
    }
    private val bySlug by lazy { seed.values.associateBy { it.item.id } }
    private val counts by lazy { JSONObject(asset("wedotv-series.json")) }
    private var library: PublicVodIndex? = null

    override suspend fun invalidateCatalog() {
        mutex.withLock { library = null }
        seasonsLock.withLock { seasonCache = null }
    }

    override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage = publicVodRequest(NAME) {
        val index = mutex.withLock {
            library ?: PublicVodIndex(listOf("it")) { _, _ -> libraryFeed() }.also { library = it }
        }
        index.browse(type, query, page)
    }

    private suspend fun libraryFeed(): PublicVodFeed {
        val rows = mutableListOf<NativeTitle>()
        val seen = hashSetOf<String>()
        var complete = true
        try {
            val home = http.get("$BASE/it-it/movies/all", IT)
            if (!territory(home)) throw SourceException("Catalogo italiano non disponibile", 451)
            for (type in listOf(VodMediaType.MOVIE, VodMediaType.TV)) {
                val kind = if (type == VodMediaType.TV) "series" else "movies"
                var number = 1
                var size = -1
                var count = 0
                do {
                    val listing = JSONObject(http.get("$API/$kind.php?genre=all&page=$number&limit=25&poster_format=portrait",
                        IT + ("Referer" to "$BASE/it-it/$kind/all")))
                    if (number == 1) size = listing.getInt("total")
                    require(size in 1..2500 && listing.getInt("total") == size &&
                        listing.getInt(if (kind == "movies") "page" else "currentPage") == number)
                    val block = listing.getJSONArray("movies")
                    require(block.length() == minOf(25, size - count))
                    for (i in 0 until block.length()) {
                        val row = block.getJSONObject(i)
                        val link = row.getString("link").lowercase()
                        val slug = link.removePrefix("/it-it/")
                        require(link.startsWith("/it-it/") && SLUG.matches(slug))
                        val catalog = row.optString(if (kind == "movies") "id" else "media_catalog_id")
                        require(NUMBER.matches(catalog) && seen.add("$type:$slug"))
                        val key = key(type, catalog, slug)
                        val old = seed[key]
                        // A known foreign-language series can gain a new Italian season.
                        val changed = type == VodMediaType.TV && row.has("episodes") &&
                            counts.optInt(slug, -1) != row.optInt("episodes", -1)
                        val title = if (old != null && !changed) {
                            val description = row.optString("description").trim().take(1200)
                            old.item.copy(description = listOf(old.item.description, description)
                                .filter(String::isNotBlank).joinToString("\n\n"))
                        } else if (key !in known || changed) {
                            discover(type, slug, row) { complete = false }
                        } else null
                        if (title != null) rows += title.copy(facts = title.facts.copy(
                            people = row.vodLabels("director", "cast"),
                            certificate = nativeCertificate((row.opt("rating") as? String).orEmpty())
                        ))
                    }
                    count += block.length()
                    require(listing.getBoolean("hasMore") == (count < size))
                    number++
                } while (count < size)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is SourceException && e.status in setOf(401, 403, 429, 451)) throw e
            // Never infer deletions from missing pages. The verified seed permits a cold start.
            complete = false
            rows.clear()
            rows += seed.values.map { it.item }
        }
        return PublicVodFeed(rows, complete = complete)
    }

    private suspend fun discover(
        type: VodMediaType, slug: String, row: JSONObject, incomplete: () -> Unit
    ): NativeTitle? {
        val page = try { page(slug) } catch (e: SourceException) {
            if (e.status == 404) return null
            throw e
        }
        if (!available(page, slug, type)) return null
        if (type == VodMediaType.TV) {
            // A broken detail response is not evidence that the last Italian episode was withdrawn.
            var reliable = true
            if (italianEpisodes(slug, page, firstOnly = true) { reliable = false }.isEmpty()) {
                if (!reliable) incomplete()
                return null
            }
        } else {
            if (!italianAudio(page) || startId(page) == null) return null
            if (EPISODE_TITLE.containsMatchIn(row.optString("title"))) return null
        }
        val name = TITLE.find(page)?.groupValues?.get(1)?.trim()?.takeIf { '&' !in it }
            ?: row.getString("title").trim()
        if (name.isBlank()) return null
        val year = YEAR.find(page)?.groupValues?.get(1)?.toIntOrNull() ?: row.optInt("year")
        val labels = METADATA.findAll(page).associate { it.groupValues[1] to it.groupValues[2].trim() }
        val score = labels["Punteggio IMDB"]?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it > 0 && it <= 10 }
        val genres = nativeLabels(labels["Genere"]).mapNotNull(::nativeGenre).take(16)
        val movie = type == VodMediaType.MOVIE
        val audio = if (movie) nativeLabels(AUDIO.find(page)?.groupValues?.get(1)) else emptyList()
        val subtitles = if (movie) nativeLabels(labels["Lingue dei sottotitoli"]) else emptyList()
        return NativeTitle(slug, type, name.take(300), year.takeIf { it in 1800..2100 },
            "Audio italiano\n\n" + row.optString("description").take(1200),
            poster(row.optString("image_placeholder")), genres = genres, facts = NativeFacts(
                seconds = if (movie) movieSeconds(page) else null,
                languages = (listOf("it") + audio.mapNotNull(::nativeLanguage)).distinct(),
                subtitles = subtitles.mapNotNull(::nativeLanguage).distinct(),
                countries = nativeLabels(labels["Paese"]),
                score = score, scoreSource = if (score != null) "IMDb" else ""
            ))
    }

    // Only the feature's structured duration is relevant. Trailers and publication dates are unrelated.
    private fun movieSeconds(page: String): Int? {
        for (match in STRUCTURED.findAll(page)) {
            val data = try { JSONObject(match.groupValues[1]) } catch (_: JSONException) { continue }
            val features = data.optJSONArray("@graph")?.objects() ?: listOf(data)
            val movie = features.firstOrNull { it.optString("@type") == "Movie" } ?: continue
            val units = DURATION.matchEntire(movie.optString("duration"))?.groupValues ?: continue
            val hours = units[1].toLongOrNull() ?: 0L
            val minutes = units[2].toLongOrNull() ?: 0L
            val seconds = units[3].toLongOrNull() ?: 0L
            return nativeSeconds(hours * 3600 + minutes * 60 + seconds)
        }
        return null
    }

    private suspend fun page(slug: String): String {
        require(SLUG.matches(slug))
        return http.get("$BASE/it-it/$slug", IT)
    }

    private fun available(html: String, slug: String, type: VodMediaType): Boolean {
        val kind = if (type == VodMediaType.TV) "series" else "movie"
        val flags = GEO.findAll(html).map { it.groupValues[1] }.toList()
        return territory(html) && flags.isNotEmpty() && flags.all { it == "false" } &&
            html.contains("""<link rel="canonical" href="$BASE/it-it/$slug"""", true) &&
            html.contains("""<main class="$kind-detail-page"""") && !html.contains("adult-content-gate-title") &&
            !html.contains("""data-geo-restricted="1"""")
    }

    private suspend fun episode(slug: String, chapter: Chapter, incomplete: () -> Unit = {}): NativeEpisode? {
        val payload = try {
            JSONObject(http.get("$API/episode.php?video_id=${chapter.video}", refer(slug)))
        } catch (e: SourceException) {
            if (e.status != 404) throw e
            incomplete()
            return null
        } catch (_: JSONException) {
            incomplete()
            return null
        }
        if (!payload.isNull("error") || !payload.has("language")) {
            incomplete()
            return null
        }
        if (!isItalian(payload.optString("language"))) return null
        if (payload.optInt("season", -1) != chapter.season ||
            payload.optInt("episode_number", -1) != chapter.number) return null
        val label = payload.optString("title").trim().ifBlank { "Episodio ${chapter.number}" }
        return NativeEpisode("$slug~${chapter.video}", label.take(300), payload.optString("description").take(1200))
    }

    private fun chapters(html: String) = CARD.findAll(html).map { match ->
        val (season, number, video) = match.destructured
        Chapter(season.toInt(), number.toInt(), video)
    }.distinctBy { it.video }.sortedWith(compareBy({ it.season }, { it.number }))

    private suspend fun italianEpisodes(
        slug: String, html: String, firstOnly: Boolean, incomplete: () -> Unit
    ): List<Episode> {
        val result = mutableListOf<Episode>()
        val chapters = chapters(html).toList()
        if (chapters.isEmpty()) incomplete()
        // Check recent episodes first during discovery. Keep the player in chronological order.
        val order = if (firstOnly) chapters.asReversed() else chapters
        for (c in order.take(500)) {
            if (c.number < 1) continue
            val episode = episode(slug, c, incomplete)
            if (episode != null) {
                result += Episode(c, episode)
                if (firstOnly) break
            }
            delay(100)
        }
        return result
    }

    private suspend fun series(slug: String): List<Episode> = seasonsLock.withLock {
        val at = now()
        seasonCache?.takeIf { it.slug == slug && at - it.at in 0 until 900_000 }?.let { return it.episodes }
        val html = page(slug)
        require(available(html, slug, VodMediaType.TV))
        var reliable = true
        val episodes = italianEpisodes(slug, html, false) { reliable = false }
        if (reliable) seasonCache = SeasonCache(at, slug, episodes)
        episodes
    }

    override suspend fun seasons(seriesId: String) = publicVodRequest(NAME) {
        series(seriesId).map { it.chapter.season }.distinct().map { NativeSeason(it.toString(), "Stagione $it") }
    }

    override suspend fun episodes(seriesId: String, seasonId: String) = publicVodRequest(NAME) {
        series(seriesId).filter { it.chapter.season.toString() == seasonId }.map { it.item }
    }

    override suspend fun resolve(id: String): ResolvedStream = publicVodRequest(NAME) {
        val slug = id.substringBefore('~')
        val tv = '~' in id
        if (tv) require(NUMBER.matches(id.substringAfter('~')))
        val old = bySlug[slug]
        val type = if (tv) VodMediaType.TV else VodMediaType.MOVIE
        require(old == null || old.item.type == type)
        if (old?.night == true) {
            val hour = Instant.ofEpochMilli(now()).atZone(ROME).hour
            require(hour >= 22 || hour < 6)
        }
        val html = page(slug)
        require(available(html, slug, type))
        val video = if (tv) {
            val chapter = chapters(html).first { it.video == id.substringAfter('~') }
            requireNotNull(episode(slug, chapter))
            chapter.video
        } else {
            require(italianAudio(html))
            val fresh = requireNotNull(startId(html))
            require(old == null || old.video.isBlank() || fresh == old.video)
            fresh
        }
        val response = JSONObject(http.get("$API/player_video.php?video_id=$video&_cb=${now()}", refer(slug)))
        require(response.isNull("error") && response.optLong("duration") > 0)
        val label = if (tv) "Episode" else "Movie"
        require(response.getJSONArray("labels").objects().any { it.optString("text") == label })
        val raw = response.getString("video_source")
        require(raw.startsWith("https://") && raw.length <= 16384 && raw.none { it <= ' ' || it == '\\' })
        val uri = requireNotNull(raw.toHttpUrlOrNull())
        require(uri.isHttps && uri.username.isEmpty() && uri.password.isEmpty() && uri.port == 443 &&
            uri.fragment == null && CDN.matches(uri.host) && uri.encodedPath.endsWith(".m3u8", true))
        // Only hand the original HLS to Lume. No web player, ad SDK, tracking or persistent session.
        ResolvedStream(uri.toString(), "application/x-mpegURL", HttpClient.browserHeaders(BASE))
    }

    companion object {
        const val NAME = "wedotv"
        const val BASE = "https://www.wedotv.com"
        const val API = "$BASE/api-v2.0.2"
        const val NIGHT = "Audio italiano · Disponibile dalle 22 alle 6, ora italiana."
        private val IT = mapOf("Accept-Language" to "it-IT,it;q=0.9")
        private val ROME = ZoneId.of("Europe/Rome")
        private val SLUG = Regex("[a-z0-9][a-z0-9_-]{0,179}|_[0-9]+")
        private val NUMBER = Regex("[0-9]{1,14}")
        private val CDN = Regex("""cdn-\d{1,3}(?:-[a-z]{2})?\.wedo\.tv""")
        private val POSTER = Regex("""https://cdn-images\.watch4\.com/\d+/\d+/\d+\.(?:webp|jpg)""")
        private val COUNTRY = Regex("""W4_COUNTRY_CF\s*=\s*['"]it['"]""")
        private val GEO = Regex("""window\.geoRestricted\s*=\s*(true|false)""")
        private val AUDIO = Regex("""<strong>\s*Lingue audio:\s*</strong>\s*([^<]+)</p>""")
        private val START = Regex("""<a\s+id="start-player-button"[^>]{0,500}data-video-id="(\d{1,14})"""")
        private val TITLE = Regex("""<h1 class="hero-title">([^<]+)</h1>""")
        private val YEAR = Regex("""<strong>Anno:</strong>\s*(\d{4})\s*</p>""")
        private val METADATA = Regex("""<strong>\s*(Genere|Punteggio IMDB|Lingue dei sottotitoli|Paese):\s*</strong>([^<]{1,512})</p>""")
        private val STRUCTURED = Regex("""(?is)<script[^>]*application/ld\+json[^>]*>(.*?)</script>""")
        private val DURATION = Regex("""PT(?:(\d{1,2})H)?(?:(\d{1,4})M)?(?:(\d{1,5})S)?""")
        private val EPISODE_TITLE = Regex("""\bS\d+\s*:?\s*E\d+\b""", RegexOption.IGNORE_CASE)
        private val CARD = Regex("""data-season="(\d{1,4})"\s+data-episode="(\d{1,5})"\s+class="episode-card"[^>]*>\s*<div\s+class="episode-thumbnail watch-button[^"]*"[^>]*data-video-id="(\d{1,14})"""")
        private fun territory(html: String) = COUNTRY.containsMatchIn(html)
        private fun key(type: VodMediaType, catalog: String, slug: String) = "${type.name}:$catalog:$slug"
        private fun poster(raw: String) = raw.substringBefore('?').takeIf(POSTER::matches).orEmpty()
        private fun isItalian(value: String) = value.split(',', ';').any {
            it.trim().lowercase() in setOf("it", "ita", "italiano", "italian", "it-it")
        }
        private fun italianAudio(html: String) = AUDIO.find(html)?.groupValues?.get(1)?.let(::isItalian) == true
        private fun startId(html: String) = START.find(html)?.groupValues?.get(1)
        private fun refer(slug: String) = IT + ("Referer" to "$BASE/it-it/$slug")

        private fun guest(): Transport {
            val locale = object : CookieJar {
                @Volatile private var values: List<Cookie> = emptyList()
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    val selection = cookies.filter { it.name in setOf("language", "country") && it.value == "it" }
                    if (url.host == "www.wedotv.com" && selection.isNotEmpty()) values = selection
                }
                override fun loadForRequest(url: HttpUrl) = values.filter { it.matches(url) && it.expiresAt > System.currentTimeMillis() }
            }
            return HttpClient(HttpClient().client.newBuilder().cookieJar(locale)
                .followRedirects(false).followSslRedirects(false).build())
        }
    }
}
