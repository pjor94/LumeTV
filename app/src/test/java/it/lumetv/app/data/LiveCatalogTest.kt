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
        app.getSharedPreferences("live_channels",0).edit().clear().commit()
    }
    private suspend fun seed(repo:PersonalPlaylistRepository)=PersonalCatalogQuery(
        source=repo.save("Canali",repo.prepareFile(fixture)),kind=MediaKind.TV)

    @Test fun normalizedSearchRespectsRelevanceFavoritesAndMediaBoundaries()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        suspend fun names(text:String)=repo.catalog(q.copy(text=text)).rows.map {it.name}
        assertEquals(listOf("Rai 1"),names("Rai1"))
        assertEquals(listOf("Rai 1"),names("01"))
        assertEquals(listOf("Rai 1","Tele 01"),repo.catalog(q.copy(text="01",exactNumeric=false)).rows.map {it.name})
        assertEquals(listOf("Fàro Sport"),names("sport FARO"))
        assertEquals(listOf("Sport","Sport locale","Fàro Sport"),names("Sport"))
        assertEquals(2,repo.catalog(q.copy(number=2)).total)
        assertEquals(1,repo.catalog(q.copy(kind=MediaKind.RADIO)).total)
        assertEquals(1,repo.catalog(q.copy(content=PlaylistContentKind.VOD)).total)
        val favorites=repo.catalog(q).rows.map {it.id}.toSet()
        assertEquals(listOf("Rai 1"),repo.catalog(q.copy(ids=favorites,
            favoriteOrder=true,text="01")).rows.map {it.name})
        assertEquals(listOf("Rai 1"),repo.catalog(q.copy(ids=favorites,favoriteOrder=true,text="rai1")).rows.map {it.name})
    }

    @Test fun searchPreviewsKeepExactBeforePrefixesAndNeverCacheLowerBounds()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        val source=requireNotNull(q.source)
        val query=q.copy(text="Sport",limit=2,boundedSearch=true)
        assertEquals(listOf("Sport","Sport locale"),repo.catalog(query).rows.map {it.name})
        assertEquals(2,repo.catalog(query).total)
        assertEquals(3,repo.catalog(query.copy(boundedSearch=false)).total)
        assertEquals("Sport locale",repo.catalog(query.copy(offset=1,limit=1)).rows.single().name)
        assertEquals("Fàro Sport",repo.catalog(query.copy(offset=2)).rows.single().name)
        assertEquals("Fàro Sport",repo.catalog(query.copy(text="sport faro")).rows.single().name)
        val all=repo.catalog(q).rows
        val edits=LiveEdits(app)
        edits.set(source,all[2].id,LiveEdit(name="Altra emittente"))
        edits.set(source,all[4].id,LiveEdit(name="Sport"))
        assertEquals(listOf(all[4].id,all[1].id),repo.catalog(query).rows.map {it.id})
        layout.hide(all[4])
        assertEquals(listOf(all[1].id,all[0].id),repo.catalog(query).rows.map {it.id})
        assertEquals(2,repo.catalog(query.copy(boundedSearch=false)).total)
    }

    @Test fun latePrefixesOutrankCommonSubstringsAcrossMixedQualityIndexBatches()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val sample=buildString {
            appendLine("#EXTM3U")
            for(n in 1..1100) {
                val type=if(n%10==0)"movie" else "live"
                val title=when(n) {
                    1099 -> "Locale HD"
                    1098 -> "Locale"
                    else -> "Rete locale $n"
                }
                appendLine("#EXTINF:-1 type=\"$type\",$title")
                appendLine("https://example.org/$type/$n")
            }
        }
        val source=repo.save("Canali",repo.prepareFile(sample.toByteArray()))
        val q=PersonalCatalogQuery(source=source,kind=MediaKind.TV,limit=4)
        val search=q.copy(text="Locale",boundedSearch=true)
        assertEquals(listOf("Locale","Locale HD","Rete locale 1","Rete locale 2"),repo.catalog(search).rows.map {it.name})
        assertEquals(listOf("Rete locale 1","Rete locale 2","Rete locale 3","Rete locale 4"),
            repo.catalog(search.copy(text="ocal")).rows.map {it.name})
        assertEquals("Locale HD",repo.catalog(q.copy(quality=720)).rows.single().name)
        assertEquals(990,repo.catalog(q.copy(order=LiveOrder.QUALITY)).total)
    }

    @Test fun deepJumpsAccountForHiddenMovesAndRefreshThePageBoundary()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        val source=requireNotNull(q.source)
        val rows=repo.catalog(q).rows
        val edits=LiveEdits(app)
        edits.move(source,rows.last().id,2)
        edits.move(source,rows[2].id,1)
        layout.hide(rows[2])
        layout.hide(rows[3])
        val custom=q.copy(order=LiveOrder.CUSTOM)
        val expected=listOf(rows[0],rows[1],rows[4])
        assertEquals(expected.last(),repo.catalog(custom.copy(offset=2,limit=1)).rows.single())
        assertEquals(expected,repo.catalog(custom).rows)
        assertEquals(3,repo.catalog(q).total)
        assertEquals(rows[4],repo.catalog(q.copy(offset=2)).rows.single())
        layout.restore(rows[3].id)
        val visible=listOf(rows[0],rows[1],rows[4],rows[3])
        assertEquals(rows[3],repo.catalog(custom.copy(offset=3)).rows.single())
        assertEquals(visible.take(3),repo.catalog(custom.copy(limit=3)).rows)
        assertEquals(rows[3],repo.catalog(custom.copy(offset=3)).rows.single())
        for((i,row) in visible.withIndex()) {
            assertEquals(i,repo.catalogPosition(row,query=custom))
            assertEquals(visible[(i+1)%visible.size],repo.next(row,1,query=custom))
            assertEquals(visible[(i+visible.size-1)%visible.size],repo.next(row,-1,query=custom))
        }
        val (indexes,moves)=repo.liveMovePositions(rows+rows.first().copy(id="removed"),q)
        assertEquals(visible.withIndex().associate { it.value.id to it.index },indexes)
        assertEquals(mapOf(rows[4].id to 3),moves)
        edits.move(source,rows[3].id,1,group="Sport")
        val group=custom.copy(group="Sport")
        val (inGroup,groupMoves)=repo.liveMovePositions(rows,group)
        assertEquals(repo.catalog(group).rows.withIndex().associate {it.value.id to it.index},inGroup)
        assertEquals(mapOf(rows[3].id to 1),groupMoves)
        assertFalse(rows[4].id in inGroup)
    }

    @Test fun newestPagesAndBothZapDirectionsWorkAcrossStampAndLegacyBoundaries()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        val source=requireNotNull(q.source)
        val extra=(6..9).joinToString("") {
            "\n#EXTINF:-1 type=\"live\" group-title=\"Sport\",Nuovo $it\nhttps://example.org/live/new$it"
        }
        repo.save("Canali",repo.prepareFile(fixture+extra.toByteArray()),source)
        val path=File(directory,"$source.sqlite")
        SQLiteDatabase.openDatabase(path.path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
            db.execSQL("UPDATE live_added SET stamp=CASE WHEN rid=(SELECT rowid FROM records WHERE name='Nuovo 8') THEN 20 ELSE 10 END")
        }
        val all=repo.catalog(q).rows
        layout.hide(all.last())
        suspend fun verify() {
            val request=q.copy(order=LiveOrder.NEWEST,group="Sport")
            val expected=listOf(all[7],all[5],all[6])+all.take(4)
            assertEquals(expected,repo.catalog(request).rows)
            assertEquals(expected.drop(2).take(2),repo.catalog(request.copy(offset=2,limit=2)).rows)
            expected.forEachIndexed {i,row->
                assertEquals(row,repo.catalog(request.copy(offset=i,limit=1)).rows.single())
                assertEquals(i,repo.catalogPosition(row,query=request))
                assertEquals(expected[(i+1)%expected.size],repo.next(row,1,query=request))
                assertEquals(expected[(i+expected.size-1)%expected.size],repo.next(row,-1,query=request))
            }
        }
        verify()
        SQLiteDatabase.openDatabase(path.path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
            db.execSQL("ALTER TABLE live_added RENAME TO old_added")
            db.execSQL("CREATE TABLE live_added(rid INTEGER PRIMARY KEY,stamp INTEGER NOT NULL)")
            db.execSQL("INSERT INTO live_added SELECT rid,stamp FROM old_added")
            db.execSQL("DROP TABLE old_added")
            db.execSQL("CREATE INDEX live_added_stamp ON live_added(stamp DESC,rid)")
        }
        verify()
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
        val edits=LivePreferences(app).edits
        edits.set(source,original.last().id,LiveEdit(name="AAA TV",number=99))
        val alphabetical=q.copy(order=LiveOrder.AZ)
        assertEquals("AAA TV",reopened.catalog(alphabetical).rows.first().name)
        val labels=File(app.cacheDir,"live-sorting/$source-labels.sqlite")
        assertTrue(labels.delete())
        assertEquals("AAA TV",reopened.catalog(alphabetical).rows.first().name)
        assertEquals("AAA TV",reopened.catalog(q.copy(number=99)).rows.single().name)
        reopened.delete(source)
        assertFalse(cached.exists())
        assertFalse(labels.exists())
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
    @Test fun customMovesAndEditedNumbersStayInSyncAfterRefreshAndRestore()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        val source=requireNotNull(q.source)
        val live=LivePreferences(app)
        val edits=live.edits
        val rows=repo.catalog(q).rows
        val ids=rows.map { it.id }
        edits.move(source,ids[4],2)
        edits.move(source,ids[2],1,previous=4)
        edits.set(source,ids[3],LiveEdit(name="Nuovo undici",number=11))
        edits.set(source,ids[1],LiveEdit(name="Calcio",number=1))
        assertEquals(LiveOrder.CUSTOM,live.order(source))
        val expected=listOf(ids[2],ids[0],ids[4],ids[1],ids[3])
        val sample=repo.catalog(live.query(q))
        assertEquals(expected,sample.rows.map { it.id })
        assertEquals("Calcio",repo.catalog(q.copy(number=1)).rows.first().name)
        assertEquals("Calcio",repo.catalog(q.copy(text="01")).rows.first().name)
        assertEquals("Nuovo undici",repo.catalog(q.copy(text="11")).rows.single().name)
        assertEquals("Nuovo undici",repo.catalog(q.copy(text="undici nuovo")).rows.single().name)
        assertEquals(1,repo.catalog(q.copy(number=2)).total)
        for(order in listOf(LiveOrder.CUSTOM,LiveOrder.NUMBER,LiveOrder.AZ,LiveOrder.ZA,LiveOrder.QUALITY)) {
            val query=live.query(q).copy(order=order)
            val all=repo.catalog(query).rows
            all.forEachIndexed { index,c ->
                assertEquals(c,repo.catalog(query.copy(offset=index,limit=1)).rows.single())
                assertEquals(index,repo.catalogPosition(c,query=query))
                assertEquals(all[(index+1)%5],repo.next(c,1,query=query))
                assertEquals(all[(index+4)%5],repo.next(c,-1,query=query))
            }
        }
        val value=edits.export(source)
        edits.reset(source)
        assertEquals(rows,repo.catalog(live.query(q)).rows)
        edits.restore(source,value)
        live.setOrder(source,LiveOrder.CUSTOM)
        assertEquals(expected,repo.catalog(live.query(q)).rows.map {it.id})
        val extra="\n#EXTINF:-1 type=\"live\" group-title=\"Sport\",Nuovo canale\nhttps://example.org/live/new"
        repo.save("Canali",repo.prepareFile(fixture+extra.toByteArray()),source)
        val reopened=PersonalPlaylistRepository(app)
        assertEquals(expected,reopened.catalog(live.query(q)).rows.take(5).map {it.id})
        assertEquals("Calcio",reopened.catalog(q.copy(number=1)).rows.first().name)
        val recent=q.copy(order=LiveOrder.NEWEST)
        val added=reopened.catalog(recent).rows
        assertEquals("Nuovo canale",added.first().name)
        assertEquals(added.last(),reopened.next(added.first(),-1,query=recent))
        assertEquals(0,reopened.catalogPosition(added.first(),query=recent))
        assertEquals("Radio Sport",repo.catalog(q.copy(kind=MediaKind.RADIO)).rows.single().name)
        assertEquals("Film Sport",repo.catalog(q.copy(content=PlaylistContentKind.VOD)).rows.single().name)
    }

    @Test fun mergedAndPersonalGroupsRespectRenamesZappingVisibilityAndGroupOrder()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val q=seed(repo)
        val source=requireNotNull(q.source)
        val live=LivePreferences(app)
        val edits=live.edits
        val rows=repo.catalog(q).rows
        edits.group(source,"Miei")
        edits.set(source,rows.last().id,LiveEdit(groups=setOf("Miei")))
        edits.group(source,"Tutti insieme",setOf("Sport","Città"))
        edits.renameGroup(source,"Sport","Sport Italia")
        assertEquals(5,repo.catalog(q.copy(group="Tutti insieme")).total)
        assertEquals(4,repo.catalog(q.copy(group="Sport Italia")).total)
        assertEquals("Miei",repo.catalog(q.copy(group="Miei")).rows.single().groups.last())
        assertEquals(listOf("Sport Italia" to 4),repo.liveGroups(q.copy(text="Italia Sport")).first)
        assertEquals(listOf("Tutti insieme" to 5),repo.liveGroups(q.copy(text="insieme")).first)
        edits.renameGroup(source,"Miei","Soliti")
        edits.setGroupOrder(source,"Sport Italia",LiveOrder.NUMBER)
        val group=live.query(q.copy(group="Sport Italia"))
        assertEquals(LiveOrder.ORIGINAL,live.order(source))
        assertEquals(LiveOrder.NUMBER,group.order)
        live.selectGroupForZap(source,"Sport Italia")
        assertEquals("Sport Italia",live.validateZap(rows.first()))
        assertEquals(rows.last().id,repo.catalog(q.copy(group="Soliti")).rows.single().id)
        edits.move(source,rows[2].id,1,"Sport Italia")
        val ordered=live.query(group)
        assertEquals(rows[2].id,repo.catalog(ordered).rows.first().id)
        assertEquals(rows[0].id,repo.next(rows[2],1,query=ordered)?.id)
        layout.hide(rows[0])
        assertEquals(4,repo.liveGroups(q.copy(text="insieme")).first.single().second)
        edits.removeGroup(source,"Soliti")
        assertTrue(repo.liveGroups(q.copy(text="Soliti")).first.isEmpty())
    }

    @Test fun variantsFiltersAndNaturalOrderingDoNotChangePlaylistRows()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val data="""
            #EXTM3U
            #EXTINF:-1 type="live" group-title="Gruppo 10",IT | Sport 10 HD
            https://example.org/live/n1
            #EXTINF:-1 type="live" group-title="Gruppo 2",IT | Sport 2 HD
            https://example.org/live/n2
            #EXTINF:-1 type="live" group-title="Gruppo 2",IT | Sport 2 4K
            https://example.org/live/n3
            #EXTINF:-1 type="live" group-title="Gruppo 1",FR | Cinéma
            https://example.org/live/n4
        """.trimIndent().toByteArray()
        val source=repo.save("Canali",repo.prepareFile(data))
        val q=PersonalCatalogQuery(source=source,kind=MediaKind.TV)
        val rows=repo.catalog(q).rows
        val live=LivePreferences(app)
        assertEquals(listOf("Gruppo 1","Gruppo 2","Gruppo 10"),repo.groups(q).first)
        assertEquals(rows[2],repo.catalog(q.copy(order=LiveOrder.QUALITY)).rows.first())
        assertEquals(rows[1],repo.catalog(q.copy(order=LiveOrder.AZ,quality=720)).rows.first())
        assertEquals(rows[0],repo.catalog(q.copy(order=LiveOrder.ZA,quality=720)).rows.first())
        val variants=q.copy(variantKey=LiveMatching.base(rows[1].name))
        assertEquals(2,repo.catalog(variants).total)
        live.edits.set(source,rows[1].id,LiveEdit(hiddenVariant=true,variant=rows[2].id))
        assertEquals(3,repo.catalog(q).total)
        assertEquals(1,repo.catalog(variants).total)
        assertEquals(2,repo.catalog(variants.copy(includeVariants=true)).total)
        layout.hide(rows[2])
        assertEquals(rows[1],repo.catalog(variants).rows.single())
        assertEquals(1,repo.liveGroups(q.copy(text="Gruppo 2")).first.single().second)
        layout.restore(rows[2].id)
        assertEquals(rows[2],repo.catalog(variants).rows.single())
        live.setFilters(source,720,"it")
        assertEquals(listOf(rows[0]),repo.catalog(live.query(q)).rows)
        assertEquals(rows[0],repo.next(rows[0],1,query=live.query(q)))
        live.setFilters(source,null,"fr")
        assertEquals(listOf(rows[3]),repo.catalog(live.query(q)).rows)
        live.edits.reset(source)
        assertEquals(rows,repo.catalog(live.query(q)).rows)
    }
}
