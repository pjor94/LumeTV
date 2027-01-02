package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import it.lumetv.core.*
import kotlinx.coroutines.test.runTest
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
class VideoEngineTest {
    private val context:Context get()=RuntimeEnvironment.getApplication()
    private val store get()=PersonalPlaylistStore(File(context.filesDir,"personal-playlists"))
    private val history get()=PersonalPlaybackStore.get(context)
    private lateinit var repo:PersonalPlaylistRepository

    @Before fun reset() {
        store.directory.deleteRecursively()
        File(context.filesDir,"personal-watch.sqlite").delete()
        context.getSharedPreferences("lume",0).edit().clear().commit()
        repo=PersonalPlaylistRepository(context)
    }

    private suspend fun save(name:String,vararg entries:String):String {
        val bytes=buildString {
            appendLine("#EXTM3U")
            entries.forEachIndexed {index,entry->
                appendLine("#EXTINF:$entry")
                appendLine("https://example.org/$name/$index.mp4")
            }
        }.toByteArray()
        return repo.save(name,repo.prepareFile(bytes))
    }

    @Test fun listSelectionIntersectsSingleSourceAndSurvivesCacheHitsAndUnavailableSources()=runTest {
        val first=save("uno","""-1 type="movie" year="1995" group-title="A" language="it" quality="HD",Uno""")
        val second=save("due","""-1 type="movie" year="2020" group-title="B" language="de" quality="UHD",Due""")
        val third=save("tre","""-1 type="movie" year="2010" group-title="C" language="en" quality="FHD",Tre""")
        val q=VideoQuery(sources=setOf(first,third),unified=true,details=false,order=VideoOrder.YEAR_DESC)
        assertEquals(3,repo.videos().total)
        repeat(2) {
            assertEquals(listOf(third,first),repo.videos(q).rows.map { it.source })
            assertEquals(setOf(first,third),repo.videoPreview(q).rows.map { it.source }.toSet())
            assertEquals(listOf("A","C"),repo.videoCategories(q).map { it.name })
            assertEquals(listOf("en","it"),repo.videoLanguages(q))
            assertEquals(listOf("FHD","HD"),repo.videoQualities(q))
            assertEquals(listOf(2010,1995),repo.videoYears(q).map { it.year })
            assertEquals(1,repo.videos(q.copy(source=third)).total)
            assertEquals(0,repo.videos(q.copy(source=second)).total)
            assertEquals(0,repo.videos(q.copy(sources=emptySet())).total)
            assertTrue(repo.videoCategories(q.copy(sources=emptySet())).isEmpty())
            assertTrue(repo.videoPreview(q.copy(sources=emptySet())).rows.isEmpty())
        }
        repo.setEnabled(first,false)
        assertEquals(third,repo.videos(q).rows.single().source)
        repo.setEnabled(third,false)
        assertEquals(0,repo.videos(q).total)
        assertEquals(1,repo.videos().total)
        repo.setEnabled(first,true)
        assertEquals(first,repo.videos(q).rows.single().source)
    }

    @Test fun mixedFiltersAndGroupedSortValuesAreSpecificToTheMatchingCopies()=runTest {
        val owner=save("varianti",
            """-1 type="movie" tmdb-id="12" language="it" rating="6.2" quality="HD",Onda""",
            """-1 type="movie" tmdb-id="12" language="en" rating="8.7" quality="4K",Onda UHD""",
            """-1 type="movie" language="es" rating="7",Brezza""")
        val q=VideoQuery(sources=setOf(owner),unified=true,details=false,order=VideoOrder.RATING)
        assertEquals(listOf(8.7,7.0),repo.videos(q).rows.map { it.rating })
        assertEquals(listOf(6.2),repo.videos(q.copy(language="it")).rows.map { it.rating })
        assertEquals(0,repo.videos(q.copy(language="it",quality="4K")).total)
        assertEquals(0,repo.videos(q.copy(language="it",minRating=7.0)).total)
        assertEquals("en",repo.videos(q.copy(language="en",quality="4K")).rows.single().language)
    }

    @Test fun unifiedEpisodeSearchKeepsOnlyTheRequestedEpisodeInTheChosenList()=runTest {
        val first=save("uno","""-1 type="series",Onda S02E03""","""-1 type="series",Onda S02E04""")
        save("due","""-1 type="series",Onda S02E03""")
        for(text in listOf("Onda S02E03","Onda 2x03")) {
            val item=repo.videos(VideoQuery(sources=setOf(first),unified=true,text=text)).rows.single()
            assertFalse(item.isSeries)
            assertEquals(first,item.source)
            assertEquals(3,item.episode)
        }
    }

    @Test fun yearWindowsIncludeTheUndatedTailAndSeparateSeriesFromEpisodeDates()=runTest {
        val source=save("uno",
            """-1 type="movie" group-title="A",1917""",
            """-1 type="movie" group-title="A",Uno (2022)""",
            """-1 type="movie" group-title="A" year="2022",Due""",
            """-1 type="series" series-id="orbit" series-year="2001" year="2024",Orbita S01E01""",
            """-1 type="series" series-id="orbit" year="2025",Orbita S01E02""",
            """-1 type="series" year="2020",Onda S01E01""")
        val ascending=VideoQuery(source=source,order=VideoOrder.YEAR_ASC)
        val descending=ascending.copy(order=VideoOrder.YEAR_DESC)
        assertEquals(listOf(2001,2022,2022,null,null),repo.videos(ascending).rows.map {it.year})
        assertEquals(listOf(2022,2022,2001,null,null),repo.videos(descending).rows.map {it.year})
        assertEquals(listOf(2022,2022,null),repo.videos(ascending.copy(group="A")).rows.map {it.year})
        assertEquals(listOf(2024,2025),repo.videos(ascending.copy(yearFrom=2024,collapseSeries=false)).rows.map {it.year})
        assertEquals(2,repo.videos(ascending.copy(unknownYear=true)).total)
        assertEquals(listOf(VideoYearCount(2022,2),VideoYearCount(2001,1),VideoYearCount(null,2)),repo.videoYears(ascending))
        for(order in VideoOrder.entries) {
            val query=VideoQuery(order=order)
            val all=repo.videos(query)
            for(offset in 0..all.total) {
                val window=repo.videos(query.copy(offset=offset,limit=2))
                assertEquals("$order $offset",all.rows.drop(offset).take(2).map {it.id},window.rows.map {it.id})
                assertEquals(all.total,window.total)
            }
        }
    }

    @Test fun combineEditorCreditsGenreAndMediaFiltersWithoutLeakingProfileRows()=runTest {
        val source=save("due",
            """5400 type="movie" group-title="A" director="Niccolò Riva" genre="Azione" rating="8.1" language="ITA" quality="UHD",Viaggio""",
            """-1 type="movie" group-title="B" language="en" quality="HD",Onda""")
        val query=VideoQuery(minMinutes=90,maxMinutes=90,language="it",quality="4K",minRating=8.0,person="niccolo",genre="Azione")
        assertEquals("Viaggio",repo.videos(query).rows.single().title)
        assertEquals(0,repo.videos(query.copy(maxMinutes=89)).total)
        assertEquals(listOf("en","it"),repo.videoLanguages(VideoQuery()))
        assertEquals(listOf("4K","HD"),repo.videoQualities(VideoQuery()))
        assertEquals(1,repo.videos(VideoQuery(text="niccolo azione")).total)
        val movie=repo.videos(VideoQuery(group="B")).rows.single()
        val key="i:${movie.id}"
        val fact=VideoCatalogFact(key,1988,6000000L,9.0,18.0,listOf("Marta"),listOf("Dramma"),42,2,listOf(20))
        val current=VideoSource(store.read(source)!!,VideoIndexInfo(0),setOf("B"),mapOf(key to fact))
        fun page(q:VideoQuery,s:VideoSource=current)=store.videoPage(listOf(s),q,history.database(),emptySet(),emptySet(),CancellationSignal())
        val filtered=VideoQuery(person="Marta",personId=20,yearFrom=1988,genre="Dramma",minRating=8.5,minMinutes=100,collectionId=2)
        assertEquals(movie.id,page(filtered).rows.single().id)
        assertEquals(0L,page(filtered).rows.single().duration)
        assertEquals(0,page(VideoQuery(group="A")).total)
        assertEquals(1,page(query.copy(personId=20),current.copy(allowedGroups=null)).total)
        val excluded=current.copy(hidden=setOf(movie.id))
        assertEquals(0,page(VideoQuery(id=movie.id),excluded).total)
        assertEquals(1,page(VideoQuery(hiddenOnly=true),excluded).total)
        assertEquals(1,page(VideoQuery(includeHidden=true),excluded).total)
    }

    @Test fun versionsPreserveEachStreamAndKeepUnidentifiedTitlesIndependent()=runTest {
        save("tre","""-1 type="movie" group-title="A" genre="Azione" tmdb-id="12",Sogno""","""-1 type="movie" group-title="A" genre="Azione" tmdb-id="12",Sogno UHD""",
            """-1 type="movie",Sogno""")
        save("quattro","""-1 type="movie" group-title="A" genre="Azione" tmdb-id="12",Sogno HD""","""-1 type="movie",Sogno""")
        val page=repo.videos()
        assertEquals(3,page.total)
        val grouped=page.rows.single {it.versionKey.isNotEmpty()}
        assertEquals(3,grouped.versions)
        val versions=repo.videos(VideoQuery(versionKey=grouped.versionKey))
        assertEquals(3,versions.total)
        assertEquals(3,versions.rows.distinctBy {it.key}.size)
        assertEquals(3,repo.videos(VideoQuery(text="sogno")).total)
        assertEquals(3,repo.videoYears(VideoQuery()).single().count)
        assertEquals(1,repo.videoCategories(VideoQuery()).single().count)
        assertEquals(1,repo.videoCategories(VideoQuery(text="sogno"),genres=true).single().count)
    }

    @Test fun nextIsOfferedOnlyUntilTheEpisodeIsStarted()=runTest {
        val source=save("cinque","""-1 type="series",Onda S02E01""","""-1 type="series",Onda S01E03""")
        val rows=repo.videos(VideoQuery(collapseSeries=false)).rows
        val next=VideoQuery(shelf=VideoShelf.NEXT)
        assertEquals(0,repo.videos(next).total)
        history.write(source,PlaybackTarget(rows.last().id,PlaybackMode.VOD),180000,180000,true)
        assertEquals(rows.first().id,repo.videos(next).rows.single().id)
        history.write(source,PlaybackTarget(rows.first().id,PlaybackMode.VOD),100000,180000)
        assertEquals(0,repo.videos(next).total)
        val q=VideoQuery(watchState=VideoWatchState.IN_PROGRESS,maxRemainingMinutes=2,collapseSeries=false)
        assertEquals(rows.first().id,repo.videos(q).rows.single().id)
        assertEquals(0,repo.videos(q.copy(maxRemainingMinutes=1)).total)
    }

    @Test fun customAndDateOrdersKeepLegacyFavoritesAndSeriesOnStablePages()=runTest {
        save("sei","""-1 type="movie",Primo""","""-1 type="movie",Secondo""",
            """-1 type="series",Onda S01E01""","""-1 type="series",Onda S01E02""")
        val (first,second,series)=repo.videos().rows
        val dates=org.json.JSONObject().put(second.key,50L).put(series.key,40L)
        val custom=org.json.JSONArray(listOf(series.key,first.key))
        context.getSharedPreferences("lume",0).edit()
            .putStringSet("favorites",setOf(first.id,second.id))
            .putStringSet("video_saved_series",setOf(series.key))
            .putString(VideoSaves.DATES,dates.toString())
            .putString(VideoSaves.ORDER,custom.toString()).commit()
        val q=VideoQuery(shelf=VideoShelf.SAVED,order=VideoOrder.CUSTOM)
        assertEquals(listOf(series.key,first.key,second.key),repo.videos(q).rows.map {it.key})
        assertEquals(first.key,repo.videos(q.copy(limit=1,offset=1)).rows.single().key)
        val ranked=repo.videos(q.copy(unified=true)).rows.map { it.catalogRank }
        assertTrue(ranked[0]>ranked[1] && ranked[1]>ranked[2])
        assertEquals(listOf(50L,40L,0L),repo.videos(q.copy(unified=true,order=VideoOrder.SAVED_AT)).rows.map { it.catalogRank })
        assertEquals(listOf(second.key,series.key,first.key),repo.videos(q.copy(order=VideoOrder.SAVED_AT)).rows.map {it.key})
    }

    @Test fun ordinaryHomeAndMissingHistoryTargetsSkipTheCatalogProjection()=runTest {
        val source=save("sette","""-1 type="movie" group-title="A",Film (2024)""")
        val item=repo.videos().rows.single()
        history.write(source,PlaybackTarget(item.id,PlaybackMode.VOD),180000,180000,true)
        history.write(source,PlaybackTarget("removed",PlaybackMode.VOD),12000,180000)
        val reopened=PersonalPlaylistRepository(context)
        fun reads()=VideoPerformance.snapshot()["catalog_facts"] ?: 0L
        val before=reads()
        val q=VideoQuery(source=source)
        assertTrue(reopened.videoPreview(q.copy(shelf=VideoShelf.CONTINUE)).rows.isEmpty())
        assertTrue(reopened.videoPreview(q.copy(shelf=VideoShelf.NEXT)).rows.isEmpty())
        assertTrue(reopened.videoPreview(q.copy(shelf=VideoShelf.ARRIVALS)).rows.isEmpty())
        assertEquals(item.id,reopened.videoPreview(q.copy(kind=VodKind.MOVIE)).rows.single().id)
        assertEquals(item.id,reopened.videoDetails(item)!!.id)
        assertEquals("A",reopened.videoCategories(q).single().name)
        assertEquals(before,reads())
        val search=q.copy(text="film")
        assertEquals(item.id,reopened.videos(search).rows.single().id)
        val after=reads()
        assertEquals(before+1,after)
        assertEquals(item.id,reopened.videos(search).rows.single().id)
        assertEquals(item.id,reopened.videos(q.copy(yearFrom=2024)).rows.single().id)
        assertEquals(after,reads())
    }
}
