// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from WorldLiveTV 2.0.0~beta16 (WLTV Group), catalogs/mediaset.py and broadcasters/{,helpers/}mediaset.py.
// Modified by the Lume TV project, 2026-12-30: native account pairing, AVOD catalogue and Media3 playback.
package it.lumetv.app.data

import it.lumetv.core.DrmSpec
import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** All account material lives in this instance. A code can only complete the request that issued it. */
internal class MediasetVod(
    http: Transport = HttpClient(),
    private val now: () -> Long = System::currentTimeMillis,
    private val waitForPoll: suspend () -> Unit = { delay(4_000) }
) : NativeVod {
    // Neither account requests nor the authenticated media selector may forward tokens to redirects.
    private val http = if (http is HttpClient) HttpClient(http.client.newBuilder()
        .followRedirects(false).followSslRedirects(false).build()) else http

    private companion object {
        const val SITE = "https://mediasetinfinity.mediaset.it"
        const val LINK = "https://account.mediasetinfinity.mediaset.it/tv"
        const val API = "https://services-ott-prod-fe.mediaset.net/ita"
        const val FEED = "https://feed.entertainment.tv.theplatform.eu/f/PR1GhC/mediaset-prod-all"
        const val LICENSE = "https://widevine.entitlement.theplatform.eu/wv/web/ModularDrm/getRawWidevineLicense"
        const val AVOD = "MediasetPlay_AVOD"
        const val FREE = "{channelsRights}{MediasetPlay_AVOD}"
        const val FULL = "$FREE,{editorialType}{Full Episode}"
        const val INDEX_FIELDS = "id,guid,title,year,:channelsRights"
        const val FIELDS = "$INDEX_FIELDS,description,thumbnails,:genres,:countryProduction,ratings"
        // The series feed rejects the fields specific to programmes.
        fun catalogFields(movie: Boolean) = if (movie) "$FIELDS,:duration,languages" else FIELDS
        const val SCAN_SIZE = 100
        const val UNAVAILABLE = "Mediaset Infinity non è disponibile. Riprova tra poco."
        const val EXPIRED = "Accesso Mediaset Infinity scaduto. Collega di nuovo il tuo account."
        const val DENIED = "Mediaset Infinity non autorizza la riproduzione di questo titolo."
        val ID = Regex("[A-Za-z0-9_-]{1,128}")
        val NUMBER = Regex("[0-9]{1,32}")
        val PARAM = Regex("""<([\w.-]+:)?param\b[^>]*>""", RegexOption.IGNORE_CASE)
        val IS_EXCEPTION = Regex("""\bname\s*=\s*["']isException["']""", RegexOption.IGNORE_CASE)
        val IS_TRUE = Regex("""\bvalue\s*=\s*["']true["']""", RegexOption.IGNORE_CASE)
        val REFUSED = setOf("AG005", "AG006", "MX401", "MX403")
        val headers = HttpClient.browserHeaders(SITE)
    }

    class Code internal constructor(val pin: String, val expiresAt: Long) {
        val url: String get() = "$LINK?pin=$pin"
    }

    private class Session(val app: String, val sid: String, val token: String)
    private class Profile(val id: String, val name: String)
    private class Account(val client: String, val token: String, val profile: Profile)
    private sealed class State(val expiry: Long)
    private class Starting(expiry: Long) : State(expiry)
    private class Pairing(val code: Code, val client: String, val action: String, val session: Session) : State(code.expiresAt)
    private class Choosing(val code: Code, val client: String, val token: String, val profiles: List<Profile>) : State(code.expiresAt)
    private class Linked(val account: Account, val session: Session, expiry: Long) : State(expiry)
    private val state = AtomicReference<State?>()

    private fun current(): State? {
        val value = state.get() ?: return null
        if (now() < value.expiry) return value
        state.compareAndSet(value, null)
        return null
    }

    private suspend fun transition(before: State, after: State) {
        currentCoroutineContext().ensureActive()
        if (current() !== before || !state.compareAndSet(before, after)) throw SourceException(EXPIRED)
    }

    val signedIn: Boolean get() = current() is Linked
    val profileName: String? get() = (current() as? Linked)?.account?.profile?.name
    fun logout() { state.set(null) }

    // OkHttp and JSON failures can contain URLs, tokens or part of the server response.
    private suspend fun <T> request(block: suspend () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw SourceException(UNAVAILABLE, (failure as? SourceException)?.status ?: 0)
    }

    private fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key).trim()
    private fun JSONObject.required(key: String) = text(key).ifBlank { throw SourceException(UNAVAILABLE) }
    private fun JSONObject.response() = optJSONObject("response") ?: throw SourceException(UNAVAILABLE)
    private fun JSONObject.errorCode() = optJSONObject("error")?.text("code").orEmpty()

    private suspend fun post(path: String, data: JSONObject, session: Session? = null): JSONObject = request {
        val endpoint = "$API/$path".toHttpUrl().newBuilder()
        val auth = headers.toMutableMap().apply { put("Accept", "application/json") }
        if (session != null) {
            endpoint.addQueryParameter("sid", session.sid)
            if (session.token.isNotEmpty()) auth["Authorization"] = "Bearer ${session.token}"
        }
        JSONObject(http.post(endpoint.build().toString(), data, auth))
    }

    private suspend fun visitor(client: String): Session {
        val head = request { http.getHtmlHead(SITE, headers) }
        val app = Regex("""["']app-name["']\s+content=["']([^"']+)["']""").find(head)?.groupValues?.get(1)
            ?: throw SourceException(UNAVAILABLE)
        val reply = post("idm/v3.0/anonymous/login", JSONObject().put("appName", app).put("client_id", client)).response()
        return Session(app, reply.required("sid"), reply.required("beToken"))
    }

    suspend fun beginLogin(): Code {
        val starting = Starting(now() + 20 * 60_000L)
        state.set(starting)
        val client = UUID.randomUUID().toString()
        val visitor = visitor(client)
        val body = JSONObject().put("action_name", "LOGIN").put("action_url", "$LINK?pin={action_pin}")
            .put("action_data", JSONObject().put("client_id", client).put("appName", visitor.app))
            .put("action_info", JSONObject().put("appName", visitor.app))
        val response = post("idm/v3.0/action/create", body, visitor).response()
        val pin = response.required("action_pin").takeIf { it.matches(Regex("[a-zA-Z0-9-]{1,24}")) }
            ?: throw SourceException(UNAVAILABLE)
        val code = Code(pin, now() + 20 * 60_000L)
        transition(starting, Pairing(code, client, response.required("action_id"), visitor))
        return code
    }

    suspend fun awaitProfiles(code: Code): List<String> {
        val pairing = (current() as? Pairing)?.takeIf { it.code === code } ?: throw SourceException(EXPIRED)
        while (current() === pairing) {
            waitForPoll()
            currentCoroutineContext().ensureActive()
            if (current() !== pairing) break
            val body = JSONObject().put("action_id", pairing.action)
            val response = post("idm/v3.0/action/pair", body, pairing.session).response()
            if (!response.optBoolean("action_complete")) continue
            val login = response.optJSONObject("action_result")?.optJSONObject("login") ?: throw SourceException(EXPIRED)
            val profiles = login.optJSONObject("account")?.optJSONArray("personas")?.objects().orEmpty()
                .map { Profile(it.required("id"), it.required("name")) }
            if (profiles.isEmpty()) throw SourceException(EXPIRED)
            transition(pairing, Choosing(code, pairing.client, login.required("caToken"), profiles))
            return profiles.map { it.name }
        }
        throw SourceException(EXPIRED)
    }

    private suspend fun login(account: Account): Session {
        val visitor = visitor(account.client)
        val body = JSONObject().put("id", account.profile.id).put("caToken", account.token)
        val reply = post("idm/v3.0/persona/login", body, Session(visitor.app, visitor.sid, ""))
        if (reply.errorCode().take(2) in setOf("AG", "MX")) throw SourceException(EXPIRED, 401)
        return Session(visitor.app, visitor.sid, reply.response().required("beToken"))
    }

    suspend fun selectProfile(code: Code, index: Int) {
        val choice = (current() as? Choosing)?.takeIf { it.code === code } ?: throw SourceException(EXPIRED)
        val account = Account(choice.client, choice.token, choice.profiles.getOrNull(index) ?: throw SourceException(EXPIRED))
        transition(choice, Linked(account, login(account), now() + 24 * 60 * 60_000L))
    }

    private fun linked() = current() as? Linked ?: throw SourceException(EXPIRED)

    private class Feed(val rows: List<JSONObject>, val total: Int, val received: Int, val complete: Boolean,
                       val countKnown: Boolean = false, val start: Int? = null)
    private suspend fun feed(kind: String, fields: String, vararg options: Pair<String, String>): Feed {
        linked()
        val name = if (kind == "series") "series" else "programs"
        val url = "$FEED-$name-v2".toHttpUrl().newBuilder()
            .addQueryParameter("form", "cjson").addQueryParameter("httpError", "true")
            .addQueryParameter("byCustomValue", if (kind == "episode") FULL else FREE)
            .addQueryParameter("fields", fields)
        if (kind == "episode" || kind == "movie") url.addQueryParameter("byProgramType", kind)
        options.forEach { (key, value) -> url.addQueryParameter(key, value) }
        val result = try {
            request { JSONObject(http.get(url.build().toString(), headers)) }
        } catch (failure: SourceException) {
            if (failure.status == 404) return Feed(emptyList(), 0, 0, complete = false)
            throw failure
        }
        val entries = result.optJSONArray("entries") ?: throw SourceException(UNAVAILABLE)
        val objects = entries.objects()
        val rows = objects.filter { item ->
            val rights = item.optJSONArray("mediasetprogram\$channelsRights") ?: return@filter false
            (0 until rights.length()).any { rights.optString(it) == AVOD }
        }
        return Feed(rows, result.optInt("totalResults", entries.length()), entries.length(),
            complete = objects.size == entries.length() && objects.all { it.optJSONArray("mediasetprogram\$channelsRights") != null },
            countKnown = result.optInt("totalResults", -1) >= 0,
            start = result.optInt("startIndex", -1).takeIf { it >= 0 })
    }

    private fun JSONObject.art(key: String): String {
        val image = optJSONObject("thumbnails")?.optJSONObject(key)?.text("url")
            ?.takeIf { it.length <= 2048 }?.toHttpUrlOrNull() ?: return ""
        if (!image.isHttps || image.port != 443 || image.username.isNotEmpty() || image.password.isNotEmpty()) return ""
        return if (listOf(".mediaset.it", ".mediaset.net", ".theplatform.eu").any { image.host.endsWith(it) })
            image.newBuilder().query(null).fragment(null).build().toString() else ""
    }

    private fun JSONObject.numberId(field: String) = text(field).substringAfterLast('/').takeIf { it.matches(NUMBER) }

    private fun JSONObject.title(type: VodMediaType): NativeTitle? {
        val id = if (type == VodMediaType.MOVIE) text("guid").takeIf { it.matches(ID) } else numberId("id")
        if (id == null || text("title").isEmpty()) return null
        val movie = type == VodMediaType.MOVIE
        val certificate = optJSONArray("ratings")?.objects()?.firstOrNull { it.text("scheme") == "urn.ita" }
        return NativeTitle(id, type, text("title").take(300), optInt("year").takeIf { it in 1800..2099 }, text("description").take(1500),
            art("image_vertical-264x396"), art("image_keyframe_poster-1280x720"),
            (vodGenres("mediasetprogram\$genres") + vodGenres()).distinct().take(16),
            facts = NativeFacts(
                seconds = if (movie) nativeSeconds(optLong("mediasetprogram\$duration")) else null,
                countries = vodLabels("mediasetprogram\$countryProduction"),
                languages = if (movie) vodLanguages("languages") else emptyList(),
                certificate = nativeCertificate(certificate?.text("rating").orEmpty())
            ))
    }

    // MPX search distinguishes accents. Keep a short-lived index of public IDs and names only.
    private class Index(val expiry: Long, val rows: List<Pair<NativeTitle, String>>, val complete: Boolean)
    private val indexes = mutableMapOf<Pair<VodMediaType, String>, Index>()
    private val indexLock = Mutex()
    override suspend fun invalidateCatalog() {
        indexLock.withLock { indexes.clear() }
        scanLock.withLock { scans.clear() }
    }

    private suspend fun index(type: VodMediaType, kind: String, tags: Pair<String, String>): Index = indexLock.withLock {
        val key = type to tags.second
        indexes[key]?.takeIf { now() < it.expiry } ?: run {
            val result = feed(kind, INDEX_FIELDS, tags, "sort" to "title|asc", "range" to "1-5000")
            val rows = result.rows.take(5000).mapNotNull { it.title(type) }.map { it to VodTitleMatcher.fold(it.title) }
            Index(now() + 5 * 60_000L, rows, result.complete && result.received < 5000 &&
                result.received == result.total && result.rows.size == rows.size).also { indexes[key] = it }
        }
    }

    override suspend fun browse(type: VodMediaType?, query: String, page: Int) =
        browse(type, query, page, documentaries = false)

    override suspend fun collection(collection: VodCollection, query: String, page: Int) = when (collection) {
        VodCollection.DOCUMENTARIES -> browse(null, query, page, documentaries = true)
        VodCollection.RECENT -> NativePage(emptyList())
    }

    private fun tags(movie: Boolean, documentaries: Boolean) = "byTags" to when {
        documentaries -> "category:Documentari"
        movie -> "category:Film|Documentari"
        else -> "category:Fiction|Serie TV|Microdrama|Documentari|Cartoni"
    }

    // The movie and series feeds have independent one-based ranges. Advance by the raw reply
    // length (including excluded rows) if a server limits a request to fewer than SCAN_SIZE.
    private data class Range(val start: Int = 1, val total: Int? = null)
    private data class Scan(val revision: Long, val page: Int, val ranges: Map<VodMediaType, Range>,
                            val seen: MutableSet<Pair<VodMediaType, String>> = hashSetOf())
    private val scans = mutableMapOf<VodCollection?, Scan>()
    private val scanLock = Mutex()
    private var revision = 0L

    override suspend fun scanPage(collection: VodCollection?, page: Int): NativePage = scanLock.withLock {
        require(page > 0)
        if (collection == VodCollection.RECENT) return NativePage(emptyList())
        val account = linked()
        val scan = if (page == 1) Scan(++revision, 1, VodMediaType.entries.associateWith { Range() })
            else scans[collection]?.takeIf { it.page == page } ?: return NativePage(emptyList(), complete = false)
        val next = mutableMapOf<VodMediaType, Range>()
        val items = mutableListOf<NativeTitle>()
        var complete = true
        for ((type, range) in scan.ranges) {
            val movie = type == VodMediaType.MOVIE
            val result = feed(if (movie) "movie" else "series", catalogFields(movie),
                tags(movie, collection == VodCollection.DOCUMENTARIES), "sort" to "title|asc", "count" to "true",
                "range" to "${range.start}-${range.start + SCAN_SIZE - 1}")
            if (linked() !== account) throw SourceException(EXPIRED)
            val found = result.rows.mapNotNull { it.title(type) }
            val following = range.start + result.received
            if (!result.complete || !result.countKnown || result.received > SCAN_SIZE ||
                range.total != null && result.total != range.total || following - 1 > result.total ||
                result.start != null && result.start != range.start && result.received != 0 ||
                found.size != result.rows.size) complete = false
            items += found
            if (following <= result.total && result.received == 0) complete = false
            if (following <= result.total && complete) next[type] = Range(following, result.total)
        }
        // A repeated range (or a title moving across the boundary) is unsafe for removals.
        val unique = items.filter { scan.seen.add(it.type to it.id) }
        complete = complete && unique.size == items.size
        if (complete && next.isNotEmpty()) scans[collection] = scan.copy(page = page + 1, ranges = next)
        else scans.remove(collection)
        NativePage(unique, complete && next.isNotEmpty(), complete, scan.revision)
    }

    private suspend fun browse(type: VodMediaType?, query: String, page: Int, documentaries: Boolean): NativePage {
        linked()
        require(page >= 1)
        if (page > 500) return NativePage(emptyList(), complete = false)
        val types = type?.let { listOf(it) } ?: VodMediaType.entries
        val size = 24 / types.size
        val start = (page - 1) * size
        val words = VodTitleMatcher.fold(query.take(200)).split(' ').filter(String::isNotBlank)
        val items = mutableListOf<NativeTitle>()
        var more = false
        var complete = true
        for (category in types) {
            val movie = category == VodMediaType.MOVIE
            val kind = if (movie) "movie" else "series"
            val tags = tags(movie, documentaries)
            if (words.isEmpty()) {
                val result = feed(kind, catalogFields(movie), tags, "sort" to "title|asc", "count" to "true",
                    "range" to "${start + 1}-${start + size}")
                val titles = result.rows.take(size).mapNotNull { it.title(category) }
                val expected = (result.total - start).coerceIn(0, size)
                if (!result.complete || result.received != expected || result.rows.size != titles.size) complete = false
                items += titles
                more = more || start + size < result.total
            } else {
                val index = index(category, kind, tags)
                if (!index.complete) complete = false
                val matches = index.rows.mapNotNull { (item, folded) ->
                    item.takeIf { words.all(folded::contains) }
                }
                val slice = matches.drop(start).take(size)
                if (slice.isEmpty()) continue
                val filter = if (movie) "byGuid" else "byId"
                val result = feed(kind, catalogFields(movie), tags, filter to slice.joinToString("|") { it.id })
                val details = result.rows.mapNotNull { it.title(category) }.associateBy { it.id }
                if (!result.complete || slice.any { it.id !in details }) complete = false
                items += slice.map { details[it.id] ?: it }
                more = more || start + size < matches.size
            }
        }
        val unique = items.distinctBy { it.type to it.id }
        return NativePage(unique, more, complete && items.size == unique.size)
    }

    override suspend fun seasons(seriesId: String): List<NativeSeason> {
        if (!seriesId.matches(NUMBER)) throw SourceException(DENIED)
        return feed("episode", "tvSeasonId,tvSeasonNumber,:channelsRights", "bySeriesId" to seriesId, "range" to "1-5000")
            .rows.sortedBy { it.optInt("tvSeasonNumber") }.mapNotNull { entry ->
                val id = entry.numberId("tvSeasonId") ?: return@mapNotNull null
                val number = entry.optInt("tvSeasonNumber")
                NativeSeason(id, if (number > 0) "Stagione $number" else "Episodi")
            }.distinctBy { it.id }
    }

    override suspend fun episodes(seriesId: String, seasonId: String): List<NativeEpisode> {
        if (!seriesId.matches(NUMBER) || !seasonId.matches(NUMBER)) throw SourceException(DENIED)
        return feed("episode", "guid,title,description,tvSeasonEpisodeNumber,:channelsRights",
            "bySeriesId" to seriesId, "byTvSeasonId" to seasonId, "sort" to "tvSeasonEpisodeNumber|asc", "range" to "1-5000")
            .rows.mapNotNull { entry ->
                val id = entry.text("guid").takeIf { it.matches(ID) } ?: return@mapNotNull null
                val title = entry.text("title").ifBlank { "Episodio ${entry.optInt("tvSeasonEpisodeNumber")}" }
                NativeEpisode("$seriesId~$seasonId~$id", title.take(300), entry.text("description").take(1500))
            }.distinctBy { it.id }
    }

    private suspend fun checkPlayback(id: String, session: Session): JSONObject {
        val body = JSONObject().put("contentId", id).put("streamType", "VOD")
            .put("delivery", "Streaming").put("createDevice", "true").put("overrideAppName", session.app)
        return post("playback/v3.0/check", body, session)
    }

    // Recheck public AVOD rights before every play. A subscription must never widen the catalogue.
    private suspend fun authorizedGuid(id: String): String {
        val parts = id.split('~', limit = 4)
        val guid = parts.last().takeIf { it.matches(ID) } ?: throw SourceException(DENIED)
        val fields = "guid,programType,:editorialType,:channelsRights"
        val result = when {
            parts.size == 1 -> feed("movie", fields, "byGuid" to guid)
            parts.size == 3 && parts[0].matches(NUMBER) && parts[1].matches(NUMBER) ->
                feed("episode", fields, "byGuid" to guid, "bySeriesId" to parts[0], "byTvSeasonId" to parts[1])
            else -> throw SourceException(DENIED)
        }
        val allowed = result.rows.any { entry ->
            val type = entry.text("programType")
            val editorial = entry.text("mediasetprogram\$editorialType")
            entry.text("guid") == guid && if (parts.size == 1) type.isEmpty() || type == "movie"
                else (type.isEmpty() || type == "episode") && (editorial.isEmpty() || editorial == "Full Episode")
        }
        if (!allowed) throw SourceException(DENIED)
        return guid
    }

    override suspend fun resolve(id: String): ResolvedStream {
        var user = linked()
        val guid = authorizedGuid(id)
        if (current() !== user) throw SourceException(EXPIRED)
        var answer = checkPlayback(guid, user.session)
        if (answer.errorCode() in REFUSED) {
            try {
                val renewed = Linked(user.account, login(user.account), user.expiry)
                transition(user, renewed)
                user = renewed
                answer = checkPlayback(guid, user.session)
                if (answer.errorCode() in REFUSED) throw SourceException(EXPIRED, 401)
            } catch (failure: SourceException) {
                if (failure.status == 401) state.compareAndSet(user, null)
                throw failure
            }
        }
        if (current() !== user) throw SourceException(EXPIRED)
        val selector = answer.optJSONObject("response")?.optJSONObject("mediaSelector") ?: throw SourceException(DENIED)
        val stream = selectStream(selector, user.session.token)
        if (current() !== user) throw SourceException(EXPIRED)
        return stream
    }

    private suspend fun selectStream(selector: JSONObject, token: String): ResolvedStream {
        val endpoint = selector.text("url").toHttpUrlOrNull() ?: throw SourceException(DENIED)
        if (!endpoint.isHttps || !endpoint.host.endsWith(".theplatform.eu") || endpoint.port != 443 || endpoint.fragment != null ||
            endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty()) throw SourceException(DENIED)
        val url = endpoint.newBuilder()
        selector.keys().asSequence().filter { it != "url" && it != "auth" }.forEach {
            url.addQueryParameter(it, selector.text(it))
        }
        url.setQueryParameter("auth", token)
        val smil = request { http.get(url.build().toString(), headers) }
        if (PARAM.findAll(smil).any { IS_EXCEPTION.containsMatchIn(it.value) && IS_TRUE.containsMatchIn(it.value) })
            throw SourceException(DENIED)
        val (address, pid) = request { parseSmil(smil) }
        val stream = address.toHttpUrlOrNull()?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
            ?: throw SourceException(DENIED)
        val drm = if (pid.isEmpty()) null else {
            val license = LICENSE.toHttpUrl().newBuilder().addQueryParameter("releasePid", pid)
                .addQueryParameter("account", "http://access.auth.theplatform.com/data/Account/2702976343")
                .addQueryParameter("schema", "1.0").addQueryParameter("token", token).build()
            DrmSpec(license.toString(), headers + mapOf("Accept" to "*/*", "Content-Type" to "application/octet-stream"))
        }
        val mime = when {
            drm != null || address.contains(".mpd", true) -> "application/dash+xml"
            address.contains(".m3u8", true) -> "application/x-mpegURL"
            else -> null
        }
        return ResolvedStream(stream.toString(), mime, headers, drm, seekable = true)
    }
}
