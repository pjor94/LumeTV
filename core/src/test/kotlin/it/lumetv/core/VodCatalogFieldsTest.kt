package it.lumetv.core

import org.junit.Assert.*
import org.junit.Test

class VodCatalogFieldsTest {
    private fun item(title:String,attrs:String="",header:String=""):VodMetadata {
        val raw="#EXTM3U $header\n#EXTINF:-1 type=\"movie\" $attrs,$title\nhttps://example.org/file.mp4"
        return VodMetadata.from(PersonalM3uParser.parse(raw).entries.single())
    }

    @Test fun distinguishNumericTitlesAndAmbiguousYears() {
        for(name in listOf("1917","Blade Runner 2049","(1999)","Film (1870)","Film (2019) [2020]"))
            assertNull(name,item(name).year)
        assertEquals(2019,item("1917 [2019]").year)
        assertEquals(2020,item("Titolo","year=\"?\" release-year=\"2020\"").year)
        assertNull(item("Titolo (2018)","year=\"2017\"").year)
        assertNull(item("Titolo","year=\"2017\" release-year=\"2020\"").year)
    }

    @Test fun avoidGlobalIdentifiersAndGuessingTitleNumbers() {
        assertEquals("",item("1080",header="tmdb-id=\"9\"").versionKey)
        assertEquals("",item("1080").quality)
        assertEquals("FHD",item("Titolo 1080p").quality)
        assertEquals("HD",item("Titolo","resolution=\"720\"").quality)
        assertEquals("tmdb:9",item("Titolo","tmdb-id=\"9\"").versionKey)
        assertEquals("imdb:tt1234567",item("Titolo","imdb-id=\"tt1234567\"").versionKey)
        assertEquals("",item("Titolo","imdb-id=\"1234567\"").versionKey)
        val invalid=item("Titolo","rating=\"20\" popularity=\"NaN\" language=\"ITA\"")
        assertNull(invalid.rating)
        assertNull(invalid.popularity)
        assertEquals("it",invalid.language)
    }
}
