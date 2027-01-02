package it.lumetv.app.data

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.media.tv.TvContract.WatchNextPrograms as Programs
import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RakutenWatchNextTest {
    class LocalTvProvider : ContentProvider() {
        val programs = linkedMapOf<Long, ContentValues>()
        private var sequence = 0L
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
            val columns = requireNotNull(projection)
            return MatrixCursor(columns).apply {
                for (value in programs.values) addRow(columns.map { value.get(it) })
            }
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            assertEquals(Programs.CONTENT_URI, uri)
            val id = ++sequence
            programs[id] = ContentValues(requireNotNull(values)).apply {
                put("_id", id)
                put("package_name", requireNotNull(context).packageName)
            }
            return ContentUris.withAppendedId(uri, id)
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            val row = programs[ContentUris.parseId(uri)] ?: return 0
            row.putAll(requireNotNull(values))
            return 1
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) =
            if (programs.remove(ContentUris.parseId(uri)) == null) 0 else 1
    }

    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val watch = RakutenWatchNext
    private val settings get() = OnlineSettings.get(app)
    private val history get() = RakutenProgress.get(app)
    private fun television() = shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
    private fun testProvider(body: suspend (MutableMap<Long, ContentValues>) -> Unit) = runBlocking {
        television()
        val controller = Robolectric.buildContentProvider(LocalTvProvider::class.java).create("android.media.tv")
        try { body(controller.get().programs) }
        finally {
            watch.flush()
            controller.shutdown()
        }
    }

    private fun token(row: ContentValues): String {
        val intent = Intent.parseUri(row.getAsString(Programs.COLUMN_INTENT_URI), Intent.URI_INTENT_SCHEME)
        val link = requireNotNull(intent.data)
        assertEquals("lumetv", link.scheme)
        assertEquals("rakuten", link.host)
        assertNull(link.query)
        return link.pathSegments.single().also { assertTrue(it.matches(Regex("[a-f0-9]{32}"))) }
    }

    @Test fun `only opted-in genuine progress is published and finishing invalidates its opaque link`() =
        testProvider { rows ->
            val id = "show~season~pilot"
            val channel = settings.channel(OnlineSource.RAKUTEN, id, "Serie · Pilota")
            assertFalse(watch.enabled(app))
            watch.update(app, channel, 3_000, 10_000, false)
            watch.setEnabled(app, true)
            watch.update(app, channel, 3_000, 10_000, false)
            watch.flush()
            assertTrue(rows.isEmpty())
            val current = history.session(id)
            history.enqueue(current, 3_000, 10_000, false, seasonNumber = 1, episodeNumber = 1)
            watch.update(app, channel, 3_000, 10_000, false)
            watch.flush()
            val first = rows.values.single()
            val token = token(first)
            assertFalse(first.toString().contains(id))
            assertEquals(Programs.TYPE_TV_EPISODE, first.getAsInteger(Programs.COLUMN_TYPE))
            assertEquals(3_000L, first.getAsLong(Programs.COLUMN_LAST_PLAYBACK_POSITION_MILLIS))
            assertEquals(channel, watch.resolve(app, token))
            assertNull(watch.resolve(app, "a".repeat(32)))
            assertNull(watch.resolve(app, id))
            history.enqueue(current, 8_000, 10_000, false)
            watch.update(app, channel, 8_000, 10_000, false)
            watch.flush()
            assertEquals(token, token(rows.values.single()))
            assertEquals(8_000L, rows.values.single().getAsLong(Programs.COLUMN_LAST_PLAYBACK_POSITION_MILLIS))
            history.enqueue(current, 9_500, 10_000, false)
            watch.update(app, channel, 9_500, 10_000, true)
            watch.flush()
            assertTrue(rows.isEmpty())
            assertNull(watch.resolve(app, token))
        }

    @Test fun `clearing history removes only this package's Rakuten entries`() = testProvider { rows ->
        watch.setEnabled(app, true)
        val channel = settings.channel(OnlineSource.RAKUTEN, "film", "Titolo")
        history.enqueue(history.session("film"), 15_000, 100_000, false)
        watch.update(app, channel, 15_000, 100_000, false)
        watch.flush()
        val item = rows.values.single()
        val link = token(item)
        rows[90] = ContentValues(item).apply { put("_id", 90L); put("package_name", "elsewhere") }
        rows[91] = ContentValues(item).apply { put("_id", 91L); put(Programs.COLUMN_INTERNAL_PROVIDER_ID, "another") }
        history.clear()
        watch.flush()
        assertEquals(setOf(90L, 91L), rows.keys)
        assertNull(watch.resolve(app, link))
    }

    @Test fun `profile change and source opt out cannot leave a valid link or revive the previous title`() =
        testProvider { rows ->
            val profiles = VideoProfiles.get(app)
            val second = profiles.save("Altro", false)
            watch.setEnabled(app, true)
            val original = settings.channel(OnlineSource.RAKUTEN, "film", "Titolo")
            history.enqueue(history.session("film"), 15_000, 100_000, false)
            watch.update(app, original, 15_000, 100_000, false)
            watch.flush()
            val old = token(rows.values.single())
            assertTrue(profiles.select(second.id))
            assertFalse(watch.enabled(app))
            watch.setEnabled(app, true)
            history.enqueue(history.session("film"), 22_000, 100_000, false)
            watch.update(app, original, 22_000, 100_000, false)
            watch.flush()
            assertTrue(rows.isEmpty())
            assertNull(watch.resolve(app, old))
            val current = settings.channel(OnlineSource.RAKUTEN, "film", "Altro titolo")
            watch.update(app, current, 22_000, 100_000, false)
            watch.setEnabled(app, false)
            watch.flush()
            assertTrue(rows.isEmpty())
            watch.setEnabled(app, true)
            watch.update(app, current, 22_000, 100_000, false)
            watch.flush()
            val ref = token(rows.values.single())
            assertNotEquals(old, ref)
            settings.setEnabled(OnlineSource.RAKUTEN, false)
            assertNull(watch.resolve(app, ref))
            watch.flush()
            assertTrue(rows.isEmpty())
            assertNotNull(history.read("film"))
        }

    @Test @Config(sdk = [25]) fun `unsupported Android TV cannot opt in`() {
        television()
        watch.setEnabled(app, true)
        assertFalse(watch.enabled(app))
    }

    @Test fun `phone cannot opt in`() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, false)
        watch.setEnabled(app, true)
        assertFalse(watch.enabled(app))
    }
}
