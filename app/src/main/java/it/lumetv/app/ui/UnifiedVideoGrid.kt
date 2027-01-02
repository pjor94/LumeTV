package it.lumetv.app.ui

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
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class UnifiedVideoGrid(
    private val activity: ComponentActivity,
    private val mobile: Boolean,
    private val work: CoroutineScope,
    private val artwork: VideoArtworkRepository,
    private val choose: (VideoEntry) -> Unit,
    private val save: (VideoEntry.Card) -> Unit,
    private val need: (VideoEntry.Heading) -> Unit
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

    var showYear = false
    var showDuration = false
    private val pool = RecyclerView.RecycledViewPool()
    private val positions = mutableMapOf<String, Parcelable?>()

    fun save(grid: RecyclerView, out: Bundle) {
        for (i in 0 until grid.childCount) {
            (grid.getChildViewHolder(grid.getChildAt(i)) as? Shelf)?.remember()
        }
        out.putBundle("online_shelves", Bundle().apply {
            positions.forEach { (key, state) -> putParcelable(key, state) }
        })
    }

    @Suppress("DEPRECATION")
    fun restore(saved: Bundle?) {
        val state = saved?.getBundle("online_shelves") ?: return
        state.keySet().take(12).forEach { positions[it] = state.getParcelable(it) }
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
        is VideoEntry.Featured -> HERO
        is VideoEntry.Shelf -> SHELF
        is VideoEntry.Shortcuts -> SHORTCUTS
        is VideoEntry.Card -> if (entry.span > 1 || compact) RESUME else POSTER
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        if (viewType == HEADING) return Heading(LinearLayout(activity))
        if (viewType == HERO) return Hero(UnifiedVideoHero(activity, mobile, choose, save))
        if (viewType == SHELF) return Shelf(RecyclerView(activity))
        if (viewType == SHORTCUTS) return Shortcuts(UnifiedVideoShortcuts(activity, mobile))
        return Poster(LinearLayout(activity), wide = viewType == RESUME)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val entry = getItem(position)
        when (holder) {
            is Poster -> holder.bind(entry as VideoEntry.Card)
            is Heading -> holder.bind(entry as VideoEntry.Heading)
            is Hero -> holder.bind(entry as VideoEntry.Featured)
            is Shelf -> holder.bind(entry as VideoEntry.Shelf)
            is Shortcuts -> holder.strip.bind(entry as VideoEntry.Shortcuts, choose)
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        if (holder is Heading) holder.itemView.post {
            if (holder.itemView.isShown) (currentList.getOrNull(holder.bindingAdapterPosition) as? VideoEntry.Heading)?.let(need)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is Poster -> holder.release()
            is Hero -> holder.release()
            is Shelf -> holder.release()
        }
    }

    private class Shortcuts(val strip: UnifiedVideoShortcuts) : RecyclerView.ViewHolder(strip)

    private inner class Hero(private val hero: UnifiedVideoHero) : RecyclerView.ViewHolder(hero) {
        private var job: Job? = null
        private var previous: VideoEntry.Featured? = null
        fun bind(entry: VideoEntry.Featured) {
            hero.bind(entry)
            val old = previous
            previous = entry
            if (old != null && old.card.key == entry.card.key && old.card.online == entry.card.online &&
                old.extra == entry.extra) return
            job?.cancel()
            hero.clearImage()
            job = work.launch { entry.card.artwork(activity, artwork, true, entry.extra, hero::display) }
        }
        fun release() {
            previous = null
            job?.cancel()
            hero.clearImage()
        }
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
            row.setPadding(0, activity.dp(3), activity.dp(8), activity.dp(4))
        }
        fun bind(entry: VideoEntry.Shelf) {
            val wide = entry.wide || compact
            if (key != entry.key || (row.adapter as? Posters)?.wide != wide) {
                release()
                key = entry.key
                row.tag = "online_shelf_" + entry.id
                val posters = Posters(wide)
                posters.submitList(entry.items)
                row.adapter = posters
                val position = positions[entry.key]
                if (position == null) manager.scrollToPositionWithOffset(0, 0)
                else manager.onRestoreInstanceState(position)
            } else (row.adapter as Posters).submitList(entry.items)
        }
        fun remember() {
            key?.let { positions[it] = manager.onSaveInstanceState() }
        }
        fun release() {
            remember()
            key = null
            row.adapter = null
        }
    }

    private inner class Posters(val wide: Boolean) :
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
            holder.bind(getItem(position))
        }
        override fun onViewRecycled(holder: Poster) = holder.release()
    }

    private inner class Heading(private val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        private val name = TvStyle.text(activity, "", if (mobile) 18f else 20f, bold = true)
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
            row.addView(more, LinearLayout.LayoutParams(-2, -1))
        }
        fun bind(entry: VideoEntry.Heading) {
            name.text = entry.title
            more.visibility = if (entry.destination != null) View.VISIBLE else View.GONE
            more.contentDescription = "Vedi tutti · " + entry.title
            more.tag = "video_more_" + entry.destination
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
            card.setOnFocusChangeListener { _, focused ->
                if (!wide) cover.foreground = if (focused)
                    TvStyle.rounded(Color.TRANSPARENT, radius, TvStyle.white, activity.dp(3)) else null
                label.setTextColor(if (focused) TvStyle.accent else TvStyle.white)
                TvStyle.focusMotion(card, focused, if (wide) 1.015f else 1.035f)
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
            val local = if (point == null) entry.personal.firstOrNull { it.resume > 0 } else null
            val season = point?.seasonNumber ?: local?.season
            val episode = point?.episodeNumber ?: local?.episode
            val elapsed = point?.positionMs ?: local?.resume ?: 0L
            val number = if (season != null && episode != null) "S$season E$episode" else null
            return when {
                elapsed <= 0 -> number ?: "Continua la serie"
                number != null -> "$number · ${videoTime(elapsed)}"
                else -> "Riprendi da ${videoTime(elapsed)}"
            }
        }

        fun release() {
            job?.cancel()
            job = null
            image.setImageDrawable(null)
        }

        fun bind(entry: VideoEntry.Card) {
            release()
            val name = entry.name
            fullSource = entry.sources
            sourceCount = entry.online?.sources.orEmpty().size + entry.personal.distinctBy { it.source }.size
            val resume = if ((wide || entry.continuing) && (entry.point != null || entry.personal.any { it.resume > 0 }))
                resumeLabel(entry) else null
            track.visibility = if (entry.progress > 0) View.VISIBLE else View.GONE
            bar.level = (entry.progress * 10_000).toInt()
            job = work.launch { entry.artwork(activity, artwork, false, display = image::setImageBitmap) }
            card.setOnClickListener { if (bindingAdapterPosition != RecyclerView.NO_POSITION) choose(entry) }
            card.tag = "online_item_" + entry.key
            // Keep the source in the spoken label even when the filter already names it.
            provider.visibility = if (sourceCount == 1 && fullSource == filteredSource) View.GONE else View.VISIBLE
            card.contentDescription = "$name, $fullSource"
            val year = entry.online?.catalogYear ?: entry.personal.firstOrNull()?.year
            val duration = entry.online?.catalogDuration?.takeIf { it > 0 }
                ?: entry.personal.firstOrNull { it.duration > 0 }?.duration
            val detail = if (wide) "" else listOfNotNull(year?.takeIf { showYear },
                duration?.takeIf { showDuration }?.let { if (it < 60_000L) "<1 min" else "${it / 60_000} min" }).joinToString(" · ")
            facts.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
            facts.text = detail
            androidx.core.view.ViewCompat.setStateDescription(card, resume ?: detail.takeIf { it.isNotEmpty() })
            label.text = name
            showSource()
            time?.apply {
                text = resume ?: year?.toString()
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
