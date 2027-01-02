package it.lumetv.app.home

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.media.tv.TvContract
import android.os.Build
import android.os.Bundle
import it.lumetv.app.data.OnlineSettings
import it.lumetv.app.data.OnlineSource
import org.json.JSONArray
import org.json.JSONObject

/** Emulator-only inspection of the real provider as the owning app. Never included in the app APK. */
class HomeInspection : Instrumentation() {
    private lateinit var arguments: Bundle
    override fun onCreate(arguments: Bundle) { super.onCreate(arguments); this.arguments = arguments; start() }

    /** Keep local library fixtures independent of the enabled public catalogues and their network requests. */
    private inline fun <T> personalVideoOnly(inspect: () -> T): T {
        val settings = OnlineSettings.get(targetContext)
        val original = settings.enabled.value
        val prefs = targetContext.getSharedPreferences("online_video_sources", Context.MODE_PRIVATE)
        val implicit = OnlineSource.entries.filterNot { prefs.contains(it.name) }
        try {
            original.forEach { settings.setEnabled(it, false) }
            return inspect()
        } finally {
            val current = settings.enabled.value
            (current - original).forEach { settings.setEnabled(it, false) }
            (original - current).forEach { settings.setEnabled(it, true) }
            // A device default must not become an explicit choice after this inspection.
            prefs.edit().apply { implicit.forEach { remove(it.name) } }.commit()
        }
    }

    override fun onStart() {
        try {
            check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Only disposable emulators are supported" }
            check(Build.VERSION.SDK_INT >= 26)
            val context = targetContext
            if(arguments.getString("operation")=="unified-video-migration") {
                val result = personalVideoOnly { UnifiedCatalogueInspection.run(this, arguments) }
                finish(Activity.RESULT_OK, Bundle().apply { putString("snapshot", result.toString()) })
                return
            }
            if(arguments.getString("operation")=="unified-video-fixture") {
                val result=it.lumetv.app.playlists.UnifiedVideoFixture.run(context,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if(arguments.getString("operation")=="rakuten-player") {
                val result=it.lumetv.app.playlists.RakutenPlayerInspection.run(this,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if(arguments.getString("operation")=="online-player") {
                val result=it.lumetv.app.playlists.OnlinePlayerInspection.run(this,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if(arguments.getString("operation")=="vod-player") {
                val result=it.lumetv.app.playback.VodPlayerInspection.run(this,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if(arguments.getString("operation")=="companion") {
                val result=it.lumetv.app.companion.CompanionInspection.run(this,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if(arguments.getString("operation")=="backup") {
                val result=it.lumetv.app.playlists.BackupInspection.run(this,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if(arguments.getString("operation")=="live-search") {
                val result=it.lumetv.app.playlists.LiveSearchInspection.run(this,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if(arguments.getString("operation")=="live-editor") {
                val result=it.lumetv.app.playlists.LiveEditorInspection.run(this,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if(arguments.getString("operation")=="live-channels") {
                val result=if(arguments.getString("phase")=="guide")it.lumetv.app.playlists.LiveGuideInspection.run(context)
                else if(arguments.getString("phase") in setOf("controls","launch","flow","reopen"))
                    it.lumetv.app.playlists.LiveControlsInspection.run(this,arguments)
                else it.lumetv.app.playlists.LivePerformanceInspection.run(this,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if(arguments.getString("operation")=="channel-personalization") {
                val result=personalVideoOnly { it.lumetv.app.playlists.ChannelPersonalizationInspection.run(this,arguments) }
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            if (arguments.getString("operation") == "playback-options") {
                val result = it.lumetv.app.playback.PlaybackOptionsInspection.run(this, arguments)
                finish(Activity.RESULT_OK, Bundle().apply { putString("snapshot", result.toString()) }); return
            }
            if(arguments.getString("operation").orEmpty().startsWith("playlist-")) {
                val result=if(arguments.getString("operation")=="playlist-large")it.lumetv.app.playlists.LargePlaylistInspection.run(context,arguments)
                else if(arguments.getString("operation")=="playlist-continuous")personalVideoOnly { it.lumetv.app.playlists.ContinuousCatalogInspection.run(this,arguments) }
                else if(arguments.getString("operation")=="playlist-vod-detection")personalVideoOnly { it.lumetv.app.playlists.VodDetectionInspection.run(this,arguments) }
                else if(arguments.getString("operation")=="playlist-video-library")personalVideoOnly { it.lumetv.app.playlists.VideoLibraryInspection.run(this,arguments) }
                else if(arguments.getString("operation")=="playlist-video-metadata")personalVideoOnly { it.lumetv.app.playlists.VideoMetadataInspection.run(this,arguments) }
                else if(arguments.getString("operation")=="playlist-video-trailer")personalVideoOnly { it.lumetv.app.playlists.VideoTrailerInspection.run(this,arguments) }
                else if(arguments.getString("operation")=="playlist-video-navigation")personalVideoOnly { it.lumetv.app.playlists.VideoNavigationInspection.run(this,arguments) }
                else if(arguments.getString("operation")=="playlist-video-continuity")personalVideoOnly { it.lumetv.app.playlists.VideoContinuityInspection.run(this,arguments) }
                else if(arguments.getString("operation")=="playlist-video-performance")personalVideoOnly { it.lumetv.app.playlists.VideoPerformanceInspection.run(this,arguments) }
                else if(arguments.getString("operation")=="playlist-pages")it.lumetv.app.playlists.PlaylistPagesInspection.run(this,arguments)
                else if(arguments.getString("operation") in setOf("playlist-import-recovery","playlist-import-compatibility"))it.lumetv.app.playlists.PlaylistRecoveryInspection.run(this,arguments)
                else if(arguments.getString("operation")=="playlist-def")kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    it.lumetv.app.playlists.OnDemandInspection.run(context,requireNotNull(arguments.getString("fixtureRoot")),arguments.getString("mode")=="phone")
                } else it.lumetv.app.playlists.PlaylistInspection.run(context,arguments)
                finish(Activity.RESULT_OK,Bundle().apply {putString("snapshot",result.toString())});return
            }
            val store = AndroidHomeRowStore(context)
            when (arguments.getString("operation", "snapshot")) {
                "snapshot" -> Unit
                "publish" -> HomeChannels.publish(context)
                "remove-card" -> {
                    val key = arguments.getString("id") ?: error("Missing channel ID")
                    val program = store.rows().flatMap { store.programs(it.id) }.single { it.key == key }
                    store.deleteProgram(program.id)
                }
                "remove-row" -> store.rows().forEach { store.deleteRow(it.id) }
                else -> error("Unsupported inspection operation")
            }
            val rows = JSONArray()
            val allPrograms = JSONArray()
            store.rows().forEach { row ->
                rows.put(JSONObject().put("id", row.id).put("browsable", row.browsable))
                context.contentResolver.query(TvContract.buildPreviewProgramsUriForChannel(row.id),
                    arrayOf("_id", "channel_id", "internal_provider_id", "title", "short_description", "intent_uri", "poster_art_uri",
                        "browsable", "type", "live", "weight"), null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val item = JSONObject()
                        cursor.columnNames.forEachIndexed { index, name ->
                            item.put(name, if (cursor.isNull(index)) JSONObject.NULL else when (cursor.getType(index)) {
                                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                                else -> cursor.getString(index)
                            })
                        }
                        allPrograms.put(item)
                    }
                }
            }
            val result = JSONObject().put("rows", rows).put("programs", allPrograms).put("summary", HomeChannels.summary(context))
            finish(Activity.RESULT_OK, Bundle().apply { putString("snapshot", result.toString()) })
        } catch (error: Exception) {
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("failure", error.javaClass.simpleName + ": " + error.message); putString("at", error.stackTrace.firstOrNull { it.className.startsWith("it.lumetv.") }?.toString()) })
        }
    }
}
