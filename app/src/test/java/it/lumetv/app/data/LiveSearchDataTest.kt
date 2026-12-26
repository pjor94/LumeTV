package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.MediaKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class LiveSearchDataTest {
    private val app:Context get()=RuntimeEnvironment.getApplication()
    private val now=1_900_000_000_000L
    private val sample="""
        #EXTM3U
        #EXTINF:-1 type="live" tvg-chno="1" group-title="Italia Sport",Rai 1
        https://media.example/live/rai
        #EXTINF:-1 type="live" tvg-chno="2" group-title="Nord",Tele 01
        https://media.example/live/tele
        #EXTINF:-1 radio="true" tvg-chno="1",Rai Radio 1
        https://media.example/radio/rai
        #EXTINF:-1 type="movie",Rai 1 video
        https://media.example/movie/film.mp4
    """.trimIndent().toByteArray()

    @Test fun exactNumberAndOptionalTextStayIndependent()=runBlocking {
        val repo=ChannelRepository(app,HttpClient())
        val source=repo.personal.save("Dirette",repo.personal.prepareFile(sample))
        suspend fun results(text:String,exact:Boolean)=repo.liveChannelMatches(source,null,text,exact,0,20).rows
        assertEquals(listOf("Rai 1"),results("01",true).map { it.name })
        assertEquals(listOf("Rai 1","Tele 01"),results("01",false).map { it.name })
        assertEquals("Rai 1",results("rai1",false).single().name)
        val edited=results("01",true).single()
        repo.live.edits.set(source,edited.id,LiveEdit(name="Rete Italia",number=88))
        assertEquals(listOf("Rete Italia"),results("088",true).map { it.name })
        assertEquals(emptyList<String>(),results("01",true).map { it.name })
        repo.personalization.hide(edited)
        assertTrue(results("88",true).isEmpty())
    }

    @Test fun removingFiltersIsLocalAndNeverShowsHiddenChannelsOrOtherSections()=runBlocking {
        val repo=ChannelRepository(app,HttpClient())
        val source=repo.personal.save("Dirette",repo.personal.prepareFile(sample))
        val query=PersonalCatalogQuery(source=source,kind=MediaKind.TV)
        val rows=repo.catalog(query).rows
        repo.live.setFilters(source,720,"IT")
        assertTrue(repo.liveChannelMatches(source,null,"01",true,0,5).rows.isEmpty())
        fun request(ignore:Boolean)=repo.live.searchRequest(query,ignore)
        assertNull(request(true).market)
        assertEquals("IT",request(false).market)
        val match=repo.liveChannelMatches(source,null,"01",true,0,5,ignoreFilters=true)
        assertEquals("Rai 1",match.rows.single().name)
        repo.personalization.hide(rows.first())
        assertTrue(repo.liveChannelMatches(source,null,"01",true,0,5,ignoreFilters=true).rows.isEmpty())
        assertEquals(720,repo.live.quality(source))
    }

    @Test fun firstLivePageIsInvalidatedOnPersonalizationEditsOrReplacement()=runBlocking {
        val repo=ChannelRepository(app,HttpClient())
        val source=repo.personal.save("Dirette",repo.personal.prepareFile(sample))
        fun query()=repo.live.query(PersonalCatalogQuery(source=source,kind=MediaKind.TV))
        val original=query()
        val rows=repo.firstLivePage(original).rows
        val another=ChannelRepository(app,HttpClient())
        assertEquals(rows,another.takeFirstLive(original)?.first)
        repo.live.edits.set(source,rows.first().id,LiveEdit(name="Nuovo"))
        assertNull(another.takeFirstLive(original))
        assertEquals("Nuovo",repo.firstLivePage(query()).rows.first().name)
        repo.personalization.hide(rows.first())
        assertNull(another.takeFirstLive(query()))
        assertEquals("Tele 01",repo.firstLivePage(query()).rows.single().name)
        repo.personal.prepareFile(sample).use {repo.personal.save("Dirette",it,replacing=source)}
        assertNull(another.takeFirstLive(query()))
    }

    @Test fun temporaryOverrideFollowsZappingInTheSelectedListAndOnlyThatSession()=runBlocking {
        val repo=ChannelRepository(app,HttpClient())
        val fixture=String(sample).replace("Nord","Italia Sport").toByteArray()
        val source=repo.personal.save("Dirette",repo.personal.prepareFile(fixture))
        val selected=repo.catalog(PersonalCatalogQuery(source=source,kind=MediaKind.TV)).rows
        val group="Italia Sport"
        repo.live.setFilters(source,720,null)
        repo.live.setGroup("builtin","Origine")
        repo.live.selectGroupForZap(source,group,ignoreFilters=true)
        val picker=ChannelRepository(app,HttpClient())
        val q=PersonalCatalogQuery(source=source,group=group,kind=MediaKind.TV)
        assertNull(picker.live.zapQuery(q).quality)
        assertEquals(720,picker.live.query(q).quality)
        assertEquals(selected[1].id,picker.nextChannel(selected,selected[0].id,1)?.id)
        assertEquals(selected[0].id,picker.nextChannel(selected,selected[1].id,-1)?.id)
        assertEquals(group,picker.live.activeZapGroup(source))
        assertEquals("Origine",picker.live.group("builtin"))
        repo.live.selectGroupForZap(source,group)
        assertEquals(720,picker.live.zapQuery(q).quality)
    }

    @Test fun correctionsAreLocalBoundedAndNeverReplaceAnExactMatch() {
        assertEquals(listOf("Rai 1"),liveSuggestions("Raii1",sequenceOf("Rai 1","rai 1","Video","Raii1")))
        assertEquals(listOf("Sport"),liveSuggestions("Sprot",sequenceOf("Sport","Sporadic")))
        assertTrue(liveSuggestions("01",sequenceOf("001")).isEmpty())
        assertNull(liveNumber("1+"))
        assertNull(liveNumber("1000000"))
        assertEquals(1,liveNumber("00001"))
    }

    @Test fun currentAndNextAreTimeAware() {
        val current=Programme("In corso",now-900_000,now+900_000)
        val later=Programme("Inizio",now+900_000,now+1_000_000)
        val old=Programme("Scaduto",now-1_000_000,now)
        val early=Programme("Più tardi",now+1_000_000,now+1_100_000)
        val rows=listOf(early,old,later,current)
        assertEquals(current,LiveTimeFilter.NOW.pick(rows,now))
        assertEquals(current,LiveTimeFilter.JUST_STARTED.pick(rows,now))
        assertNull(LiveTimeFilter.JUST_STARTED.pick(rows,now+1))
        assertEquals(later,LiveTimeFilter.NEXT.pick(rows,now))
        assertEquals(later,LiveTimeFilter.STARTING_SOON.pick(rows,now))
        assertNull(LiveTimeFilter.STARTING_SOON.pick(rows,now-1))
    }

    @Test fun shiftedGuideDoesNotLeakHiddenChannelsAndSupportsEditedGroupsAndPagination()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val source=repo.save("Dirette",repo.prepareFile(sample))
        val q=PersonalCatalogQuery(source=source,kind=MediaKind.TV)
        val rows=repo.catalog(q).rows
        val guide=PersonalGuideStore(File(app.filesDir,"personal-guides"))
        assertTrue(repo.liveSchedule(q,"",now,LiveTimeFilter.NOW,false).rows.isEmpty())
        guide.feeds(source)
        SQLiteDatabase.openDatabase(guide.file(source).path,null,SQLiteDatabase.OPEN_READWRITE).use { db->
            for((i,channel) in rows.withIndex()) {
                val shift=if(i==1)60_000L else 0L
                db.execSQL("INSERT INTO bindings VALUES(?,0,?,?)",arrayOf<Any?>(channel.id,"c$i",shift))
                fun item(name:String,start:Long,end:Long) {
                    db.execSQL("INSERT INTO programmes VALUES(0,?,?,?,?,?,'','')",
                        arrayOf<Any?>("c$i","$i$name",now+start-shift,now+end-shift,name))
                }
                item("Calcio in diretta",if(i==0)-900_000L else -901_000L,if(i==0)900_000L else 901_000L)
                item("News",if(i==0)900_000L else 901_000L,1_000_000L)
                item("Più tardi",1_000_000L,2_000_000L)
            }
        }
        suspend fun search(time:LiveTimeFilter,text:String="",group:String?=null)=
            repo.liveSchedule(q.copy(group=group),text,now,time,false).rows
        assertEquals(2,search(LiveTimeFilter.NOW,"Diretta CALCIO").size)
        assertEquals(rows[0].id,search(LiveTimeFilter.JUST_STARTED).single().channel.id)
        assertEquals(rows[0].id,search(LiveTimeFilter.STARTING_SOON).single().channel.id)
        assertEquals(now+901_000L,search(LiveTimeFilter.NEXT,"News","Nord").single().start)
        assertTrue(search(LiveTimeFilter.NEXT,"Più tardi").isEmpty())
        val first=repo.liveSchedule(q.copy(limit=1),"",now,LiveTimeFilter.NOW,false)
        assertTrue(first.more)
        assertNull(first.total)
        val second=repo.liveSchedule(q.copy(limit=1,offset=1),"",now,LiveTimeFilter.NOW,true)
        assertFalse(second.more)
        assertEquals(2,second.total)
        assertNotEquals(first.rows.single().channel.id,second.rows.single().channel.id)

        val edits=LiveEdits(app)
        edits.renameGroup(source,"Nord","Locali")
        edits.group(source,"Mie")
        edits.set(source,rows[1].id,LiveEdit(name="Rete Nord",number=99,groups=setOf("Mie")))
        assertEquals("Rete Nord",search(LiveTimeFilter.NOW,group="Locali").single().channel.name)
        assertEquals(99,search(LiveTimeFilter.NOW,group="Mie").single().channel.displayNumber)
        assertTrue(repo.liveSchedule(q.copy(quality=720),"",now,LiveTimeFilter.NOW,false).rows.isEmpty())
        assertEquals(2,repo.liveSchedule(q.copy(quality=0),"",now,LiveTimeFilter.NOW,false).rows.size)
        val alternative=LiveEdit(hiddenVariant=true,variant=rows[1].id)
        edits.set(source,rows[0].id,alternative)
        assertEquals(rows[1].id,search(LiveTimeFilter.NOW).single().channel.id)
        ChannelPersonalization.get(app).hide(rows[1])
        for(time in listOf(LiveTimeFilter.NOW,LiveTimeFilter.NEXT))
            assertEquals(rows[0].id,search(time).single().channel.id)
        assertTrue(search(LiveTimeFilter.NOW,group="Mie").isEmpty())
        edits.set(source,rows[0].id,LiveEdit(hiddenVariant=true))
        assertTrue(search(LiveTimeFilter.NOW).isEmpty())
    }
}
