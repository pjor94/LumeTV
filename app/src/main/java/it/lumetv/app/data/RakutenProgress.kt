package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Profile-local resume points and public catalogue labels. Never store playback URLs or licence data. */
internal class RakutenProgress(context: Context) {
    companion object {
        private val instances = java.util.WeakHashMap<Context, RakutenProgress>()
        fun get(context: Context): RakutenProgress = synchronized(instances) {
            val app = context.applicationContext
            instances.getOrPut(app) { RakutenProgress(app) }
        }

        private val slug = Regex("[a-zA-Z0-9_-]{1,160}")
        private fun valid(id: String): Boolean {
            val keys = id.split('~')
            return (keys.size == 1 || keys.size == 3) && keys.all(slug::matches)
        }

        private fun poster(path: String): String {
            if (path.length > 2048) return ""
            val url = path.toHttpUrlOrNull() ?: return ""
            if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) return ""
            if (listOf("rakuten.tv", "wuaki.tv", "image.tmdb.org").none {
                url.host == it || url.host.endsWith(".$it")
            }) return ""
            return url.newBuilder().query(null).fragment(null).build().toString()
        }

        fun finished(positionMs: Long, durationMs: Long, creditsMs: Long? = null): Boolean {
            if (durationMs <= 0 || positionMs <= 0) return false
            // The threshold is inclusive. Round 95% up without multiplying large durations.
            val threshold = creditsMs?.takeIf { it in 1..durationMs } ?: (durationMs - durationMs / 20)
            return positionMs >= threshold
        }
    }

    data class Entry(
        val id: String, val positionMs: Long, val durationMs: Long, val timestamp: Long,
        val seasonNumber: Int? = null, val episodeNumber: Int? = null
    )
    internal data class Visit(val profile: String, val selection: Long)
    class Session internal constructor(internal val visit: Visit, val id: String, internal var title: OnlineTitle?)

    private val app = context.applicationContext
    private val profiles = VideoProfiles.get(app)
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val writer = CoroutineScope(SupervisorJob() + io)
    private val changes = MutableStateFlow(0L)
    val version = changes.asStateFlow()
    private val databaseLock = Any()
    private var active: Session? = null

    private fun visit(): Visit? = synchronized(profiles) {
        profiles.active.value.takeUnless { it.kids }?.let { Visit(it.id, profiles.selection) }
    }

    private fun Visit.current() = selection == profiles.selection && profile == profiles.active.value.id
    private fun file(profile: String) = "rakuten-${VideoProfiles.storage(profile)}.sqlite"

    fun session(id: String): Session? {
        val visit = visit() ?: return null
        if (!valid(id)) return null
        // Capture the selection before another title can replace it while the last sample is queued.
        val title = OnlineSettings.get(app).rakutenTitle(id)?.takeIf {
            it.type == (if ('~' in id) VodMediaType.TV else VodMediaType.MOVIE) &&
                (it.nativeIds.isEmpty() || it.nativeIds[OnlineSource.RAKUTEN] == id.substringBefore('~')) &&
                "://" !in it.title && it.title.none(Char::isISOControl)
        }
        return synchronized(this) {
            if (!visit.current()) null else Session(visit, id, title).also { active = it }
        }
    }

    @Synchronized fun isCurrent(session: Session?): Boolean =
        session != null && session === active && session.visit.current()

    @Synchronized fun release(session: Session?) {
        if (active === session) active = null
    }

    /** Queue final samples before releasing the player. A later callback cannot revive a closed session. */
    @Synchronized fun enqueue(
        session: Session?, positionMs: Long, durationMs: Long, isAd: Boolean?,
        ended: Boolean = false, creditsMs: Long? = null, nextId: String? = null,
        seasonNumber: Int? = null, episodeNumber: Int? = null
    ) {
        if (session == null || session !== active || !session.visit.current()) return
        if (isAd != false || durationMs <= 0 || (!ended && positionMs < 0)) return
        val position = if (ended) durationMs else positionMs
        val complete = finished(position, durationMs, creditsMs)
        if (complete) active = null
        val entry = Entry(session.id, position, durationMs, System.currentTimeMillis(), seasonNumber, episodeNumber)
        val next = nextId?.takeIf {
            complete && '~' in session.id && valid(it) && it != session.id &&
                it.startsWith(session.id.substringBefore('~') + "~")
        }
        writer.launch {
            val saved = access(session.visit, false, create = !complete) {
                it.save(entry, complete, next, session.title)
            }
            if (saved) {
                // Only the serialized writer consumes this label, once per playback session.
                session.title = null
                changes.value++
            }
        }
    }

    suspend fun flush() = writer.launch {}.join()

    suspend fun read(id: String): Entry? {
        if (!valid(id)) return null
        return lookup { it.read(id) }.firstOrNull()
    }

    suspend fun season(series: String, season: String): List<Entry> {
        if (!slug.matches(series) || !slug.matches(season)) return emptyList()
        return lookup { it.episodes("tv_show_id=? AND season_id=?", arrayOf(series, season)) }
    }

    suspend fun latest(series: String): Entry? {
        if (!slug.matches(series)) return null
        return lookup { it.episodes("tv_show_id=?", arrayOf(series), limitOne = true) }.firstOrNull()
    }

    suspend fun recent(limit: Int): List<Pair<OnlineTitle, Entry>> {
        val settings = OnlineSettings.get(app)
        if (limit <= 0 || !settings.active(OnlineSource.RAKUTEN)) return emptyList()
        val results = lookup { it.recent(limit) }
        return if (settings.active(OnlineSource.RAKUTEN)) results else emptyList()
    }

    private suspend fun <T> lookup(query: (Database) -> List<T>): List<T> {
        val visit = visit() ?: return emptyList()
        val result = withContext(io) { access(visit, emptyList(), false, query) }
        return if (visit.current()) result else emptyList()
    }

    private fun <T> access(visit: Visit, empty: T, create: Boolean, block: (Database) -> T): T =
        synchronized(databaseLock) {
            if (!visit.current()) return empty
            val name = file(visit.profile)
            if (!create && !app.getDatabasePath(name).exists()) return empty
            try {
                Database(app, name).use(block)
            } catch (_: SQLiteException) {
                // Lack of space or a damaged history must never prevent playback.
                empty
            }
        }

    suspend fun clear() {
        val visit = visit() ?: return
        val removal = synchronized(this) {
            if (active?.visit == visit) active = null
            writer.async {
                synchronized(databaseLock) {
                    if (visit.current()) {
                        remove(visit.profile)
                        changes.value++
                    }
                }
                if (visit.current()) RakutenWatchNext.clear(app)
            }
        }
        removal.await()
    }

    fun deleteProfile(id: String) {
        require(id != VideoProfiles.DEFAULT && id != profiles.active.value.id)
        synchronized(databaseLock) { remove(id) }
    }

    private fun remove(profile: String) {
        val name = file(profile)
        if (app.getDatabasePath(name).exists()) check(app.deleteDatabase(name))
    }

    private class Database(context: Context, name: String) : SQLiteOpenHelper(context, name, null, 2) {
        private val movies = "continue_watching_movies"
        private val episodes = "continue_watching_episodes"
        private val titles = "continue_watching_titles"
        private val times = "start_position,duration,timestamp"
        private val episodeKey = "tv_show_id=? AND season_id=? AND episode_id=?"

        override fun onCreate(db: SQLiteDatabase) {
            val timing = "start_position INTEGER NOT NULL, duration INTEGER NOT NULL, timestamp INTEGER NOT NULL"
            db.execSQL("CREATE TABLE $movies(content_id TEXT PRIMARY KEY NOT NULL, $timing)")
            db.execSQL("""CREATE TABLE $episodes(tv_show_id TEXT NOT NULL, season_id TEXT NOT NULL,
                episode_id TEXT NOT NULL, $timing, season_number INTEGER, episode_number INTEGER,
                PRIMARY KEY(tv_show_id,season_id,episode_id))""")
            db.execSQL("CREATE INDEX series_recent ON $episodes(tv_show_id,timestamp DESC)")
            createTitles(db)
        }

        private fun createTitles(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE $titles(content_id TEXT NOT NULL, series INTEGER NOT NULL,
                title TEXT NOT NULL, release_year INTEGER, poster TEXT NOT NULL, PRIMARY KEY(content_id,series))""")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Version 1 has IDs only. Existing points remain usable from the catalogue.
            if (oldVersion < 2) createTitles(db)
        }

        fun read(id: String): List<Entry> {
            if ('~' in id) return episodes(episodeKey, id.split('~').toTypedArray())
            return readableDatabase.rawQuery("SELECT $times FROM $movies WHERE content_id=?", arrayOf(id)).use {
                if (it.moveToFirst()) listOf(Entry(id, it.getLong(0), it.getLong(1), it.getLong(2))) else emptyList()
            }
        }

        fun episodes(where: String, args: Array<String>, limitOne: Boolean = false): List<Entry> {
            val limit = if (limitOne) " LIMIT 1" else ""
            val query = """SELECT tv_show_id,season_id,episode_id,$times,season_number,episode_number
                FROM $episodes WHERE $where ORDER BY timestamp DESC,rowid DESC$limit"""
            return readableDatabase.rawQuery(query, args).use { row ->
                buildList {
                    while (row.moveToNext()) {
                        val id = "${row.getString(0)}~${row.getString(1)}~${row.getString(2)}"
                        add(Entry(id, row.getLong(3), row.getLong(4), row.getLong(5),
                            if (row.isNull(6)) null else row.getInt(6),
                            if (row.isNull(7)) null else row.getInt(7)))
                    }
                }
            }
        }

        fun recent(limit: Int): List<Pair<OnlineTitle, Entry>> {
            // Use the same episode as latest(), including a prepared next episode with no position.
            // Correlated lookup works on API 23, without window functions.
            val label = "t.title,t.release_year,t.poster,t.rowid AS saved_order"
            val query = """SELECT m.content_id,$times,NULL,NULL,$label
                FROM $titles t JOIN $movies m ON m.content_id=t.content_id
                WHERE t.series=0 AND m.start_position>0
                UNION ALL
                SELECT e.tv_show_id||'~'||e.season_id||'~'||e.episode_id,$times,e.season_number,e.episode_number,$label
                FROM $titles t JOIN $episodes e ON e.rowid=(
                    SELECT x.rowid FROM $episodes x WHERE x.tv_show_id=t.content_id
                    ORDER BY x.timestamp DESC,x.rowid DESC LIMIT 1)
                WHERE t.series=1 AND (e.start_position>0 OR e.duration=0)
                ORDER BY timestamp DESC,saved_order DESC LIMIT ?"""
            val source = OnlineSource.RAKUTEN
            return readableDatabase.rawQuery(query, arrayOf(limit.toString())).use { row ->
                buildList {
                    while (row.moveToNext()) {
                        val id = row.getString(0)
                        if (!valid(id)) continue
                        val type = if ('~' in id) VodMediaType.TV else VodMediaType.MOVIE
                        val item = OnlineTitle(0, type, row.getString(6), if (row.isNull(7)) null else row.getInt(7),
                            "", row.getString(8), "", setOf(source), mapOf(source to id.substringBefore('~')))
                        add(item to Entry(id, row.getLong(1), row.getLong(2), row.getLong(3),
                            if (row.isNull(4)) null else row.getInt(4),
                            if (row.isNull(5)) null else row.getInt(5)))
                    }
                }
            }
        }

        fun save(entry: Entry, complete: Boolean, next: String?, title: OnlineTitle?): Boolean {
            val db = writableDatabase
            val key = entry.id.substringBefore('~')
            val series = '~' in entry.id
            db.beginTransaction()
            try {
                if (!savePosition(db, entry, complete, next)) return false
                if (title != null && (!complete || next != null)) {
                    db.execSQL("INSERT OR REPLACE INTO $titles VALUES(?,?,?,?,?)",
                        arrayOf<Any?>(key, if (series) 1 else 0, title.title.trim().take(300),
                            title.year?.takeIf { it in 1888..2100 }, poster(title.posterPath)))
                }
                if (complete && next == null) {
                    if (series) db.delete(titles, "series=1 AND content_id=? AND NOT EXISTS " +
                        "(SELECT 1 FROM $episodes WHERE tv_show_id=?)", arrayOf(key, key))
                    else db.delete(titles, "series=0 AND content_id=?", arrayOf(key))
                }
                db.setTransactionSuccessful()
                return true
            } finally {
                db.endTransaction()
            }
        }

        private fun savePosition(db: SQLiteDatabase, entry: Entry, complete: Boolean, next: String?): Boolean {
            if ('~' !in entry.id) {
                if (complete) return db.delete(movies, "content_id=?", arrayOf(entry.id)) > 0
                db.execSQL("INSERT OR REPLACE INTO $movies VALUES(?,?,?,?)",
                    arrayOf<Any?>(entry.id, entry.positionMs, entry.durationMs, entry.timestamp))
                return true
            }
            val ids = entry.id.split('~').toTypedArray()
            if (!complete) {
                db.execSQL("INSERT OR REPLACE INTO $episodes VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(ids[0], ids[1], ids[2], entry.positionMs, entry.durationMs, entry.timestamp,
                        entry.seasonNumber, entry.episodeNumber))
                return true
            }
            if (db.delete(episodes, episodeKey, ids) == 0) return false
            if (next != null) {
                val keys = next.split('~')
                // Rewatching the previous episode must not erase a later resume point.
                // RakutenVod supplies a next ID only for a numbered, consecutive episode.
                val sameSeason = keys[1] == ids[1]
                db.execSQL("INSERT OR IGNORE INTO $episodes VALUES(?,?,?,0,0,?,?,?)",
                    arrayOf<Any?>(keys[0], keys[1], keys[2], entry.timestamp, entry.seasonNumber?.takeIf { sameSeason },
                        entry.episodeNumber?.takeIf { sameSeason && it < Int.MAX_VALUE }?.plus(1)))
            }
            return true
        }
    }
}
