package it.lumetv.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.core.view.doOnNextLayout
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.PersonalPlaylistRepository
import it.lumetv.app.data.VideoArtworkRepository
import it.lumetv.app.data.VideoItem
import it.lumetv.app.data.VideoQuery
import it.lumetv.app.ui.TvStyle.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Keep the season controls above the list while swiping through a long season on a phone. */
internal class VideoSeriesScroll(context: Context) : NestedScrollView(context) {
    var episodes: View? = null
    override fun onNestedPreScroll(target: View, dx: Int, dy: Int, consumed: IntArray, type: Int) {
        val section = episodes
        if (section != null && target.parent === section) {
            val distance = section.top - scrollY
            // Before the first episode or beyond the last, move the page first. At the ends of
            // the list NestedScrollView receives the remaining scroll delta in onNestedScroll.
            if (dy > 0 && distance > 0 || dy < 0 && distance < 0) {
                val old = scrollY
                scrollBy(0, if (dy > 0) minOf(distance, dy) else maxOf(distance, dy))
                consumed[1] += scrollY - old
                return
            }
        }
        super.onNestedPreScroll(target, dx, dy, consumed, type)
    }
}

/** A scroll container offers unlimited height. Cap it before RecyclerView lays out children
 * so even "Tutte le stagioni" only binds the visible episodes. TV supplies an exact height. */
@SuppressLint("ViewConstructor")
internal class VideoEpisodeList(context: Context, private val page: View?, private val header: View) : RecyclerView(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val boundedHeight = if (page == null) heightSpec else {
            val viewport = page.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            val limit = (viewport - header.measuredHeight).coerceAtLeast(context.dp(132))
            View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST)
        }
        super.onMeasure(widthSpec, boundedHeight)
    }
}

/** One bounded episode window for both the remote and the touch series page. */
internal class TvVideoEpisodes(
    activity: ComponentActivity,
    private val scroll: VideoSeriesScroll?,
    private val repository: PersonalPlaylistRepository,
    artwork: VideoArtworkRepository,
    private val scope: CoroutineScope,
    saved: Bundle?,
    private var restoredScroll: Int,
    openEpisode: (VideoItem) -> Unit,
    episodeInfo: (VideoItem) -> Unit,
    openSeasons: (VideoItem, (Int?) -> Unit) -> Unit,
) {
    private val mobile = scroll != null
    val view = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
    private val manager = LinearLayoutManager(activity)
    private val list = VideoEpisodeList(activity, scroll, row).apply {
        tag = "video_grid_results"
        layoutManager = manager
        itemAnimator = null
        clipChildren = false
        clipToPadding = false
        setPadding(0, activity.dp(2), 0, activity.dp(7))
    }
    private val status = TvStyle.text(activity, "Carico gli episodi…", 14f, TvStyle.muted)
    private val selector = VideoSeasonSelector(activity, mobile, ::selectSeason) {
        series?.let { openSeasons(it, ::selectSeason) }
    }
    private var series: VideoItem? = null
    private var seasonPage: Pair<List<Int>, Int>? = null
    private var choice: Int? = saved?.getInt("season")?.takeIf { saved.containsKey("season") }
    private var initialized = saved != null
    private var explicitSeason = saved?.getBoolean("explicit_season") == true
    private var focusedKey = saved?.getString("focus_key")
    private var startPosition = saved?.getInt("position", 0) ?: 0
    private var startTop = saved?.getInt("top", 0) ?: 0
    private var resetAnchor = true
    private var focusFirst = false
    private var restoreFocused = saved?.getBoolean("list_focus") == true
    private var closed = false
    private var returnToList = false
    private var catalogKey: Pair<VideoQuery, Any>? = null
    private var decoration: Pair<Long, Long>? = null
    private var watchJob: Job? = null
    private val catalog = ContinuousCatalog<VideoItem>(scope, blockSize = 50, initialDelay = 0, changed = ::onChange)
    private val posters = VideoPosterAdapter(activity, mobile, artwork, if (mobile) 92 else 102, fixedWidth = false, wide = true,
        choose = { explicitSeason = true; focusedKey = it.key; openEpisode(it) },
        focus = { focusedKey = it.key; focusFirst = false; restoreFocused = false },
        episodeRows = true,
        episodeInfo = { explicitSeason = true; focusedKey = it.key; episodeInfo(it) }
    ).apply { catalog = this@TvVideoEpisodes.catalog }

    init {
        val heading = TvVideoStyle.title(activity, if (mobile) 19f else 22f, 1).apply { text = "Stagioni ed episodi" }
        if (scroll != null) {
            scroll.episodes = view
            scroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) list.post { if (!closed) list.requestLayout() }
            }
            row.orientation = LinearLayout.VERTICAL
            row.addView(heading, LinearLayout.LayoutParams(-1, -2))
            row.addView(selector, LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(5) })
        } else {
            val help = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(heading)
                addView(TvStyle.text(activity, "Tieni premuto OK per i dettagli", 12f, TvStyle.muted))
            }
            row.addView(help, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = activity.dp(14) })
            row.addView(selector, LinearLayout.LayoutParams(0, activity.dp(46), 1f))
        }
        view.addView(row, LinearLayout.LayoutParams(-1, -2))
        view.addView(status, LinearLayout.LayoutParams(-1, -2))
        view.addView(list, if (mobile) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(-1, 0, 1f))
        list.adapter = posters
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recycler: RecyclerView, dx: Int, dy: Int) {
                catalog.viewport(manager.findFirstVisibleItemPosition(), manager.findLastVisibleItemPosition())
            }
        })
    }

    fun bind(item: VideoItem, target: VideoItem, seasons: Pair<List<Int>, Int>?, historyVersion: Long,
        targetPosition:Int = 0) {
        series = item
        if (seasons == null) return
        val previous = choice
        if (!initialized || !explicitSeason || choice != null && seasons.second <= seasons.first.size && choice !in seasons.first) {
            explicitSeason = false
            choice = VideoSeasonSelector.initialSeason(seasons.first, target, seasons.second)
            if (initialized && previous != choice) resetSeasonPosition()
            if ((!initialized || previous != choice) && !target.isSeries && targetPosition>0) {
                startPosition=targetPosition
                startTop=0
                focusedKey=target.key
            }
            initialized = true
        }
        if (seasons != seasonPage || previous != choice) {
            seasonPage = seasons
            selector.submit(seasons, choice)
        }
        bindCatalog(historyVersion)
    }

    fun needsAnchor(season: Int?): Boolean = !initialized || !explicitSeason && choice != season

    fun retrySeasons(tryAgain: () -> Unit) {
        seasonPage = null
        selector.retry(tryAgain)
        showStatus("")
    }

    private fun selectSeason(season: Int?) {
        if (closed) return
        explicitSeason = true
        if (choice == season) return
        choice = season
        resetSeasonPosition()
        // The list receives focus after the first page has attached.
        focusFirst = !mobile
        seasonPage?.let { selector.submit(it, choice) }
        bindCatalog(decoration?.second ?: 0)
    }

    private fun resetSeasonPosition() {
        startPosition = 0
        startTop = 0
        focusedKey = null
        focusFirst = false
        restoreFocused = false
        posters.restoreFocusKey = null
        catalogKey = null
    }

    private fun bindCatalog(historyVersion: Long) {
        val item = series ?: return
        val query = VideoQuery(source = item.source, series = item.series, season = choice, collapseSeries = false)
        val key = query to repository.videoCacheKey(query)
        val nextDecoration = repository.videoFavoritesVersion.value to historyVersion
        if (catalogKey != null && catalogKey != key) {
            val first = manager.findFirstVisibleItemPosition()
            if (first >= 0) {
                startPosition = first
                startTop = manager.findViewByPosition(first)?.let { manager.getDecoratedTop(it) - list.paddingTop } ?: 0
            }
            restoreFocused = !mobile && list.hasFocus()
        }
        val offset = startPosition / catalog.blockSize * catalog.blockSize
        val seed = if (catalogKey == key) null else
            repository.cachedVideos(query.copy(offset = offset, limit = catalog.blockSize))?.let { it.rows to it.total }
        val changed = catalog.bind(key, startPosition, seed) { start ->
            repository.videos(query.copy(offset = start, limit = catalog.blockSize)).let { it.rows to it.total }
        }
        if (changed) {
            resetAnchor = true
            if (seed == null) showStatus("Carico gli episodi…")
            posters.notifyDataSetChanged()
        } else if (decoration != nextDecoration) {
            watchJob?.cancel()
            watchJob = scope.launch { catalog.refreshLoaded() }
        }
        catalogKey = key
        decoration = nextDecoration
    }

    private fun onChange(change: ContinuousCatalog.Change) {
        list.post {
            if (closed) return@post
            val count = catalog.size
            if (count == 0) {
                val failed = catalog.hasError
                showStatus(if (failed) "Impossibile caricare gli episodi. Riprova" else "Nessun episodio in questa stagione.", failed)
            } else {
                showStatus("")
                if (!mobile && (focusFirst || restoreFocused)) {
                    posters.restoreFocusKey = focusedKey ?: catalog.peek(0)?.key
                }
            }
            if (change.sizeChanged) posters.notifyDataSetChanged()
            else if (change.start < count)
                posters.notifyItemRangeChanged(change.start, change.count.coerceAtMost(count - change.start))
            if (resetAnchor && count > 0) {
                val position = catalog.indexOf { it.key == focusedKey } ?: startPosition.coerceIn(0, count - 1)
                manager.scrollToPositionWithOffset(position, if (position == startPosition) startTop else 0)
                if (scroll != null && restoredScroll > 0) {
                    // The initial layout has only the header. Wait for the bounded list to
                    // contribute its real height before restoring the outer page.
                    val y = restoredScroll
                    restoredScroll = 0
                    scroll.doOnNextLayout { if (!closed) it.scrollTo(0, y) }
                    scroll.requestLayout()
                }
                resetAnchor = false
            }
        }
    }

    private fun showStatus(text: String, retry: Boolean = false) {
        status.text = text
        status.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        status.setOnClickListener(if (retry) View.OnClickListener { showStatus("Carico gli episodi…"); catalog.retry() } else null)
        status.isClickable = retry
        status.isFocusable = retry
        status.minimumHeight = if (retry) status.context.dp(42) else 0
    }

    private fun restoreFocus() {
        if (!mobile && focusedKey != null) {
            restoreFocused = true
            posters.restoreFocusKey = focusedKey
            val position = catalog.indexOf { it.key == focusedKey } ?: return
            list.post {
                if (!closed && list.isShown && restoreFocused && catalog.peek(position)?.key == focusedKey &&
                    list.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus() == true) {
                    restoreFocused = false
                    posters.restoreFocusKey = null
                }
            }
        }
    }

    fun hide() {
        if (!mobile && list.hasFocus()) returnToList = true
        catalog.pause()
        posters.pause(list)
        watchJob?.cancel()
    }

    fun show() {
        catalog.resume()
        posters.resume(list)
        if (returnToList) {
            returnToList = false
            restoreFocus()
        }
    }

    fun save(): Bundle? = if (!initialized) null else Bundle().apply {
        choice?.let { putInt("season", it) }
        putBoolean("explicit_season", explicitSeason)
        putString("focus_key", focusedKey)
        putBoolean("list_focus", !mobile && (list.hasFocus() || focusedKey != null && !view.isShown))
        val position = manager.findFirstVisibleItemPosition().takeIf { it >= 0 } ?: startPosition
        putInt("position", position)
        putInt("top", manager.findViewByPosition(position)?.let { manager.getDecoratedTop(it) - list.paddingTop } ?: startTop)
    }

    fun close() {
        closed = true
        watchJob?.cancel()
        catalog.close()
        list.adapter = null
    }
}
