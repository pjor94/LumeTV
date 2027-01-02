// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from WorldLiveTV 2 (WLTV Group), catalogs/raiplay.py and broadcasters/helpers/raiplay.py.
// Modified by Lume TV, 2026-12-30: Kotlin, in-memory sign-in and native Media3 playback.
package it.lumetv.app.data

import it.lumetv.core.DrmSpec
import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal class RaiVod(
    client: OkHttpClient = HttpClient().client,
    private val now: () -> Long = System::currentTimeMillis
) : NativeVod {
    private companion object {
        const val HOST = "https://www.raiplay.it"
        // Public site identifier sent by the RaiPlay login form.
        const val SITE_ID = "arSgRtwasD324SaA"
        const val SESSION_MS = 12 * 60 * 60 * 1000L
        const val GENRES_PER_FEED = 2
        const val LOGIN_REQUIRED = "Accedi a RaiPlay per riprodurre questo titolo."
        const val LOGIN_REJECTED = "Accesso a RaiPlay rifiutato. Verifica le credenziali e l’attivazione dell’account."
        const val UNAVAILABLE = "Questo titolo non è disponibile su RaiPlay."
        const val SERVICE_ERROR = "RaiPlay non risponde. Riprova più tardi."
        val ID = Regex("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_.-]{0,249}")
        val SECTIONS = listOf("film", "serieitaliane", "serieinternazionali", "documentari", "programmi", "bambini")
    }

    // Neither the password POST nor the authenticated relinker request may follow a redirect.
    private val http = HttpClient(client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).cache(null).build())
    private val headers = HttpClient.browserHeaders(HOST)
    private class Session(val token: String, val expires: Long)
    private var session: Session? = null
    private var generation = 0L

    val signedIn: Boolean get() = currentSession() != null

    @Synchronized private fun currentSession(): Session? {
        if (session?.let { now() >= it.expires } == true) session = null
        return session
    }

    @Synchronized fun logout() {
        generation++
        session = null
    }

    suspend fun login(email: String, password: String) {
        val attempt = synchronized(this) {
            logout()
            generation
        }
        if (email.isBlank() || password.isEmpty()) throw SourceException("Inserisci email e password di RaiPlay.")
        val form = FormBody.Builder().add("domainApiKey", SITE_ID)
            .add("email", email.trim()).add("password", password).build()
        val request = http.request("$HOST/atomatic/raisso-service/login/site", headers).newBuilder()
            .header("Accept", "application/json").header("x-caller", "web").post(form).build()
        val answer = try {
            json(request, 1024 * 1024L)
        } catch (e: SourceException) {
            if (e.status == 401 || e.status == 403) throw SourceException(LOGIN_REJECTED, e.status)
            throw e
        }
        if (answer.text("response") == "KO") throw SourceException(LOGIN_REJECTED)
        val token = answer.optJSONObject("raisso")?.text("ua")?.takeIf(::safeHeader)
            ?: throw SourceException(SERVICE_ERROR)
        synchronized(this) {
            if (generation != attempt) throw CancellationException("Accesso a RaiPlay annullato.")
            session = Session(token, now() + SESSION_MS)
        }
    }

    private data class Genre(val path: String, val name: String?)
    private data class Details(val description: String, val genres: List<String>, val facts: NativeFacts)
    private data class GenrePaths(val genres: List<Genre>, val complete: Boolean, val featured: Map<String, Details>)

    // Each index owns its genre paths so concurrent browsing cannot change a collection's cursor.
    private fun index(roots: List<String>): PublicVodIndex {
        val genres = mutableMapOf<String, GenrePaths>()
        return PublicVodIndex(roots) { section, page ->
            if (page == 1) genres[section] = genrePaths(section)
            loadFeed(genres.getValue(section), page)
        }
    }

    private val catalog = index(SECTIONS)
    private val documentaries = index(listOf("documentari"))

    override suspend fun invalidateCatalog() {
        catalog.invalidate()
        documentaries.invalidate()
    }

    override suspend fun catalogGenres() = catalog.genres()
    override suspend fun catalogFacts() = catalog.facts()

    override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage =
        catalog.browse(type, query, page)

    override suspend fun collection(collection: VodCollection, query: String, page: Int) = when (collection) {
        VodCollection.DOCUMENTARIES -> documentaries.browse(null, query, page)
        VodCollection.RECENT -> NativePage(emptyList())
    }

    private suspend fun loadFeed(paths: GenrePaths, page: Int): PublicVodFeed {
        // At most three feeds per page, each with one section request and up to two genres.
        val start = (page - 1) * GENRES_PER_FEED
        val batch = paths.genres.drop(start).take(GENRES_PER_FEED)
        val results = coroutineScope {
            batch.map { path ->
                async {
                    try {
                        genreTitles(path, paths.featured) to null
                    } catch (e: SourceException) {
                        if (e.status in setOf(401, 403, 429, 451)) throw e
                        if (e.status == 404) PublicVodFeed(complete = false) to null else null to e
                    }
                }
            }.awaitAll()
        }
        // Keep a working sibling genre when the other is temporarily unavailable.
        val rows = results.mapNotNull { it.first }
        if (rows.isEmpty()) results.firstNotNullOfOrNull { it.second }?.let { throw it }
        return PublicVodFeed(rows.flatMap { it.titles }, more = start + batch.size < paths.genres.size,
            complete = paths.complete && rows.size == batch.size && rows.all { it.complete })
    }

    private suspend fun genrePaths(section: String): GenrePaths {
        val data = page("/tipologia/$section/index.json")
        val rows = data.rows("contents")
        var complete = data.optJSONArray("contents")?.length() == rows.size
        val paths = linkedMapOf<String, Genre>()
        for (slider in rows.filter { it.text("type") == "RaiPlay Slider Generi Block" }) {
            val entries = slider.rows("contents")
            if (entries.size != slider.optJSONArray("contents")?.length()) complete = false
            val listed = entries.filterNot { it.text("name") == "Tutti" }
            var linked = false
            for (item in listed) {
                val path = item.text("path_id")
                // RaiPlay also publishes disabled tiles (e.g. Bambini). Both targets
                // are explicitly empty strings. Missing fields still signal data loss.
                if (item.text("type") == "RaiPlay Genere Item" && item.text("name").isNotEmpty() &&
                    item.opt("path_id") == "" && item.opt("weblink") == "") continue
                // A carousel may also link to unrelated programmes and sections.
                if (path.isEmpty()) complete = false
                if (!path.startsWith("/genere/")) continue
                if (!path.endsWith(".json")) {
                    complete = false
                    continue
                }
                linked = true
                paths.putIfAbsent(path, Genre(path, nativeGenre(item.text("name"))))
            }
            if (listed.isNotEmpty() && !linked) complete = false
        }
        // A handful of featured cards carry more metadata than the same programme in a genre.
        // Keep only their fields, never the whole section or any per-programme URLs.
        val featured = buildMap {
            for (slider in rows) for (item in slider.rows("contents")) {
                if (item.text("type") == "RaiPlay Programma Item" && item.has("details")) {
                    val path = item.text("path_id")
                    if (path.isNotBlank()) put(path, item.details())
                }
            }
        }
        return GenrePaths(paths.values.take(128), complete && paths.size <= 128, featured)
    }

    private fun JSONObject.details(): Details {
        val labels = rows("details").associate { it.text("key") to it.text("value") }
        return Details(text("description").take(1500),
            listOfNotNull(labels["genre"]?.let(::nativeGenre)),
            NativeFacts(
                startYear = labels["year"]?.toIntOrNull()?.takeIf { it in 1888..2100 },
                countries = vodLabels("country").ifEmpty { nativeLabels(labels["country"]) },
                certificate = nativeCertificate(labels["parental_control"].orEmpty())
            ))
    }

    private suspend fun genreTitles(genre: Genre, featured: Map<String, Details>): PublicVodFeed {
        val groups = page(genre.path).optJSONObject("contents") ?: throw SourceException(SERVICE_ERROR)
        var complete = true
        val titles = groups.keys().asSequence().sorted().flatMap { key ->
            groups.rows(key).also { if (it.size != groups.optJSONArray(key)?.length()) complete = false }
        }.mapNotNull { item ->
            if (item.text("type") != "RaiPlay Programma Item") return@mapNotNull null
            val type = when (item.text("layout")) {
                "single" -> VodMediaType.MOVIE
                "multi" -> VodMediaType.TV
                else -> return@mapNotNull null
            }
            val id = item.text("path_id").substringAfterLast('/').removeSuffix(".json")
            val title = item.text("name")
            if (!ID.matches(id) || title.isBlank()) {
                complete = false
                return@mapNotNull null
            }
            val images = item.optJSONObject("images")
            fun image(key: String) = siteUrl(images?.text(key).orEmpty()).orEmpty()
            val details = featured[item.text("path_id")] ?: item.takeIf { it.has("details") || it.has("country") }?.details()
            val genres = (listOfNotNull(genre.name) + details?.genres.orEmpty() + item.vodGenres()).distinct().take(16)
            NativeTitle(id, type, title, item.optInt("year").takeIf { it in 1888..2100 },
                item.text("vanity").ifBlank { details?.description.orEmpty() },
                image("portrait43"), image("landscape"), genres, facts = details?.facts ?: NativeFacts())
        }.toList()
        return PublicVodFeed(titles, complete = complete)
    }

    override suspend fun seasons(seriesId: String): List<NativeSeason> {
        val block = programme(seriesId).rows("blocks").firstOrNull {
            (it.optJSONArray("sets")?.length() ?: 0) > 0
        } ?: return emptyList()
        return block.rows("sets").mapNotNull {
            val id = it.text("id")
            if (ID.matches(id)) NativeSeason(id, it.text("name").ifBlank { "Episodi" }) else null
        }
    }

    override suspend fun episodes(seriesId: String, seasonId: String): List<NativeEpisode> =
        videos(seriesId, seasonId).map { video ->
            val name = video.text("episode_title").ifBlank { video.text("name") }
            val number = video.optInt("episode")
            val title = if (number > 0) "$number. $name" else name
            NativeEpisode("$seriesId~$seasonId~${video.text("id")}", title, video.text("description"))
        }

    private suspend fun programme(id: String): JSONObject {
        if (!ID.matches(id)) throw SourceException(UNAVAILABLE)
        return page("/programmi/$id.json")
    }

    private suspend fun videos(series: String, season: String): List<JSONObject> {
        if (!ID.matches(series) || !ID.matches(season)) throw SourceException(UNAVAILABLE)
        return page("/programmi/$series/$season.json").rows("items")
            .filter { it.text("forma") == "Integrale" && ID.matches(it.text("id")) }
    }

    override suspend fun resolve(id: String): ResolvedStream {
        val account = currentSession() ?: throw SourceException(LOGIN_REQUIRED)
        val parts = id.split('~', limit = 4)
        val content = when (parts.size) {
            1 -> page(programme(id).text("first_item_path")).optJSONObject("video")?.text("content_url")
            3 -> videos(parts[0], parts[1]).firstOrNull { it.text("id") == parts[2] }?.text("video_url")
            else -> null
        }
        val relinker = content?.toHttpUrlOrNull()?.takeIf {
            it.host == "mediapolis.rai.it" && it.username.isEmpty() && it.password.isEmpty() &&
                it.port == HttpUrl.defaultPort(it.scheme) && it.encodedPath.startsWith("/relinker/")
        } ?: throw SourceException(UNAVAILABLE)
        val endpoint = relinker.newBuilder().scheme("https").port(443).setQueryParameter("output", "62").build()
        if (currentSession() !== account) throw SourceException(LOGIN_REQUIRED)
        val result = try {
            json(http.request(endpoint.toString(), headers + ("x-ua-token" to account.token)))
        } catch (e: SourceException) {
            if (e.status != 401 && e.status != 403) throw e
            synchronized(this) { if (session === account) logout() }
            throw SourceException("RaiPlay non ha autorizzato la riproduzione. Accedi di nuovo.", e.status)
        }
        if (currentSession() !== account) throw SourceException(LOGIN_REQUIRED)
        val url = https(result.optJSONArray("video")?.optString(0))
        if ("video_no_available" in url.toString()) throw SourceException(UNAVAILABLE)
        val licenses = result.optJSONObject("licence_server_map")?.optJSONArray("drmLicenseUrlValues")
        val drm = if (licenses == null || licenses.length() == 0) null else {
            val widevine = licenses.objects().firstOrNull { it.text("drm").equals("WIDEVINE", ignoreCase = true) }
                ?: throw SourceException("Questo titolo non offre una licenza Widevine.")
            val license = https(widevine.text("licenceUrl"))
            val auth = license.queryParameter("Authorization")?.takeIf(::safeHeader)
                ?: throw SourceException("Licenza RaiPlay non disponibile.")
            DrmSpec(license.newBuilder().query(null).fragment(null).build().toString(),
                headers + mapOf("Content-Type" to "application/octet-stream", "Accept" to "application/octet-stream",
                    "nv-authorizations" to auth))
        }
        val mime = when {
            url.encodedPath.endsWith(".mpd", true) -> "application/dash+xml"
            url.encodedPath.endsWith(".m3u8", true) -> "application/x-mpegURL"
            else -> null
        }
        return ResolvedStream(url.toString(), mime, headers, drm)
    }

    private fun https(value: String?): HttpUrl = value?.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty()
    } ?: throw SourceException(UNAVAILABLE)

    private fun siteUrl(path: String): String? {
        if (!path.startsWith('/') || path.startsWith("//")) return null
        return "$HOST$path".toHttpUrlOrNull()?.takeIf { it.host == "www.raiplay.it" }?.toString()
    }

    private suspend fun page(path: String): JSONObject {
        val url = siteUrl(path)?.takeIf { it.endsWith(".json") } ?: throw SourceException(UNAVAILABLE)
        return json(http.request(url, headers))
    }

    // Do not surface response bodies, account details, signed URLs or parser exception text.
    private suspend fun json(request: Request, limit: Long = 8 * 1024 * 1024L): JSONObject = try {
        http.read(request) { response ->
            val source = response.body?.source() ?: throw SourceException(SERVICE_ERROR)
            if (source.request(limit + 1)) throw SourceException(SERVICE_ERROR)
            JSONObject(source.readUtf8())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: SourceException) {
        throw when (e.status) {
            404 -> SourceException(UNAVAILABLE, e.status)
            429 -> e
            else -> SourceException(SERVICE_ERROR, e.status)
        }
    } catch (_: Exception) {
        throw SourceException(SERVICE_ERROR)
    }

    private fun safeHeader(value: String) = value.isNotBlank() && value.all { it.code in 32..126 }
    private fun JSONObject.text(key: String) = (opt(key) as? String).orEmpty().trim()
    private fun JSONObject.rows(key: String) = optJSONArray(key)?.objects().orEmpty()
}
