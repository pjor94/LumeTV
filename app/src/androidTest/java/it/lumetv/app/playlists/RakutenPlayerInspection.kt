package it.lumetv.app.playlists

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import it.lumetv.app.MobileActivity
import it.lumetv.app.TvActivity
import it.lumetv.app.data.*
import it.lumetv.app.playback.TvPlayer
import it.lumetv.core.PlaybackMode
import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Emulator-only. Real UI, Media3 and persistence with a local, unprotected DASH sample.
 * Run save and reopen in separate instrumentation invocations to exercise process death.
 * The simulated error is raised before a stream is returned. It is not a DRM result.
 */
object RakutenPlayerInspection {
    private const val ID = "lume-local-rakuten-inspection"
    private const val NOTICE = "rakuten_privacy_notice_v1"

    fun run(runner: Instrumentation, args: Bundle): JSONObject {
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT >= 29)
        val context = runner.targetContext
        val mobile = args.getString("mode") == "phone"
        val phase = args.getString("phase", "all")
        require(phase in setOf("save", "reopen", "all", "bridge"))
        val root = requireNotNull(args.getString("fixtureRoot"))
        val fixture = FixtureVod(root)
        val pageStream = AtomicReference<ResolvedStream>()
        val failNext = AtomicBoolean()
        val provider = object : NativeVod by fixture {
            override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage {
                val films = fixture.browse(VodMediaType.MOVIE, query, page)
                return films.copy(items = films.items.map { it.copy(id = ID) })
            }
            override suspend fun resolve(id: String): ResolvedStream {
                check(id == ID)
                if (failNext.getAndSet(false)) throw SourceException("Errore di prova del catalogo")
                if (phase == "bridge") return requireNotNull(pageStream.get())
                // This is the DASH file in FixtureVod, used here as a standalone film.
                return fixture.resolve("eden~one~pilot")
            }
        }
        val checks = JSONArray()
        val result = JSONObject().put("checks", checks).put("phase", phase).put("pid", android.os.Process.myPid())
            .put("mode", if (mobile) "phone" else "tv").put("media", "local-clear-dash")
        fun <T> main(block: () -> T): T {
            val value = AtomicReference<Result<T>>()
            runner.runOnMainSync { value.set(runCatching(block)) }
            return value.get().getOrThrow()
        }
        fun await(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 16_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (main(condition)) { checks.put(label); return }
                Thread.sleep(80)
            }
            error("Timeout: $label")
        }
        fun views() = WindowInspector.getGlobalWindowViews().asReversed().asSequence()
            .filterIsInstance<ViewGroup>().flatMap { it.descendants }.filter { it.isShown && it.hasWindowFocus() }
        fun click(label: String) = await("press $label") {
            val view = views().firstOrNull { it.isEnabled && it.isClickable &&
                (it.tag == label || it.contentDescription == label || (it as? TextView)?.text == label) }
            if (!mobile) view?.requestFocus()
            view?.performClick() == true
        }
        val store = RakutenProgress.get(context)
        fun saved() = runBlocking { store.flush(); store.read(ID) }
        fun removeFixture() = runBlocking {
            val session = requireNotNull(store.session(ID))
            store.enqueue(session, 45_000, 45_000, isAd = false, ended = true)
            store.flush()
        }
        val settings = OnlineSettings.get(context)
        val sources = settings.enabled.value
        check(!VideoProfiles.get(context).active.value.kids && !RakutenWatchNext.enabled(context))
        check(sources.none { OnlineSettings.needsAccount(it) })
        PersonalPlaylistRepository.get(context).configureVideoMetadataForTests(TmdbClient(""))
        val prefs = context.getSharedPreferences("online_video_sources", Context.MODE_PRIVATE)
        val implicit = OnlineSource.entries.filterNot { prefs.contains(it.name) }
        val notice = prefs.getBoolean(NOTICE, false)
        fun launch(resume: Boolean, restart: Boolean = false) {
            // Stopping the player can restore the retained detail page, including its extra actions.
            await("catalogue or details visible") {
                views().any { it.tag == "video_detail" || it.tag == "online_grid" }
            }
            if (!main { views().any { it.tag == "video_detail" } }) {
                click("online_tab_MOVIE")
                click("Film di prova, Rakuten TV")
            }
            await(if (resume) "resume offered" else "film ready") {
                views().any { it.tag == "video_detail" } && views().any {
                    it.tag == "video_play" && it.isEnabled &&
                        (it as TextView).text.toString() == (if (resume) "Riprendi" else "Guarda")
                } && (!resume || views().any { it.tag == "video_resume" && (it as TextView).text.isNotBlank() })
            }
            val prompt = !prefs.getBoolean(NOTICE, false)
            if (restart && !mobile && !main { views().any { it.tag == "video_restart" } }) click("video_more_actions")
            click(if (restart) "video_restart" else "video_play")
            if (prompt) click("Continua")
        }
        var activity: ComponentActivity? = null
        var player: TvPlayer? = null
        var preserve = false
        val restore = fixture.install(settings, OnlineSource.RAKUTEN, provider)
        try {
            if (phase != "reopen") removeFixture()
            (sources - OnlineSource.RAKUTEN).forEach { settings.setEnabled(it, false) }
            settings.setEnabled(OnlineSource.RAKUTEN, true)
            val screen = runner.startActivitySync(Intent(context, if (mobile) MobileActivity::class.java else TvActivity::class.java)
                .setAction(Intent.ACTION_VIEW).setData(Uri.parse("lumetv://catalog"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
            activity = screen
            await("activity ready") { screen.hasWindowFocus() }
            val owner = main {
                screen.javaClass.getDeclaredField(if (mobile) "player" else "tvPlayer")
                    .apply { isAccessible = true }.get(screen) as TvPlayer
            }
            player = owner
            fun playing(range: LongRange): Boolean {
                val state = owner.snapshot
                return state.playing && state.duration > 40_000 && state.mode == PlaybackMode.VOD &&
                    state.channel?.isRakuten == true && state.channel.key == ID && state.position in range
            }
            fun stop() {
                main { owner.stop() }
                await("selection cleared") { owner.snapshot.channel == null }
            }
            if (!main { views().any { it.tag == "online_grid" } }) click("Video")
            if (phase == "bridge") {
                await("native player connected") { owner.isConnected }
                click("online_tab_MOVIE")
                await("fixture catalogue ready") { views().any { it.contentDescription == "Film di prova, Rakuten TV" } }
                val bridge = main {
                    FixturePlayerPage(screen, root, owner) { stream, title, startMs ->
                        pageStream.set(stream)
                        owner.selectAt(settings.channel(OnlineSource.RAKUTEN, ID, title), mobile, startMs)
                        screen.javaClass.getDeclaredMethod("openPlayback").apply { isAccessible = true }.invoke(screen)
                    }
                }
                try {
                    main { bridge.open() }
                    await("remote page received native playback states") {
                        bridge.update()
                        bridge.complete && playing(5000L..20_000L)
                    }
                    result.put("events", bridge.events).put("positionMs", main { owner.snapshot.position })
                        .put("firstPositionMs", requireNotNull(bridge.firstPositionMs))
                } finally {
                    main { bridge.close() }
                }
                stop()
                return result
            }
            if (phase != "reopen") {
                launch(resume = false)
                await("synthetic DASH advances") { playing(500L..10_000L) }
                main { owner.seek(15_000) }
                await("seek takes effect") { playing(15_000L..25_000L) }
                main { owner.togglePause() }
                await("paused after seek") { !owner.snapshot.playing && owner.snapshot.position >= 15_000 }
                val paused = requireNotNull(saved())
                check(paused.positionMs in 15_000L..25_000L)
                result.put("pausedMs", paused.positionMs)
                stop()
            }
            val before = requireNotNull(saved())
            check(before.positionMs in 15_000L..25_000L)
            result.put("savedMs", before.positionMs)
            if (phase == "save") {
                preserve = true
                return result
            }
            failNext.set(true)
            launch(resume = true, restart = true)
            await("simulated provider failure") { !failNext.get() && owner.snapshot.error != null }
            stop()
            check(saved() == before) { "A failed restart changed the persisted position" }
            checks.put("failure preserves saved position")
            launch(resume = true)
            await("resume from persistent history") { playing(before.positionMs - 500..before.positionMs + 5_000) }
            result.put("resumedMs", main { owner.snapshot.position })
            stop()
            launch(resume = true, restart = true)
            await("restart from beginning") { playing(200L..5_000L) }
            stop()
            val restarted = requireNotNull(saved())
            check(restarted.positionMs in 0L..6_000L)
            launch(resume = restarted.positionMs > 0)
            await("second playback") { playing(100L..9_000L) }
            main { owner.seek(15_000) }
            await("second seek") { playing(15_000L..25_000L) }
            main { owner.togglePause() }
            await("paused before clearing fixture") { !owner.snapshot.playing }
            // Invalidate only the fixture, preserving other history on the emulator.
            removeFixture()
            check(saved() == null)
            main { owner.reopenVideo() }
            await("cleared point cannot be recovered from loaded player") { playing(100L..5_000L) }
            stop()
            return result.put("restartedMs", restarted.positionMs)
        } finally {
            main { player?.stop(); activity?.finish() }
            runner.waitForIdleSync()
            restore()
            if (!preserve) removeFixture()
            if (OnlineSource.RAKUTEN !in sources) settings.setEnabled(OnlineSource.RAKUTEN, false)
            sources.forEach { settings.setEnabled(it, true) }
            prefs.edit().apply {
                implicit.forEach { remove(it.name) }
                if (!notice) remove(NOTICE)
            }.commit()
        }
    }
}
