package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RakutenProgressTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val history get() = RakutenProgress.get(app)
    private val source = OnlineSource.RAKUTEN

    private fun select(id: String, name: String, poster: String = ""): RakutenProgress.Session {
        val type = if ('~' in id) VodMediaType.TV else VodMediaType.MOVIE
        val item = OnlineTitle(0, type, name, 2021, "Descrizione di catalogo", poster, "https://example.invalid/bg",
            setOf(source, OnlineSource.PLUTO), mapOf(source to id.substringBefore('~'), OnlineSource.PLUTO to "other"))
        OnlineSettings.get(app).channel(source, id, name, item)
        return requireNotNull(history.session(id))
    }

    @Test fun recentUsesOnlyCommittedPointsAndPublicLabelsForEachFilmOrSeries() = runBlocking {
        val version = history.version.value
        val movie = select("film", "Film", "https://images-1.wuaki.tv/cover.jpg?token=private#secret")
        history.enqueue(movie, 5_000, 100_000, true)
        history.flush()
        assertTrue(history.recent(10).isEmpty())
        assertEquals(version, history.version.value)
        history.enqueue(movie, 0, 100_000, false)
        assertTrue(history.recent(10).isEmpty())
        history.enqueue(movie, 10_000, 100_000, false)
        history.enqueue(select("serie~s1~e1", "Serie"), 15_000, 100_000, false)
        history.enqueue(select("serie~s2~e2", "Serie"), 20_000, 100_000, false, seasonNumber = 2, episodeNumber = 2)
        history.flush()
        assertTrue(history.version.value > version)
        val reader = RakutenProgress(app)
        val rows = reader.recent(10)
        assertEquals(listOf("serie~s2~e2", "film"), rows.map { it.second.id })
        assertEquals(rows.take(1), reader.recent(1))
        assertTrue(reader.recent(0).isEmpty())
        assertEquals(reader.latest("serie"), rows.first().second)
        assertEquals(VodMediaType.TV, rows.first().first.type)
        assertEquals(mapOf(source to "serie"), rows.first().first.nativeIds)
        val film = rows.last().first
        assertEquals("Film", film.title)
        assertEquals(2021, film.year)
        assertEquals("https://images-1.wuaki.tv/cover.jpg", film.posterPath)
        assertTrue(film.description.isEmpty() && film.backdropPath.isEmpty())
        assertEquals(setOf(source), film.sources)
        assertEquals(mapOf(source to "film"), film.nativeIds)
        assertTrue(film.validEntry())
    }

    @Test fun completionKeepsOnlyAConfirmedNextEpisodeAndClearCannotReviveTitles() = runBlocking {
        val film = select("same", "Film")
        history.enqueue(film, 3_000, 100_000, false)
        val episode = select("same~s1~e1", "Serie", "https://user:secret@images.wuaki.tv/cover.jpg")
        history.enqueue(episode, 5_000, 100_000, false)
        assertEquals(2, history.recent(10).size)
        history.enqueue(episode, 95_000, 100_000, false, nextId = "same~s1~e2", seasonNumber = 1, episodeNumber = 1)
        val next = history.recent(10).single { it.first.type == VodMediaType.TV }
        assertEquals("same~s1~e2", next.second.id)
        assertEquals(0L, next.second.positionMs)
        assertEquals("", next.first.posterPath)
        history.enqueue(history.session("same~s1~e2"), 100_000, 100_000, false)
        assertEquals("Film", history.recent(10).single().first.title)
        history.enqueue(history.session("same"), 95_000, 100_000, false)
        assertTrue(history.recent(10).isEmpty())
        val last = select("another", "Altro")
        history.enqueue(last, 5_000, 100_000, false)
        history.flush()
        val version = history.version.value
        history.clear()
        history.enqueue(last, 8_000, 100_000, false)
        assertTrue(history.version.value > version)
        assertTrue(history.recent(10).isEmpty())
    }

    @Test fun recentRespectsServiceSelectionProfilesAndChildRestrictions() = runBlocking {
        val settings = OnlineSettings.get(app)
        val profiles = VideoProfiles.get(app)
        val second = profiles.save("Altro", false)
        profiles.setPin("4981")
        val child = profiles.save("Piccoli", true)
        history.enqueue(select("film", "Titolo", "https://private.invalid/image.jpg"), 9_000, 100_000, false)
        assertEquals("", history.recent(10).single().first.posterPath)
        settings.setEnabled(source, false)
        assertTrue(history.recent(10).isEmpty())
        settings.setEnabled(source, true)
        assertTrue(profiles.select(second.id))
        assertTrue(history.recent(10).isEmpty())
        history.enqueue(select("film", "Altra scheda"), 3_000, 100_000, false)
        assertEquals("Altra scheda", history.recent(10).single().first.title)
        assertTrue(profiles.select(child.id))
        assertTrue(history.recent(10).isEmpty())
        assertTrue(profiles.select(VideoProfiles.DEFAULT, "4981"))
        assertEquals("Titolo", history.recent(10).single().first.title)
    }

    @Test fun upgradeRetainsLegacyPointsAndOnlyAddsLabelsAfterSuccessfulPlayback() = runBlocking {
        history.enqueue(history.session("film"), 8_000, 100_000, false)
        history.flush()
        app.openOrCreateDatabase("rakuten-lume.sqlite", Context.MODE_PRIVATE, null).use {
            it.execSQL("DROP TABLE continue_watching_titles")
            it.version = 1
        }
        val watch = select("film", "Film")
        assertTrue(history.recent(10).isEmpty())
        assertEquals(8_000L, history.read("film")?.positionMs)
        history.enqueue(watch, 9_000, 100_000, false)
        assertEquals("Film", history.recent(10).single().first.title)
    }

    @Test fun `a fresh reader sees exact milliseconds including a short start outside ads`() = runBlocking {
        val film = requireNotNull(history.session("cold-blood"))
        history.enqueue(film, 0, 100_000, false)
        assertEquals(0L, history.read(film.id)?.positionMs)
        history.enqueue(film, 1_234, 100_000, false)
        history.enqueue(film, 25_000, 30_000, true, ended = true)
        history.enqueue(film, 5_000, 100_000, null)
        history.enqueue(film, 6_000, 0, false)
        history.enqueue(film, -1, 100_000, false)
        history.release(film)
        history.enqueue(film, 75_000, 100_000, false)
        history.flush()
        val saved = requireNotNull(RakutenProgress(app).read(film.id))
        assertEquals(1_234L, saved.positionMs)
        assertEquals(100_000L, saved.durationMs)
        assertTrue(saved.timestamp > 0)
    }

    @Test fun `credits override the inclusive 95 percent boundary in either direction`() = runBlocking {
        assertFalse(RakutenProgress.finished(95, 101))
        assertTrue(RakutenProgress.finished(96, 101))
        assertFalse(RakutenProgress.finished(0, 100))
        assertFalse(RakutenProgress.finished(95, 0))
        for (credits in listOf(null, 92_000L, 97_000L)) {
            val film = requireNotNull(history.session("film"))
            val threshold = credits ?: 95_000L
            history.enqueue(film, threshold - 1, 100_000, false, creditsMs = credits)
            assertEquals(threshold - 1, history.read(film.id)?.positionMs)
            history.enqueue(film, threshold, 100_000, false, creditsMs = credits)
            history.enqueue(film, 3_000, 100_000, false)
            assertNull(history.read(film.id))
        }
    }

    @Test fun `episode keys distinguish shows and seasons and the last update sorts first`() = runBlocking {
        val pilot = "sweet~s1~e1"
        val other = "sweet~s1~e2"
        history.enqueue(history.session("other~s1~e1"), 1_000, 100_000, false)
        history.enqueue(history.session("sweet~s2~e1"), 2_000, 100_000, false)
        history.enqueue(history.session(other), 3_000, 100_000, false)
        history.enqueue(history.session(pilot), 4_000, 100_000, false, seasonNumber = 1, episodeNumber = 1)
        val episodes = history.season("sweet", "s1")
        assertEquals(listOf(pilot, other), episodes.map { it.id })
        assertEquals(1, episodes.first().seasonNumber)
        assertEquals(1, episodes.first().episodeNumber)
        assertEquals(episodes.first(), history.latest("sweet"))
        assertEquals(1_000L, history.read("other~s1~e1")?.positionMs)
        assertEquals(2_000L, history.read("sweet~s2~e1")?.positionMs)
        assertTrue(history.season("sweet", "s3").isEmpty())
    }

    @Test fun `only completion with an existing position can prepare the next episode`() = runBlocking {
        val first = "sweet~s1~e1"
        val second = "sweet~s1~e2"
        history.enqueue(history.session(first), 10_000, 100_000, false, ended = true, nextId = second)
        assertNull(history.latest("sweet"))
        val play = history.session(first)
        history.enqueue(play, 5_000, 100_000, false)
        history.enqueue(play, 6_000, 100_000, false, ended = true, nextId = second)
        assertNull(history.read(first))
        assertEquals(second, history.latest("sweet")?.id)
        assertEquals(0L, history.read(second)?.positionMs)
        history.enqueue(history.session(second), 32_000, 100_000, false)
        val replay = history.session(first)
        history.enqueue(replay, 50_000, 100_000, false)
        history.enqueue(replay, 95_000, 100_000, false, nextId = second)
        assertEquals(32_000L, history.read(second)?.positionMs)
    }

    @Test fun `reset invalidates the current session and queued writes cannot restore prior data`() = runBlocking {
        val old = history.session("film")
        history.enqueue(old, 4_000, 100_000, false)
        val active = history.session("sweet~s1~e1")
        history.enqueue(active, 8_000, 100_000, false)
        history.enqueue(old, 7_000, 100_000, false)
        assertEquals(4_000L, history.read("film")?.positionMs)
        assertTrue(history.isCurrent(active))
        history.clear()
        assertFalse(history.isCurrent(active))
        history.enqueue(active, 9_000, 100_000, false)
        assertNull(history.read("film"))
        assertNull(history.latest("sweet"))
        history.enqueue(history.session("film"), 3_000, 100_000, false)
        assertEquals(3_000L, history.read("film")?.positionMs)
    }

    @Test fun `profile switch drains outgoing writes and isolates each adult and child`() = runBlocking {
        val profiles = VideoProfiles.get(app)
        val adult = profiles.save("Altro", false)
        profiles.setPin("4981")
        val kids = profiles.save("Piccoli", true)
        val original = history.session("film")
        history.enqueue(original, 10_000, 100_000, false)
        assertTrue(profiles.select(adult.id))
        assertNull(history.read("film"))
        history.enqueue(history.session("film"), 20_000, 100_000, false)
        assertEquals(20_000L, history.read("film")?.positionMs)
        val path = app.getDatabasePath("rakuten-${VideoProfiles.storage(adult.id)}.sqlite")
        assertTrue(path.exists())
        assertTrue(profiles.select(kids.id))
        assertNull(history.session("film"))
        assertNull(history.read("film"))
        assertTrue(profiles.select(VideoProfiles.DEFAULT, "4981"))
        history.enqueue(original, 80_000, 100_000, false)
        assertEquals(10_000L, history.read("film")?.positionMs)
        profiles.delete(adult.id)
        assertFalse(path.exists())
    }

    @Test fun `reject transport data malformed keys and unrelated next episodes`() = runBlocking {
        for (bad in listOf("", "https://example.test/stream?token=secret", "a~b", "s~~e", "a".repeat(161))) {
            assertNull(history.session(bad))
            assertNull(history.read(bad))
        }
        val episode = history.session("sweet~s1~e1")
        history.enqueue(episode, 5_000, 100_000, false)
        history.enqueue(episode, 96_000, 100_000, false, nextId = "other~s1~e2")
        assertNull(history.latest("sweet"))
        assertNull(history.latest("other"))
    }
}
