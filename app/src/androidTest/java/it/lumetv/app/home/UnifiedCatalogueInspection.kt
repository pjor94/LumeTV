// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.home

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.BuildConfig
import it.lumetv.app.MobileActivity
import it.lumetv.app.TvActivity
import it.lumetv.app.data.*
import it.lumetv.app.playback.TvPlayer
import it.lumetv.app.ui.*
import it.lumetv.core.PlaybackMode
import it.lumetv.core.PlaybackTarget
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** End-to-end migration checks. Only a fresh opted-in emulator may contain these synthetic profiles. */
internal object UnifiedCatalogueInspection {
    fun run(runner: Instrumentation, args: Bundle): JSONObject {
        check(BuildConfig.DEBUG && Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT >= 29)
        check(args.getString("disposableLumeAvd") == "yes")
        val context = runner.targetContext
        val root = requireNotNull(args.getString("fixtureRoot"))
        require(Uri.parse(root).host == "10.0.2.2")
        val mobile = args.getString("mode") == "phone"
        val dir = File(context.cacheDir, "unified").apply { mkdirs() }
        val checks = JSONArray()
        fun record(label: String) {
            checks.put(label)
            dir.resolve("progress.json").writeText(checks.toString())
        }
        fun <T> main(block: () -> T): T {
            val result = AtomicReference<Result<T>>()
            runner.runOnMainSync { result.set(runCatching(block)) }
            return result.get().getOrThrow()
        }
        fun <T> io(block: suspend () -> T) = runBlocking(Dispatchers.IO) { block() }
        fun shot(name: String) {
            Thread.sleep(250)
            runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                dir.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        }
        fun views(v: View): List<View> = if (!v.isShown) emptyList() else listOf(v) +
            if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()
        fun all() = WindowInspector.getGlobalWindowViews().flatMap(::views)
        fun tag(key: String) = all().lastOrNull { it.tag == key }
        fun await(label: String, test: () -> Boolean) {
            val end = System.currentTimeMillis() + 18000
            while (System.currentTimeMillis() < end) {
                if (main(test)) { record(label); return }
                Thread.sleep(100)
            }
            shot("failure")
            val state = main { all().mapNotNull { it.tag as? String ?: (it as? TextView)?.text?.toString() } }
            dir.resolve("error.txt").writeText("$label\n$state")
            error(label)
        }
        fun click(key: String) = await("click $key") {
            tag(key)?.let { it.isEnabled && it.performClick() } == true
        }
        fun label(name: String) = await("choose $name") {
            val text = all().lastOrNull { it is TextView && it.text.toString() == name ||
                it.contentDescription?.toString() == name }
            val action = generateSequence(text) { it.parent as? View }.firstOrNull { it.isClickable && it.isEnabled }
            action?.performClick() == true
        }
        val repo = PersonalPlaylistRepository.get(context)
        val profiles = VideoProfiles.get(context)
        io { repo.local() }
        check(repo.state.value.isEmpty() && !profiles.hasPin && profiles.active.value.id == VideoProfiles.DEFAULT)
        repo.videoMetadata.setEnabled(false)
        val count = args.getString("size")?.toIntOrNull()?.coerceIn(30, 50000) ?: 500
        fun seed(name: String, code: String, size: Int) = io {
            val text = buildString {
                appendLine("#EXTM3U")
                for (i in 1..size) {
                    val group = if (i % 2 == 0) "Famiglia" else "Avventura"
                    appendLine("#EXTINF:-1 type=\"movie\" tvg-id=\"$code-$i\" group-title=\"$group\" year=\"${2015 + i % 10}\" genre=\"Commedia\",$code ${i.toString().padStart(5, '0')}")
                    appendLine("$root/video.mp4?movie=$code-$i")
                }
                for (i in 1..3) {
                    appendLine("#EXTINF:-1 type=\"series\" group-title=\"Serie\",$code Orbita S01E0$i")
                    appendLine("$root/video.mp4?episode=$code-$i")
                }
            }
            repo.prepareFile(text.toByteArray(), allowHttp = true).use { repo.save(name, it) }
        }
        val a = seed("Cinema A", "Alba", count)
        val b = seed("Cinema B", "Borea", 30)
        val c = seed("Cinema C", "Cielo", 30)
        val prefs = profiles.prefs
        val chosen = setOf(VideoRules.personalKey(a), VideoRules.personalKey(b))
        VideoRules.setServices(prefs, chosen)
        VideoRules.save(prefs, listOf(VideoRule("Classici", VideoQuery(yearFrom = 2022))))
        val resumed = io { repo.videos(VideoQuery(source = a, limit = 1)).rows.single() }
        PersonalPlaybackStore.get(context).write(a, PlaybackTarget(resumed.id, PlaybackMode.VOD), 9000L, 90000L)
        val ids = setOf(a, b)
        fun films(q: VideoQuery) = io { repo.videos(q.copy(kind = VodKind.MOVIE, sources = ids, limit = 8)) }
        check(films(VideoQuery()).total == count + 30)
        check(films(VideoQuery(source = c)).total == 0)
        check(films(VideoQuery(group = "Famiglia")).total == count / 2 + 15)
        check(films(VideoQuery(watchState = VideoWatchState.IN_PROGRESS)).total == 1)
        record("Source intersection, categories, history and count")
        val launch = Intent(context, if (mobile) MobileActivity::class.java else TvActivity::class.java)
            .setAction(Intent.ACTION_VIEW).setData(Uri.parse("lumetv://catalog")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        var activity = runner.startActivitySync(launch) as ComponentActivity
        fun back() = main { activity.onBackPressedDispatcher.onBackPressed() }
        fun recreate() {
            val monitor = runner.addMonitor(activity.javaClass.name, null, false)
            main { activity.recreate() }
            activity = requireNotNull(runner.waitForMonitorWithTimeout(monitor, 12000)) as ComponentActivity
            runner.removeMonitor(monitor)
        }
        fun grid() = tag("online_grid") as? RecyclerView
        fun entries() = (grid()?.adapter as? UnifiedVideoGrid)?.currentList.orEmpty()
        fun cards() = entries().filterIsInstance<VideoEntry.Card>()
        fun carousel() = entries().filterIsInstance<VideoEntry.Carousel>().firstOrNull()?.slides.orEmpty()
        fun openFirst() = await("Open poster") {
            grid()?.findViewHolderForAdapterPosition(0)?.itemView?.performClick() == true
        }
        fun player() = activity.javaClass.getDeclaredField(if (mobile) "player" else "tvPlayer")
            .apply { isAccessible = true }.get(activity) as TvPlayer
        val start = System.currentTimeMillis()
        label("Video")
        await("Only unified root, direct profiles and categories") {
            grid() != null && tag("video_home") == null && tag("online_profiles") != null && tag("online_categories") != null
        }
        await("First usable home") { carousel().isNotEmpty() }
        val firstMs = System.currentTimeMillis() - start
        await("Filtered carousel with both selected lists") {
            carousel().size >= 5 && carousel().map { it.card.personal.single().source }.toSet() == ids
        }
        await("Saved rule and continue use unified shelves") {
            val headings = entries().filterIsInstance<VideoEntry.Heading>()
            headings.any { it.title == "Classici" } && headings.any { it.title == "Continua a guardare" }
        }
        shot("01-home")
        val slides = main { carousel().size }
        if (count >= 5000) check(slides == 10)
        click("online_settings")
        click("video_service_lists")
        await("Two named playlists, third list excluded") {
            fun checked(id: String) = (tag("video_service_personal:$id") as? android.widget.CheckBox)?.isChecked
            checked(a) == true && checked(b) == true && checked(c) == false
        }
        shot("09-sources")
        click("video_lists_apply")
        click("video_services_apply")
        click("online_collections")
        label("Classici")
        await("Legacy collection keeps all personal sources only") {
            cards().isNotEmpty() && cards().all { it.online == null && it.personal.all { row -> (row.year ?: 0) >= 2022 } }
        }
        back()
        await("Collection returns to filtered home") { carousel().size == slides }
        click("online_tab_MOVIE")
        click("online_collections")
        label("Salva raccolta")
        await("New collection prompt") {
            val input = all().filterIsInstance<EditText>().lastOrNull() ?: return@await false
            input.setText("Preferiti di prova")
            input.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
            true
        }
        await("Saved rule contains stable selected list IDs") {
            VideoRules.collections(prefs).any { it.name == "Preferiti di prova" && it.query.sources == ids &&
                it.query.kind == VodKind.MOVIE && VideoRules.ruleServices(it.query) == chosen }
        }
        click("online_tab_ALL")
        await("Home reopens after saving collection") { carousel().size == slides }
        click("online_collections")
        label("Personalizza la home")
        label("Preferiti di prova")
        label("Nascondi")
        await("Personalized row hidden") { "rule:Preferiti di prova" in VideoRules.hidden(prefs) }
        click("online_collections")
        label("Gestisci raccolte")
        label("Preferiti di prova")
        label("Rinomina")
        await("Rename rule") {
            val input = all().filterIsInstance<EditText>().lastOrNull() ?: return@await false
            input.setText("Film scelti")
            input.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
            true
        }
        await("Rename preserves hidden row") { "rule:Film scelti" in VideoRules.hidden(prefs) &&
            "rule:Preferiti di prova" !in VideoRules.hidden(prefs) }
        val child = io {
            profiles.setPin("7483")
            profiles.save("Junior", true, mapOf(a to setOf("Famiglia")))
        }
        val restricted = io { profiles.save("Piccoli", true) }
        io { check(profiles.select(child.id)) }
        await("Child carousel shows only permitted titles") {
            tag("online_settings") == null && tag("online_profiles") != null && carousel().size >= 4 &&
                carousel().all { it.card.personal.single().let { row -> row.source == a &&
                    row.title.substringAfterLast(" ").toInt() % 2 == 0 } }
        }
        shot("10-child")
        click("online_tab_MOVIE")
        await("No namesakes in child grid") { cards().size >= 10 && cards().all { card ->
            card.online == null && card.personal.all { row -> row.source == a && row.title.substringAfterLast(" ").toInt() % 2 == 0 }
        } }
        openFirst()
        await("Child may open a permitted film") { tag("video_play")?.isEnabled == true }
        back()
        check(!io { profiles.select(VideoProfiles.DEFAULT, "1122") })
        check(io { profiles.select(restricted.id, "7483") })
        await("No allowed categories leaves protected profile picker") {
            tag("online_grid") == null && tag("online_profiles") != null && tag("online_settings") == null
        }
        check(io { profiles.select(VideoProfiles.DEFAULT, "7483") })
        await("Adult profile scope restored") { tag("online_settings") != null &&
            carousel().size == slides && carousel().map { it.card.personal.single().source }.toSet() == ids }
        click("online_tab_MOVIE")
        await("Movie grid excludes unselected list") { cards().size >= 12 && cards().all { it.personal.all { row -> row.source in ids } } }
        click("online_sort")
        label("Aggiunti di recente")
        await("Old movie sort stored for this profile") { VideoRules.unifiedOrder(prefs, "MOVIE", true) == VideoOrder.ADDED }
        click("online_filters")
        await("Filters loaded") { tag("video_filters_apply") != null }
        shot("02-filters")
        click("video_filters_apply")
        click("online_categories")
        await("Original groups available") { tag("video_categories") != null }
        shot("03-categories")
        back()
        click("online_find")
        await("Voice and scoped search") { tag("video_voice_search") != null }
        fun search(text: String) = main { (tag("online_search") as EditText).setText(text) }
        search("commedie anni 90")
        await("Interpret Italian search") { tag("video_phrase") != null }
        search("Alba 00002")
        await("Find exact movie") { cards().singleOrNull()?.name == "Alba 00002" }
        shot("04-search")
        recreate()
        await("Restore filtered search after recreation") { cards().singleOrNull()?.name == "Alba 00002" }
        openFirst()
        await("Title detail without autoplay") { tag("video_play")?.isEnabled == true && player().snapshot.channel == null }
        shot("05-detail")
        if (main { tag("video_hide_title") == null }) click("video_more_actions")
        click("video_hide_title")
        await("Hidden item removed, original search restored") { grid() != null && cards().isEmpty() && tag("online_search") != null }
        click("online_find")
        click("online_collections")
        shot("06-collections")
        label("Titoli nascosti")
        await("Recovery available") { cards().singleOrNull()?.name == "Alba 00002" }
        openFirst()
        click("video_hide_title")
        await("Restored without opening old library") { grid() != null && prefs.getStringSet("vod14.hiddenTitles", null).orEmpty().isEmpty() }
        back()
        click("online_tab_TV")
        await("Series grouped per source") { cards().size == 2 && cards().all { it.personal.single().isSeries } }
        openFirst()
        await("Episodes available") { tag("video_play")?.isEnabled == true }
        shot("07-series")
        back()
        click("online_tab_MOVIE")
        await("Movies available after series") { cards().isNotEmpty() && cards().all { it.type == VodMediaType.MOVIE } }
        if (!mobile) {
            main { grid()?.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            await("TV directional focus") { grid()?.hasFocus() == true }
        }
        val toPlay = main { cards().first().personal.single() }
        openFirst()
        await("Film ready") { tag("video_play")?.isEnabled == true }
        click("video_play")
        await("Lume player playing synthetic local movie") { player().snapshot.let { it.playing && it.mode == PlaybackMode.VOD && it.channel?.id == toPlay.id } }
        shot("08-playback")
        main { player().stop() }
        await("Stop returns to the same personal movie detail") {
            player().snapshot.channel == null && tag("video_play")?.isEnabled == true
        }
        back()
        await("Back after Stop restores the scoped movie grid") {
            cards().any { card -> card.personal.any { it.key == toPlay.key } }
        }
        return JSONObject().put("mode", args.getString("mode")).put("checks", checks).put("firstHomeMs", firstMs)
            .put("slides", slides).put("movies", count + 60).put("included", count + 30).put("played", toPlay.title)
    }
}
