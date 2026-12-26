package it.lumetv.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** Public profile thumbnails. They never inherit a playlist's cookies, headers or access token. */
internal class TmdbPortraits {
    private val cache = object : LruCache<String,Bitmap>(3*1024*1024) {
        override fun sizeOf(key:String,value:Bitmap) = value.allocationByteCount
    }
    private val slots = Semaphore(2)
    private val fetcher by lazy {
        LogoFetcher(OkHttpClient(), allowed = { it.isHttps && it.host=="image.tmdb.org" && it.port==443 },
            redirectAllowed = { _,_ -> false })
    }
    fun clear() { cache.evictAll() }
    suspend fun load(path:String, valid:()->Boolean):Bitmap? = withContext(Dispatchers.IO) {
        val url=TmdbClient.portraitUrl(path) ?: return@withContext null
        slots.withPermit {
            if(!valid())return@withPermit null
            cache.get(path)?.let {return@withPermit it}
            try {
                val bytes=fetcher.fetch(url.toHttpUrl()).bytes ?: return@withPermit null
                val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
                BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
                if(bounds.outWidth !in 1..512 || bounds.outHeight !in 1..1024 || !valid())return@withPermit null
                BitmapFactory.decodeByteArray(bytes,0,bytes.size)?.also {if(valid())cache.put(path,it)}
            } catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){null}
        }
    }
}
