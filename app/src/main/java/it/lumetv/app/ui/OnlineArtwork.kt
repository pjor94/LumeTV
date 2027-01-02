package it.lumetv.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.util.LruCache
import android.widget.ImageView
import it.lumetv.app.BuildConfig
import it.lumetv.app.data.LogoDownloadException
import it.lumetv.app.data.LogoFetcher
import it.lumetv.app.data.TmdbClient
import it.lumetv.app.data.TmdbMetadata
import it.lumetv.app.data.La7Vod
import it.lumetv.app.data.NexoVod
import it.lumetv.app.data.OnlineTitle
import it.lumetv.app.data.OnlineSettings
import it.lumetv.app.data.OnlineSource
import it.lumetv.app.data.decodeVideoArtwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/** Public service artwork. Neither service accounts nor playlist headers belong on this client. */
internal object OnlineArtwork {
    private val domains = listOf("image.tmdb.org", "pluto.tv", "plutotv.net", "rakuten.tv", "wuaki.tv",
        "la7.it", "la7play.it", "raiplay.it", "rai.it", "mediaset.it", "mediaset.net", "theplatform.eu")

    private fun allowed(url: HttpUrl) = url.isHttps && url.port == 443 &&
        url.username.isEmpty() && url.password.isEmpty() &&
        (url.host in NexoVod.ARTWORK_HOSTS || domains.any { url.host == it || url.host.endsWith(".$it") })

    private val fetcher by lazy {
        LogoFetcher(OkHttpClient(), allowed = ::allowed, redirectAllowed = { _, _ -> false })
    }
    private val loader = Loader { fetcher.fetch(it).bytes }

    private fun address(path: String, wide: Boolean): HttpUrl? {
        if (path.isBlank()) return null
        val url = if (path.startsWith("https://")) path else TmdbClient.imageUrl(path, wide)
            ?.replace("/w500/", "/w342/")?.replace("/w1280/", "/w780/")
        val result = url?.toHttpUrlOrNull()?.takeIf(::allowed)
        if (result == null && BuildConfig.DEBUG) Log.w("LumeArtwork", "online_artwork_invalid_address")
        return result?.let(NexoVod::thumbnail)
    }

    /** Only visible cards need a second public lookup when the programme index omits artwork. */
    suspend fun bitmap(title: OnlineTitle, wide: Boolean, context: Context, extra: TmdbMetadata? = null): Bitmap? {
        val id = title.nativeIds[OnlineSource.LA7]
        val program = if (id != null && title.posterPath.isBlank()) {
            val settings = OnlineSettings.get(context)
            if (settings.active(OnlineSource.LA7)) withContext(Dispatchers.IO) {
                try {
                    (settings.provider(OnlineSource.LA7) as? La7Vod)?.artwork(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The service can be disabled while the visible card is being bound.
                    null
                }
            } else null
        } else null
        val poster = title.posterPath.ifBlank { program?.first.orEmpty() }
        val scene = title.backdropPath.ifBlank { program?.second.orEmpty() }
        val covers = listOfNotNull(address(poster, false), address(extra?.posterPath.orEmpty(), false))
        val scenes = listOfNotNull(address(scene, true), address(extra?.backdropPath.orEmpty(), true))
        val urls = (if (wide) scenes + covers else covers + scenes).distinct()
        return withContext(Dispatchers.IO) { loader.firstAvailable(urls) }
    }

    fun load(scope: CoroutineScope, image: ImageView, path: String, wide: Boolean = false, fallback: String = ""): Job? {
        image.setImageDrawable(null)
        val urls = candidates(path, wide, fallback)
        val first = urls.firstOrNull() ?: return null
        loader.cached(first)?.let { image.setImageBitmap(it); return null }
        return scope.launch(Dispatchers.Main.immediate) {
            val bitmap = withContext(Dispatchers.IO) { loader.firstAvailable(urls) }
            ensureActive()
            if (bitmap != null) image.setImageBitmap(bitmap)
        }
    }

    internal fun candidates(path: String, wide: Boolean, fallback: String) =
        listOfNotNull(address(path, wide), if (path != fallback) address(fallback, !wide) else null).distinct()

    internal class Loader(private val download: suspend (HttpUrl) -> ByteArray?) {
        private val cache = object : LruCache<HttpUrl, Bitmap>(8 * 1024 * 1024) {
            override fun sizeOf(key: HttpUrl, value: Bitmap) = value.allocationByteCount
        }
        private val slots = Semaphore(3)
        // A card and its opened detail can ask for the same poster while it is still downloading.
        private val locks = Array(32) { Mutex() }

        fun cached(url: HttpUrl): Bitmap? = cache.get(url)

        suspend fun firstAvailable(urls: List<HttpUrl>): Bitmap? {
            for (url in urls) {
                currentCoroutineContext().ensureActive()
                try {
                    return locks[url.hashCode() and 31].withLock {
                        cached(url) ?: slots.withPermit {
                            val bytes = download(url) ?: throw LogoDownloadException()
                            currentCoroutineContext().ensureActive()
                            val bitmap = decodeVideoArtwork(bytes, if ("/artwork/" in url.encodedPath) 640 else 1200)
                            currentCoroutineContext().ensureActive()
                            cache.put(url, bitmap)
                            bitmap
                        }
                    }
                } catch (timeout: TimeoutCancellationException) {
                    // The fetcher's own timeout may expire while the card is still visible.
                    currentCoroutineContext().ensureActive()
                    if (BuildConfig.DEBUG) Log.w("LumeArtwork", "online_artwork_timeout")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (BuildConfig.DEBUG) Log.w("LumeArtwork",
                        "online_artwork_failed type=${error.javaClass.simpleName} http=${(error as? LogoDownloadException)?.status ?: 0}")
                }
            }
            return null
        }
    }
}
