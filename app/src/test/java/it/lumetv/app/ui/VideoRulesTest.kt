package it.lumetv.app.ui

import android.content.Context
import it.lumetv.app.data.*
import it.lumetv.core.VodKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class VideoRulesTest {
    private val prefs get()=RuntimeEnvironment.getApplication().getSharedPreferences("video-rules-test",Context.MODE_PRIVATE)
    @Test fun savedRulesKeepTheCompleteSelectionWithoutResults() {
        val q=VideoQuery(source="a",group="group",kind=VodKind.MOVIE,shelf=VideoShelf.SAVED,order=VideoOrder.YEAR_DESC,
            genre="Commedia",groupAliases=listOf("VOD","Film"),yearFrom=2020,maxMinutes=90,quality="4K",language="it",
            minRating=7.5,watchState=VideoWatchState.UNWATCHED,person="Regista",personId=50,tmdbIds=listOf(1,2),details=false)
        VideoRules.save(prefs,listOf(VideoRule("Stasera",q)))
        val rule=VideoRules.collections(prefs).single()
        assertEquals("Stasera",rule.name)
        assertEquals(q,rule.query)
        assertFalse(rule.query.isHome)
        assertTrue(rule.query.isScoped)
        assertEquals(VideoShelf.SAVED,rule.query.changeType(VodKind.EPISODE).shelf)
        assertEquals(VodKind.MOVIE,rule.query.toggleSaved().kind)
        assertEquals(VideoShelf.ALL,rule.query.toggleSaved().shelf)
        assertFalse(VideoQuery(yearFrom=2020).isHome)
        assertFalse(VideoQuery(hiddenOnly=true).isHome)
        assertEquals(VideoQuery(details=false),rule.query.allVideos())
    }
    @Test fun orderIsScopedAndSearchHistoryIsBounded() {
        val films=VideoQuery(kind=VodKind.MOVIE,order=VideoOrder.YEAR_ASC)
        VideoRules.rememberOrder(prefs,films)
        assertEquals(films,VideoRules.preferred(prefs,VideoQuery(kind=VodKind.MOVIE)))
        val saved=VideoQuery(kind=VodKind.MOVIE,shelf=VideoShelf.SAVED)
        assertEquals(saved,VideoRules.preferred(prefs,saved))
        val text=VideoQuery(kind=VodKind.MOVIE,text="Titolo")
        assertEquals(text,VideoRules.preferred(prefs,text))
        repeat(13){VideoRules.remember(prefs,"Titolo $it")}
        VideoRules.remember(prefs,"Titolo 7")
        assertEquals("Titolo 7",VideoRules.history(prefs).first())
        assertEquals(10,VideoRules.history(prefs).distinct().size)
        VideoRules.clearHistory(prefs)
        assertTrue(VideoRules.history(prefs).isEmpty())
    }
    @Test fun phrasesNeverTurnNumberedTitlesIntoFilters() {
        fun phrase(text:String)=VideoPhrase.parse(VideoQuery(text=text))
        for(text in listOf("1917","Blade Runner 2049","2001 Odissea nello spazio","Orbita 2x1","Film 100%_ 27"))assertNull(phrase(text))
        assertEquals("Azione",phrase("azione 2025")?.genre)
        assertEquals(2025,phrase("azione 2025")?.yearFrom)
        assertEquals(1999,phrase("commedie anni 90")?.yearTo)
        assertEquals(120,phrase("film sotto 2 ore")?.maxMinutes)
        assertEquals(VideoWatchState.UNWATCHED,phrase("fantascienza non visti")?.watchState)
        assertEquals("Anna Rossi",phrase("film con Anna Rossi")?.person)
        assertEquals("Interstellar",VideoPhrase.correction("Interstelar",listOf("Intervista","Interstellar")))
        assertNull(VideoPhrase.correction("1917",listOf("1918")))
    }
    @Test fun previewDoesNotRemoveResultsFromFullCatalog() {
        val q=VideoQuery()
        val a=VideoItem("1","source","Uno",VodKind.MOVIE)
        val b=VideoItem("2","source","Due",VodKind.MOVIE)
        val saved=VideoShelfRow("saved","Salvati",q,VideoPage(listOf(a),1))
        val all=VideoShelfRow("all","Tutti",q,VideoPage(listOf(a,b),2))
        val rows=arrangeVideoRows(listOf(all,saved),listOf("saved","all"),emptySet())
        assertEquals(listOf(a),rows.first().page.rows)
        assertEquals(listOf(b),rows.last().page.rows)
        assertEquals(2,rows.last().page.total)
        assertEquals(2,all.page.rows.size)
        assertEquals(listOf(all),arrangeVideoRows(listOf(saved,all),emptyList(),setOf("saved")))
    }
}
