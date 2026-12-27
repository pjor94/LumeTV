package it.lumetv.app.ui

import org.junit.Assert.*
import org.junit.Test

class VideoCorrectionTest {
    @Test fun eitherEndIsEnoughEvenWithAnInitialMistype() {
        for(typo in listOf("Xnterstellar","nIterstellar","Interstelar","Interstellra")) {
            val probes=VideoPhrase.probes(typo)
            assertTrue(probes.size in 1..2)
            assertTrue(probes.any {"interstellar".contains(it)})
            assertEquals("Interstellar",VideoPhrase.correction(typo,listOf("Stella","Interstellar")))
        }
        assertEquals("Alfa",VideoPhrase.correction("lAfa",listOf("Alfa")))
    }

    @Test fun noProbesForShortNumericOrEpisodeSearches() {
        for(value in listOf("a","ab","ABC","1917","Orbita S02E03","orbita 2x3","a".repeat(71)))
            assertTrue(VideoPhrase.probes(value).isEmpty())
    }
}
