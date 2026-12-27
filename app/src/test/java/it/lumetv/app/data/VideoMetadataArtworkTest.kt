package it.lumetv.app.data

import android.content.Context
import android.graphics.Bitmap
import it.lumetv.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VideoMetadataArtworkTest {
    @Test fun `a failed explicit poster uses only the chosen cached match and respects exclusions`()=runBlocking {
        val context:Context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("video-metadata.sqlite");context.getSharedPreferences("video-metadata",0).edit().clear().commit()
        File(context.filesDir,"personal-playlists").deleteRecursively();File(context.filesDir,"video-artwork").deleteRecursively()
        VideoArtworkRepository.clearForTests()
        val repo=PersonalPlaylistRepository(context)
        val metadataCalls=AtomicInteger()
        repo.configureVideoMetadataForTests(object:TmdbService {
            override val configured=true
            override suspend fun search(query:VodLookupQuery):List<VodTitleCandidate> {metadataCalls.incrementAndGet();return emptyList()}
            override suspend fun details(type:VodMediaType,id:Int):TmdbMetadata {
                metadataCalls.incrementAndGet()
                return TmdbMetadata(id,type,"Orizzonte",2023,"Una storia",posterPath="/poster-$id.jpg",backdropPath="/backdrop.jpg")
            }
        })
        val playlist="""#EXTM3U
            |#EXTINF:-1 type="movie" year="2023" poster="https://example.org/broken.png" backdrop="https://example.org/wide.png",Orizzonte
            |https://example.org/video.mp4
        """.trimMargin()
        repo.prepareFile(playlist.toByteArray(),settings=PlaylistSettings(access=mapOf(
            PlaylistResource.LOGO to PlaylistAccessRule(mapOf("X-Art" to "private-fixture"))))).use {repo.save("Cinema",it)}
        val item=repo.videos().rows.single()
        val input=repo.videoLookup(item)!!
        val online=repo.videoMetadata
        val bytes=ByteArrayOutputStream().also {out->Bitmap.createBitmap(100,150,Bitmap.Config.ARGB_8888).apply {
            compress(Bitmap.CompressFormat.PNG,100,out);recycle()
        }}.toByteArray()
        val requests=CopyOnWriteArrayList<Request>()
        val client=OkHttpClient.Builder().addInterceptor {chain->
            val request=chain.request()
            requests.add(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if(request.url.encodedPath=="/broken.png")404 else 200).message("Fixture")
                .body(bytes.toResponseBody("image/png".toMediaType())).build()
        }.build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val loader=VideoArtworkRepository(context,repo,HttpClient(client),scope,addressAllowed={true})
        suspend fun load(wide:Boolean=false):Bitmap? {
            val image=AtomicReference<Bitmap?>()
            withTimeout(3000){loader.request(item,wide,256){image.set(it)}.join()}
            return image.get()
        }
        try {
            online.choose(input,VodTitleCandidate(42,VodMediaType.MOVIE,"Orizzonte",year=2023))
            withTimeout(3000){online.observe(input).first {it.status==VideoMetadataStatus.READY}}
            assertNotNull(load(wide=true))
            assertEquals(listOf("/wide.png"),requests.map {it.url.encodedPath})
            val fallback=load()
            assertNotNull(fallback)
            assertSame(fallback,load())
            assertEquals(listOf("/wide.png","/broken.png","/t/p/w500/poster-42.jpg"),requests.map {it.url.encodedPath})
            assertEquals("private-fixture",requests[1].header("X-Art"))
            assertEquals("image.tmdb.org",requests.last().url.host)
            assertNull(requests.last().header("X-Art"))
            online.setEnabled(false)
            assertNull(load())
            online.setEnabled(true)
            online.choose(input,null)
            assertNull(load())
            assertEquals(3,requests.size)
            assertEquals(1,metadataCalls.get())
        }finally {loader.close();scope.cancel();online.close();VideoArtworkRepository.clearForTests()}
    }

    @Test fun `arriving metadata invalidates a cached absent image and never forwards playlist credentials`()=runBlocking {
        val context:Context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("video-metadata.sqlite");context.getSharedPreferences("video-metadata",0).edit().clear().commit()
        File(context.filesDir,"personal-playlists").deleteRecursively();File(context.filesDir,"video-artwork").deleteRecursively()
        VideoArtworkRepository.clearForTests()
        val repo=PersonalPlaylistRepository(context)
        repo.configureVideoMetadataForTests(object:TmdbService {
            override val configured=true
            override suspend fun search(query:VodLookupQuery)=listOf(VodTitleCandidate(42,VodMediaType.MOVIE,"Orizzonte",year=2023))
            override suspend fun details(type:VodMediaType,id:Int)=TmdbMetadata(id,type,"Orizzonte",2023,"Una storia",posterPath="/poster.jpg")
        })
        repo.prepareFile("#EXTM3U\n#EXTINF:-1 type=\"movie\" year=\"2023\",Orizzonte\nhttps://example.org/video.mp4\n".toByteArray(),
            settings=PlaylistSettings(access=mapOf(PlaylistResource.LOGO to PlaylistAccessRule(mapOf("Authorization" to "private-fixture","X-Art" to "private-fixture"))))).use {repo.save("Cinema",it)}
        val item=repo.videos().rows.single();val online=repo.videoMetadata
        val bytes=ByteArrayOutputStream().also {out->Bitmap.createBitmap(200,300,Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.BLUE);compress(Bitmap.CompressFormat.PNG,100,out);recycle()
        }}.toByteArray()
        val request=AtomicReference<Request>()
        val client=OkHttpClient.Builder().addInterceptor {chain->
            request.set(chain.request());Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody("image/png".toMediaType())).build()
        }.build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val loader=VideoArtworkRepository(context,repo,HttpClient(client),scope,addressAllowed={true})
        try {
            val before=loader.bindingKey(item,false,256)
            withTimeout(3000){loader.request(item,targetPx=256){}.join()}
            assertNull(request.get())
            withTimeout(3000){online.observe(repo.videoLookup(item)!!).first {it.status==VideoMetadataStatus.READY}}
            assertNotEquals(before,loader.bindingKey(item,false,256))
            val image=CompletableDeferred<Bitmap>();val task=loader.request(item,targetPx=256){it?.let(image::complete)}
            try {assertTrue(withTimeout(3000){image.await()}.height>0)}finally {task.cancelAndJoin()}
            assertEquals("image.tmdb.org",request.get().url.host)
            assertNull(request.get().header("Authorization"));assertNull(request.get().header("X-Art"))
        }finally {loader.close();scope.cancel();online.close();VideoArtworkRepository.clearForTests()}
    }
}
