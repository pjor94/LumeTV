package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.MediaKind
import it.lumetv.core.VodLookupQuery
import it.lumetv.core.VodMediaType
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoStorageTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val mib = 1024L * 1024

    @Before @After fun reset() {
        VideoArtworkRepository.clearForTests()
        app.deleteDatabase("video-metadata.sqlite")
        app.getSharedPreferences("video-storage", 0).edit().clear().commit()
        app.getSharedPreferences("live_controls", 0).edit().clear().commit()
        for (dir in listOf("video-artwork", "personal-playlists", "personal-guides")) File(app.filesDir, dir).deleteRecursively()
        for (dir in listOf("live-sorting", "personal-imports")) File(app.cacheDir, dir).deleteRecursively()
    }

    private fun file(path: String, length: Long, dir: File = app.filesDir) = File(dir, path).apply {
        parentFile!!.mkdirs()
        RandomAccessFile(this, "rw").use { it.setLength(length) }
    }

    @Test fun automaticOnSmallTelevisionsAndManualOverride() {
        assertEquals(VideoStorageProfile.AUTO, VideoStorageProfile.selected(app))
        assertEquals(VideoStorageProfile.SAVER, VideoStorageProfile.automatic(true, 400 * mib, 20000 * mib))
        assertEquals(VideoStorageProfile.SAVER, VideoStorageProfile.automatic(true, 2000 * mib, 8000 * mib))
        assertEquals(VideoStorageProfile.BALANCED, VideoStorageProfile.automatic(true, 2000 * mib, 20000 * mib))
        assertEquals(VideoStorageProfile.BALANCED, VideoStorageProfile.automatic(false, 400 * mib, 8000 * mib))
        for (profile in VideoStorageProfile.entries.drop(1)) {
            VideoStorageProfile.set(app, profile)
            assertEquals(profile, VideoStorageProfile.effective(app))
        }
    }

    @Test fun smallerArtworkBudgetEvictsOldestAndClearLeavesUnrelatedFiles() {
        val old = file("video-artwork/old.image", 10 * mib).apply { setLastModified(1_000L) }
        val fresh = file("video-artwork/fresh.image", 10 * mib)
        val keep = file("video-artwork/user.data", 200)
        VideoStorageProfile.set(app, VideoStorageProfile.BALANCED)
        VideoArtworkRepository.maintain(app)
        assertTrue(old.exists() && fresh.exists())
        VideoStorageProfile.set(app, VideoStorageProfile.SAVER)
        VideoArtworkRepository.maintain(app)
        assertFalse(old.exists())
        assertTrue(fresh.exists())
        VideoArtworkRepository.maintain(app, clear = true)
        assertFalse(fresh.exists())
        assertTrue(keep.exists())
    }

    @Test fun reducingMetadataBudgetReclaimsDiskWithoutDeletingChoices() {
        val input = VideoLookup("s", "i:id", 1, VodLookupQuery("Cinema", VodMediaType.MOVIE, 2024))
        VideoStorageProfile.set(app, VideoStorageProfile.QUALITY)
        VideoMetadataStore(app).use { store ->
            store.save(input, VideoStoredMatch(42, emptyList(), true, false, Long.MAX_VALUE), null, 0) { true }
            val db = store.writableDatabase
            db.beginTransaction()
            try {
                for (n in 1..160) db.execSQL(
                    "INSERT INTO details VALUES('MOVIE',?,'it-IT',zeroblob(131072),0,?,NULL)", arrayOf(n,n))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val path = app.getDatabasePath("video-metadata.sqlite")
            assertTrue(path.length() > 16 * mib)
            VideoStorageProfile.set(app, VideoStorageProfile.SAVER)
            assertTrue(store.applyStorageLimit())
            assertTrue(path.length() <= 16 * mib)
            assertTrue(db.maximumSize <= 16 * mib)
            assertEquals(42, store.match(input)?.id)
            db.rawQuery("SELECT MIN(tmdb_id), MAX(tmdb_id) FROM details", null).use {
                assertTrue(it.moveToFirst())
                assertTrue(it.getInt(0) > 1)
                assertEquals(160, it.getInt(1))
            }
            store.clear()
            assertTrue(store.match(input)!!.manual)
            assertTrue(path.length() <= mib)
        }
    }

    @Test fun diskReportKeepsDraftsSeparateAndHidesProtectedListNames() {
        val id = "user_" + "a".repeat(32)
        val source = PersonalPlaylistSource(id, "Cinema", PlaylistLocation.FILE, true, 200000, 1, 1, 1, MediaKind.TV)
        val temporary = VideoStorageUsage.measure(app, emptyList()).temporary
        file("personal-playlists/$id.sqlite", 220 * mib)
        file("live-sorting/$id-labels.sqlite", 8 * mib, app.cacheDir)
        file("personal-playlists/.draft-x.sqlite", 22 * mib)
        file("personal-imports/temp.m3u", 2 * mib, app.cacheDir)
        file("personal-guides/$id.sqlite", 3 * mib)
        val usage = VideoStorageUsage.measure(app, listOf(source))
        assertEquals("Cinema" to 228 * mib, usage.lists.single())
        assertEquals(24 * mib + temporary, usage.temporary)
        assertTrue(usage.guides >= 3 * mib)
        app.getSharedPreferences("live_controls", 0).edit().putStringSet("$id/groups", setOf("g")).commit()
        assertEquals("Lista 1", VideoStorageUsage.measure(app, listOf(source)).lists.single().first)
    }
}
