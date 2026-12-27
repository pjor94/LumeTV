package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.PlaybackMode
import it.lumetv.core.PlaybackTarget
import it.lumetv.core.PlaylistContentKind
import it.lumetv.core.VodKind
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
@Config(sdk = [35])
class VideoSearchTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: PersonalPlaylistRepository

    @Before fun reset() {
        File(context.filesDir, "personal-playlists").deleteRecursively()
        File(context.filesDir, "personal-watch.sqlite").delete()
        context.getSharedPreferences("lume", 0).edit().clear().commit()
        repo = PersonalPlaylistRepository(context)
    }

    private suspend fun save(name: String, vararg titles: Pair<String, String>): String {
        val content = buildString {
            appendLine("#EXTM3U")
            titles.forEachIndexed { index, (title, attributes) ->
                appendLine("#EXTINF:-1 $attributes,$title")
                appendLine("https://example.org/$name/$index.mp4")
            }
        }
        return repo.save(name, repo.prepareFile(content.toByteArray()))
    }

    private val movie = """type="movie""""
    private val series = """type="series" group-title="Fantascienza" genre="Mistero""""
    private suspend fun find(text: String) = repo.videos(VideoQuery(text = text)).rows

    @Test fun homeReusesTypedGroupsOnlyForAnEquivalentSingleList() = runTest {
        val source=save("Una", "Mare" to """$movie group-title="Azione"""",
            "Alba" to """$movie group-title="Azione"""", "Orbita S01E01" to series, "Orbita S01E02" to series)
        val films=VideoQuery(source=source,kind=VodKind.MOVIE)
        val shows=VideoQuery(kind=VodKind.EPISODE)
        val all=repo.videoCategories(VideoQuery())
        val hits=VideoPerformance.snapshot()["category_cache_hit"] ?: 0L
        assertEquals(2,all.size)
        assertSame(all.single {it.name=="Azione"},repo.videoCategories(films).single())
        assertSame(all.single {it.name=="Fantascienza"},repo.videoCategories(shows).single())
        assertEquals(hits+2,VideoPerformance.snapshot()["category_cache_hit"])
        assertEquals(2,repo.videoCategories(films).single().count)
        assertEquals(1,repo.videoCategories(shows).single().count)
        assertEquals(1,repo.videoCategories(films.copy(text="Alba")).single().count)
        save("Altra","Oceano" to """$movie group-title="Azione"""")
        assertEquals(3,repo.videoCategories(films.copy(source=null)).single().count)
        assertEquals(2,repo.videoCategories(films).single().count)
    }

    @Test fun mixedCategoriesStillComputeDifferentFilmAndSeriesCounts() = runTest {
        save("Mista","Uno" to """$movie group-title="Fantascienza"""",
            "Due" to """$movie group-title="Fantascienza"""", "Orbita S01E01" to series)
        assertEquals(3,repo.videoCategories(VideoQuery()).single().count)
        assertEquals(2,repo.videoCategories(VideoQuery(kind=VodKind.MOVIE)).single().count)
        assertEquals(1,repo.videoCategories(VideoQuery(kind=VodKind.EPISODE)).single().count)
    }

    @Test fun normalizedTokensNumbersAndReleaseYears() = runTest {
        save("Cinema", "Città di vetro" to movie, "L'ultimo viaggio" to movie,
            "La stazione" to """$movie year="2023"""", "La stazione" to """$movie year="2024"""",
            "1917" to """$movie year="2019"""", "Blade Runner 2049" to """$movie year="2017"""",
            "ITA | Mare [HD]" to movie, "Programma 100%_ HD" to movie)
        assertEquals("Città di vetro", find("vetro    CITTA").single().title)
        assertEquals("L'ultimo viaggio", find("l’ultimo").single().title)
        assertEquals("L'ultimo viaggio", find("viaggio l-ultimo").single().title)
        assertEquals(2023, find("stazione 2023").single().year)
        assertEquals(2024, find("2024 stazione").single().year)
        assertTrue(find("stazione 2025").isEmpty())
        assertEquals("1917", find("1917").single().title)
        assertEquals("Blade Runner 2049", find("Blade Runner 2049").single().title)
        assertEquals("ITA | Mare [HD]", find("mare").single().title)
        assertEquals("Programma 100%_ HD", find("%_").single().title)
        assertTrue(find("_%").isEmpty())
    }

    @Test fun relevancePrecedesPaginationAndUsesAStableOrderAcrossSources() = runTest {
        save("Prima", "Amarena" to movie, "Il mare lontano" to movie, "Mare aperto" to movie)
        save("Seconda", "Il mare" to movie, "Mare" to movie)
        val q = VideoQuery(text = "mare")
        val page = repo.videos(q)
        assertEquals(5, page.total)
        assertEquals(listOf("Mare", "Mare aperto"), page.rows.take(2).map { it.title })
        assertEquals("Amarena", page.rows.last().title)
        assertEquals(page.rows, (0 until 5).map { repo.videos(q.copy(limit = 1, offset = it)).rows.single() })
        assertEquals("Amarena", repo.videos(q.copy(order = VideoOrder.TITLE)).rows.first().title)
    }

    @Test fun literalYearAndTitleWordsOutrankInferredDatesAndMetadata() = runTest {
        save("Cinema", "Stazione" to """$movie year="2020"""", "Stazione 2020" to movie,
            "Primo" to """$movie genre="Mistero"""", "Il mistero" to movie)
        assertEquals("Stazione 2020", find("Stazione 2020").first().title)
        assertEquals(listOf("Il mistero", "Primo"), find("mistero").map { it.title })
    }

    @Test fun shortSearchPagesHaveExactTotalsWithoutAnotherScan() = runTest {
        save("Cinema","Notte" to movie,"Notte bianca" to movie,"Giorno" to movie)
        fun counts()=VideoPerformance.snapshot()["count"] ?: 0L
        val initial=counts()
        val found=repo.videos(VideoQuery(text="Notte"))
        assertTrue(found.countKnown)
        assertEquals(2,found.total)
        assertEquals(0,repo.videos(VideoQuery(text="Mare")).total)
        assertEquals(initial,counts())
        assertEquals(1,repo.videos(VideoQuery(text="Giorno",offset=10)).total)
        assertEquals(2,repo.videos(VideoQuery(text="Nott",limit=1)).total)
        assertEquals(initial+2,counts())
    }

    @Test fun boundedSearchPreviewKeepsGlobalRelevanceAndCategoryBeforePaging() = runTest {
        val rows=(1..72).map {"Viaggio $it" to """$movie group-title="Italia""""}
        save("Cinema", *rows.toTypedArray(), "Viaggio" to """$movie group-title="Italia"""",
            "Viaggio fuori" to """$movie group-title="Altro"""")
        val q=VideoQuery(text="Viaggio",group="Italia",details=false)
        fun counts()=VideoPerformance.snapshot()["count"] ?: 0L
        val before=counts()
        val preview=repo.videoSearchPreview(q)
        assertFalse(preview.countKnown)
        assertEquals(51,preview.rows.size)
        assertEquals(before,counts())
        assertTrue(preview.rows.none {it.detailsLoaded})
        assertEquals("Viaggio",preview.rows.first().title)
        val second=repo.videos(q.copy(offset=50))
        assertEquals(before+1,counts())
        assertEquals(73,second.total)
        assertEquals(preview.rows.last().key,second.rows.first().key)
        assertEquals(73,(preview.rows.take(50)+second.rows).map {it.key}.distinct().size)
    }

    @Test fun cachedSuggestionsAndGlobalSearchCannotReuseAdultResults() = runTest {
        val source=save("Cinema","Alfa" to """$movie group-title="Famiglia"""",
            "Alfa speciale" to """$movie group-title="Adulti"""")
        val profiles=VideoProfiles.get(context)
        val query=VideoQuery(text="Alfa")
        assertEquals(2,repo.videoSearchPreview(query).rows.size)
        profiles.setPin("4981")
        val child=profiles.save("Bambini",true,mapOf(source to setOf("Famiglia")))
        assertTrue(profiles.select(child.id))
        try {
            assertEquals("Alfa",repo.videoSearchPreview(query).rows.single().title)
            assertTrue(repo.videoSearchPreview(query.copy(text="speciale")).rows.isEmpty())
        } finally {
            assertTrue(profiles.select(VideoProfiles.DEFAULT,"4981"))
        }
    }

    @Test fun anExplicitEpisodeSurvivesHydrationAndPreservesTheSeriesLink() = runTest {
        save("Serie", "Extra" to """$series series-name="Orbita"""", "Orbita S01E01" to series,
            "Orbita S02E01" to series, "Orbita S02E10" to series)
        val show = find("orbita").single()
        assertTrue(show.isSeries)
        assertEquals(4, show.episodes)
        val ordered = repo.videos(VideoQuery(series = show.series, collapseSeries = false)).rows
        assertEquals(listOf("Orbita S01E01", "Orbita S02E01", "Orbita S02E10", "Extra"), ordered.map { it.title })
        val target = repo.videos(VideoQuery(series = show.series, season = 2, collapseSeries = false)).rows.first()
        for (text in listOf("orbita 2x1", "orbita s2e1", "Orbita S02E01", "S02 E01", "2x01 orbita")) {
            val row = repo.videos(VideoQuery(text = text, details = false)).rows.single()
            assertFalse(row.isSeries)
            assertEquals(show.series, row.seriesId)
            assertEquals(target.id, row.id)
            assertEquals(target.id, repo.videoDetails(row)?.id)
        }
        assertTrue(find("orbita 2x2").isEmpty())
        assertEquals(1, repo.videoCategories(VideoQuery(text = "orbita 2x1")).single().count)
    }

    @Test fun equivalentGroupsCountTheUnionOfTitlesWithinEachSource() = runTest {
        val first = save("Prima", "Mare" to """$movie group-title="Azione;VOD · Azione" genre="Dramma,Mistero"""",
            "Mare due" to """$movie group-title="VOD · Film · Azione" genre="Mistero"""",
            "Sole" to """$movie group-title="Azione" genre="Dramma"""",
            "Puntata S01E01" to series, "Puntata S01E02" to series)
        save("Seconda", "Mare" to """$movie group-title="VOD · Azione" genre="mistero"""",
            "Puntata S01E01" to series)
        val all = repo.videoCategories(VideoQuery())
        assertEquals(listOf("Azione", "Fantascienza"), all.map { it.label })
        val category = all.first()
        assertEquals(4, category.count)
        assertEquals(4, category.origins.size)
        assertEquals(5, category.origins.sumOf { it.count })
        assertTrue(category.matches("azione FILM"))
        assertEquals(setOf("VOD · Azione", "VOD · Film · Azione"), category.aliases.toSet())
        val q = VideoQuery(group = category.name, groupAliases = category.aliases)
        assertEquals(category.count, repo.videos(q).total)
        assertEquals(3, repo.videos(q.copy(source = first)).total)
        assertEquals(2, all.last().count)
        assertEquals(1, repo.videoCategories(q.copy(source = first)).last().count)
        assertEquals(3, repo.videoCategories(q.copy(text = "mare")).single().count)
        assertEquals(1, repo.videoCategories(q.copy(kind = VodKind.MOVIE)).size)
        val facets = repo.videoCategories(q.copy(genre = "Dramma"), genres = true)
        assertEquals(listOf(2, 3), facets.map { it.count })
        for (facet in facets) assertEquals(facet.count, repo.videos(q.copy(genre = facet.name)).total)
        assertEquals(2, repo.videoCategories(q.copy(genre = "Dramma")).single().count)
        assertTrue(repo.videoCategories(q.copy(text = "inesistente")).isEmpty())
    }

    @Test fun rawNamesStayDistinctWhenKindsConflictAndUnknownTitlesRemainReachable() = runTest {
        val id = save("Lista", "Sole" to """$movie group-title="Città"""",
            "Sole S01E01" to """type="series" group-title="VOD · Città"""",
            "Mare" to """$movie group-title="Tutte le categorie"""",
            "Altro" to """type="vod"""", "Live" to """type="live" group-title="Sport"""")
        val all = repo.videoCategories(VideoQuery())
        assertEquals(setOf("Città", "VOD · Città"), all.filter(VideoCategory.matching("citta")).map { it.label }.toSet())
        assertEquals(1, repo.videos(VideoQuery(group = "Tutte le categorie")).total)
        assertEquals(4, repo.videos().total)
        assertTrue(repo.videoCategories(VideoQuery(), genres = true).isEmpty())
        assertTrue(all.none { it.name == "Sport" })
        repo.setSettings(id, PlaylistSettings(contentOverride = PlaylistContentKind.VOD))
        assertEquals(1, repo.videoCategories(VideoQuery()).single { it.name == "Sport" }.count)
        repo.setSettings(id, PlaylistSettings(contentOverride = PlaylistContentKind.LIVE))
        assertTrue(repo.videoCategories(VideoQuery()).isEmpty())
    }

    @Test fun shelvesAndGenreFacetsRespectSourceFavoritesAndPlayback() = runTest {
        val id = save("Serie", "Orbita S01E01" to series, "Orbita S01E02" to series,
            "Mare" to """$movie group-title="Cinema" genre="Dramma"""")
        save("Altra", "Orbita S01E01" to series)
        val show = repo.videos(VideoQuery(source = id, kind = VodKind.EPISODE)).rows.single()
        repo.toggleSavedSeries(show)
        val saved = VideoQuery(shelf = VideoShelf.SAVED)
        assertEquals(1, repo.videoCategories(saved).single().count)
        assertEquals("Mistero", repo.videoCategories(saved, genres = true).single().name)
        val episodes = repo.videos(VideoQuery(source = id, series = show.series, collapseSeries = false)).rows
        val target = PlaybackTarget(episodes.last().id, PlaybackMode.VOD)
        val first = PlaybackTarget(episodes.first().id, PlaybackMode.VOD)
        val history = PersonalPlaybackStore.get(context)
        history.write(id, target, 15_000, 180_000)
        history.write(id, first, 20_000, 180_000)
        val watching = VideoQuery(shelf = VideoShelf.CONTINUE, text = "Orbita")
        assertEquals(2, repo.videoCategories(watching).single().count)
        assertEquals(repo.videos(watching).total, repo.videoCategories(watching, genres = true).single().count)
        assertEquals("Mistero", repo.videoCategories(watching, genres = true).single().name)
        history.write(id, target, 180_000, 180_000, true)
        assertEquals(1, repo.videoCategories(watching).single().count)
        history.write(id, first, 180_000, 180_000, true)
        assertTrue(repo.videoCategories(watching).isEmpty())
    }
}
