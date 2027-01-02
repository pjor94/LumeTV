// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted for Lume TV, 2026-12-30, from World Live TV 2 beta16 catalogs/rakuten.py and broadcasters/rakuten.py.
package it.lumetv.app.data

import android.util.Log
import it.lumetv.app.BuildConfig
import it.lumetv.core.DrmScheme
import it.lumetv.core.DrmSpec
import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal fun rakutenPlaybackError(status: Int?): String? = when (status) {
    400 -> "Rakuten TV ha rifiutato i parametri del profilo di riproduzione."
    426 -> "Questo dispositivo non soddisfa i requisiti di protezione di Rakuten TV."
    else -> null
}

/** The free garden only. Recheck the film or season before requesting a visitor stream. */
internal class RakutenVod(
    private val http: Transport,
    private val device: () -> RakutenDevice
) : NativeVod {
    companion object {
        private const val CLASSIFICATION = "36"
        private const val AUDIO_QUALITY = "2.0"
        private val SERIES_YEARS = Regex("""(\d{4})(?:\s*[-–]\s*(\d{4}))?""")
        private val WIDEVINE = setOf("", "WVM", "WIDEVINE", "COM.WIDEVINE.ALPHA")

        // Each profile visit has its own in-memory first-party cookies. Never send these
        // to the media, provisioning or licence hosts or follow a redirect with them.
        fun visitor(context: android.content.Context): RakutenVod {
            val client = HttpClient().client.newBuilder().cookieJar(SessionCookies())
                .followRedirects(false).followSslRedirects(false).build()
            return RakutenVod(HttpClient(client)) { RakutenDevice.inspect(context) }
        }
    }

    // The public catalogue is independent of the playback device. Never copy these
    // browser headers to an Android offer, manifest, segment or licence request.
    private val catalogHeaders = HttpClient.browserHeaders("https://rakuten.tv") + mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.9",
        "Accept-Language" to "it-IT,it;q=0.9,en-US;q=0.8,en;q=0.7,de;q=0.6"
    )
    private val searches = linkedMapOf<Pair<VodCollection?, String>, PublicVodIndex>()
    override suspend fun invalidateCatalog() = synchronized(searches) { searches.clear() }

    override suspend fun catalogGenres() =
        synchronized(searches) { searches[null to ""] }?.genres().orEmpty()

    override suspend fun catalogFacts() =
        synchronized(searches) { searches[null to ""] }?.facts().orEmpty()

    private val slug = Regex("[a-zA-Z0-9_-]{1,160}")
    private val numberedTitle = Regex("""(?:ep\.?|episodio|episode)\s*0*(\d+)""", RegexOption.IGNORE_CASE)

    private fun endpoint(path: String, profile: RakutenProfile? = null) =
        "https://gizmo.rakuten.tv/v3/".toHttpUrl().newBuilder().addPathSegments(path)
            .addQueryParameter("classification_id", CLASSIFICATION)
            .addQueryParameter("device_identifier", profile?.deviceIdentifier ?: "web")
            .addQueryParameter("locale", "it").addQueryParameter("market_code", "it").apply {
                if (profile != null) addQueryParameter("app_version", profile.appVersion)
            }

    private fun visitorEndpoint(path: String, profile: RakutenProfile? = null) =
        endpoint(path, profile).addQueryParameter("user_status", "visitor")

    private fun JSONObject.rows(key: String): List<JSONObject> {
        val array = optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull(array::optJSONObject)
    }
    private fun JSONObject.text(key: String) = (opt(key) as? String)?.trim().orEmpty()
    private fun JSONObject.id() = text("id").takeIf(slug::matches)
    private fun JSONObject.free() = rows("order_options").any { it.optJSONObject("purchase_type")?.text("kind") == "avod" }
    private fun JSONObject.plot() = text("short_plot").ifBlank { text("plot") }.take(2000)
    private suspend fun details(collection: String, id: String, profile: RakutenProfile? = null): JSONObject {
        require(slug.matches(id))
        val url = visitorEndpoint("$collection/$id", profile).build().toString()
        return JSONObject(http.get(url, profile?.apiHeaders ?: catalogHeaders))
            .getJSONObject("data").also { check(it.id() == id) }
    }

    override suspend fun browse(type: VodMediaType?, query: String, page: Int) = browse(type, query, page, null)

    override suspend fun collection(collection: VodCollection, query: String, page: Int) =
        browse(null, query, page, collection)

    private suspend fun browse(type: VodMediaType?, query: String, page: Int, collection: VodCollection?) =
        publicVodRequest("Rakuten TV") {
            val word = query.replace("'", "").trim().take(200).takeIf { it.length >= 3 }.orEmpty()
            val key = collection to word
            val index = synchronized(searches) {
                // Keep the unfiltered catalogues until refresh, even during a sequence of typed searches.
                if (searches.size >= 4 && key !in searches) {
                    val remove = searches.keys.firstOrNull { it.second.isNotEmpty() } ?: searches.keys.first()
                    searches.remove(remove)
                }
                searches.getOrPut(key) {
                    PublicVodIndex(listOf("gardens/free")) { section, number -> feed(section, number, word, collection) }
                }
            }
            index.browse(type, query, page)
        }

    private suspend fun feed(section: String, page: Int, query: String, collection: VodCollection?): PublicVodFeed {
        if (section == "gardens/free") {
            val data = JSONObject(http.get(visitorEndpoint(section).build().toString(), catalogHeaders)).getJSONObject("data")
            val lists = data.rows("lists")
            val listId = when (collection) {
                VodCollection.DOCUMENTARIES -> "free-cgtn-docs"
                VodCollection.RECENT -> "free-recently-added"
                null -> null
            }
            val selected = lists.filter { it.text("content_type") in setOf("Movie", "TvShow") }
                .filter { collection == null || it.id() == listId || collection.matchesCategory(it.text("name")) }
            val sections = selected.mapNotNull { it.id() }
            val names = selected.mapNotNull { list ->
                val id = list.id()?.takeUnless { it == "free-recently-added" } ?: return@mapNotNull null
                nativeGenre(list.text("name").removePrefix("GRATIS | "))?.let { id to it }
            }.toMap()
            return PublicVodFeed(sections = sections, labels = names, complete =
                lists.size == data.getJSONArray("lists").length() && sections.size == selected.size)
        }
        val url = visitorEndpoint("lists/$section/contents").addQueryParameter("page", page.toString())
            .addQueryParameter("per_page", "24").apply { if (query.isNotBlank()) addQueryParameter("query", query) }
        val response = JSONObject(http.get(url.build().toString(), catalogHeaders))
        val rows = response.rows("data")
        var complete = rows.size == response.getJSONArray("data").length()
        val items = rows.mapNotNull { row ->
            val kind = when (row.text("type")) {
                "movies" -> VodMediaType.MOVIE
                "tv_shows" -> VodMediaType.TV
                else -> return@mapNotNull null
            }
            // Unsupported offers can lack purchase labels. Never treat them as free.
            val licenses = row.optJSONObject("labels")?.rows("purchase_types")
            if (licenses?.any { it.text("kind") == "avod" } != true) return@mapNotNull null
            val id = row.id()
            if (id == null || row.text("title").isEmpty()) {
                complete = false
                return@mapNotNull null
            }
            val images = row.optJSONObject("images")
            // Some original PNG covers exceed the capped artwork download by several MiB.
            fun image(key: String) = images?.text(key + "_webp").orEmpty().ifBlank { images?.text(key).orEmpty() }
            NativeTitle(id, kind, row.text("title").take(300),
                row.optInt("year").takeIf { it in 1888..2100 }, row.plot(),
                image("artwork"), image("snapshot"), row.vodGenres(), facts = row.catalogFacts(kind))
        }
        val pages = response.optJSONObject("meta")?.optJSONObject("pagination")?.optInt("total_pages", -1) ?: -1
        return PublicVodFeed(items, page < pages, complete = complete &&
            (pages >= 0 || rows.size < 24) && (page >= pages || rows.isNotEmpty()))
    }

    private fun JSONObject.catalogFacts(kind: VodMediaType): NativeFacts {
        val movie = kind == VodMediaType.MOVIE
        // "years" describes the available run, which may start after the actual premiere.
        val years = if (movie) null else SERIES_YEARS.matchEntire(text("years"))?.groupValues
        val start = years?.get(1)?.toInt()
        val end = years?.get(2)?.toIntOrNull() ?: start
        val highlight = optJSONObject("highlighted_score")
        val site = highlight?.optJSONObject("site")
        val source = when (site?.text("name")) {
            "IMDb" -> "IMDb"
            "The Movie Database" -> "TMDB"
            else -> ""
        }
        // The separate rating.average is on Rakuten's five-point scale.
        val score = highlight?.optDouble("score")?.takeIf {
            source.isNotEmpty() && site?.optDouble("scale") == 10.0 && it > 0 && it <= 10
        }
        return NativeFacts(
            seconds = if (movie) optLong("duration").takeIf { it in 1L..1440L }?.times(60)?.toInt() else null,
            startYear = start?.takeIf { it in 1888..2100 && end != null && end in it..2100 },
            certificate = nativeCertificate(optJSONObject("classification")?.text("name").orEmpty()),
            score = score, scoreSource = if (score != null) source else "",
            votes = highlight?.optInt("amount_of_votes")?.takeIf { score != null && it > 0 }
        )
    }

    override suspend fun seasons(seriesId: String) = publicVodRequest("Rakuten TV") {
        details("tv_shows", seriesId).rows("seasons").filter { it.free() }.mapNotNull {
            NativeSeason(it.id() ?: return@mapNotNull null, "Stagione ${it.optInt("number")}")
        }
    }

    private suspend fun freeEpisodes(id: String): List<JSONObject> {
        val season = details("seasons", id)
        check(season.free())
        return season.rows("episodes")
    }

    override suspend fun episodes(seriesId: String, seasonId: String) = publicVodRequest("Rakuten TV") {
        require(slug.matches(seriesId))
        freeEpisodes(seasonId).mapNotNull {
            val id = it.id() ?: return@mapNotNull null
            // Some shows use continuous titles (Ep.21) but restart the season index at 1.
            val title = it.text("title")
            val number = it.optInt("number").takeIf { n -> n > 0 }
            val label = when {
                numberedTitle.matches(title) -> numberedTitle.replace(title, "Episodio $1")
                title.isBlank() -> number?.let { n -> "Episodio $n" } ?: "Episodio"
                number == null -> title
                else -> "$number. $title"
            }
            NativeEpisode("$seriesId~$seasonId~$id", label, it.plot())
        }
    }

    override suspend fun resolve(id: String) = playback(id).stream

    suspend fun playback(id: String): OnlinePlayback {
        val capabilities = device()
        if (DrmScheme.WIDEVINE !in capabilities.systems)
            throw SourceException("Questo video Rakuten TV richiede Widevine. Il dispositivo non lo supporta.")
        return try {
            publicVodRequest("Rakuten TV") { offer(id, capabilities) }
        } catch (error: SourceException) {
            val message = when (error.status) {
                403 -> "Rakuten TV ha rifiutato la richiesta di riproduzione."
                else -> rakutenPlaybackError(error.status) ?: throw error
            }
            throw SourceException(message, error.status)
        }
    }

    private suspend fun requestStreams(
        device: RakutenDevice,
        body: (RakutenProfile) -> JSONObject
    ): Pair<RakutenProfile, List<JSONObject>> {
        suspend fun post(client: RakutenProfile.Client): Pair<RakutenProfile, String> {
            val profile = device.profile.copy(client = client)
            val url = endpoint("avod/streamings", profile)
                .addQueryParameter("device_stream_audio_quality", AUDIO_QUALITY)
                .addQueryParameter("device_stream_hdr_type", "NONE")
                .addQueryParameter("device_stream_video_quality", device.requestedQuality.name)
                .addQueryParameter("disable_dash_legacy_packages", "false").build().toString()
            if (BuildConfig.DEBUG) Log.i("LumePlayer",
                "rakuten_request device=${profile.deviceIdentifier} player=${profile.player} quality=${device.requestedQuality}")
            return profile to http.post(url, body(profile), profile.apiHeaders)
        }

        // Only a rejected initial AVOD POST can switch clients, before any MediaDrm request.
        val (profile, response) = try {
            post(RakutenProfile.Client.ANDROID_TV)
        } catch (error: SourceException) {
            if (error.status != 400) throw error
            if (BuildConfig.DEBUG) Log.i("LumePlayer", "rakuten_offer_retry device=andtv http=400")
            post(RakutenProfile.Client.ANDROID)
        }
        return profile to JSONObject(response).getJSONObject("data").rows("stream_infos")
    }

    private suspend fun offer(id: String, device: RakutenDevice): OnlinePlayback {
        val parts = id.split('~')
        require(parts.all(slug::matches))
        var seasonNumber: Int? = null
        var nextId: String? = null
        val content = when (parts.size) {
            1 -> details("movies", id, device.profile).also { check(it.free()) }
            3 -> {
                val season = details("seasons", parts[1], device.profile)
                check(season.free())
                seasonNumber = season.optInt("number", -1).takeIf { it >= 0 }
                val episodes = season.rows("episodes")
                val current = episodes.single { it.id() == parts[2] }
                val number = current.optInt("number", -1)
                if (number >= 0) {
                    episodes.singleOrNull { it.optInt("number", -1) == number + 1 }?.id()
                        ?.takeIf { it != parts[2] }?.let { nextId = "${parts[0]}~${parts[1]}~$it" }
                }
                current
            }
            else -> throw SourceException("Titolo non valido.")
        }
        val streams = content.getJSONObject("view_options").getJSONObject("private").rows("streams")
        val languages = streams.map { stream ->
            stream.rows("audio_languages").mapNotNull { it.id() } to stream.rows("subtitle_languages").mapNotNull { it.id() }
        }.filter { it.first.isNotEmpty() }
        val (audio, subtitles) = languages.firstOrNull { "ITA" in it.first } ?: languages.first()
        val language = if ("ITA" in audio) "ITA" else audio.first()
        val preferred = if (language == "ITA") listOf("MIS", "ITA") else listOf("ITA", "MIS")
        val subtitle = preferred.firstOrNull { it in subtitles } ?: subtitles.firstOrNull() ?: "MIS"
        val (profile, offers) = requestStreams(device) { client ->
            val body = JSONObject().put("audio_language", language).put("audio_quality", AUDIO_QUALITY)
                .put("classification_id", CLASSIFICATION).put("content_id", content.id())
                .put("content_type", if (parts.size == 1) "movies" else "episodes")
                // Keep the visitor placeholder. Never send a hardware ID or the installation UUID.
                .put("device_serial", "not implemented").put("player", client.player)
                .put("subtitle_formats", JSONArray().put("vtt"))
                .put("strict_video_quality", false).put("subtitle_language", subtitle).put("video_type", "stream")
            client.appBundle?.takeIf { it.isNotBlank() }?.let { body.put("app_bundle", it) }
            client.appStoreUrl?.takeIf { it.isNotBlank() }?.let { body.put("app_store_url", it) }
            body
        }
        val best = bestOffer(offers, profile, subtitle, device.requestedQuality)
        val media = RakutenMedia(best.limit,
            creditsMs = content.optLong("credits_start_ms", -1).takeIf { it > 0 },
            seasonNumber = seasonNumber,
            episodeNumber = if (parts.size == 3) content.optInt("number", -1).takeIf { it >= 0 } else null,
            nextId = nextId)
        return OnlinePlayback(best.stream, media)
    }

    private data class Offer(val stream: ResolvedStream, val limit: RakutenQuality, val advertised: RakutenQuality?)

    private fun bestOffer(
        offers: List<JSONObject>, profile: RakutenProfile, subtitle: String, requested: RakutenQuality
    ): Offer {
        fun secure(address: String) = address.toHttpUrlOrNull()?.takeIf { it.isHttps && safeVodUrl(it) }
        val compatible = offers.mapNotNull { result ->
            val manifest = secure(result.text("url")) ?: return@mapNotNull null
            val license = secure(result.text("license_url")) ?: return@mapNotNull null
            // Some packages omit these fields. A malformed declaration is not an omission.
            if (listOf("player", "drm", "drm_type").any { !result.isNull(it) && result.opt(it) !is String })
                return@mapNotNull null
            val player = result.text("player")
            if (player.isNotEmpty() && player != profile.player) return@mapNotNull null
            if (!manifest.encodedPath.endsWith(".mpd", ignoreCase = true)) return@mapNotNull null
            if (result.text("drm").uppercase() !in WIDEVINE || result.text("drm_type").uppercase() !in WIDEVINE) return@mapNotNull null
            if ("playready" in license.host || license.encodedPath.contains("playready", ignoreCase = true)) return@mapNotNull null
            val captions = result.optJSONObject("subtitle")?.text("url")?.let(::secure)?.takeIf { subtitle == "ITA" }
            val stream = ResolvedStream(manifest.toString(), "application/dash+xml", profile.mediaHeaders,
                DrmSpec(license.toString(), profile.licenseHeaders, DrmScheme.WIDEVINE, multiSession = true),
                subtitleUrl = captions?.toString())
            val quality = result.text("video_quality").uppercase()
            val advertised = RakutenQuality.entries.find { it.name == quality }
            Offer(stream, minOf(requested, advertised ?: requested), advertised)
        }
        // Prefer confirmed HD, then an adaptive package over an explicit SD ceiling on HD screens.
        // For the same usable ceiling pick the closest match, e.g. FHD over UHD on a FHD display.
        return compatible.maxWithOrNull(compareBy<Offer> { it.limit >= RakutenQuality.HD }
            .thenBy { it.advertised != null }
            .thenBy { it.limit }.thenByDescending { it.advertised })
            ?: throw SourceException("Nessuna offerta Rakuten TV compatibile.")
    }
}
