package it.lumetv.app.data

import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import org.junit.Assert.*
import org.junit.Test

class LiveMatchingTest {
    private fun tv(name:String,number:Int)=Channel(name,name,number,"","","","","direct","")
    private val reference=listOf(tv("Rai 1",1),tv("Rai 2",2),tv("Rai 3",3),tv("Rai 3 TGR Lazio",815),
        tv("Rai 3 TGR Campania",818),tv("Italia 1",6),tv("Canale 5",5),tv("Leggera",1).copy(kind=MediaKind.RADIO))

    @Test fun qualityUsesExplicitMarketingLabelsOnly() {
        for((tag,height) in mapOf("4K" to 2160,"UHD" to 2160,"Ultra HD" to 2160,
            "Full HD" to 1080,"FHD" to 1080,"1080i" to 1080,"HD" to 720,"720p" to 720,
            "SD" to 576, "576i" to 576,"HDMI" to 0,"720" to 0)){
            assertEquals(tag,height,LiveMatching.quality("Rete ($tag)"))
        }
        assertEquals(0,LiveMatching.quality("Canale sport 1080"))
    }

    @Test fun variantFamiliesKeepEditionDelayAndCountry() {
        assertEquals("rai1",LiveMatching.base("Rai 1 4K HDR10"))
        assertEquals("rai1",LiveMatching.base("Rái1 FHD 50fps HEVC"))
        assertEquals("rai1",LiveMatching.base("Rai 1 [HD] H.264"))
        assertNotEquals(LiveMatching.base("Rete +1"),LiveMatching.base("Rete 1"))
        assertNotEquals(LiveMatching.base("Rai 3 TGR Lazio"),LiveMatching.base("Rai 3 TGR Campania"))
        assertNotEquals(LiveMatching.base("UK: News"),LiveMatching.base("IT: News HD"))
        assertEquals("it",LiveMatching.market("IT: Rai 1 FHD"))
        assertEquals("de",LiveMatching.market("News [DE]"))
        assertEquals("fr",LiveMatching.market("[FR] Info"))
        assertNull(LiveMatching.market("La 7"))
    }

    @Test fun numberingChoosesOneBestVersionAndKeepsUnrelatedChannelsUntouched() {
        val wizard=ItalianNumbering(reference+tv("Rai 1 HD",501))
        wizard.accept("low","Rai 1 HD",7201)
        wizard.accept("best","IT | Rai Uno 4K",5100)
        wizard.accept("other","Rai 1 UHD",4400)
        wizard.accept("foreign","[FR] Rai 2",2)
        wizard.accept("unrelated","Canale 50 HD",50)
        wizard.accept("delay","Canale 5 +1",777)
        wizard.accept("radio","Leggera",null)
        wizard.accept("italia","Italia 1 HD",90)
        wizard.accept("cinque","Canale Cinque SD",null)
        assertEquals(listOf("best","cinque","italia"),wizard.result().map {it.id})
        assertEquals(listOf(1,5,6),wizard.result().map {it.number})
    }

    @Test fun regionalEditionReplacesNationalOnlyWhenAvailable() {
        val wizard=ItalianNumbering(reference,"Rai 3 TGR Lazio")
        wizard.accept("national","Rai 3 HD",855)
        wizard.accept("other","Rai 3 TGR Campania",856)
        assertEquals("national",wizard.result().single {it.number==3}.id)
        wizard.accept("local","Rai 3 Lazio",870)
        wizard.accept("hd","Rai 3 TGR Lazio Full HD",871)
        assertEquals(listOf("hd","other"),wizard.result().map {it.id})
        assertEquals(listOf(3,818),wizard.result().map {it.number})
    }
}
