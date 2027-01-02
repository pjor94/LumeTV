package it.lumetv.app.playlists

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.TextView
import androidx.activity.ComponentActivity
import it.lumetv.app.MobileActivity
import it.lumetv.app.TvActivity
import it.lumetv.app.data.*
import it.lumetv.app.playback.TvPlayer
import it.lumetv.core.PlaybackMode
import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Only the provider transport is simulated. The catalogue, Media3 service and player controls are real. */
internal class FixtureVod(private val root: String, private val seriesOnly: Boolean = false) : NativeVod {
    override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage {
        val items = listOf(NativeTitle("film", VodMediaType.MOVIE, "Film di prova", 2024, "Filmato sintetico."),
            NativeTitle("eden", VodMediaType.TV, "Eden"), NativeTitle("serie", VodMediaType.TV, "Serie di prova"))
        return NativePage(items.filter { page == 1 && (!seriesOnly || it.type == VodMediaType.TV) &&
            (type == null || type == it.type) && it.title.contains(query, ignoreCase = true) })
    }
    override suspend fun seasons(seriesId: String) = listOf(NativeSeason("one", "Stagione 1"))
    override suspend fun episodes(seriesId: String, seasonId: String) =
        listOf(NativeEpisode("$seriesId~$seasonId~pilot", "Prima puntata"))
    override suspend fun resolve(id: String): ResolvedStream {
        require(id == "film" || id == "eden~one~pilot")
        return if (id == "film") ResolvedStream("$root/test.m3u8", "application/x-mpegURL")
        else ResolvedStream("$root/test.mpd", "application/dash+xml")
    }

    /** Test APK only. No overrides or test endpoints exposed by production code. */
    @Suppress("UNCHECKED_CAST")
    fun install(settings: OnlineSettings, source: OnlineSource, replacement: NativeVod = this): () -> Unit {
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Uri.parse(root).host == "10.0.2.2")
        val field = settings.javaClass.getDeclaredField("adapters\$delegate").apply { isAccessible = true }
        val adapters = (field.get(settings) as Lazy<MutableMap<OnlineSource, NativeVod>>).value
        val old = adapters.getValue(source)
        adapters[source] = replacement
        return { adapters[source] = old }
    }
}

object OnlinePlayerInspection {
    fun run(runner: Instrumentation, args: Bundle): JSONObject {
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT >= 29)
        val context = runner.targetContext
        val mobile = args.getString("mode") == "phone"
        val fixture = FixtureVod(requireNotNull(args.getString("fixtureRoot")))
        val checks = JSONArray()
        fun <T> main(block: () -> T): T {
            val result = AtomicReference<Result<T>>()
            runner.runOnMainSync { result.set(runCatching(block)) }
            return result.get().getOrThrow()
        }
        fun capture(label: String) {
            runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.cacheDir, "online-$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        }
        fun await(label: String, test: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 16_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (main(test)) { checks.put(label); return }
                Thread.sleep(100)
            }
            capture("failure")
            error(label)
        }
        fun all(view: View): List<View> = listOf(view) + if (view is ViewGroup)
            (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()
        fun views() = WindowInspector.getGlobalWindowViews().asReversed().flatMap(::all).filter { it.isShown }
        fun click(label: String) = await("press $label") {
            val view = views().firstOrNull { it.isEnabled && it.isClickable &&
                (it.tag == label || it.contentDescription == label || (it as? TextView)?.text == label) }
            if (!mobile) view?.requestFocus()
            view?.performClick() == true
        }
        val settings = OnlineSettings.get(context)
        val original = settings.enabled.value
        PersonalPlaylistRepository.get(context).configureVideoMetadataForTests(TmdbClient(""))
        val restore = fixture.install(settings, OnlineSource.PLUTO)
        OnlineSource.entries.forEach { settings.setEnabled(it, it == OnlineSource.PLUTO) }
        val activity = runner.startActivitySync(Intent(context, if (mobile) MobileActivity::class.java else TvActivity::class.java)
            .setAction(Intent.ACTION_VIEW).setData(Uri.parse("lumetv://catalog"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val launches = AtomicInteger()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                launches.incrementAndGet()
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        runner.addMonitor(monitor)
        try {
            await("Lume owns focus") { activity.hasWindowFocus() }
            val player = main {
                activity.javaClass.getDeclaredField(if (mobile) "player" else "tvPlayer")
                    .apply { isAccessible = true }.get(activity) as TvPlayer
            }
            if (!main { views().any { it.tag == "online_grid" } }) click("Video")
            val series = args.getString("title") == "series"
            // The home carousel and its poster rows need not fit in the same viewport.
            click(if (series) "online_tab_TV" else "online_tab_MOVIE")
            click(if (series) "Eden, Pluto TV" else "Film di prova, Pluto TV")
            await("full details open") {
                views().any { it.tag == "video_detail" } &&
                    views().any { it.tag == "video_play" && it.isEnabled } &&
                    views().any { it.tag == "video_saved" }
            }
            if (series) await("inline season and episode list") {
                views().any { it.tag == "online_seasons" } && views().any { it.tag == "online_episodes" } &&
                    views().any { it.tag == "online_episode_title" && (it as TextView).text == "Prima puntata" }
            }
            capture("details")
            click(if (series) "online_episode_play" else "video_play")
            await("native VOD playing") {
                val state = player.snapshot
                state.playing && state.position > 500 && state.duration > 40_000 &&
                    state.mode == PlaybackMode.VOD && state.channel?.isOnlineVod == true &&
                    state.channel?.key == (if (series) "eden~one~pilot" else "film")
            }
            capture("playing")
            if (mobile) {
                click("player_favorite")
                await("save the current film or series in online favourites") {
                    OnlineFavorites.list(context).singleOrNull()?.nativeIds?.get(OnlineSource.PLUTO) ==
                        (if (series) "eden" else "film")
                }
                click("player_favorite")
                await("remove online favourite") { OnlineFavorites.list(context).isEmpty() }
            }
            main { player.togglePause() }
            await("native pause") { !player.snapshot.playing }
            main { player.seek(15_000); player.resumePlayback() }
            await("native seek and resume") { player.snapshot.playing && player.snapshot.position >= 15_000 }
            main { player.reopenVideo() }
            await("resolving the same title preserves progress") { player.snapshot.playing && player.snapshot.position >= 15_000 }
            await("no external activity or web player") { launches.get() == 0 &&
                views().none { it.javaClass.name.contains("WebView") } }
            val restoreSecond = fixture.install(settings, OnlineSource.LA7)
            try {
                settings.setEnabled(OnlineSource.LA7, true)
                settings.setEnabled(OnlineSource.PLUTO, false)
                await("disabling provider stops playback") { player.snapshot.channel == null }
                await("catalogue returns after stop") { views().any { it.tag == "online_grid" } }
                click("online_tab_TV")
                await("new provider available") { views().any { it.contentDescription == "Eden, La7Play" } }
            } finally {
                restoreSecond()
            }
            return JSONObject().put("checks", checks).put("mode", if (mobile) "phone" else "tv")
        } finally {
            runner.removeMonitor(monitor)
            main { activity.finish() }
            restore()
            OnlineSource.entries.forEach { settings.setEnabled(it, it in original) }
        }
    }
}
