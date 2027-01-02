package it.lumetv.app.playlists

import android.content.Context
import android.os.Build
import android.os.Bundle
import it.lumetv.app.BuildConfig
import it.lumetv.app.data.*
import it.lumetv.core.PlaybackMode
import it.lumetv.core.PlaybackTarget
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Test APK only. Leave one local list on an explicitly selected temporary AVD for manual UI checks. */
object UnifiedVideoFixture {
    private const val COLD = "Cold Blood - senza pace"
    private const val RUN = "Run Hide Fight: Sotto Assedio"
    private const val DOCS = "Documentari"
    private const val SERIES = "Serie"

    private data class Sample(
        val title: String, val year: Int?, val group: String, val image: String = "", val scene: String = ""
    )

    fun run(context: Context, args: Bundle): JSONObject = runBlocking(Dispatchers.IO) {
        check(BuildConfig.DEBUG && Build.HARDWARE in setOf("ranchu", "goldfish"))
        require(args.getString("disposableLumeAvd") == "yes") { "Requires an explicitly opted-in disposable AVD" }
        val repo = PersonalPlaylistRepository.get(context)
        val profiles = VideoProfiles.get(context)
        fun checkEmpty() {
            check(profiles.active.value.id == VideoProfiles.DEFAULT && !profiles.active.value.kids)
            check(repo.state.value.isEmpty() && repo.videoSources.value.isEmpty()) { "Expected an empty playlist library" }
        }
        repo.local()
        checkEmpty()
        val samples = samples(context, args.getString("artwork") == "rakuten")
        val data = buildString {
            appendLine("#EXTM3U")
            samples.forEachIndexed { index, item ->
                val series = item.group == SERIES
                for (part in 1..(if (series) 2 else 1)) {
                    append("#EXTINF:-1 type=\"").append(if (series) "episode" else "movie").append("\"")
                    append(" tvg-id=\"unified-$index-$part\" group-title=\"${item.group}\" genre=\"${item.group}\"")
                    item.year?.let {
                        append(" year=\"$it\"")
                        if (series) append(" series-year=\"$it\"")
                    }
                    if (item.image.isNotBlank()) append(" poster=\"${item.image}\"")
                    if (item.scene.isNotBlank()) append(" backdrop=\"${item.scene}\"")
                    append(",").append(item.title)
                    if (series) append(" S01E0$part")
                    appendLine()
                    // Reserved, non-resolving domain. There is deliberately no playable media in this list.
                    appendLine("https://lume-fixture.invalid/video/$index-$part.mp4")
                }
            }
        }
        val source = repo.prepareFile(data.toByteArray()).use { draft ->
            check(draft.report.count == samples.size + 1 && draft.report.excluded == 0)
            checkEmpty()
            repo.save("Cinema di prova", draft)
        }
        val rows = repo.videos(VideoQuery(source = source, collapseSeries = false)).rows
        val cold = rows.single { it.title == COLD && it.year == 2019 }
        val run = rows.single { it.title == RUN && it.year == 2021 }
        val doc = rows.single { DOCS in it.groups }
        val episode = rows.single { it.episode == 1 && it.season == 1 }
        val history = PersonalPlaybackStore.get(context)
        fun progress(item: VideoItem, minutes: Long, duration: Long) {
            history.write(source, PlaybackTarget(item.id, PlaybackMode.VOD), minutes * 60_000, duration * 60_000)
        }
        progress(doc, 24, 50)
        progress(episode, 7, 25)
        progress(cold, 32, 91)
        val prefs = profiles.prefs
        val editor = prefs.edit().putStringSet("favorites", prefs.getStringSet("favorites", emptySet()).orEmpty() + run.id)
        VideoSaves.change(prefs, editor, run.key, true)
        check(editor.commit())
        repo.toggleSavedSeries(repo.videos(VideoQuery(source = source)).rows.single { it.isSeries })

        val saved = repo.videos(VideoQuery(source = source, savedOnly = true)).total
        val resume = repo.videos(VideoQuery(source = source, shelf = VideoShelf.CONTINUE)).total
        val docs = repo.videos(VideoQuery(source = source, documentaries = true)).total
        check(saved == 2 && resume == 3 && docs >= 1) { "Unexpected counts: $saved saved, $resume resumable, $docs documentaries" }
        JSONObject().put("entries", rows.size).put("saved", saved).put("continue", resume).put("documentaries", docs)
            .put("posters", samples.count { it.image.isNotEmpty() })
            .put("coldPoster", samples[0].image.isNotEmpty()).put("runPoster", samples[1].image.isNotEmpty())
            .put("documentaryPoster", samples[2].image.isNotEmpty()).put("seriesPoster", samples[3].image.isNotEmpty())
    }

    /** Only public catalogue GETs. No offers, accounts, playback requests, or replacement adapters. */
    private suspend fun samples(context: Context, artwork: Boolean): List<Sample> {
        val movies = mutableListOf<NativeTitle>()
        var documentary: NativeTitle? = null
        var series: NativeTitle? = null
        fun movie(title: String, year: Int) = movies.firstOrNull {
            VodTitleMatcher.fold(it.title) == VodTitleMatcher.fold(title) && (it.year == year || it.year == null)
        }
        if (artwork && OnlineSettings.get(context).active(OnlineSource.RAKUTEN)) withTimeoutOrNull(25_000) {
            val catalog = RakutenVod.visitor(context)
            // A filtered public page can be empty, while still advertising later matches.
            suspend fun load(type: VodMediaType, request: suspend (Int) -> NativePage): List<NativeTitle> {
                for (number in 1..3) {
                    val page = try { request(number) } catch (_: SourceException) { return emptyList() }
                    val rows = page.items.filter { row ->
                        row.type == type && row.title.length in 1..120 && row.title.none(Char::isISOControl) &&
                            "://" !in row.title && '=' !in row.title && '"' !in row.title && poster(row.poster).isNotBlank()
                    }
                    if (rows.isNotEmpty() || !page.more) return rows
                }
                return emptyList()
            }
            val film = VodMediaType.MOVIE
            movies += load(film) { catalog.browse(film, "", it) }
            if (movie(COLD, 2019) == null) movies += load(film) { catalog.browse(film, "Cold Blood", it) }
            if (movie(RUN, 2021) == null) movies += load(film) { catalog.browse(film, "Run Hide Fight", it) }
            documentary = load(film) { catalog.collection(VodCollection.DOCUMENTARIES, "", it) }.firstOrNull()
            series = load(VodMediaType.TV) { catalog.browse(VodMediaType.TV, "Sweet Revenge", it) }.firstOrNull()
        }
        fun sample(row: NativeTitle?, title: String, year: Int?, group: String) =
            Sample(title, year, group, poster(row?.poster), poster(row?.backdrop))
        val extras = movies.distinctBy { VodTitleMatcher.fold(it.title) }.filter { row ->
            listOf(COLD, RUN, documentary?.title.orEmpty()).none { VodTitleMatcher.fold(it) == VodTitleMatcher.fold(row.title) }
        }
        return buildList {
            add(sample(movie(COLD, 2019), COLD, 2019, "Thriller"))
            add(sample(movie(RUN, 2021), RUN, 2021, "Thriller"))
            add(sample(documentary, documentary?.title ?: "I sentieri dell’acqua", documentary?.year, DOCS))
            add(sample(series, series?.title ?: "Orbita", series?.year, SERIES))
            listOf("Il faro", "Un nuovo inverno", "La casa sul lago").forEachIndexed { index, title ->
                val row = extras.getOrNull(index)
                add(sample(row, row?.title ?: title, row?.year, "Film"))
            }
        }
    }

    private fun poster(raw: String?): String {
        val url = raw?.takeIf { it.length <= 2048 }?.toHttpUrlOrNull() ?: return ""
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) return ""
        if (!url.host.endsWith(".wuaki.tv") && !url.host.endsWith(".rakuten.tv")) return ""
        if (url.encodedPath.lowercase().substringAfterLast('.') !in setOf("jpg", "jpeg", "png", "webp")) return ""
        return url.newBuilder().query(null).fragment(null).build().toString()
    }
}
