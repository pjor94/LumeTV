package it.lumetv.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Parcelable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.R
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay

internal class UnifiedVideoGrid(
    private val activity: ComponentActivity,
    private val mobile: Boolean,
    private val work: CoroutineScope,
    private val artwork: VideoArtworkRepository,
    private val choose: (VideoEntry) -> Unit,
    private val save: (VideoEntry.Card) -> Unit,
    private val need: (VideoEntry.Heading) -> Unit,
    private val quick: (VideoEntry.Card) -> Unit = {},
    private val play: (VideoEntry.Card) -> Unit
) : ListAdapter<VideoEntry, RecyclerView.ViewHolder>(object : DiffUtil.ItemCallback<VideoEntry>() {
    override fun areItemsTheSame(old: VideoEntry, new: VideoEntry) = old.key == new.key
    override fun areContentsTheSame(old: VideoEntry, new: VideoEntry) = old == new
}) {
    private companion object {
        const val POSTER = 0
        const val HEADING = 2
        const val RESUME = 3
        const val HERO = 4
        const val SHELF = 5
        const val SHORTCUTS = 6
    }

    private var attached: Hero? = null
    var focusPreview: (suspend (VideoEntry.Card) -> VideoEntry.Featured?)? = null
    private var previewJob: Job? = null
    private val lastFocused = mutableMapOf<String, String>()
    private fun preview(view: View, entry: VideoEntry.Card) {
        if (mobile || !carouselActive) return
        val hero = attached ?: return
        val reader = focusPreview ?: return
        previewJob?.cancel()
        previewJob = work.launch {
            delay(185)
            if (hero !== attached || !view.hasFocus() || !hero.carousel.onScreen()) return@launch
            val slide = reader(entry) ?: return@launch
            if (hero === attached && view.hasFocus() && view.tag == "online_item_" + entry.key)
                hero.carousel.preview(slide)
        }
    }
    private var selectedKey: String? = null
    var carouselActive = false
        set(value) {
            field = value
            if (!value) previewJob?.cancel()
            attached?.carousel?.enable(value)
        }

    fun updateCarousel() = attached?.carousel?.update()
    fun resetCarousel() {
        previewJob?.cancel()
        selectedKey = null
        lastFocused.clear()
        positions.clear()
    }

    var showYear = false
    var showDuration = false
    private val pool = RecyclerView.RecycledViewPool()
    private val positions = mutableMapOf<String, Parcelable?>()

    fun save(grid: RecyclerView, out: Bundle) {
        for (i in 0 until grid.childCount) {
            (grid.getChildViewHolder(grid.getChildAt(i)) as? Shelf)?.remember()
        }
        out.putString("carousel_key", selectedKey)
        out.putBundle("online_focused_cards", Bundle().apply {
            lastFocused.forEach { (key, card) -> putString(key, card) }
        })
        out.putBundle("online_shelves", Bundle().apply {
            positions.forEach { (key, state) -> putParcelable(key, state) }
        })
    }

    @Suppress("DEPRECATION")
    fun restore(saved: Bundle?) {
        selectedKey = saved?.getString("carousel_key")
        lastFocused.clear()
        positions.clear()
        saved?.getBundle("online_focused_cards")?.let { cards ->
            cards.keySet().take(64).forEach { key -> cards.getString(key)?.let { lastFocused[key] = it } }
        }
        val state = saved?.getBundle("online_shelves") ?: return
        state.keySet().take(64).forEach { positions[it] = state.getParcelable(it) }
    }

    var filteredSource: String? = null
    var compact = false
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    override fun getItemViewType(position: Int) = when (val entry = getItem(position)) {
        is VideoEntry.Heading -> HEADING
        is VideoEntry.Carousel -> HERO
        is VideoEntry.Shelf -> SHELF
        is VideoEntry.Shortcuts -> SHORTCUTS
        is VideoEntry.Card -> if (entry.span > 1 || compact) RESUME else POSTER
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        if (viewType == HEADING) return Heading(LinearLayout(activity))
        if (viewType == HERO) return Hero(UnifiedVideoHero(activity, mobile, { card, autoplay ->
            if (autoplay) play(card) else choose(card)
        }, save))
        if (viewType == SHELF) return Shelf(object : RecyclerView(activity) {
            override fun onRequestFocusInDescendants(direction: Int, previouslyFocusedRect: android.graphics.Rect?): Boolean {
                val id = (tag as? String)?.removePrefix("online_shelf_")
                val key = lastFocused[id]
                if (key != null && !isComputingLayout &&
                    findViewWithTag<View>("online_item_" + key)?.requestFocus(direction, previouslyFocusedRect) == true)
                    return true
                return super.onRequestFocusInDescendants(direction, previouslyFocusedRect)
            }
        })
        if (viewType == SHORTCUTS) return Shortcuts(UnifiedVideoShortcuts(activity, mobile))
        return Poster(LinearLayout(activity), wide = viewType == RESUME)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val entry = getItem(position)
        when (holder) {
            is Poster -> holder.bind(entry as VideoEntry.Card)
            is Heading -> {
                holder.bind(entry as VideoEntry.Heading)
                if (holder.itemView.isAttachedToWindow) notifyVisibleHeading(holder)
            }
            is Hero -> holder.carousel.bind((entry as VideoEntry.Carousel).slides, selectedKey)
            is Shelf -> holder.bind(entry as VideoEntry.Shelf)
            is Shortcuts -> holder.strip.bind(entry as VideoEntry.Shortcuts, choose)
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        if (holder is Hero) {
            attached = holder
            holder.carousel.enable(carouselActive)
            holder.itemView.post { holder.carousel.update() }
        }
        if (holder is Heading) notifyVisibleHeading(holder)
    }

    private fun notifyVisibleHeading(holder: Heading) {
        holder.itemView.post {
            if (holder.itemView.isShown) (currentList.getOrNull(holder.bindingAdapterPosition) as? VideoEntry.Heading)?.let(need)
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is Hero) {
            if (attached === holder) {
                previewJob?.cancel()
                attached = null
            }
            holder.carousel.enable(false)
            holder.carousel.preview(null)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is Poster -> holder.release()
            is Hero -> holder.carousel.release()
            is Shelf -> holder.release()
        }
    }

    private class Shortcuts(val strip: UnifiedVideoShortcuts) : RecyclerView.ViewHolder(strip)

    private inner class Hero(hero: UnifiedVideoHero) : RecyclerView.ViewHolder(hero) {
        val carousel = VideoCarousel(hero, work, load = { slide ->
            var ready: Bitmap? = null
            slide.card.artwork(activity, artwork, true, slide.extra) { ready = it }
            ready
        }, selected = { selectedKey = it })
    }

    /** Each shelf binds only its visible covers. Preserve horizontal position as rows are recycled. */
    private inner class Shelf(private val row: RecyclerView) : RecyclerView.ViewHolder(row) {
        private var key: String? = null
        private val manager = LinearLayoutManager(activity, RecyclerView.HORIZONTAL, false)
        init {
            row.layoutParams = RecyclerView.LayoutParams(-1, -2)
            row.layoutManager = manager
            row.itemAnimator = null
            row.clipToPadding = false
            row.setRecycledViewPool(pool)
            row.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            row.setPadding(0, activity.dp(3), activity.dp(8), activity.dp(4))
        }
        fun bind(entry: VideoEntry.Shelf) {
            val wide = entry.wide || compact
            if (key != entry.key || (row.adapter as? Posters)?.wide != wide) {
                release()
                key = entry.key
                row.tag = "online_shelf_" + entry.id
                val posters = Posters(wide, entry.id)
                posters.submitList(entry.items)
                row.adapter = posters
                val position = positions[entry.key]
                if (position == null) manager.scrollToPositionWithOffset(0, 0)
                else manager.onRestoreInstanceState(position)
            } else (row.adapter as Posters).submitList(entry.items)
        }
        fun remember() {
            key?.let {
                positions[it] = manager.onSaveInstanceState()
                if (positions.size > 64) positions.remove(positions.keys.first())
            }
        }
        fun release() {
            remember()
            key = null
            row.adapter = null
        }
    }

    private inner class Posters(val wide: Boolean, val shelfId: String) :
        ListAdapter<VideoEntry.Card, Poster>(object : DiffUtil.ItemCallback<VideoEntry.Card>() {
            override fun areItemsTheSame(old: VideoEntry.Card, new: VideoEntry.Card) = old.key == new.key
            override fun areContentsTheSame(old: VideoEntry.Card, new: VideoEntry.Card) = old == new
        }) {
        override fun getItemViewType(position: Int) = if (wide) RESUME else POSTER
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Poster(LinearLayout(activity), wide)
        override fun onBindViewHolder(holder: Poster, position: Int) {
            val width = activity.resources.configuration.screenWidthDp
            holder.itemView.layoutParams.width = activity.dp(when {
                wide && mobile -> 262
                wide -> ((width - 100) / 2).coerceIn(260, 440)
                mobile -> (width / 3).coerceIn(116, 144)
                else -> (width / 7).coerceIn(130, 180)
            })
            holder.bind(getItem(position), shelfId)
        }
        override fun onViewRecycled(holder: Poster) = holder.release()
    }

    private inner class Heading(private val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        private val name = TvStyle.text(activity, "", if (mobile) 18f else 20f, bold = true)
        private fun cards(): VideoEntry.Shelf? {
            val position = bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) return null
            return currentList.getOrNull(position + 1) as? VideoEntry.Shelf
        }
        private val actions = CatalogPanelStyle.button(activity, mobile, "Opzioni") {
            val shelf = cards()
            val selected = shelf?.let { row -> row.items.find { it.key == lastFocused[row.id] } ?: row.items.firstOrNull() }
            if (selected != null) quick(selected)
        }
        private val more = CatalogPanelStyle.button(activity, mobile, "Vedi tutti  ›") {
            currentList.getOrNull(bindingAdapterPosition)?.let(choose)
        }
        init {
            row.gravity = Gravity.CENTER_VERTICAL
            row.layoutParams = RecyclerView.LayoutParams(-1, activity.dp(if (mobile) 48 else 42))
            row.setPadding(activity.dp(if (mobile) 5 else 7), 0, 0, 0)
            name.maxLines = 1
            name.ellipsize = TextUtils.TruncateAt.END
            androidx.core.view.ViewCompat.setAccessibilityHeading(name, true)
            row.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(actions, LinearLayout.LayoutParams(-2, -1))
            row.addView(more, LinearLayout.LayoutParams(-2, -1))
        }
        fun bind(entry: VideoEntry.Heading) {
            name.text = entry.title
            val id = entry.destination ?: entry.rowKey
            actions.visibility = if (!mobile && (entry.destination == "CONTINUE" ||
                entry.query?.shelf in listOf(VideoShelf.NEXT, VideoShelf.CONTINUE)) && cards()?.wide == true)
                View.VISIBLE else View.GONE
            actions.tag = "video_options_" + id
            actions.contentDescription = "Opzioni · " + entry.title
            more.visibility = if (entry.destination != null || entry.query != null) View.VISIBLE else View.GONE
            more.contentDescription = "Vedi tutti · " + entry.title
            more.tag = "video_more_" + id
        }
    }

    private inner class Poster(private val card: LinearLayout, private val wide: Boolean) : RecyclerView.ViewHolder(card) {
        private val radius = activity.dp(9).toFloat()
        private val cover = object : FrameLayout(activity) {
            override fun onMeasure(w: Int, h: Int) {
                val height = View.MeasureSpec.getSize(w) * 3 / 2
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            }
        }
        private val lettering = TvStyle.text(activity, "", if (wide) 24f else if (mobile) 15f else 17f, bold = true)
        private val image = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        private val label = TvStyle.text(activity, "", if (wide) 16f else if (mobile) 13f else 14f, bold = true)
        private val provider = TvStyle.text(activity, "", if (wide) 13f else 12f, TvStyle.muted)
        private val time = if (wide) TvStyle.text(activity, "", 13f, TvStyle.accent, true) else null
        private val bar = ClipDrawable(TvStyle.rounded(TvStyle.accent, activity.dp(2).toFloat()), Gravity.START, ClipDrawable.HORIZONTAL)
        private val facts = TvStyle.text(activity, "", 12f, TvStyle.white, true).apply {
            maxLines = 1
            background = TvStyle.rounded(0xDB131C29.toInt(), activity.dp(5).toFloat())
            setPadding(activity.dp(5), activity.dp(2), activity.dp(5), activity.dp(2))
        }
        private val track = View(activity).apply {
            background = TvStyle.rounded(if (wide) 0xff434b58.toInt() else 0xB9000000.toInt(), activity.dp(2).toFloat())
            foreground = bar
        }
        private var item: VideoEntry.Card? = null
        private var shelf: String? = null
        private val options = if (!mobile) null else TvVideoStyle.action(activity, "", R.drawable.ic_mobile_more) {
            item?.takeIf { bindingAdapterPosition != RecyclerView.NO_POSITION }?.let(quick)
        }.apply {
            tag = "video_card_options"
            isFocusable = false
            background = TvStyle.rounded(0xBE111923.toInt(), activity.dp(20).toFloat())
        }
        private val direct = if (!mobile) null else TvVideoStyle.action(activity, "", R.drawable.ic_tv_video_play, primary = true) {
            item?.takeIf { bindingAdapterPosition != RecyclerView.NO_POSITION }?.let(play)
        }.apply {
            tag = "video_card_play"
            isFocusable = false
            setPadding(0, 0, 0, 0)
        }
        private var job: Job? = null
        private var fullSource = ""
        private var sourceCount = 0

        init {
            val gap = activity.dp(if (mobile) 5 else 7)
            card.isFocusable = true
            card.isClickable = true
            TvStyle.buttonSemantics(card)
            cover.clipToOutline = true
            cover.outlineProvider = ViewOutlineProvider.BACKGROUND
            lettering.gravity = Gravity.CENTER
            lettering.maxLines = 5
            if (!wide && android.os.Build.VERSION.SDK_INT >= 26) {
                lettering.setAutoSizeTextTypeUniformWithConfiguration(11, if (mobile) 15 else 17, 1,
                    android.util.TypedValue.COMPLEX_UNIT_SP)
            }
            lettering.ellipsize = TextUtils.TruncateAt.END
            lettering.setPadding(gap, gap, gap, gap)
            cover.addView(lettering, FrameLayout.LayoutParams(-1, -1))
            cover.addView(image, FrameLayout.LayoutParams(-1, -1))
            label.maxLines = 2
            if (!wide) label.minLines = 2
            label.ellipsize = TextUtils.TruncateAt.END
            provider.maxLines = 1
            provider.ellipsize = TextUtils.TruncateAt.END
            provider.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
                if (r - l != oldR - oldL) showSource()
            }
            if (time != null) resumeLayout(gap, time) else posterLayout(gap)
            if (options != null) {
                if (wide) card.addView(options, LinearLayout.LayoutParams(activity.dp(44), activity.dp(44)))
                else cover.addView(options, FrameLayout.LayoutParams(activity.dp(44), activity.dp(44), Gravity.TOP or Gravity.END))
            }
            if (direct != null) cover.addView(direct, FrameLayout.LayoutParams(activity.dp(48), activity.dp(48), Gravity.CENTER))
            card.setOnLongClickListener {
                val entry = item
                if (entry == null || bindingAdapterPosition == RecyclerView.NO_POSITION) false
                else { quick(entry); true }
            }
            card.setOnFocusChangeListener { _, focused ->
                if (!wide) cover.foreground = if (focused)
                    TvStyle.rounded(Color.TRANSPARENT, radius, TvStyle.white, activity.dp(3)) else null
                label.setTextColor(if (focused) TvStyle.accent else TvStyle.white)
                TvStyle.focusMotion(card, focused, if (wide) 1.015f else 1.035f)
                if (focused) item?.let { entry ->
                    shelf?.let { lastFocused[it] = entry.key }
                    preview(card, entry)
                }
            }
        }

        private fun posterLayout(gap: Int) {
            card.orientation = LinearLayout.VERTICAL
            card.setPadding(gap, gap, gap, gap)
            card.layoutParams = RecyclerView.LayoutParams(-1, -2)
            cover.addView(track, FrameLayout.LayoutParams(-1, activity.dp(5), Gravity.BOTTOM))
            cover.addView(facts, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(gap, 0, gap, gap)
            })
            card.addView(cover, LinearLayout.LayoutParams(-1, -2))
            label.setPadding(0, activity.dp(6), 0, activity.dp(2))
            card.addView(label, LinearLayout.LayoutParams(-1, -2))
            card.addView(provider, LinearLayout.LayoutParams(-1, -2))
        }

        private fun resumeLayout(gap: Int, position: TextView) {
            val inset = activity.dp(8)
            val outer = activity.dp(14).toFloat()
            card.orientation = LinearLayout.HORIZONTAL
            card.gravity = Gravity.CENTER_VERTICAL
            card.layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                setMargins(gap, activity.dp(4), gap, activity.dp(4))
            }
            card.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), TvStyle.rounded(TvStyle.raised, outer, TvStyle.accent, activity.dp(2)))
                addState(intArrayOf(android.R.attr.state_focused), TvStyle.rounded(0xff202834.toInt(), outer, TvStyle.white, activity.dp(3)))
                addState(intArrayOf(), TvStyle.rounded(TvStyle.surface, outer))
            }
            card.setPadding(inset, inset, inset, inset)
            card.addView(cover, LinearLayout.LayoutParams(activity.dp(64), -2))
            val copy = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            card.addView(copy, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = activity.dp(12)
                marginEnd = activity.dp(4)
            })
            copy.addView(label, LinearLayout.LayoutParams(-1, -2))
            copy.addView(provider, LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(4) })
            position.maxLines = 2
            position.ellipsize = TextUtils.TruncateAt.END
            copy.addView(position, LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(7) })
            copy.addView(track, LinearLayout.LayoutParams(-1, activity.dp(4)).apply { topMargin = activity.dp(7) })
        }

        private fun showSource() {
            val compact = sourceCount > 1 && (provider.width == 0 || provider.paint.measureText(fullSource) > provider.width)
            val text = if (compact) "$sourceCount fonti" else fullSource
            if (provider.text != text) provider.text = text
        }

        private fun resumeLabel(entry: VideoEntry.Card): String {
            val point = entry.point
            val local = if (point == null) entry.personal.firstOrNull() else null
            val season = point?.seasonNumber ?: local?.season
            val episode = point?.episodeNumber ?: local?.episode
            val elapsed = point?.positionMs ?: local?.resume ?: 0L
            val number = if (season != null && episode != null) "S$season E$episode" else null
            val duration = point?.durationMs ?: local?.watchedDuration?.takeIf { it > 0 } ?: local?.duration ?: 0L
            val remaining = videoRemaining(elapsed, duration)
            return when {
                elapsed <= 0 -> number ?: "Continua la serie"
                number != null -> "$number · " + (remaining ?: videoTime(elapsed))
                else -> remaining ?: "Riprendi da ${videoTime(elapsed)}"
            }
        }

        fun release() {
            item = null
            job?.cancel()
            job = null
            image.setImageDrawable(null)
        }

        fun bind(entry: VideoEntry.Card, shelfId: String? = null) {
            release()
            item = entry
            shelf = shelfId
            val local = entry.personal.firstOrNull()
            val name = if (entry.online == null && local != null) local.episodeHeading() else entry.name
            fullSource = entry.sources
            sourceCount = entry.online?.sources.orEmpty().size + entry.personal.distinctBy { it.source }.size
            val playable = entry.continuing || entry.point != null || local?.resume?.let { it > 0 } == true
            val resume = if (playable) resumeLabel(entry) else null
            val completed = local?.completed == true && !local.isSeries && entry.online == null
            track.visibility = if (entry.progress > 0 || completed) View.VISIBLE else View.GONE
            bar.level = if (completed) 10_000 else (entry.progress * 10_000).toInt()
            job = work.launch { entry.artwork(activity, artwork, false, display = image::setImageBitmap) }
            val directPlay = !mobile && entry.continuing && (entry.point != null ||
                entry.online == null && entry.personal.size == 1 && local?.isSeries == false)
            card.setOnClickListener {
                if (bindingAdapterPosition != RecyclerView.NO_POSITION) {
                    if (directPlay) play(entry) else choose(entry)
                }
            }
            val verb = if (entry.point != null || (local?.resume ?: 0) > 0) "Riprendi" else "Guarda"
            options?.contentDescription = "Opzioni, $name"
            direct?.visibility = if (playable) View.VISIBLE else View.GONE
            direct?.contentDescription = "$verb, $name"
            card.tag = "online_item_" + entry.key
            // Keep the source in the spoken label even when the filter already names it.
            provider.visibility = if (sourceCount == 1 && fullSource == filteredSource) View.GONE else View.VISIBLE
            card.contentDescription = if (directPlay) "$verb, $name, $fullSource" else "$name, $fullSource"
            val year = entry.online?.catalogYear ?: entry.personal.firstOrNull()?.year
            val duration = entry.online?.catalogDuration?.takeIf { it > 0 }
                ?: entry.personal.firstOrNull { it.duration > 0 }?.duration
            val detail = if (wide) "" else listOfNotNull(year?.takeIf { showYear },
                duration?.takeIf { showDuration }?.let { if (it < 60_000L) "<1 min" else "${it / 60_000} min" },
                if (completed) "Visto" else null, local?.posterBadge() ?: entry.online?.facts?.score?.let {
                    if (it > 0) "★ " + it.videoScore() else null
                }).joinToString(" · ")
            facts.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
            facts.text = detail
            androidx.core.view.ViewCompat.setStateDescription(card, resume ?: detail.takeIf { it.isNotEmpty() })
            label.text = name
            showSource()
            time?.apply {
                text = resume ?: if (completed) "Visto" else year?.toString()
                visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
            }
            lettering.text = if (wide) name.take(1).uppercase() else name
            val tint = when (name.hashCode() and 3) {
                0 -> 0xff34486c
                1 -> 0xff265258
                2 -> 0xff554062
                else -> 0xff614636
            }
            cover.background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(tint.toInt(), TvStyle.surface)).apply { cornerRadius = radius }
        }
    }
}
