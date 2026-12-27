package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.CancellationException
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
class PlaylistCompactionTest {
    private val context get()=RuntimeEnvironment.getApplication()
    private val store get()=PersonalPlaylistStore(File(context.filesDir,"personal-playlists"))

    private fun sample(n:Int=620)=buildString {
        appendLine("#EXTM3U")
        appendLine("#EXTINF:-1 type=\"live\" group-title=\"News\",Diretta")
        appendLine("https://example.invalid/live")
        repeat(n) { i ->
            appendLine("#EXTINF:90 type=\"movie\" genre=\"Commedia\" year=\"2020\" group-title=\"Sala ${i%5}\" plot=\"${"Descrizione ".repeat(20)}$i\",Film $i")
            appendLine("https://example.invalid/movie/$i.mp4")
        }
    }.toByteArray()

    // Turn the test records back into the text format used before beta.8.
    private fun legacy(id:String) {
        store.writeDb(store.file(id)).use { db ->
            val rows=db.rawQuery("SELECT rowid,payload FROM records",null).use {c->buildList {
                while(c.moveToNext())add(c.getLong(0) to PlaylistPayload.read(c,1))
            }}
            db.beginTransaction()
            try {
                for((row,text) in rows)db.execSQL("UPDATE records SET payload=? WHERE rowid=?",arrayOf<Any>(text,row))
                db.execSQL("DELETE FROM metadata WHERE key='vod-storage'")
                db.setTransactionSuccessful()
            } finally {db.endTransaction()}
        }
    }

    private fun identities(id:String)=SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READONLY).use {db->
        db.rawQuery("""SELECT r.id,r.rowid,r.position,r.active,r.seen,a.added,r.payload
            FROM records r JOIN video_added a ON a.id=r.id ORDER BY r.rowid""",null).use {c->buildList {
            while(c.moveToNext())add(List(6){c.getString(it)}+PlaylistPayload.read(c,6))
        }}
    }

    @Test fun compactMixedSourcePreservesEveryRowAndItsPlaybackIdentity()=runBlocking {
        store.directory.deleteRecursively()
        val repo=PersonalPlaylistRepository(context)
        val id=repo.save("Mista",repo.prepareFile(sample(621)))
        repo.save("Mista",repo.prepareFile(sample()),id)
        val film=repo.videos(VideoQuery(source=id,details=true)).rows.first()
        fun sourceMetadata()=store.writeDb(store.file(id)).use {db ->
            db.rawQuery("SELECT value FROM metadata WHERE key='source'",null).use { it.moveToFirst();it.getString(0) }
        }
        val before=sourceMetadata()
        legacy(id)
        val entries=identities(id)
        assertEquals(622,entries.size)
        val file=store.file(id)
        val bytes=file.length()
        val stages=mutableListOf<String>()
        assertEquals(1,repo.optimizeStorage {stages.add(it)})
        assertTrue(stages.isNotEmpty())
        assertTrue(file.length()<bytes)
        assertEquals(entries,identities(id))
        assertEquals(before,sourceMetadata())
        assertEquals(film,repo.videos(VideoQuery(source=id,details=true)).rows.first())
        assertEquals("Diretta",repo.catalog(PersonalCatalogQuery(source=id)).rows.single().name)
        assertEquals("https://example.invalid/movie/0.mp4",repo.playbackEntry(film.id).entry.url)
        assertEquals(0,repo.optimizeStorage {})
        assertFalse(store.directory.listFiles().orEmpty().any {it.name.startsWith(".draft-")})
    }

    @Test fun interruptionKeepsOriginalAndRetrySucceeds()=runBlocking {
        store.directory.deleteRecursively()
        val repo=PersonalPlaylistRepository(context)
        val id=repo.save("Prova",repo.prepareFile(sample()))
        repo.videos(VideoQuery(source=id))
        legacy(id)
        val original=store.file(id).readBytes()
        try {
            repo.optimizeStorage {throw CancellationException("Test")}
            fail("Expected interruption")
        } catch (_:CancellationException) {}
        assertArrayEquals(original,store.file(id).readBytes())
        assertFalse(store.directory.listFiles().orEmpty().any {it.name.startsWith(".draft-")})
        assertEquals(1,repo.optimizeStorage {})
    }

    @Test fun newlyImportedVodAlreadyCompactAndLiveOnlyUnaffected()=runBlocking {
        store.directory.deleteRecursively()
        val repo=PersonalPlaylistRepository(context)
        val id=repo.save("Mista",repo.prepareFile(sample(1)))
        repo.save("Dirette",repo.prepareFile(sample(0)))
        val types=store.writeDb(store.file(id)).use {db->
            db.rawQuery("SELECT typeof(payload) FROM records ORDER BY position",null).use {c->buildList {
                while(c.moveToNext())add(c.getString(0))
            }}
        }
        assertEquals(listOf("text","blob"),types)
        assertEquals(0,repo.optimizeStorage {})
    }

    @Test fun equivalentReencodingIsNotAReplacement()=runBlocking {
        store.directory.deleteRecursively()
        val repo=PersonalPlaylistRepository(context)
        val input=(String(sample())+"""
            #EXTINF:90 type="movie" plot="Prima parte",Omonimo
            https://example.invalid/same.mp4
            #EXTINF:91 type="movie" plot="Seconda parte",Omonimo
            https://example.invalid/same.mp4
        """.trimIndent()+"\n").toByteArray()
        val id=repo.save("Prima",repo.prepareFile(input))
        legacy(id)
        val previous=identities(id)
        assertEquals(623,previous.size)
        repo.prepareFile(input).use {
            assertTrue(store.sameRecords(it.file,store.file(id)))
            repo.save("Seconda",it,id)
        }
        assertEquals(previous,identities(id))
        val changed=String(input).replace("Film 610","Nuovo titolo").toByteArray()
        repo.prepareFile(changed).use { assertFalse(store.sameRecords(it.file,store.file(id))) }
        assertEquals("Seconda",store.read(id)!!.source.name)
    }

    @Test fun forcingAllEntriesToVideoMakesFormerLiveRowsEligible()=runBlocking {
        store.directory.deleteRecursively()
        val repo=PersonalPlaylistRepository(context)
        val id=repo.save("Mista",repo.prepareFile(sample(2)))
        assertFalse(store.needsCompaction(store.read(id)!!,false))
        repo.setSettings(id,PlaylistSettings(contentOverride=it.lumetv.core.PlaylistContentKind.VOD))
        assertTrue(store.needsCompaction(store.read(id)!!,false))
    }

    @Test fun oldScratchFilesAreRemovedButResumableCheckpointsSurvive() {
        val dir=store.directory
        dir.deleteRecursively()
        dir.mkdirs()
        fun previous(file:String)=File(dir,file).apply {
            writeText("test")
            setLastModified(PersonalPlaylistStore.startedAt-1000)
        }
        val scratch=previous(".draft-video-123.sqlite.part-journal")
        val orphan=previous(".draft-video-456.sqlite-journal")
        val checkpoint=previous(".draft-video-123.sqlite")
        val journal=previous(".draft-video-123.sqlite-journal")
        val pending=File(dir,".draft-active.sqlite").apply {writeText("active")}
        store.cleanup(emptySet())
        assertFalse(scratch.exists())
        assertFalse(orphan.exists())
        assertTrue(pending.exists())
        assertTrue(checkpoint.exists())
        assertTrue(journal.exists())
    }
}
