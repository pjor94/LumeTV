// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted for Lume TV, 2026-12-30, from WorldLiveTV 2.0.0~beta16 (WLTV Group), catalogs/pluto.py.
package it.lumetv.app.data

import it.lumetv.core.DrmSpec
import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Anonymous session and playback addresses never become part of a catalogue entry. */
internal class PlutoVod(
    private val http: Transport = HttpClient(),
    private val supportsWidevine: Boolean = true
) : NativeVod {
    private val headers = HttpClient.browserHeaders("https://pluto.tv")
    private fun index(collection: VodCollection?) = PublicVodIndex(listOf("categories")) { section, page ->
        loadFeed(section, page, collection)
    }
    private val catalog = index(null)
    private val collections = VodCollection.entries.associateWith(::index)
    private val sessionLock = Mutex()
    private var current: Session? = null

    override suspend fun invalidateCatalog() {
        catalog.invalidate()
        collections.values.forEach { it.invalidate() }
    }

    override suspend fun catalogGenres() = catalog.genres()
    override suspend fun catalogFacts() = catalog.facts()

    private class Session(
        val servers: JSONObject, val token: String, val params: String,
        val started: Long = System.currentTimeMillis()
    ) {
        fun server(key: String) = trustedUrl(servers.optString(key))
            ?.takeIf { it.encodedQuery == null }?.toString()?.trimEnd('/') ?: unavailable()
    }

    private suspend fun session(): Session = sessionLock.withLock {
        current?.takeIf { System.currentTimeMillis() - it.started in 0 until 60 * 60_000L }?.let { return it }
        // Public web protocol. Keep server-side ad stitching and the service's complete playback parameters.
        val url = "https://boot.pluto.tv/v4/start?appName=web&appVersion=9.20.0" +
            "&deviceVersion=146.0.0&deviceModel=web&deviceMake=chrome&deviceType=web&clientID=" +
            UUID.randomUUID() + "&clientModelNumber=1.0.0&serverSideAds=true" +
            if (supportsWidevine) "&drmCapabilities=widevine%3AL3" else ""
        val boot = JSONObject(http.get(url, headers))
        val token = (boot.opt("sessionToken") as? String)?.takeIf { value ->
            value.isNotBlank() && value.length <= 16_384 && value.all { it in '!'..'~' }
        } ?: unavailable()
        val params = (boot.opt("stitcherParams") as? String)?.takeIf {
            it.isNotBlank() && it.length <= 32_768 && it.none { c -> c == '#' || c < ' ' }
        } ?: unavailable()
        Session(boot.getJSONObject("servers"), token, params).also { current = it }
    }

    private suspend fun Session.get(path: String): String = try {
        http.get(server("vod") + "/v4/vod/" + path, headers + ("Authorization" to "Bearer $token"))
    } catch (e: SourceException) {
        if (e.status == 401) sessionLock.withLock { if (current === this@get) current = null }
        throw e
    }

    override suspend fun browse(type: VodMediaType?, query: String, page: Int) =
        publicVodRequest("Pluto TV") { catalog.browse(type, query, page) }

    override suspend fun collection(collection: VodCollection, query: String, page: Int) =
        publicVodRequest("Pluto TV") { collections.getValue(collection).browse(null, query, page) }

    private suspend fun loadFeed(section: String, page: Int, collection: VodCollection?): PublicVodFeed {
        val session = session()
        if (section == "categories") {
            val response = JSONObject(session.get("categories?offset=1000&page=1"))
            val categories = response.getJSONArray("categories")
            val rows = categories.objects()
            val selected = rows.filterNot { it.optBoolean("hero_carousel") }
                .filter { collection == null || collection.matchesCategory(it.text("name")) }
            val sections = selected.mapNotNull { it.publicId() }
            val names = selected.mapNotNull { item ->
                val id = item.publicId() ?: return@mapNotNull null
                nativeGenre(item.text("name"))?.let { id to it }
            }.toMap()
            return PublicVodFeed(sections = sections, labels = names, complete = rows.size == categories.length() &&
                (selected.isEmpty() || sections.isNotEmpty()) && response.optInt("totalCategoriesCount") <= rows.size)
        }
        val json = JSONObject(session.get("categories/$section/items?offset=100&page=$page"))
        val items = json.getJSONArray("items")
        val rows = items.objects()
        val moviesAndSeries = rows.filter { it.text("type") == "movie" || it.text("type") == "series" }
        val titles = moviesAndSeries.mapNotNull { item ->
            val type = if (item.text("type") == "movie") VodMediaType.MOVIE else VodMediaType.TV
            val id = item.publicId() ?: return@mapNotNull null
            val name = item.text("name").ifBlank { return@mapNotNull null }
            val covers = item.optJSONArray("covers")?.objects().orEmpty()
            fun cover(ratio: String) = covers.firstOrNull { it.optString("aspectRatio") == ratio }?.text("url")
            val clip = item.optJSONObject("clip")
            val genres = (listOfNotNull(nativeGenre(item.text("genre"))) + item.vodGenres()).distinct().take(16)
            NativeTitle(id, type, name.take(300),
                clip?.text("originalReleaseDate")?.take(4)?.toIntOrNull(),
                item.text("description").take(1500), image(cover("347:500")),
                image(cover("16:9") ?: item.optJSONObject("featuredImage")?.text("path")), genres,
                facts = NativeFacts(
                    // "duration" also includes the time allocated to ad breaks.
                    seconds = if (type == VodMediaType.MOVIE)
                        nativeSeconds(item.optLong("originalContentDuration") / 1000L) else null,
                    people = clip?.vodLabels("directors", "actors").orEmpty(),
                    certificate = nativeCertificate(item.text("rating"))
                ))
        }
        val total = json.optInt("totalItemsCount", -1)
        val expected = if (total < 0) 0 else (total - (page - 1) * 100).coerceIn(0, 100)
        return PublicVodFeed(titles, items.length() > 0 && page * 100 < total,
            complete = rows.size == items.length() && titles.size == moviesAndSeries.size && rows.size >= expected &&
                (total >= 0 || items.length() < 100))
    }

    private suspend fun Session.readSeasons(id: String): List<JSONObject> {
        if (!ID.matches(id)) unavailable()
        return JSONObject(get("series/$id/seasons?offset=1000&page=1")).getJSONArray("seasons")
            .objects().filter { it.optInt("number", -1) >= 0 && (it.optJSONArray("episodes")?.length() ?: 0) > 0 }
    }

    override suspend fun seasons(seriesId: String) = publicVodRequest("Pluto TV") {
        session().readSeasons(seriesId).map {
            val number = it.getInt("number")
            NativeSeason(number.toString(), if (number == 0) "Speciali" else "Stagione $number")
        }
    }

    override suspend fun episodes(seriesId: String, seasonId: String) = publicVodRequest("Pluto TV") {
        val season = session().readSeasons(seriesId).firstOrNull { it.optString("number") == seasonId }
        val entries = season?.getJSONArray("episodes")?.objects().orEmpty()
        val first = entries.minOfOrNull { it.optInt("number") } ?: 0
        val base = if ((first / 100).toString() == seasonId) first / 100 * 100 else 0
        entries.mapNotNull { episode ->
            val id = episode.publicId() ?: return@mapNotNull null
            val number = episode.optInt("number") - base
            val title = episode.text("name").ifBlank { "Episodio" }
            NativeEpisode("$seriesId~$seasonId~$id", if (number > 0) "$number. $title" else title,
                episode.text("description").take(1500))
        }
    }

    override suspend fun resolve(id: String) = publicVodRequest("Pluto TV") {
        val parts = id.split('~', limit = 4)
        if (parts.size !in setOf(1, 3) || parts.any { !ID.matches(it) }) unavailable()
        val session = session()
        // Read a fresh offer, including the stitched ad playlist, on every play and resume.
        val item = if (parts.size == 1) {
            JSONArray(session.get("items?ids=$id")).objects()
                .firstOrNull { it.publicId() == id && it.optString("type", "movie") == "movie" }
        } else {
            session.readSeasons(parts[0]).firstOrNull { it.optString("number") == parts[1] }
                ?.optJSONArray("episodes")?.objects()?.firstOrNull { it.publicId() == parts[2] }
        }
        val stitched = item?.optJSONObject("stitched") ?: unavailable()
        val paths = stitched.optJSONArray("paths")?.objects().orEmpty()
        val selected = paths.firstOrNull { it.optString("type") == "hls" }
            ?: paths.firstOrNull { it.optString("type") == "mpd" }
        // Guest sessions without Widevine can receive a single HLS offer instead of a list.
        val path = selected?.text("path") ?: stitched.text("path").takeIf {
            !stitched.has("paths") && SINGLE_HLS.matches(it)
        } ?: unavailable()
        if (!path.startsWith('/') || path.startsWith("//") || path.any { it in "\\?#" }) unavailable()
        val stream = trustedUrl(session.server("stitcher") + "/v2" + path)?.newBuilder()
            ?.encodedQuery(session.params)?.addQueryParameter("jwt", session.token)
            ?.addQueryParameter("masterJWTPassthrough", "true")?.build() ?: unavailable()
        if (selected == null || selected.optString("type") == "hls") {
            ResolvedStream(stream.toString(), "application/x-mpegURL", headers)
        } else {
            val license = trustedUrl(session.server("concierge") + "/v1/wv/alt")?.newBuilder()
                ?.addQueryParameter("jwt", session.token)?.build() ?: unavailable()
            ResolvedStream(stream.toString(), "application/dash+xml", headers,
                DrmSpec(license.toString(), headers + ("Content-Type" to "application/octet-stream")))
        }
    }

    private companion object {
        val ID = Regex("[a-zA-Z0-9_-]{1,128}")
        val SINGLE_HLS = Regex("/stitch/hls/episode/[a-zA-Z0-9_-]{1,128}/master[.]m3u8")
        fun JSONObject.publicId() = (opt("_id") as? String)?.takeIf { ID.matches(it) }
        fun trustedUrl(value: String) = value.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null &&
                (it.host.endsWith(".pluto.tv") || it.host.endsWith(".plutotv.net"))
        }
        fun image(value: String?) = value?.takeIf { it.length <= 2048 }?.let { trustedUrl(it) }
            ?.newBuilder()?.query(null)?.build()?.toString().orEmpty()
        fun unavailable(): Nothing = throw SourceException("Titolo Pluto TV non disponibile.")
    }
}

private fun JSONObject.text(key: String) = (opt(key) as? String)?.trim().orEmpty()
