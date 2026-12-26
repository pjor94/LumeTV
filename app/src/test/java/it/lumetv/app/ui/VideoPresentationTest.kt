package it.lumetv.app.ui

import it.lumetv.app.data.VideoItem
import it.lumetv.core.VodKind
import org.junit.Assert.*
import org.junit.Test

class VideoPresentationTest {
    private val episode=VideoItem("e","s","Orbita S02E03",VodKind.EPISODE,season=2,episode=3,seriesId="orbita")

    @Test fun `following the show never selects the episode action`() {
        val followed=episode.copy(seriesSaved=true)
        assertEquals("Salva episodio",followed.savePresentation(true).label)
        assertFalse(followed.savePresentation(false).active)
        assertEquals("Rimuovi episodio",episode.copy(episodeSaved=true).savePresentation(false).label)
        val series=followed.copy(series="orbita",seriesTitle="Orbita")
        assertEquals("Serie seguita",series.savePresentation(false).label)
        assertEquals("Segui serie",series.copy(seriesSaved=false,episodeSaved=true).savePresentation(true).label)
    }

    @Test fun `navigation number replaces only a verified redundant code`() {
        assertEquals("S2 E3 · Orbita",episode.episodeHeading())
        assertEquals("S2 E3 · Il viaggio",episode.copy(title="2x03 - Il viaggio").episodeHeading())
        assertEquals("S2 E3 · Vedi anche S01E07",episode.copy(title="Vedi anche S01E07").episodeHeading())
        assertEquals(episode.title,episode.copy(season=null).episodeHeading())
    }

    @Test fun `edition labels describe the source and distinguish retry from selection`() {
        val film=VideoItem("m","s","Orizzonte",VodKind.MOVIE,quality="4K",language="ITA",versions=3,year=2020)
        assertEquals("3 versioni",film.posterBadge())
        assertEquals("Selezionata · Cinema · 4K · ITA · 2020",VideoVersions.versionLabel(film,"Cinema",true,false))
        assertEquals("Riprova · Cinema · 4K · ITA · 2020",VideoVersions.versionLabel(film,"Cinema",true,true))
        assertEquals("Cinema · 4K · ITA · 2020",VideoVersions.versionLabel(film,"Cinema",false,true))
        assertEquals("★ 8,5",film.copy(versions=1,quality="",rating=8.5).posterBadge())
    }
}
