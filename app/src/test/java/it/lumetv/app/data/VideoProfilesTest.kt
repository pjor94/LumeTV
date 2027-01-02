package it.lumetv.app.data

import android.content.Context
import it.lumetv.app.ui.VideoRule
import it.lumetv.app.ui.VideoRules
import it.lumetv.app.ui.VideoCategoryOrder
import it.lumetv.core.PlaybackMode
import it.lumetv.core.PlaybackTarget
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class VideoProfilesTest {
    private val app:Context get()=RuntimeEnvironment.getApplication()
    private val profiles get()=VideoProfiles.get(app)
    private val history get()=PersonalPlaybackStore.get(app)
    private val source="user_"+"a".repeat(32)
    private val target=PlaybackTarget("movie",PlaybackMode.VOD)
    private val input="""#EXTM3U
        #EXTINF:-1 type="movie" group-title="Famiglia",Film
        https://example.org/1.mp4?token=secret-video
        #EXTINF:-1 type="episode" group-title="Adulti",Serie S01E01
        https://example.org/2.mp4?token=secret-video
    """.trimIndent().replace("        ","").toByteArray()

    @Test fun `default history remains available and stale writes cannot cross profiles`()=runBlocking {
        val prefs=app.getSharedPreferences("lume",0)
        prefs.edit().putStringSet("favorites",setOf("legacy")).commit()
        assertEquals(setOf("legacy"),profiles.prefs.getStringSet("favorites",null))
        history.write(source,target,42_000,90_000)
        val old=history.session(source,target)
        val archive=PlaybackTarget("news",PlaybackMode.ARCHIVE,"event")
        history.write(source,archive,32_000,90_000)
        val original=history.database()
        val second=profiles.save("Luca",false)
        assertTrue(profiles.select(second.id))
        assertTrue(profiles.prefs.getStringSet("favorites",emptySet()).isNullOrEmpty())
        assertNotEquals(original,history.database())
        assertFalse(history.record(old,80_000,90_000,false))
        assertEquals(0L,history.read(source,target).position)
        assertEquals(32_000L,history.read(source,archive).position)
        history.write(source,target,13_000,90_000)
        assertEquals(42_000L,history.backupRows().single {it.target==target}.value.position)
        val childFile=history.database()
        assertTrue(profiles.select(VideoProfiles.DEFAULT))
        assertEquals(42_000L,history.read(source,target).position)
        profiles.delete(second.id)
        assertFalse(childFile.exists())
        assertTrue(original.exists())
    }

    @Test fun `switch waits for the outgoing playback write and does not stop on rename or invalid PIN`()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val owner=repo.prepareFile(input).use {repo.save("Cinema",it)}
        val movie=repo.videos().rows.first {it.title=="Film"}
        val playback=PlaybackTarget(movie.id,PlaybackMode.VOD)
        val original=history.session(owner,playback)
        val context=requireNotNull(repo.requestContext(owner))
        var stops=0
        history.stopVideoForSwitch={
            stops++
            history.enqueue(context,original,54_000,120_000,false)
            history.release(original)
        }
        profiles.save("Adulto",false,id=VideoProfiles.DEFAULT)
        assertTrue(profiles.select(VideoProfiles.DEFAULT))
        assertEquals(0,stops)
        profiles.setPin("4981")
        val kids=profiles.save("Bambini",true)
        assertTrue(profiles.select(kids.id))
        assertEquals(1,stops)
        assertEquals(0L,history.read(owner,playback).position)
        assertFalse(profiles.select(VideoProfiles.DEFAULT,"1111"))
        assertEquals(1,stops)
        assertFalse(history.record(original,70_000,120_000,false))
        history.stopVideoForSwitch=null
        assertTrue(profiles.select(VideoProfiles.DEFAULT,"4981"))
        assertEquals(54_000L,history.read(owner,playback).position)
    }

    @Test fun `child selection is denied by default and cannot change profiles or edit permissions without PIN`()=runBlocking {
        assertTrue(runCatching {profiles.save("Bimbi",true)}.isFailure)
        profiles.setPin("7642")
        val child=profiles.save("Bimbi",true,mapOf(source to setOf("Famiglia")))
        assertTrue(child.allows(source,listOf("Famiglia")))
        assertFalse(child.allows("different",listOf("Famiglia")))
        assertFalse(child.allows(source,listOf("famiglia")))
        assertFalse(child.allows(source,emptyList()))
        assertFalse(VideoProfile("restricted","Nessun titolo",true).allows(source,listOf("Famiglia")))
        assertTrue(profiles.select(child.id))
        assertFalse(profiles.select(VideoProfiles.DEFAULT,"1111"))
        assertEquals(child,profiles.active.value)
        assertTrue(runCatching {profiles.save("Uscita",false)}.isFailure)
        assertTrue(runCatching {profiles.setPin("1234")}.isFailure)
        assertTrue(profiles.select(VideoProfiles.DEFAULT,"7642"))
        assertFalse(app.getSharedPreferences("lume_video_profiles",0).all.values.contains("7642"))
    }

    @Test fun `five failed attempts block further profile changes for a minute`()=runBlocking {
        profiles.setPin("498315")
        val child=profiles.save("Bambini",true)
        assertTrue(profiles.select(child.id))
        repeat(5){assertFalse(profiles.select(VideoProfiles.DEFAULT,"5433"))}
        assertTrue(profiles.lockSeconds in 1..60)
        assertFalse(profiles.select(VideoProfiles.DEFAULT,"498315"))
        assertEquals(child,profiles.active.value)
    }

    @Test fun `an unreadable profile does not reuse adult preferences`() {
        app.getSharedPreferences("lume",0).edit().putStringSet("favorites",setOf("private")).commit()
        app.getSharedPreferences("lume_video_profiles",0).edit().putString("active","corrupt").commit()
        assertTrue(profiles.active.value.kids)
        assertFalse(profiles.active.value.allows(source,listOf("Famiglia")))
        assertFalse(profiles.prefs.contains("favorites"))
    }

    @Test fun `switching account retains the index but filters videos and favorites`()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val owner=repo.prepareFile(input).use {repo.save("Cinema",it)}
        val movie=repo.videos().rows.first {it.title=="Film"}
        profiles.prefs.edit().putStringSet("favorites",setOf(movie.id)).commit()
        assertEquals(1,repo.videos(VideoQuery(shelf=VideoShelf.SAVED)).total)
        profiles.setPin("1234")
        val kids=profiles.save("Bambini",true,mapOf(owner to setOf("Famiglia")))
        assertTrue(profiles.select(kids.id))
        assertEquals(0,repo.videos(VideoQuery(shelf=VideoShelf.SAVED)).total)
        assertEquals(listOf("Film"),repo.videos().rows.map {it.title})
        assertTrue(profiles.select(VideoProfiles.DEFAULT,"1234"))
        assertEquals(2,repo.videos().total)
        assertEquals(1,repo.videos(VideoQuery(shelf=VideoShelf.SAVED)).total)
    }

    @Test fun `history mutations check the database categories and the original selection before writing`()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val owner=repo.prepareFile(input).use {repo.save("Cinema",it)}
        val movie=repo.videos().rows.single {!it.isSeries}
        val playback=PlaybackTarget(movie.id,PlaybackMode.VOD)
        history.write(owner,playback,42_000,120_000)
        val other=profiles.save("Persona",false)
        // Start on this thread until the first database suspension. Holding the activation
        // monitor delays the final write until the two profile changes have completed.
        fun queueEdit()=async(start=CoroutineStart.UNDISPATCHED){runCatching {repo.setVideoCompleted(movie,true)}}
        fun switchTwice()=runBlocking {
            assertTrue(profiles.select(other.id))
            assertTrue(profiles.select(VideoProfiles.DEFAULT))
        }
        val pending=synchronized(profiles){queueEdit().also {switchTwice()}}
        assertTrue(pending.await().isFailure)
        assertEquals(42_000L,history.read(owner,playback).resume)
        assertTrue(profiles.select(other.id))
        assertEquals(WatchPosition(),history.read(owner,playback))

        profiles.setPin("6491")
        val child=profiles.save("Bambini",true,mapOf(owner to setOf("Autorizzati")))
        assertTrue(profiles.select(child.id))
        val stale=movie.copy(groups=listOf("Autorizzati"))
        assertTrue(runCatching {repo.setVideoCompleted(stale,true)}.isFailure)
        assertTrue(runCatching {repo.setContinueHidden(stale,true)}.isFailure)
        assertEquals(WatchPosition(),history.read(owner,playback))
    }

    @Test fun `deleting a profile clears its pinned recent and hidden categories only`()=runBlocking {
        VideoCategoryOrder(app).toggle("Principale")
        val other=profiles.save("Persona",false)
        assertTrue(profiles.select(other.id))
        VideoCategoryOrder(app).apply {toggle("Famiglia");visit("Festival");hide("Drammi")}
        VideoCategoryOrder(app,genres=true).apply {toggle("Commedia");visit("Avventura");hide("Sport")}
        val categories=app.getSharedPreferences("video-category-order",0)
        assertEquals(6,categories.all.keys.count {it.startsWith(other.id+".")})
        assertTrue(profiles.select(VideoProfiles.DEFAULT))
        profiles.delete(other.id)
        assertFalse(categories.all.keys.any {it.startsWith(other.id+".")})
        assertTrue(VideoCategoryOrder(app).pinned("Principale"))
    }

    @Test fun `saving and unsaving records dates and removes ordering without changing legacy saves`()=runBlocking {
        val channels=ChannelRepository(app,HttpClient())
        val repo=channels.personal
        val owner=repo.prepareFile(input).use {repo.save("Cinema",it)}
        val items=repo.videos().rows
        val movie=items.single {!it.isSeries}
        val show=items.single {it.isSeries}
        val channel=requireNotNull(repo.channel(movie.id,owner))
        val prefs=profiles.prefs
        prefs.edit().putStringSet("favorites",setOf("legacy")).commit()
        assertTrue(channels.toggleFavorite(channel))
        repo.toggleSavedSeries(show)
        val dates=VideoSaves.dates(prefs)
        assertEquals(setOf(movie.key,show.key),dates.keys)
        assertTrue(dates.values.all {it>0L})
        prefs.edit().putString(VideoSaves.ORDER,org.json.JSONArray(listOf(show.key,movie.key)).toString()).commit()
        assertFalse(channels.toggleFavorite(channel))
        assertEquals(listOf(show.key),VideoSaves.order(prefs))
        assertEquals(setOf(show.key),VideoSaves.dates(prefs).keys)
        repo.toggleSavedSeries(show)
        assertFalse(prefs.contains(VideoSaves.ORDER))
        assertFalse(prefs.contains(VideoSaves.DATES))
        assertEquals(setOf("legacy"),prefs.getStringSet("favorites",null))
    }

    @Test fun `selected sources never expand a child profile into a namesake category`()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val first=repo.prepareFile(input).use {repo.save("Prima",it)}
        val other=repo.prepareFile(input).use {repo.save("Seconda",it)}
        val q=VideoQuery(unified=true, sources=setOf(first,other))
        assertEquals(4,repo.videos(q).total)
        profiles.setPin("4981")
        val restricted=profiles.save("Piccoli",true,mapOf(other to setOf("Famiglia")))
        assertTrue(profiles.select(restricted.id))
        assertEquals(other,repo.videos(q).rows.single().source)
        assertTrue(repo.videoPreview(q.copy(sources=setOf(first))).rows.isEmpty())
        assertTrue(repo.videoCategories(q.copy(sources=setOf(first))).isEmpty())
        assertEquals(listOf("Famiglia"),repo.videoCategories(q).map { it.name })
        assertTrue(profiles.select(VideoProfiles.DEFAULT,"4981"))
        assertEquals(4,repo.videos(q).total)
    }

    @Test fun `v1 sync sends only rules that can be represented without widening the source scope`()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val first=repo.prepareFile(input).use {repo.save("Telefono",it)}
        val other=repo.prepareFile(input).use {repo.save("Seconda",it)}
        val chosen=VideoQuery(unified=true,sources=setOf(first),services=setOf(VideoRules.personalKey(first)))
        VideoRules.save(profiles.prefs,listOf(
            VideoRule("Una",chosen),
            VideoRule("Due",chosen.copy(sources=setOf(first,other),services=setOf(VideoRules.personalKey(first),VideoRules.personalKey(other)))),
            VideoRule("Tutto",VideoQuery(unified=true)),
            VideoRule("Mista",chosen.copy(services=setOf(VideoRules.personalKey(first),"PLUTO"))),
            VideoRule("Tutte le liste",VideoQuery(unified=true,services=setOf(VideoRules.PERSONAL)))))
        val bytes=VideoSyncData(app,profiles.active.value,repo).export()
        val packet=bytes.toString(Charsets.UTF_8)
        assertFalse(first in packet || other in packet)
        val rules=org.json.JSONObject(packet).getJSONArray("collections")
        assertEquals(2,rules.length())
        assertEquals("Una",rules.getJSONObject(0).getString("name"))
        assertTrue(rules.getJSONObject(0).has("source"))
        assertEquals("Tutte le liste",rules.getJSONObject(1).getString("name"))
        assertFalse(rules.getJSONObject(1).has("source"))
    }

    @Test fun `sync maps exact matching copies and excludes credentials PIN searches and live favorites`()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val origin=repo.prepareFile(input).use {repo.save("Telefono",it)}
        val items=repo.videos().rows
        val movie=items.single {!it.isSeries}
        val show=items.single {it.isSeries}
        history.write(origin,PlaybackTarget(movie.id,PlaybackMode.VOD),42_000,180_000)
        profiles.prefs.edit().putStringSet("favorites",setOf(movie.id,"builtin-station")).commit()
        repo.toggleSavedSeries(show)
        val savedAt=requireNotNull(VideoSaves.dates(profiles.prefs)[show.key])
        VideoRules.save(profiles.prefs,listOf(VideoRule("Weekend",VideoQuery(source=origin,group="Famiglia"))))
        VideoRules.remember(profiles.prefs,"private-history")
        val packet=VideoSyncData(app,profiles.active.value,repo).export()
        for(secret in listOf("private-history","secret-video","builtin-station","https://",origin,movie.id))
            assertFalse(packet.toString(Charsets.UTF_8).contains(secret))
        val copy=repo.exportPlaylist(origin).use {draft->repo.prepareTransferredPlaylist(draft.file).use {repo.save("TV",it)}}
        repo.setEnabled(origin,false)
        val profile=profiles.save("Ricevente",false)
        profiles.select(profile.id)
        val local=repo.videos().rows
        val newMovie=local.single {!it.isSeries}
        val destination=VideoSyncData(app,profile,repo)
        val result=destination.merge(packet)
        assertEquals(1,result.watches)
        assertEquals(2,result.favorites)
        assertEquals(1,result.collections)
        assertEquals(copy,VideoRules.collections(profiles.prefs).single().query.source)
        assertEquals(setOf(newMovie.id),profiles.prefs.getStringSet("favorites",null))
        assertEquals(setOf(local.single {it.isSeries}.key),profiles.prefs.getStringSet("video_saved_series",null))
        assertEquals(mapOf(local.single {it.isSeries}.key to savedAt),VideoSaves.dates(profiles.prefs))
        val newTarget=PlaybackTarget(newMovie.id,PlaybackMode.VOD)
        assertEquals(42_000L,history.read(copy,newTarget).resume)
        history.write(copy,newTarget,70_000,180_000)
        assertEquals(VideoSyncResult(0,0,0,0),destination.merge(packet))
        assertEquals(70_000L,history.read(copy,newTarget).resume)
        assertTrue(runCatching {destination.merge(packet){error("revoked")}}.isFailure)
    }
}
