package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.MediaKind
import it.lumetv.core.PlaylistContentKind
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class LiveCatalogTest {
    private val app:Context get()=RuntimeEnvironment.getApplication()
    private val directory get()=File(app.filesDir,"personal-playlists")
    private val cache get()=File(app.cacheDir,"live-catalog")
    private val layout get()=ChannelPersonalization.get(app)
    private val fixture="""
        #EXTM3U
        #EXTINF:-1 type="live" tvg-chno="10" group-title="Sport",Fàro Sport
        https://example.org/live/a
        #EXTINF:-1 type="live" tvg-chno="2" group-title="Sport",Sport locale
        https://example.org/live/b
        #EXTINF:-1 type="live" tvg-chno="2" group-title="Sport",Sport
        https://example.org/live/c
        #EXTINF:-1 type="live" group-title="Sport",Tele 01
        https://example.org/live/d
        #EXTINF:-1 type="live" tvg-chno="1" group-title="Città",Rai 1
        https://example.org/live/e
        #EXTINF:-1 radio="true" group-title="Sport",Radio Sport
        https://example.org/radio/1
        #EXTINF:-1 type="movie" group-title="Cinema",Film Sport
        https://example.org/movie/1.mp4
    """.trimIndent().toByteArray()
    @Before fun reset() {
        directory.deleteRecursively()
        cache.deleteRecursively()
        app.getSharedPreferences("lume",0).edit().clear().commit()
    }
    private suspend fun seed(repo:PersonalPlaylistRepository)=PersonalCatalogQuery(
        source=repo.save("Canali",repo.prepareFile(fixture)),kind=MediaKind.TV)

    @Test fun normalizedSearchRespectsRelevanceFavoritesAndMediaBoundaries()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        suspend fun names(text:String)=repo.catalog(q.copy(text=text)).rows.map {it.name}
        assertEquals(listOf("Rai 1"),names("Rai1"))
        assertEquals(listOf("Rai 1","Tele 01"),names("01"))
        assertEquals(listOf("Fàro Sport"),names("sport FARO"))
        assertEquals(listOf("Sport","Sport locale","Fàro Sport"),names("Sport"))
        assertEquals(2,repo.catalog(q.copy(number=2)).total)
        assertEquals(1,repo.catalog(q.copy(kind=MediaKind.RADIO)).total)
        assertEquals(1,repo.catalog(q.copy(content=PlaylistContentKind.VOD)).total)
        val favorites=repo.catalog(q).rows.map {it.id}.toSet()
        assertEquals(listOf("Rai 1","Tele 01"),repo.catalog(q.copy(ids=favorites,
            favoriteOrder=true,text="01")).rows.map {it.name})
        assertEquals(listOf("Rai 1"),repo.catalog(q.copy(ids=favorites,favoriteOrder=true,text="rai1")).rows.map {it.name})
    }

    @Test fun changingTheOrderAndTheSelectedGroupKeepsFocusAndZapInSync()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        val all=repo.catalog(q).rows
        val group=q.copy(group="Sport",popular=listOf(all[2].id,all[4].id,all[0].id))
        assertEquals(listOf("Sport locale","Sport","Fàro Sport","Tele 01"),
            repo.catalog(group.copy(order=LiveOrder.NUMBER)).rows.map {it.name})
        assertEquals(listOf("Sport","Fàro Sport","Sport locale","Tele 01"),
            repo.catalog(group.copy(order=LiveOrder.RECENT)).rows.map {it.name})
        for(order in LiveOrder.entries) {
            val query=group.copy(order=order)
            val page=repo.catalog(query)
            assertEquals(4,page.total)
            val paged=(0 until 4).map {repo.catalog(query.copy(offset=it,limit=1)).rows.single()}
            assertEquals(page.rows,paged)
            paged.forEachIndexed {i,row->
                assertEquals(i,repo.catalogPosition(row,query=query))
                assertEquals(paged[(i+1)%4],repo.next(row,1,query=query))
                assertEquals(paged[(i+3)%4],repo.next(row,-1,query=query))
            }
        }
        layout.hide(all.first())
        assertEquals(3,repo.catalog(group).total)
        assertEquals(all[1],repo.next(all[3],1,query=group))
    }

    @Test fun groupCountsFollowHiddenRowsPinsAndAccents()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        assertEquals(listOf("Città" to 1,"Sport" to 4),repo.liveGroups(q).first)
        assertEquals(listOf("Sport" to 4,"Città" to 1),repo.liveGroups(q,linkedSetOf("Sport","Città","Assente")).first)
        assertEquals(listOf("Città" to 1),repo.liveGroups(q.copy(text="citta")).first)
        assertEquals(listOf("Sport" to 4),repo.liveGroups(q,initial="S").first)
        assertEquals(listOf("Città" to 1),repo.liveGroups(q,hidden=setOf("Sport")).first)
        val rows=repo.catalog(q).rows
        layout.hide(rows.first());layout.hide(rows.last())
        assertEquals(listOf("Sport" to 3),repo.liveGroups(q).first)
        assertEquals(2,repo.groups(q.copy(includeHidden=true)).second)
        repo.save("Seconda",repo.prepareFile(fixture))
        assertEquals(listOf("Città" to 1,"Sport" to 7),repo.liveGroups(q.copy(source=null)).first)
    }

    @Test fun legacyPlaylistsOpenBeforeSearchAndNeverRebuildTheWholeSourceOnReentry()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        val source=requireNotNull(q.source)
        val original=repo.catalog(q).rows
        SQLiteDatabase.openDatabase(File(directory,"$source.sqlite").path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
            for(t in listOf("live_names","live_groups","live_format"))db.execSQL("DROP TABLE $t")
        }
        val reopened=PersonalPlaylistRepository(app)
        reopened.local()
        val cached=File(cache,"$source.sqlite")
        assertFalse(cached.exists())
        assertEquals(original,reopened.catalog(q).rows)
        assertEquals(2,reopened.liveGroups(q).second)
        assertEquals("Rai 1",reopened.catalog(q.copy(text="Rai1")).rows.single().name)
        assertEquals("Fàro Sport",reopened.catalog(q.copy(order=LiveOrder.AZ)).rows.first().name)
        assertTrue(cached.length()>0)
        val modified=cached.lastModified()
        assertEquals(2,PersonalPlaylistRepository(app).groups(q).second)
        assertEquals(modified,cached.lastModified())
        reopened.delete(source)
        assertFalse(cached.exists())
    }

    @Test fun pageBoundariesAndCountsAreInvalidatedOnRefreshAndReclassification()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        val source=requireNotNull(q.source)
        assertEquals(5,repo.catalog(q.copy(limit=2)).total)
        val next=repo.catalog(q.copy(offset=2,limit=2))
        assertEquals(listOf("Sport","Tele 01"),next.rows.map {it.name})
        repo.save("Canali",repo.prepareFile(fixture.decodeToString().replace("type=\"live\" tvg-chno=\"10\"","type=\"movie\" tvg-chno=\"10\"").toByteArray()),source)
        val changed=repo.catalog(q.copy(offset=2,limit=2))
        assertEquals(4,changed.total)
        assertEquals(listOf("Tele 01","Rai 1"),changed.rows.map {it.name})
        repo.setSettings(source,PlaylistSettings(contentOverride=PlaylistContentKind.VOD))
        assertEquals(0,repo.catalog(q).total)
        assertEquals(0,repo.liveGroups(q).second)
        repo.setSettings(source,PlaylistSettings(contentOverride=PlaylistContentKind.LIVE))
        assertEquals(6,repo.catalog(q.copy(order=LiveOrder.NUMBER)).total)
    }
}
