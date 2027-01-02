// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.data

import it.lumetv.core.DrmScheme
import it.lumetv.core.DrmSpec
import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject

/** JustWatch TV Free only. A catalogue ID identifies a work, never a playback grant. */
internal class JustWatchVod(
    private val http: Transport = HttpClient(OkHttpClient.Builder()
        .callTimeout(22, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).addNetworkInterceptor(BuiltinNetworkPolicy).build()),
    private val now: () -> Long = System::currentTimeMillis
) : NativeVod {
    private val catalogue = JustWatchCatalog(::request, now)
    private val playLock = Mutex()
    private val visit = AtomicLong()

    fun endVisit() { visit.incrementAndGet() }

    override suspend fun invalidateCatalog() = catalogue.invalidate()
    override suspend fun browse(type: VodMediaType?, query: String, page: Int) =
        catalogue.page(type, query, page, null)
    override suspend fun collection(collection: VodCollection, query: String, page: Int) =
        catalogue.page(null, query, page, collection)
    override suspend fun seasons(seriesId: String) = catalogue.seasons(seriesId)
    override suspend fun episodes(seriesId: String, seasonId: String) = catalogue.episodes(seriesId, seasonId)

    private suspend fun post(query: String, variables: JSONObject): JSONObject = publicVodRequest(NAME) {
        val body = JSONObject().put("query", query).put("variables", variables)
        JSONObject(http.post(API, body, HEADERS))
    }

    private suspend fun request(query: String, variables: JSONObject): JSONObject = publicVodRequest(NAME) {
        val reply = post(query, variables)
        // GraphQL can return partial results together with errors under HTTP 200.
        require(!reply.has("errors") || reply.optJSONArray("errors")?.length() == 0)
        reply.getJSONObject("data")
    }

    /** Fetch the current Italian edition again, including for bookmarks. No login, cache or fallback. */
    override suspend fun resolve(id: String): ResolvedStream {
        val ticket = visit.get()
        fun checkVisit() {
            if (visit.get() != ticket) throw SourceException("La sessione è terminata. Riapri il titolo.")
        }
        val type = when {
            MOVIE.matches(id) -> "Movie"
            EPISODE.matches(id) -> "Episode"
            else -> throw SourceException("Seleziona un film o un episodio JustWatch.")
        }
        return playLock.withLock {
            checkVisit()
            val node = request(EDITION, JSONObject().put("id", id)).optJSONObject("node")
            val offer = node?.takeIf { it.opt("id") == id && it.opt("__typename") == type }
                ?.italianEdition(now())?.opt("id") as? String
            if (offer == null || !OFFER.matches(offer))
                throw SourceException("Offerta JustWatch TV Free con audio italiano non disponibile.")
            checkVisit()
            val input = JSONObject().put("offerId", offer).put("drmType", "widevine")
                .put("deviceOs", "android").put("isManualStart", true)
            val result = try {
                post(PLAY, JSONObject().put("input", input))
            } catch (e: SourceException) {
                // Starting a guest session is not idempotent. Do not retry on a lost response.
                throw SourceException(e.message.orEmpty())
            }
            checkVisit()
            evaluate(result, offer).also { checkVisit() }
        }
    }

    private fun address(value: Any?): String? {
        val text = value as? String ?: return null
        if (text.length !in 1..16384 || text.any { it <= ' ' || it == '\\' }) return null
        val uri = text.toHttpUrlOrNull() ?: return null
        return text.takeIf { uri.isHttps && uri.username.isEmpty() && uri.password.isEmpty() &&
            uri.port == 443 && uri.host == "apis.justwatch.com" && uri.fragment == null && uri.encodedPath != "/" }
    }

    /** Validate the current offer and the provider’s source. Ad opportunities do not determine availability. */
    internal fun evaluate(result: JSONObject, expected: String): ResolvedStream {
        fun uncertain(): Nothing = throw SourceException("Offerta JustWatch non verificabile. Riproduzione interrotta.")
        if (result.has("errors") && result.optJSONArray("errors")?.length() != 0) uncertain()
        val payload = result.optJSONObject("data")?.optJSONObject("getPlayInformation") ?: uncertain()
        if (!payload.has("errorCode") || !payload.isNull("errorCode")) uncertain()
        val offer = payload.optJSONObject("offer") ?: uncertain()
        if (offer.opt("id") != expected || !offer.italianFree(now()))
            throw SourceException("L’offerta JustWatch è cambiata. Riapri la scheda.")
        val streams = payload.optJSONArray("streams") ?: uncertain()
        val stream = streams.optJSONObject(0)?.takeIf { streams.length() == 1 } ?: uncertain()
        val configs = stream.optJSONArray("drmConfigs") ?: uncertain()
        val drm = configs.objects().takeIf { it.size == configs.length() }
            ?.singleOrNull { it.opt("drmType") == "widevine" } ?: uncertain()
        val manifest = address(stream.opt("manifestUrlSignedVariants")) ?: uncertain()
        val license = address(drm.opt("laURL")) ?: uncertain()
        if (manifest == license) uncertain()
        return ResolvedStream(manifest, "application/x-mpegURL", drm = DrmSpec(license, scheme = DrmScheme.WIDEVINE))
    }

    companion object {
        const val NAME = "JustWatch TV Free"
        val MOVIE = Regex("tm[0-9]{1,14}")
        val EPISODE = Regex("tse[0-9]{1,14}")
        private val OFFER = Regex("[A-Za-z0-9_+=/-]{4,200}")
        private const val API = "https://apis.justwatch.com/graphql"
        private val HEADERS = mapOf("Accept-Language" to "it-IT,it;q=0.9", "Accept" to "application/json",
            "User-Agent" to "LumeTV/0.18 (Android)")
        const val TERMS = "country presentationType monetizationType package { shortName } audioLanguages availableTo"
        const val OFFERS = """offers(country:IT,platform:WEB,filter:{packages:["jwt"]})"""
        private const val EDITION = """
            query LumeOffer(${'$'}id: ID!) {
              node(id: ${'$'}id) { id __typename
                ... on Movie { $OFFERS { id $TERMS } }
                ... on Episode { $OFFERS { id $TERMS } }
              }
            }"""
        private const val PLAY = """
            mutation LumeGuest(${'$'}input: GetPlayInformationInput!) {
              getPlayInformation(input: ${'$'}input) {
                errorCode
                offer { id $TERMS }
                vastTag availableAdBreaks adBreaks { start }
                streams { manifestUrlSignedVariants drmConfigs { drmType laURL } }
              }
            }"""
    }
}

internal fun JSONObject.justWatchExpiry(): Long? = (opt("availableTo") as? String)?.let {
    runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
}

private fun JSONObject.italianFree(now: Long): Boolean =
    opt("country") == "IT" && opt("monetizationType") == "FREE" &&
        optJSONObject("package")?.opt("shortName") == "jwt" &&
        (opt("presentationType") == "HD" || opt("presentationType") == "SD") &&
        optJSONArray("audioLanguages") != null && "it" in vodLanguages("audioLanguages") &&
        has("availableTo") && (isNull("availableTo") || (justWatchExpiry() ?: 0L) > now)

internal fun JSONObject.italianEdition(now: Long): JSONObject? {
    val editions = optJSONArray("offers")?.objects()?.filter { it.italianFree(now) } ?: return null
    val hd = editions.filter { it.opt("presentationType") == "HD" }
    return hd.ifEmpty { editions }.singleOrNull()
}
