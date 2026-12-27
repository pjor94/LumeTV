package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import java.io.IOException
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class PlaylistPayloadTest {
    @Test fun `V1 remains readable across changes to the writer`() {
        // Independent zlib record. Its dictionary ID also catches accidental changes to V1.
        val encoded = "AQAASng/2jGDy6uGxY1zZknJ4QVA3cgxpK+fWpGYW5CTqpeZV5aYk5miX5aZkpqvl1tgAlQJi7gQ1+AQpVoAxD8ZEQ=="
        assertEquals("""{"name":"Città","url":"https://example.invalid/video.mp4","tvgId":"TEST"}""",
            PlaylistPayload.decode(Base64.getDecoder().decode(encoded)))
    }

    @Test fun `encoding another row never affects the bytes of a record`() {
        val original = """{"name":"L’isola 🎬","metadata":{"attributes":{"plot":"${"destinazione ".repeat(6000)}"}}}"""
        for (saver in listOf(false, true)) {
            val encoded = PlaylistPayload.encode(original, saver)
            assertTrue(encoded.size < original.length / 2)
            assertEquals(original, PlaylistPayload.decode(encoded))
            assertEquals("{}", PlaylistPayload.decode(PlaylistPayload.encode("{}", saver)))
            assertArrayEquals(encoded, PlaylistPayload.encode(original, saver))
        }
    }

    @Test fun `rejects lengths framing corruption and truncation without poisoning the next read`() {
        val packed = PlaylistPayload.encode("""{"name":"Prima"}""")
        val invalid = listOf(
            byteArrayOf(),
            packed.copyOf().apply { this[0] = 2 },
            packed.copyOf().apply { this[1] = 127 },
            packed.copyOf().apply { this[3] = 1 },
            packed.copyOf().apply { this[3] = 64 },
            packed.copyOf().apply { this[7] = this[7].inc() },
            packed.copyOf().apply { this[lastIndex] = this[lastIndex].inc() },
            packed.copyOf(packed.size - 1),
            packed + 0.toByte()
        )
        invalid.forEach { bytes ->
            assertThrows(IOException::class.java) { PlaylistPayload.decode(bytes) }
            assertEquals("""{"name":"Prima"}""", PlaylistPayload.decode(packed))
        }
        assertThrows(IllegalArgumentException::class.java) { PlaylistPayload.encode("x".repeat(2 * 1024 * 1024 + 1)) }
    }

    @Test fun `parallel imports and reads use independent zlib state`() {
        val pool = Executors.newFixedThreadPool(5)
        try {
            val jobs = List(5) { id -> Callable {
                for (i in 0 until 150) {
                    val text = """{"name":"Serie $id episodio $i","plot":"${"αβ".repeat(i * 5)}"}"""
                    val packed = PlaylistPayload.encode(text, i % 2 == 0)
                    assertEquals(text, PlaylistPayload.decode(packed))
                }
            } }
            pool.invokeAll(jobs).forEach { it.get() }
        } finally { pool.shutdownNow() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaylistPayloadSqliteTest {
    @Test fun `legacy text compressed VOD and unprofitable rows share the original TEXT column`() {
        val row = """{"name":"Film","url":"https://example.invalid/movie","plot":"${"testo ".repeat(40)}"}"""
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE records(payload TEXT NOT NULL)")
            db.compileStatement("INSERT INTO records VALUES(?)").use { insert ->
                PlaylistPayload.bind(insert, 1, row, compress = false)
                insert.executeInsert()
                PlaylistPayload.bind(insert, 1, row, compress = true)
                insert.executeInsert()
                PlaylistPayload.bind(insert, 1, "{}", compress = true)
                insert.executeInsert()
            }
            db.rawQuery("SELECT typeof(payload), payload FROM records ORDER BY rowid", null).use { cursor ->
                for ((type, text) in listOf("text" to row, "blob" to row, "text" to "{}")) {
                    assertTrue(cursor.moveToNext())
                    assertEquals(type, cursor.getString(0))
                    assertEquals(text, PlaylistPayload.read(cursor, 1))
                }
                assertFalse(cursor.moveToNext())
            }
        }
    }
}
