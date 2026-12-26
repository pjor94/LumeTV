package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class VideoIndexMigrationTest {
    private val context:Context get()=RuntimeEnvironment.getApplication()
    private val store get()=PersonalPlaylistStore(File(context.filesDir,"personal-playlists"))

    @Test fun oldIndexRemainsReadableAndRefreshMetadataSurvivesPublication()=runTest {
        store.directory.deleteRecursively()
        val repo=PersonalPlaylistRepository(context)
        val bytes="#EXTM3U\n#EXTINF:-1 type=\"movie\",Prova (2021)\nhttps://example.org/a.mp4\n".toByteArray()
        val id=repo.save("Prima",repo.prepareFile(bytes))
        val movie=repo.videos().rows.single()
        val original=store.read(id)!!
        // Exercise the large-archive branch with a small deterministic fixture. The
        // normal VOD scope counts actual records, independently of this threshold.
        val large=original.copy(source=original.source.copy(count=2048))
        fun schema()=SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READONLY).use {db->
            db.rawQuery("SELECT value FROM metadata WHERE key='video-index'",null).use {it.moveToFirst();it.getString(0)}
        }
        assertNull(VideoIndexMigration.migrate(store,large,{},{_,_,_->},{},{}))
        SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
            db.execSQL("UPDATE metadata SET value='5' WHERE key='video-index'")
        }
        var seeded=false
        try {
            VideoIndexMigration.migrate(store,large,{},{_,_,_->},{
                assertNotNull(store.displayChannel(original,movie.id))
                throw CancellationException("Test")
            },{seeded=true})
            fail("Migration did not stop")
        } catch(_:CancellationException) {}
        assertTrue(seeded)
        assertEquals("5",schema())
        val update=original.copy(source=original.source.copy(name="Cambio",checked=123456))
        assertNotNull(VideoIndexMigration.migrate(store,large,{},{_,_,_->
            assertEquals("5",schema())
            assertNotNull(store.displayChannel(original,movie.id))
        },{store.change(update)},{}))
        assertEquals(VideoCatalogIndex.VERSION,schema())
        assertEquals("Cambio",store.read(id)!!.source.name)
        assertEquals(123456L,store.read(id)!!.source.checked)
        assertNotNull(store.displayChannel(update,movie.id))
        assertFalse(store.directory.listFiles().orEmpty().any {it.name.startsWith(".draft-video")})
    }
}
