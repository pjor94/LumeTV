package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import kotlinx.coroutines.runBlocking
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
class LiveEditorCatalogTest {
    private val app:Context get()=RuntimeEnvironment.getApplication()
    private val fixture="""
        #EXTM3U
        #EXTINF:-1 type="live" tvg-chno="10" group-title="Italia",Rai 1 SD
        https://example.org/live/a
        #EXTINF:-1 type="live" tvg-chno="22" group-title="Italia",Rai 1 FHD
        https://example.org/live/b
        #EXTINF:-1 type="live" tvg-chno="12" group-title="Italia",Rai 1 +1
        https://example.org/live/c
        #EXTINF:-1 type="live" tvg-chno="55" group-title="Italia",Rai 2
        https://example.org/live/d
        #EXTINF:-1 radio="true" group-title="Radio",Rai 1 4K
        https://example.org/radio/1
        #EXTINF:-1 type="movie" group-title="Cinema",Rai 1 UHD
        https://example.org/movie/1.mp4
    """.trimIndent().toByteArray()

    @Before fun reset() {
        File(app.filesDir,"personal-playlists").deleteRecursively()
        listOf("live-catalog","live-sorting").forEach {File(app.cacheDir,it).deleteRecursively()}
        listOf("lume","live_channels").forEach {app.getSharedPreferences(it,0).edit().clear().commit()}
    }

    @Test fun numberingReadsOnlyVisibleTelevisionAndNeverWritesToThePlaylist()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val id=repo.save("Canali",repo.prepareFile(fixture))
        val query=PersonalCatalogQuery(source=id,kind=MediaKind.TV)
        val rows=repo.catalog(query).rows
        val reference=listOf(1,2).map {Channel("it$it","Rai $it",it,"","","","","direct","")}
        assertEquals(listOf(22,55),repo.numberingPreview(id,reference,null,emptySet()).map {it.previous})
        ChannelPersonalization.get(app).hide(rows.last())
        val best=rows.single {it.name=="Rai 1 FHD"}
        val result=repo.numberingPreview(id,reference,null,setOf(best.id)).single()
        assertEquals(10,result.previous)
        assertEquals(1,result.number)
        assertEquals(rows,repo.catalog(query.copy(includeHidden=true)).rows)
    }

    @Test fun groupAlternatesRemainReachableAndCanBeSeparated()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val id=repo.save("Canali",repo.prepareFile(fixture))
        val edits=LiveEdits(app)
        val query=PersonalCatalogQuery(source=id,kind=MediaKind.TV,variantKey=LiveMatching.base("Rai 1"))
        val versions=repo.catalog(query).rows
        assertEquals(2,versions.size)
        val low=versions.first()
        val primary=versions.last()
        edits.set(id,low.id,LiveEdit(variant=primary.id,hiddenVariant=true))
        val grouped=query.copy(editsKey=edits.export(id))
        assertEquals(primary.id,repo.catalog(grouped).rows.single().id)
        assertEquals(2,repo.catalog(grouped.copy(includeVariants=true)).rows.size)
        ChannelPersonalization.get(app).hide(primary)
        assertEquals(low.id,repo.catalog(grouped).rows.single().id)
        assertEquals(low.id,repo.catalog(grouped.copy(includeVariants=true)).rows.single().id)
        ChannelPersonalization.get(app).restore(primary.id)
        assertEquals(primary.id,repo.catalog(grouped).rows.single().id)
        edits.reset(id,primary.id)
        assertEquals(versions,repo.catalog(query.copy(editsKey=edits.export(id))).rows)
    }
}
