package it.lumetv.app.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.R
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.ui.mobile.MobileStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Season IDs and episode IDs belong to one provider. Switching providers keeps independent anchors. */
internal class OnlineVideoEpisodes(
    private val activity: ComponentActivity,
    private val mobile: Boolean,
    private val scope: CoroutineScope,
    private val catalog: OnlineCatalog,
    saved: Bundle?,
    private val play: (OnlineSource, NativeEpisode, Boolean) -> Unit
) {
    private class Series(val source: OnlineSource, val item: OnlineTitle, saved: Bundle?) {
        val reference = item.nativeIds[source] ?: item.key
        var id: String? = null
        var seasons = emptyList<NativeSeason>()
        var season = saved?.getString("season")
        var first = saved?.getString("first")
        var top = saved?.getInt("top") ?: 0
        var scroll = saved?.getInt("scroll") ?: 0
        var focusedSeason = saved?.getString("focusedSeason")
        var focus = saved?.getString("focus")
        var restart = saved?.getBoolean("restart") == true
        val pages = linkedMapOf<String, List<NativeEpisode>>()
    }

    private val restored = saved?.getBundle("online_episode_state") ?: Bundle()
    private val series = mutableMapOf<OnlineSource, Series>()
    private val profiles = VideoProfiles.get(activity)
    private val visit = profiles.selection
    private val history = RakutenProgress.get(activity)
    private var current: Series? = null
    private var request: Job? = null
    private var closed = false
    private var seasons = emptyList<NativeSeason>()
    private var rows = emptyList<NativeEpisode>()
    private var points = emptyMap<String, RakutenProgress.Entry>()
    private var revision = -1L
    private val header = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        orientation = if (mobile) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    }
    private val selector = RecyclerView(activity).apply {
        tag = "online_seasons"
        layoutManager = LinearLayoutManager(activity, RecyclerView.HORIZONTAL, false)
        adapter = Seasons()
        itemAnimator = null
        visibility = View.GONE
    }
    private val status = TvStyle.text(activity, "", 14f, TvStyle.muted).apply {
        tag = "online_episode_status"
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val retry = CatalogPanelStyle.button(activity, mobile, "Riprova") {
        current?.let { load(it, focusFirst = true) }
    }.apply {
        tag = "online_episode_retry"
        visibility = View.GONE
    }
    private val manager = LinearLayoutManager(activity)
    private val list = VideoEpisodeList(activity, if (mobile) activity.window.decorView else null, header).apply {
        tag = "online_episodes"
        layoutManager = manager
        adapter = Episodes()
        itemAnimator = null
        clipToPadding = false
        setPadding(0, 0, 0, activity.dp(8))
    }
    val view: View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val heading = TvVideoStyle.title(activity, if (mobile) 19f else 22f, 1).apply { text = "Stagioni ed episodi" }
        header.addView(heading, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = activity.dp(12) })
        val height = activity.dp(if (mobile) 52 else 46)
        header.addView(selector, if (mobile) LinearLayout.LayoutParams(-1, height).apply { topMargin = activity.dp(5) }
            else LinearLayout.LayoutParams(0, height, 1f))
        addView(header, LinearLayout.LayoutParams(-1, -2))
        addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(status, LinearLayout.LayoutParams(0, -2, 1f))
            addView(retry)
        }, LinearLayout.LayoutParams(-1, -2))
        addView(list, if (mobile) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun active() = !closed && profiles.selection == visit && !profiles.active.value.kids
    private fun page() = generateSequence(view.parent) { it.parent }.filterIsInstance<VideoSeriesScroll>().firstOrNull()

    fun bind(item: OnlineTitle, source: OnlineSource) {
        if (!active() || source !in item.sources) return
        val reference = item.nativeIds[source] ?: item.key
        val next = series[source]?.takeIf { it.reference == reference }
            ?: Series(source, item, restored.getBundle(source.name)).also { series[source] = it }
        if (next === current) {
            if (request?.isActive != true && rows.isNotEmpty() && source == OnlineSource.RAKUTEN &&
                revision != history.version.value) {
                request = scope.launch {
                    progress(next)
                    if (active()) list.adapter?.notifyItemRangeChanged(0, rows.size)
                }
            }
            return
        }
        remember()
        request?.cancel()
        val previous = seasons.size
        seasons = emptyList()
        if (previous > 0) selector.adapter?.notifyItemRangeRemoved(0, previous)
        selector.visibility = View.GONE
        current = next
        load(next)
    }

    private fun message(text: String, failed: Boolean = false) {
        status.text = text
        status.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        retry.visibility = if (failed) View.VISIBLE else View.GONE
    }

    private fun load(state: Series, focusFirst: Boolean = false) {
        if (!active()) return
        request?.cancel()
        val previous = rows.size
        rows = emptyList()
        points = emptyMap()
        if (previous > 0) list.adapter?.notifyItemRangeRemoved(0, previous)
        message("Carico le stagioni…")
        request = scope.launch {
            try {
                val id = state.id ?: catalog.identify(state.item, state.source).also {
                    check(validVodId(it))
                    state.id = it
                }
                if (state.seasons.isEmpty()) {
                    state.seasons = catalog.seasons(state.source, id).filter { validVodId(it.id) }.distinctBy { it.id }
                    if (state.seasons.isEmpty()) {
                        message("Nessuna stagione disponibile.", true)
                        return@launch
                    }
                }
                if (state.seasons.none { it.id == state.season }) {
                    val last = if (state.source == OnlineSource.RAKUTEN)
                        optionalHistory { history.latest(id) }?.id?.split('~')?.getOrNull(1) else null
                    state.season = state.seasons.firstOrNull { it.id == last }?.id ?: state.seasons.first().id
                }
                if (!active()) return@launch
                val season = requireNotNull(state.season)
                if (selector.visibility == View.GONE) {
                    seasons = state.seasons
                    selector.adapter?.notifyItemRangeInserted(0, state.seasons.size)
                    selector.visibility = View.VISIBLE
                    val focused = seasons.indexOfFirst { it.id == state.focusedSeason }
                    selector.scrollToPosition(if (focused >= 0) focused else seasons.indexOfFirst { it.id == season })
                    if (!mobile && focused >= 0) selector.doOnNextLayout {
                        if (active() && current === state && selector.isShown)
                            selector.findViewHolderForAdapterPosition(focused)?.itemView?.requestFocus()
                    }
                }
                message("Carico gli episodi…")
                val entries = state.pages[season] ?: catalog.episodes(state.source, id, season)
                    .filter { validVodId(it.id) }.distinctBy { it.id }
                if (entries.isEmpty()) {
                    message("Nessun episodio disponibile in questa stagione.", true)
                    return@launch
                }
                if (season !in state.pages) {
                    if (state.pages.size >= 3) state.pages.remove(state.pages.keys.first())
                    state.pages[season] = entries
                }
                if (state.source == OnlineSource.RAKUTEN) progress(state)
                ensureActive()
                if (!active()) return@launch
                message("")
                rows = entries
                list.adapter?.notifyItemRangeInserted(0, rows.size)
                val first = state.first ?: points.keys.firstOrNull()
                val position = rows.indexOfFirst { it.id == first }.coerceAtLeast(0)
                manager.scrollToPositionWithOffset(position, state.top)
                if (mobile && state.scroll > 0) {
                    // The parent cannot restore the vertical offset until the rows have a height.
                    val y = state.scroll
                    state.scroll = 0
                    page()?.doOnNextLayout { if (active() && current === state) it.scrollTo(0, y) }
                } else if (!mobile && (focusFirst || state.focus != null)) {
                    val target = rows.indexOfFirst { it.id == state.focus }.takeIf { it >= 0 } ?: position
                    list.doOnNextLayout {
                        if (active() && current === state && season == state.season && list.isShown) {
                            val row = list.findViewHolderForAdapterPosition(target) as? EpisodeRow
                            row?.focus(state.restart)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                val error = if (OnlineSettings.needsAccount(state.source))
                    "Episodi non disponibili. Verifica l’accesso a ${state.source.label} in Servizi."
                else "Non riesco a caricare gli episodi di ${state.source.label}."
                if (active()) message(error, true)
            }
        }
    }

    private suspend fun <T> optionalHistory(read: suspend () -> T): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun progress(state: Series) {
        val version = history.version.value
        points = optionalHistory { history.season(requireNotNull(state.id), requireNotNull(state.season)) }
            .orEmpty().associateBy { it.id }
        revision = version
    }

    private fun remember() {
        val state = current ?: return
        if (mobile) state.scroll = page()?.scrollY ?: 0
        state.focusedSeason = selector.findFocus()?.let { selector.findContainingViewHolder(it) }
            ?.let { seasons.getOrNull(it.bindingAdapterPosition)?.id }
        val first = manager.findFirstVisibleItemPosition()
        state.first = rows.getOrNull(first)?.id ?: return
        state.top = manager.findViewByPosition(first)?.let { manager.getDecoratedTop(it) - list.paddingTop } ?: 0
        state.focus = null
        val focused = list.findFocus() ?: return
        val index = list.findContainingViewHolder(focused)?.bindingAdapterPosition ?: return
        state.focus = rows.getOrNull(index)?.id
        state.restart = focused.tag == "online_episode_restart"
    }

    fun save(out: Bundle) {
        remember()
        out.putBundle("online_episode_state", Bundle(restored).apply {
            for ((source, state) in series) putBundle(source.name, Bundle().apply {
                putString("season", state.season)
                putString("first", state.first)
                putInt("top", state.top)
                putInt("scroll", state.scroll)
                putString("focusedSeason", state.focusedSeason)
                putString("focus", state.focus)
                putBoolean("restart", state.restart)
            })
        })
    }

    fun close() {
        closed = true
        request?.cancel()
        list.adapter = null
        selector.adapter = null
        series.clear()
        current = null
    }

    private inner class Seasons : RecyclerView.Adapter<SeasonRow>() {
        override fun getItemCount() = seasons.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = SeasonRow()
        override fun onBindViewHolder(holder: SeasonRow, position: Int) {
            val state = requireNotNull(current)
            val season = seasons[position]
            val button = holder.itemView as TextView
            button.text = season.label
            button.tag = "online_season_$position"
            val selected = state.season == season.id
            if (mobile) {
                button.isSelected = selected
                button.background = MobileStyle.ripple(activity, selected)
                button.setTextColor(if (selected) TvStyle.accent else TvStyle.white)
            } else TvStyle.setButtonSelected(button, selected)
            button.setOnClickListener {
                if (!active() || state !== current) return@setOnClickListener
                if (state.season == season.id) {
                    if (!mobile) list.requestFocus()
                    return@setOnClickListener
                }
                val old = seasons.indexOfFirst { it.id == state.season }
                state.season = season.id
                state.top = 0
                state.first = null
                state.focus = null
                state.restart = false
                if (old >= 0) notifyItemChanged(old)
                if (holder.bindingAdapterPosition >= 0) notifyItemChanged(holder.bindingAdapterPosition)
                load(state, focusFirst = true)
            }
        }
    }

    private inner class SeasonRow : RecyclerView.ViewHolder(CatalogPanelStyle.button(activity, mobile, "") {}.apply {
        maxWidth = activity.dp(240)
        layoutParams = RecyclerView.LayoutParams(-2, activity.dp(if (mobile) 48 else 42)).apply { marginEnd = activity.dp(6) }
    })

    private inner class Episodes : RecyclerView.Adapter<EpisodeRow>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = EpisodeRow()
        override fun onBindViewHolder(holder: EpisodeRow, position: Int) = holder.bind(rows[position])
    }

    private inner class EpisodeRow : RecyclerView.ViewHolder(LinearLayout(activity)) {
        private val action = LinearLayout(activity).apply {
            tag = "online_episode_play"
            isFocusable = true
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = activity.dp(60)
            background = LiveOverlayStyle.focusBackground(activity, restingColor = 0xFF151B24.toInt())
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            TvStyle.buttonSemantics(this)
        }
        private val title = TvStyle.text(activity, "", if (mobile) 15f else 16f, bold = true).apply {
            tag = "online_episode_title"
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val description = TvStyle.text(activity, "", 13f, TvStyle.muted).apply {
            tag = "online_episode_description"
            maxLines = if (mobile) 3 else 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val resumeLabel = TvStyle.text(activity, "", 13f, TvStyle.accent).apply { tag = "online_episode_position" }
        private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(TvStyle.accent)
            progressBackgroundTintList = ColorStateList.valueOf(TvStyle.raised)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val restart = CatalogPanelStyle.button(activity, mobile, "Ricomincia") { start(true) }.apply {
            tag = "online_episode_restart"
        }

        init {
            val root = itemView as LinearLayout
            root.gravity = Gravity.CENTER_VERTICAL
            root.layoutParams = RecyclerView.LayoutParams(-1, -2).apply { topMargin = activity.dp(6) }
            action.addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_tv_video_play)
                setColorFilter(TvStyle.accent)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(activity.dp(20), activity.dp(20)).apply { marginEnd = activity.dp(10) })
            action.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)
                for (line in listOf(description, resumeLabel, progress)) {
                    addView(line, LinearLayout.LayoutParams(-1, if (line === progress) activity.dp(4) else -2)
                        .apply { topMargin = activity.dp(4) })
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            action.setOnClickListener { start(false) }
            root.addView(action, LinearLayout.LayoutParams(0, -2, 1f))
            root.addView(restart)
        }

        fun bind(item: NativeEpisode) {
            val point = points[item.id]
            val elapsed = point?.positionMs ?: 0L
            val duration = point?.durationMs ?: 0L
            title.text = item.title
            description.text = item.description
            description.visibility = if (item.description.isBlank()) View.GONE else View.VISIBLE
            resumeLabel.text = when {
                elapsed > 0 -> "Riprendi da ${videoTime(elapsed)}"
                point != null -> "Continua qui"
                else -> ""
            }
            resumeLabel.visibility = if (point == null) View.GONE else View.VISIBLE
            restart.visibility = if (elapsed > 0) View.VISIBLE else View.GONE
            restart.contentDescription = "Ricomincia, ${item.title}"
            progress.visibility = if (elapsed > 0 && duration > 0) View.VISIBLE else View.GONE
            progress.progress = if (duration > 0) (elapsed.toDouble() / duration * 1000).toInt().coerceIn(0, 1000) else 0
            action.contentDescription = listOf(resumeLabel.text.ifBlank { "Guarda" }, item.title, item.description)
                .filter { it.isNotBlank() }.joinToString(", ")
        }

        fun focus(fromStart: Boolean) {
            (if (fromStart && restart.visibility == View.VISIBLE) restart else action).requestFocus()
        }

        private fun start(fromStart: Boolean) {
            val source = current?.source ?: return
            val episode = rows.getOrNull(bindingAdapterPosition) ?: return
            if (active()) play(source, episode, fromStart)
        }
    }
}
