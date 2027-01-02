package it.lumetv.app.data

import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.core.net.toUri
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.media.tv.TvContract.WatchNextPrograms as Programs
import android.os.Build
import it.lumetv.app.MainActivity
import it.lumetv.app.home.HomeChannels
import it.lumetv.core.Channel
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Android TV exposes Watch Next to the whole household. Publishing requires an adult's opt-in. */
internal object RakutenWatchNext {
    private const val OPT_IN = "rakuten.watch_next"
    private const val PREFIX = "lume.rakuten."
    private val tokenFormat = Regex("[a-f0-9]{32}")
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val worker = CoroutineScope(SupervisorJob() + io)
    private val queue = Mutex()
    private val generation = AtomicLong()

    private fun tokens(app: Context) = app.getSharedPreferences("rakuten_watch_next", Context.MODE_PRIVATE)
    @ChecksSdkIntAtLeast(api = 26)
    private fun supported(app: Context) = Build.VERSION.SDK_INT >= 26 && HomeChannels.television(app)

    fun enabled(context: Context): Boolean {
        if (!supported(context)) return false
        val profiles = VideoProfiles.get(context)
        return !profiles.active.value.kids && profiles.prefs.getBoolean(OPT_IN, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        if (!supported(context)) return
        val profiles = VideoProfiles.get(context)
        synchronized(profiles) {
            if (profiles.active.value.kids) return
            profiles.prefs.edit { putBoolean(OPT_IN, enabled) }
            if (!enabled) clear(context)
        }
    }

    /** Keep updates and cleanup ordered, including when waiting for a queued playback write. */
    private fun publish(block: suspend () -> Unit) {
        worker.launch {
            queue.withLock {
                try { block() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* A missing or restricted TV provider must not interrupt playback. */ }
            }
        }
    }

    fun clear(context: Context) {
        val app = context.applicationContext
        if (!supported(app)) return
        generation.incrementAndGet()
        publish {
            tokens(app).edit(commit = true) { clear() }
            rows(app).forEach { remove(app, it) }
        }
    }

    fun update(context: Context, channel: Channel, positionMs: Long, durationMs: Long, finished: Boolean) {
        val app = context.applicationContext
        if (!supported(app) || !channel.isRakuten || !enabled(app)) return
        val settings = OnlineSettings.get(app)
        val epoch = generation.get()
        val profile = VideoProfiles.get(app).active.value.id
        fun valid() = epoch == generation.get() && settings.authorized(channel) && enabled(app)
        if (!valid()) return
        publish {
            if (!valid()) return@publish
            val prefs = tokens(app)
            val key = "$profile/${channel.key}"
            val existing = prefs.getString(key, null)
            if (finished) {
                if (existing != null) {
                    prefs.edit(commit = true) { remove(key) }
                    rows(app).filter { it.token == existing }.forEach { remove(app, it) }
                }
                return@publish
            }
            if (positionMs <= 0 || durationMs <= positionMs) return@publish
            val point = RakutenProgress.get(app).read(channel.key) ?: return@publish
            if (point.positionMs <= 0 || !valid()) return@publish
            val token = existing ?: UUID.randomUUID().toString().replace("-", "")
            val previous = rows(app).firstOrNull { it.token == token }
            if (!valid()) return@publish
            if (existing == null && !prefs.edit().putString(key, token).commit()) return@publish
            write(app, previous, token, channel, point)
        }
    }

    /** Never accept a raw service ID, title or stream URL from an external intent. */
    suspend fun resolve(context: Context, token: String): Channel? {
        val app = context.applicationContext
        if (!supported(app) || !tokenFormat.matches(token) || !enabled(app)) return null
        val profiles = VideoProfiles.get(app)
        val selection = profiles.selection
        val prefix = profiles.active.value.id + "/"
        val settings = OnlineSettings.get(app)
        val epoch = generation.get()
        fun valid() = epoch == generation.get() && selection == profiles.selection &&
            enabled(app) && settings.active(OnlineSource.RAKUTEN)
        if (!valid()) return null
        return withContext(io) {
            queue.withLock {
                val key = tokens(app).all.entries.singleOrNull { it.value == token && it.key.startsWith(prefix) }
                    ?.key?.removePrefix(prefix) ?: return@withLock null
                val row = runCatching { rows(app).singleOrNull { it.token == token } }.getOrNull()
                    ?: return@withLock null
                val point = RakutenProgress.get(app).read(key) ?: return@withLock null
                if (point.positionMs <= 0 || row.title.isBlank() || !valid()) return@withLock null
                settings.channel(OnlineSource.RAKUTEN, key, row.title)
                    .takeIf { valid() && settings.authorized(it) }
            }
        }
    }

    internal suspend fun flush() = withContext(io) { queue.withLock {} }

    private data class Row(val id: Long, val token: String, val title: String)

    @RequiresApi(26)
    private fun rows(app: Context): List<Row> {
        val projection = arrayOf("_id", "package_name", Programs.COLUMN_INTERNAL_PROVIDER_ID, Programs.COLUMN_TITLE)
        val result = app.contentResolver.query(Programs.CONTENT_URI, projection, null, null, null)
            ?: error("Watch Next unavailable")
        return result.use {
            buildList {
                while (it.moveToNext()) {
                    if (it.getString(1) != app.packageName) continue
                    val id = it.getString(2).orEmpty()
                    val token = id.removePrefix(PREFIX)
                    if (id.startsWith(PREFIX) && tokenFormat.matches(token))
                        add(Row(it.getLong(0), token, it.getString(3).orEmpty()))
                }
            }
        }
    }

    @RequiresApi(26)
    private fun remove(app: Context, row: Row) {
        app.contentResolver.delete(TvContract.buildWatchNextProgramUri(row.id), null, null)
    }

    @RequiresApi(26)
    private fun write(app: Context, row: Row?, token: String, channel: Channel, point: RakutenProgress.Entry) {
        val intent = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
            .setData("lumetv://rakuten/$token".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val values = ContentValues().apply {
            put(Programs.COLUMN_INTERNAL_PROVIDER_ID, PREFIX + token)
            put(Programs.COLUMN_TYPE, if ('~' in channel.key) Programs.TYPE_TV_EPISODE else Programs.TYPE_MOVIE)
            put(Programs.COLUMN_WATCH_NEXT_TYPE, Programs.WATCH_NEXT_TYPE_CONTINUE)
            put(Programs.COLUMN_TITLE, channel.name.take(300))
            put(Programs.COLUMN_SHORT_DESCRIPTION, OnlineSource.RAKUTEN.label)
            put(Programs.COLUMN_INTENT_URI, intent.toUri(Intent.URI_INTENT_SCHEME))
            put(Programs.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, point.timestamp)
            put(Programs.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, point.positionMs)
            put(Programs.COLUMN_DURATION_MILLIS, point.durationMs)
            put(Programs.COLUMN_POSTER_ART_URI, "android.resource://${app.packageName}/drawable/ic_lume")
            put(Programs.COLUMN_POSTER_ART_ASPECT_RATIO, Programs.ASPECT_RATIO_1_1)
            point.seasonNumber?.let { put(Programs.COLUMN_SEASON_DISPLAY_NUMBER, it.toString()) }
            point.episodeNumber?.let { put(Programs.COLUMN_EPISODE_DISPLAY_NUMBER, it.toString()) }
        }
        if (row == null) app.contentResolver.insert(Programs.CONTENT_URI, values)
        else app.contentResolver.update(TvContract.buildWatchNextProgramUri(row.id), values, null, null)
    }
}
