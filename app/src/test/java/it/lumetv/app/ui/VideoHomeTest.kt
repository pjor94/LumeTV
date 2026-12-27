package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodKind
import org.junit.Assert.*
import org.junit.Test

class VideoHomeTest {
    private val base=VideoQuery(source="s",details=false)
    private fun movie(id:String)=VideoItem(id,"s","Film $id",VodKind.MOVIE)
    private fun episode(id:String,series:String)=VideoItem(id,"s","Episodio $id",VodKind.EPISODE,seriesId=series)
    private fun row(key:String,vararg items:VideoItem)=VideoShelfRow(key,key,base,VideoPage(items.toList(),items.size,false))

    @Test fun spotlightAvoidsTheFirstScreenAndNeverPromotesASkeleton() {
        val films=(1..12).map {movie(it.toString())}
        val resume=row("continue",movie("resume").copy(position=7000)).copy(wide=true)
        val upcoming=row("later").copy(loading=true)
        assertNull(videoSpotlight(listOf(upcoming)))
        assertEquals("resume",videoSpotlight(listOf(resume))?.id)
        assertEquals("7",videoSpotlight(listOf(resume,upcoming,row("movies",*films.toTypedArray())))?.id)
        assertEquals("1",videoSpotlight(listOf(resume,row("movies",films.first())))?.id)
    }

    @Test fun customBrowsePlacementAccountsForUnavailableRows() {
        val rows=listOf(row("continue",movie("1")).copy(wide=true),row("movies",movie("2")))
        assertEquals(1,browsePosition(rows,emptyList()))
        assertEquals(0,browsePosition(rows,listOf("browse","continue","movies")))
        assertEquals(2,browsePosition(rows,listOf("continue","saved","movies","browse")))
        assertEquals(1,browsePosition(rows.drop(1),emptyList()))
    }

    @Test fun samplesBalanceShelvesAndCountEachSeriesAndEditionOnce() {
        val film=movie("1").copy(versionKey="film1")
        val sample=videoSeeds(listOf(
            row("continue",film,film.copy(id="2"),movie("3"),movie("4"),episode("5","show")),
            row("saved",movie("6"),episode("7","show"),movie("8")),
            row("movies",movie("9"))
        ))
        assertEquals(4,sample.size)
        assertEquals(1,sample.count {it.seriesId=="show"})
        assertEquals(1,sample.count {it.versionKey=="film1"})
        assertTrue(movie("6") in sample)
        assertFalse(movie("9") in sample)
        assertTrue(videoSeeds(emptyList(),listOf(film.copy(hiddenFromContinue=true))).isEmpty())
    }

    @Test fun aSharedGenreBeatsTheFirstTitleWithoutChangingScope() {
        val seeds=listOf(movie("1").copy(genres=listOf("Horror","horror","Dramma")),
            episode("2","serie").copy(genres=listOf("dramma","Commedia")))
        val picks=videoPicks(base,seeds,emptyList(),emptyList(),listOf("Horror")) {false}!!
        assertEquals("picks",picks.key)
        assertTrue(picks.loading)
        assertEquals(base.copy(genre="Dramma",watchState=VideoWatchState.UNWATCHED,order=VideoOrder.YEAR_DESC),picks.query)
        val series=videoPicks(base,seeds.drop(1),emptyList(),emptyList(),emptyList()){it=="dramma"}!!
        assertEquals("Commedia",series.query.genre)
        assertEquals(VodKind.EPISODE,series.query.kind)
    }

    @Test fun onlyAvailableGroupsContributeWhenGenresAreHidden() {
        val genres=listOf("Dramma")
        val group=VideoCategory("A","Cinema",42,aliases=listOf("alias"))
        val seeds=listOf(movie("1").copy(genres=genres,groups=listOf("alias")))
        val picks=videoPicks(base,seeds,listOf(group),listOf("removed"),emptyList()) {true}!!
        assertEquals("A",picks.query.group)
        assertEquals(group.aliases,picks.query.groupAliases)
        assertNull(videoPicks(base,seeds,emptyList(),listOf("removed"),emptyList()) {true})
        assertEquals("A",videoPicks(base,emptyList(),listOf(group),listOf("A"),emptyList()) {false}?.query?.group)
    }

    @Test fun discoveryAlternatesKindsAfterRemovingPreviouslySeenTitles() {
        val a=movie("a")
        val b=movie("b")
        val c=episode("c","s1")
        val d=episode("d","s2")
        val watched=episode("e","s3")
        val picks=row("picks",a,b,c,d,watched.copy(id="f",series="s3"))
        val rows=arrangeVideoRows(listOf(row("continue",watched),picks,row("rated",a,b),row("all",a,b),row("movies",a,b)),
            emptyList(),emptySet())
        assertEquals(listOf("continue","picks","all","movies"),rows.map {it.key})
        assertEquals(listOf(a,c,b,d),rows[1].page.rows)
        assertEquals(5,rows[1].page.total)
        assertEquals(5,picks.page.rows.size)
        assertTrue(rows[2].page.rows.isEmpty())
        assertEquals(2,rows[2].page.total)
    }

    @Test fun intentionalCollectionsAndLastCatalogEntryRemainAccessible() {
        val items=arrayOf(movie("a"),movie("b"))
        val custom=listOf("saved","rule:Preferiti","group:Fissato").map {row(it,*items)}
        val all=row("all",*items)
        val pending=row("short").copy(loading=true)
        val shortcuts=row("browse").copy(shortcuts=listOf(VideoCategory("A","Cinema",2)))
        val visible=arrangeVideoRows(custom+all+shortcuts+pending,custom.map {it.key},setOf("movies","series"))
        assertEquals(custom.take(2),visible.take(2))
        assertEquals("group:Fissato",visible[2].key)
        assertTrue(visible[2].page.rows.isEmpty())
        assertTrue(visible[3].page.rows.isEmpty())
        assertEquals(2,visible[3].page.total)
        assertEquals(all.query,visible[3].query)
        assertEquals(shortcuts,visible[4])
        assertEquals(pending,visible.last())
    }
}
