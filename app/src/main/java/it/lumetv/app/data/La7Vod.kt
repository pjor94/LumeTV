// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted for Lume TV, 2026-12-30, from WorldLiveTV 2.0.0~beta16 (WLTV Group),
// catalogs/la7.py and broadcasters/helpers/la7.py.
package it.lumetv.app.data

import it.lumetv.core.DrmSpec
import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal class La7Vod(private val http: Transport = HttpClient()) : NativeVod {
    private val headers = HttpClient.browserHeaders(HOST)
    private val catalog = PublicVodIndex(listOf("film", "programmi", "documentari"), ::loadFeed)
    private val documentaries = PublicVodIndex(listOf("documentari"), ::loadFeed)
    private class Artwork(val urls: Pair<String, String>?, val expires: Long)
    private val artworkCache = linkedMapOf<String, Artwork>()
    private val artworkLock = Mutex()

    override suspend fun invalidateCatalog() {
        catalog.invalidate()
        documentaries.invalidate()
    }

    override suspend fun catalogGenres() = catalog.genres()
    override suspend fun catalogFacts() = catalog.facts()

    override suspend fun browse(type: VodMediaType?, query: String, page: Int) =
        publicVodRequest("La7Play") { catalog.browse(type, query, page) }

    override suspend fun collection(collection: VodCollection, query: String, page: Int) = when (collection) {
        VodCollection.DOCUMENTARIES -> publicVodRequest("La7Play") { documentaries.browse(null, query, page) }
        VodCollection.RECENT -> NativePage(emptyList())
    }

    private suspend fun loadFeed(section: String, page: Int): PublicVodFeed = when (section) {
        "film" -> {
            val entries = nodes(pageData("/film"))
                .filter { it.text("__typename") == "NodeEventoSingolo" && it.optJSONObject("uploadVideo") != null }
                .toList()
            val titles = entries.mapNotNull(::film)
            // Legacy and external cards can coexist with playable entries on the same page.
            PublicVodFeed(titles, complete = titles.isNotEmpty())
        }
        "programmi" -> {
            val entries = query(PROGRAMS).getJSONObject("graphqlTuttiProgrammi").getJSONArray("results")
            val rows = entries.objects()
            val titles = rows.mapNotNull { program(it, it.text("pathname"), it.text("img")) }
            PublicVodFeed(titles, complete = entries.length() == rows.size && (rows.isEmpty() || titles.isNotEmpty()))
        }
        "documentari" -> {
            val slots = entity(query(SECTION, "path" to "/documentari"))?.optJSONArray("contentSlots")
            val rows = slots?.objects().orEmpty()
            val sections = rows.map { it.text("path") }.filter { it.startsWith("/raccolta/") }
            val valid = sections.filter { SLUG.matches(it.removePrefix("/raccolta/")) }
            PublicVodFeed(sections = valid, labels = valid.associateWith { "Documentari" },
                complete = slots?.length() == rows.size && sections.size == valid.size)
        }
        else -> {
            val rows = entity(query(COLLECTION, "path" to section, "page" to page))?.optJSONObject("paginatedItems")
            val entries = rows?.optJSONArray("items")
            val cards = entries?.objects().orEmpty()
            val titles = cards.mapNotNull { item ->
                if (item.text("__typename") == "TermProperty") {
                    program(item, item.text("path"), item.optJSONObject("coverImage")?.text("url").orEmpty())
                } else film(item)
            }
            val pages = rows?.optInt("totalPages", -1) ?: -1
            PublicVodFeed(titles, page < pages, complete = pages >= 0 && entries?.length() == cards.size &&
                (cards.isEmpty() || titles.isNotEmpty()) && (page >= pages || cards.isNotEmpty()))
        }
    }

    private fun program(item: JSONObject, path: String, poster: String): NativeTitle? {
        val slug = path.trim('/')
        if (!SLUG.matches(slug)) return null
        val title = item.text("titolo").ifBlank { return null }
        return NativeTitle("program~" + slug.replace('/', '~'), VodMediaType.TV, title.take(300),
            description = item.text("occhiello").take(1500), poster = image(poster),
            backdrop = item.programBackdrop(), genres = item.vodGenres())
    }

    private fun JSONObject.programBackdrop() = image(text("imgRettangolare").substringBefore("||"))
        .ifBlank { image(optJSONObject("scenaImage")?.text("url")) }
        .ifBlank { image(optJSONObject("programmaImage")?.text("url")) }

    /** A visible card can request missing artwork without blocking searches or fetching episode lists. */
    internal suspend fun artwork(id: String): Pair<String, String>? {
        val path = programPath(id) ?: return null
        return artworkLock.withLock {
            val cached = artworkCache[path]
            if (cached != null && System.currentTimeMillis() < cached.expires) return@withLock cached.urls
            val urls = try {
                entity(query(PROGRAM, "path" to path))?.takeIf { item ->
                    item.text("path").trimEnd('/').let { it.isEmpty() || it == path }
                }?.let { item ->
                    val poster = image(item.optJSONObject("coverImage")?.text("url"))
                        .ifBlank { image(item.optJSONObject("coverNologoImage")?.text("url")) }
                    val backdrop = item.programBackdrop()
                    if (poster.isEmpty() && backdrop.isEmpty()) null else poster to backdrop
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            // Briefly cache misses as well, so scrolling back cannot repeatedly request missing artwork.
            if (artworkCache.size >= 32 && path !in artworkCache) artworkCache.remove(artworkCache.keys.first())
            val ttl = if (urls == null) 60_000L else 15 * 60_000L
            artworkCache[path] = Artwork(urls, System.currentTimeMillis() + ttl)
            urls
        }
    }

    private fun film(item: JSONObject): NativeTitle? {
        val id = item.optString("id").takeIf { ID.matches(it) } ?: return null
        val title = item.text("title").ifBlank { return null }
        val video = item.optJSONObject("uploadVideo")
        return NativeTitle(id, VodMediaType.MOVIE, title.take(300),
            description = item.text("sinossibreve").take(1500),
            poster = image(video?.optJSONObject("cf_thumbnail_cover")?.text("url")),
            backdrop = image(video?.optJSONObject("cf_thumbnail_scena")?.text("url")),
            genres = (item.vodGenres() + item.vodGenres("generela7")).distinct().take(16),
            facts = NativeFacts(
                seconds = video?.optLong("cf_duration")?.let(::nativeSeconds),
                people = item.vodLabels("regia", "cast"),
                countries = item.vodLabels("nazionalita"),
                startYear = item.optInt("annodiproduzione").takeIf { it in 1888..2100 }
            ))
    }

    override suspend fun seasons(seriesId: String) = publicVodRequest("La7Play") {
        val rows = videos(seriesId, 1)
        val count = rows?.optJSONObject("pageInfo")?.optInt("totalCount")?.coerceIn(0, 50_000) ?: 0
        (0 until count step GROUP).map { first ->
            NativeSeason((first / GROUP + 1).toString(),
                if (count <= GROUP) "Puntate" else "Puntate " + (first + 1) + "–" + minOf(first + GROUP, count))
        }
    }

    override suspend fun episodes(seriesId: String, seasonId: String) = publicVodRequest("La7Play") {
        val page = seasonId.toIntOrNull()?.takeIf { it in 1..1000 } ?: unavailable()
        videos(seriesId, page)?.optJSONArray("nodes")?.objects().orEmpty().take(GROUP).mapNotNull { node ->
            val id = node.optString("id").takeIf { ID.matches(it) } ?: return@mapNotNull null
            if (node.optJSONObject("uploadVideo") == null) return@mapNotNull null
            // Node IDs are unique. A page number would change as new episodes arrive.
            NativeEpisode(id, node.text("title").ifBlank { "Puntata" },
                node.optJSONObject("body")?.text("plainValue").orEmpty().take(1500))
        }
    }

    private suspend fun videos(seriesId: String, page: Int): JSONObject? {
        val path = programPath(seriesId) ?: unavailable()
        val name = entity(query(PROGRAM, "path" to path))?.text("name")?.lowercase()
            ?.takeIf { it.isNotBlank() } ?: return null
        val common = arrayOf("property" to name, "page" to page, "pageSize" to GROUP)
        val full = query(EPISODES, *common, "sortDirection" to "DESC", "stagione" to JSONObject.NULL)
            .getJSONObject("filteredNodeReplicasListing")
        if (full.getJSONObject("pageInfo").getInt("totalCount") > 0) return full
        return query(CLIPS, *common, "sezione" to JSONObject.NULL, "sottosezione" to JSONObject.NULL)
            .getJSONObject("filteredNodeVideosListing")
    }

    override suspend fun resolve(id: String) = publicVodRequest("La7Play") {
        if (!ID.matches(id)) unavailable()
        // The API can retain a withdrawn video. Only the exact node on its current page is an offer.
        val path = query(PATHS, "ids" to JSONArray().put(id)).getJSONArray("nodesByIds")
            .optJSONObject(0)?.text("path") ?: unavailable()
        val data = pageData(path)
        val title = nodes(data).firstOrNull {
            it.optString("id") == id && !it.optJSONObject("uploadVideo")?.text("cf_remote_url").isNullOrEmpty()
        } ?: unavailable()
        val video = title.getJSONObject("uploadVideo")
        val remote = video.text("cf_remote_url")
        val geo = title.flag("geolockItalia")
        val protected = title.flag("drm")
        val token = when {
            geo -> preAuth("$HOST/svc/geo/v1/access?type=vod&nid=$id")
            protected -> {
                val endpoint = siteUrl(setting(data, "drmTokenEndpoint")) ?: unavailable()
                preAuth(endpoint.newBuilder().setQueryParameter("id", "667")
                    .setQueryParameter("contentType", "VOD").build().toString())
            }
            else -> null
        }
        if (protected) {
            val name = remote.substringAfterLast('/')
            if (!FILE.matches(name) || name in listOf(".", "..")) unavailable()
            val manifest = cdn(data, "hostnameCdnDrm") + "/$name/DASH/$name.mpd"
            val license = "https://la7.prod.conax.cloud/widevine/license?d=" + System.currentTimeMillis() / 1000
            ResolvedStream(manifest, "application/dash+xml", headers,
                DrmSpec(license, headers + mapOf("Content-Type" to "application/octet-stream",
                    "preAuthorization" to (token ?: unavailable()))))
        } else {
            val old = !video.isNull("cf_old_entry_id") &&
                video.optString("cf_old_entry_id").trim() !in listOf("", "false", "0")
            val files = remote.split(',').joinToString(",") { source ->
                val pathPart = source.trim().removeSuffix(".mp4")
                if (pathPart.trimStart('/').split('/').any { !FILE.matches(it) || it == "." || it == ".." }) unavailable()
                if (old || pathPart.startsWith("/nk/")) pathPart else "/nk/" + pathPart.trimStart('/')
            }
            val manifest = cdn(data, "hostnameCdn") + "/local/hls/,$files,.mp4.urlset/master.m3u8"
            ResolvedStream(manifest, "application/x-mpegURL", headers)
        }
    }

    private suspend fun preAuth(endpoint: String): String {
        val result = JSONObject(http.get(endpoint, headers + ("Accept" to "*/*")))
        return result.text("preAuthToken").takeIf { token ->
            token.isNotEmpty() && token.length <= 16_384 && token.all { it in '!'..'~' }
        } ?: unavailable()
    }

    private suspend fun query(key: String, vararg variables: Pair<String, Any>): JSONObject {
        val json = JSONObject()
        variables.sortedBy { it.first }.forEach { (name, value) -> json.put(name, value) }
        val code = json.toString().replace("\\/", "/").encodeUtf8().base64Url().trimEnd('=')
        val reply = JSONObject(http.get("$HOST/api/gql/$key/$code", headers))
        if ((reply.optJSONArray("errors")?.length() ?: 0) > 0) unavailable()
        return reply.getJSONObject("data")
    }

    private suspend fun pageData(path: String): String {
        if (!path.startsWith('/') || path.startsWith("//") || '\\' in path) unavailable()
        val url = siteUrl(path)?.takeIf { it.host == "www.la7play.it" } ?: unavailable()
        val html = http.get(url.toString(), headers)
        // The site's Next.js response can split a JSON object across several chunks.
        return CHUNK.findAll(html).joinToString("") {
            JSONTokener(it.groupValues[1]).nextValue() as? String ?: unavailable()
        }
    }

    private companion object {
        const val HOST = "https://www.la7play.it"
        const val GROUP = 50
        const val SECTION = "2fba5736c0e6ffd7"
        const val COLLECTION = "73a68e1be2b7279c"
        const val PROGRAMS = "75b0227f0361abcf"
        const val PROGRAM = "a49a4e9d0e8b3bde"
        const val EPISODES = "6efab682c9aacc6f"
        const val CLIPS = "04ca171a1c9b9643"
        const val PATHS = "9a20dafb9c52e4c2"
        val ID = Regex("[0-9]{1,20}")
        val SLUG = Regex("[a-zA-Z0-9_-]{1,100}(?:/[a-zA-Z0-9_-]{1,100})?")
        val FILE = Regex("[a-zA-Z0-9._-]{1,256}")
        val CHUNK = Regex("""self\.__next_f\.push\(\s*\[\s*1\s*,\s*("(?:\\.|[^"\\])*+")\s*]\s*\)""")
        val NODE = Regex("""\{\s*"__typename"\s*:\s*"Node(?:Replica|EventoSingolo|Video)"\s*,\s*"id"\s*:""")

        // Bound each substring to one complete object even on a large page with many films.
        fun nodes(data: String): Sequence<JSONObject> = NODE.findAll(data).mapNotNull { match ->
            var depth = 0
            var quoted = false
            var pos = match.range.first
            while (pos < data.length) {
                val next = data[pos++]
                when {
                    next == '\\' && quoted -> pos++
                    next == '"' -> quoted = !quoted
                    !quoted && next == '{' -> depth++
                    !quoted && next == '}' && --depth == 0 ->
                        return@mapNotNull JSONObject(data.substring(match.range.first, pos))
                }
            }
            null
        }

        fun setting(data: String, name: String): String {
            val match = Regex(""""$name"\s*:\s*("(?:\\.|[^"\\])*+")""").find(data) ?: unavailable()
            return (JSONTokener(match.groupValues[1]).nextValue() as? String)
                ?.takeIf { it.isNotBlank() } ?: unavailable()
        }

        fun entity(data: JSONObject) = data.optJSONObject("route")?.optJSONObject("entity")
        fun programPath(id: String): String? {
            if (!id.startsWith("program~") || '/' in id) return null
            val slug = id.removePrefix("program~").replace('~', '/')
            return if (SLUG.matches(slug)) "/$slug" else null
        }
        fun JSONObject.text(name: String) = (opt(name) as? String)?.trim().orEmpty()
        fun JSONObject.flag(name: String): Boolean {
            if (isNull(name)) return false
            return when (optString(name).trim().lowercase()) {
                "true", "1" -> true
                "false", "0", "" -> false
                else -> unavailable()
            }
        }
        fun siteUrl(value: String): HttpUrl? = checkedUrl(value, null)
        private fun checkedUrl(value: String, externalCdn: String?): HttpUrl? = HOST.toHttpUrl().resolve(value)?.takeIf {
            it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null &&
                (it.host == externalCdn || it.host == "la7.it" || it.host == "la7play.it" ||
                    it.host.endsWith(".la7.it") || it.host.endsWith(".la7play.it"))
        }
        fun image(value: String?) = value?.takeIf { it.isNotBlank() && it.length <= 2048 }
            ?.let(::siteUrl)?.newBuilder()?.query(null)?.build()?.toString().orEmpty()
        fun cdn(data: String, key: String): String {
            // La7Play serves video through separate third-party distributions. Allow only the
            // exact media host for each player setting, never on a page or authorisation request.
            val external = when (key) {
                "hostnameCdn" -> "awsvodpkg.iltrovatore.it"
                "hostnameCdnDrm" -> "d3iki3eydrtvsa.cloudfront.net"
                else -> unavailable()
            }
            return checkedUrl(setting(data, key), external)
                ?.takeIf { it.query == null }?.toString()?.trimEnd('/') ?: unavailable()
        }
        fun unavailable(): Nothing = throw SourceException("Titolo La7Play non disponibile.")
    }
}
