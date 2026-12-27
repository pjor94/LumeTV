package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.MediaKind
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class LiveGuideIndexTest {
    private val context:Context get()=RuntimeEnvironment.getApplication()
    private val directory get()=File(context.filesDir,"personal-playlists")
    private val now=System.currentTimeMillis()
    private fun date(time:Long)=DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(time))

    @Test fun legacyAndNewSourcesDistinguishAbsentAndPerEntryFeeds()=runTest {
        val repo=PersonalPlaylistRepository(context)
        val store=PersonalPlaylistStore(directory)
        for (explicit in listOf(false,true)) {
            val url="https://media.example/schedule.xml"
            val attributes=if (explicit) "url-tvg=\"$url\"" else ""
            val text="#EXTM3U\n#EXTINF:-1 type=\"live\" $attributes,Uno\nhttps://media.example/1\n#EXTINF:-1 type=\"live\",Due\nhttps://media.example/2"
            val id=repo.save("Canali $explicit",repo.prepareFile(text.toByteArray()))
            val expected=if(explicit)listOf(url) else emptyList()
            repeat(3) { pass ->
                if(pass>0)SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READWRITE).use { db->
                    db.execSQL("DROP TABLE entry_guides")
                    if(pass==2) {
                        // Mixed snapshots may contain previously packed rows classified as live.
                        val json=db.rawQuery("SELECT payload FROM records WHERE name='Uno'",null).use { cursor->
                            assertTrue(cursor.moveToFirst())
                            PlaylistPayload.read(cursor,0)
                        }
                        db.execSQL("UPDATE records SET payload=? WHERE name='Uno'",arrayOf(PlaylistPayload.encode(json)))
                    }
                }
                assertEquals(expected,repo.guideInputs(id).flatMap {it.urls})
                SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READONLY).use { db->
                    db.rawQuery("SELECT count(*) FROM entry_guides",null).use { c->assertTrue(c.moveToFirst());assertEquals(expected.size,c.getInt(0)) }
                }
            }
        }
    }

    @Test fun largeSourcesStreamNamesAndExactIdsWithVisibleSearchScope()=runTest {
        MockWebServer().use { server->
            server.start()
            val repo=PersonalPlaylistRepository.get(context)
            val m3u=buildString {
                appendLine("#EXTM3U url-tvg=\"${server.url("/tv.xml")}\"")
                for(i in 1..4200) {
                    appendLine("#EXTINF:-1 type=\"live\" tvg-id=\"id$i\" group-title=\"G${i%2}\",Emittente $i")
                    appendLine("https://media.example/$i")
                }
            }
            val settings=PlaylistSettings(guide=PersonalGuideSettings(allowHttp=true))
            val source=repo.save("Sport",repo.prepareFile(m3u.toByteArray(),settings=settings))
            val input=repo.guideInputs(source).single()
            assertTrue(input.candidates.isEmpty())
            assertNotNull(input.stream)
            val xml=buildString {
                append("<tv>")
                val names=mapOf("id4200" to "Partita","alias" to "Emittente 4199","one" to "Emittente 2","two" to "Emittente 2")
                names.forEach { (id,name)->append("<channel id=\"$id\"><display-name>$name</display-name></channel>") }
                names.keys.forEach { id ->
                    append("<programme channel=\"$id\" start=\"${date(now-100000)}\" stop=\"${date(now+600000)}\"><title>Calcio in diretta</title></programme>")
                }
                append("</tv>")
            }
            server.enqueue(MockResponse().setBody(xml))
            val guide=PersonalGuideRepository.get(context)
            guide.refresh(true,source)
            val status=guide.state.value.single {it.sourceId==source}
            assertEquals(status.toString()+org.robolectric.shadows.ShadowLog.getLogsForTag("LumePersonalGuide"),2,status.matched)
            val q=PersonalCatalogQuery(source=source,kind=MediaKind.TV)
            val matches=repo.liveProgrammes(q,"diretta calcio",now)
            assertEquals(2,matches.second)
            assertEquals("Emittente 4200",repo.liveProgrammes(q.copy(group="G0"),"Calcio",now).first.single().first.name)
            val last=matches.first.last().first
            assertEquals("Calcio in diretta",guide.onAir(listOf(last),now)[last.epgId]?.title)
            server.enqueue(MockResponse().setResponseCode(500))
            guide.refresh(true,source)
            assertEquals(2,repo.liveProgrammes(q,"Calcio",now).second)
        }
    }
}
