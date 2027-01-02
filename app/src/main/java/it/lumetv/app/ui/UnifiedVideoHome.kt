package it.lumetv.app.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.text.LineBreaker
import android.os.Build
import android.text.Layout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.R
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

internal val videoBreakStrategy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
    LineBreaker.BREAK_STRATEGY_BALANCED else Layout.BREAK_STRATEGY_BALANCED

/** Personal artwork stays on the playlist loader, including when a public copy has no image. */
internal suspend fun VideoEntry.Card.artwork(
    context: Context, repository: VideoArtworkRepository, wide: Boolean,
    extra: TmdbMetadata? = null, display: (Bitmap) -> Unit
) {
    val contextJob = currentCoroutineContext()
    val remote = online?.let { OnlineArtwork.bitmap(it, wide, context, extra) }
    contextJob.ensureActive()
    if (remote != null) {
        display(remote)
        return
    }
    for (item in personal) {
        for (backdrop in listOf(wide, !wide)) {
            contextJob.ensureActive()
            var loaded = false
            val request = repository.request(item, backdrop, if (wide) 1280 else 384) {
                if (contextJob.isActive && it != null) {
                    loaded = true
                    display(it)
                }
            }
            try { request.join() } finally { request.cancel() }
            if (loaded) return
        }
    }
}

/** The copy sets the height. A downloaded backdrop must never push the next row off screen. */
internal class VideoHeaderImage(context: Context) : ImageView(context) {
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ScaleType.CENTER_CROP
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        } else setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), 0)
    }
}

/** First item of the scrolling home. Its actions always refer to the displayed title. */
internal class UnifiedVideoHero(
    context: Context, private val mobile: Boolean,
    choose: (VideoEntry) -> Unit, save: (VideoEntry.Card) -> Unit
) : FrameLayout(context) {
    private var entry: VideoEntry.Featured? = null
    private val scene = if (mobile) null else TvVideoBackdrop(context)
    private val image = if (mobile) VideoHeaderImage(context) else null
    private val title = TvVideoStyle.title(context, 32f).apply {
        tag = "video_featured_title"
        typeface = Typeface.create("serif", Typeface.BOLD)
        includeFontPadding = false
        breakStrategy = videoBreakStrategy
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        setShadowLayer(context.dp(4).toFloat(), 0f, context.dp(1).toFloat(), 0xC0000000.toInt())
    }
    private val meta = TvStyle.text(context, "", if (mobile) 14f else 15f, TvStyle.white, true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val plot = TvStyle.text(context, "", 15f, 0xFFD4D9E1.toInt()).apply {
        ellipsize = TextUtils.TruncateAt.END
        breakStrategy = videoBreakStrategy
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
    }
    private val copy = LinearLayout(context)
    private val watch = TvVideoStyle.action(context, "Guarda", R.drawable.ic_tv_video_play, primary = true) {
        entry?.let(choose)
    }.apply { tag = "video_featured_play" }
    private val saved = TvVideoStyle.action(context, "La mia lista") {
        entry?.let { save(it.card) }
    }.apply { tag = "video_featured_save" }
    private val details = TvVideoStyle.action(context, "Dettagli", R.drawable.ic_tv_video_info, quiet = !mobile) {
        entry?.card?.let(choose)
    }.apply { tag = "video_featured_info" }

    init {
        tag = "video_featured"
        layoutParams = RecyclerView.LayoutParams(-1, -2)
        if (scene != null) addView(scene, LayoutParams(-1, -1))
        if (image != null) {
            background = TvStyle.rounded(TvStyle.surface, context.dp(14).toFloat())
            clipToOutline = true
            addView(image, LayoutParams(-1, -1))
            copy.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00080D15, 0x6B080D15, 0xEB080D15.toInt(), TvStyle.background))
            title.gravity = Gravity.CENTER
            meta.gravity = Gravity.CENTER
            setOnClickListener { entry?.card?.let(choose) }
        }
        copy.orientation = LinearLayout.VERTICAL
        copy.gravity = if (mobile) Gravity.BOTTOM else Gravity.CENTER_VERTICAL
        val width = if (mobile) -1 else -2
        copy.addView(title, LinearLayout.LayoutParams(width, -2))
        copy.addView(meta, LinearLayout.LayoutParams(width, -2).apply { topMargin = context.dp(6) })
        if (!mobile) copy.addView(plot, LinearLayout.LayoutParams(width, -2).apply { topMargin = context.dp(6) })
        val actions = LinearLayout(context)
        for (button in if (mobile) listOf(watch, details) else listOf(watch, saved, details)) {
            if (mobile) {
                button.minHeight = context.dp(48)
                button.setPadding(context.dp(4), 0, context.dp(4), 0)
            }
            button.ellipsize = TextUtils.TruncateAt.END
            actions.addView(button, LinearLayout.LayoutParams(if (mobile) 0 else -2, -2, if (mobile) 1f else 0f)
                .apply { if (button !== watch) marginStart = context.dp(10) })
        }
        copy.addView(actions, LinearLayout.LayoutParams(width, -2).apply { topMargin = context.dp(11) })
        addView(copy, LayoutParams(-1, -2))
        adapt(resources.configuration)
    }

    private fun adapt(config: Configuration) {
        val compact = config.screenHeightDp < 480
        val short = compact || config.fontScale > 1.15f
        val gap = context.dp(if (mobile) 8 else 10)
        copy.setPadding(gap, if (mobile && !compact) context.dp(78) else gap, gap, gap)
        copy.minimumHeight = context.dp(when {
            compact -> 122
            mobile -> (config.screenHeightDp * .35f).toInt().coerceIn(224, 336)
            else -> (config.screenHeightDp * .40f).toInt().coerceIn(186, 356)
        })
        val size = when {
            short -> if (mobile) 24 else 32
            mobile -> 31
            else -> 40
        }
        title.maxLines = if (compact) 1 else 2
        title.textSize = size.toFloat()
        if (Build.VERSION.SDK_INT >= 26) {
            title.setAutoSizeTextTypeUniformWithConfiguration(if (mobile) 21 else 28, size, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        if (!mobile) {
            val width = context.dp((config.screenWidthDp * .49f).toInt().coerceAtLeast(260))
            title.layoutParams.width = width
            meta.maxWidth = width
            plot.maxWidth = width
            plot.maxLines = if (short || config.screenHeightDp < 570) 1 else 2
        }
        meta.visibility = if (compact && mobile) GONE else VISIBLE
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        adapt(newConfig)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        adapt(resources.configuration)
    }

    fun bind(value: VideoEntry.Featured) {
        entry = value
        val card = value.card
        val local = card.personal.firstOrNull()
        val remote = card.online
        val extra = value.extra
        val type = when (card.type) {
            VodMediaType.MOVIE -> "Film"
            VodMediaType.TV -> "Serie"
            null -> null
        }
        val minutes = remote?.catalogDuration?.div(60_000L)?.takeIf { it > 0 }
            ?: local?.duration?.div(60_000L)?.takeIf { it > 0 }
            ?: extra?.runtimeMinutes?.takeIf { it > 0 }?.toLong()
        val year = remote?.year ?: local?.year ?: extra?.year ?: remote?.facts?.startYear
        val genre = remote?.genres?.firstOrNull() ?: local?.genres?.firstOrNull() ?: extra?.genres?.firstOrNull()
        val count = remote?.sources.orEmpty().size + card.personal.distinctBy { it.source }.size
        val sources = if (count > 1) "$count fonti" else card.sources
        title.text = card.name
        val runtime = if (card.type == VodMediaType.MOVIE) minutes?.let { "$it min" } else null
        val summary = listOfNotNull(type, year, if (mobile) null else genre, if (mobile) null else runtime)
        meta.text = (summary + sources).joinToString(" · ")
        meta.contentDescription = (summary + card.sources).joinToString(", ")
        plot.text = remote?.description.orEmpty().ifBlank { local?.description.orEmpty() }
            .ifBlank { extra?.overview.orEmpty() }
        plot.visibility = if (plot.text.isBlank()) GONE else VISIBLE
        watch.text = if (card.point != null || card.personal.any { it.resume > 0 }) "Riprendi" else "Guarda"
        watch.contentDescription = "${watch.text} ${card.name}"
        details.contentDescription = "Dettagli di ${card.name}"
        if (remote == null && local != null) saved.bindVideoSave(local) else {
            saved.text = if (value.saved) "✓ La mia lista" else "＋ La mia lista"
            val verb = if (value.saved) "Rimuovi dalla mia lista" else "Aggiungi alla mia lista"
            saved.contentDescription = "$verb, ${card.name}"
        }
    }

    fun clearImage() {
        scene?.show(null)
        image?.setImageDrawable(null)
        val placeholder = videoPlaceholder(entry?.card?.key.orEmpty())
        image?.background = placeholder
        if (scene != null) background = placeholder
    }

    fun display(bitmap: Bitmap) {
        scene?.show(TvVideoBackdrop.Page.FILM)
        scene?.artwork(bitmap, animated = true)
        image?.scaleType = if (bitmap.width >= bitmap.height) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
        image?.setImageBitmap(bitmap)
    }
}

internal class UnifiedVideoShortcuts(context: Context, private val mobile: Boolean) : LinearLayout(context) {
    private val label = TvStyle.text(context, "", if (mobile) 18f else 20f, bold = true)
    private val links = LinearLayout(context)
    private val scroll = HorizontalScrollView(context)
    init {
        orientation = VERTICAL
        layoutParams = RecyclerView.LayoutParams(-1, -2)
        val gap = context.dp(7)
        setPadding(gap, gap, 0, gap)
        ViewCompat.setAccessibilityHeading(label, true)
        addView(label)
        scroll.isHorizontalScrollBarEnabled = false
        scroll.addView(links)
        links.setPadding(0, gap, 0, gap)
        addView(scroll, LayoutParams(-1, -2))
    }

    fun bind(entry: VideoEntry.Shortcuts, choose: (VideoEntry) -> Unit) {
        val changed = tag != entry.key
        tag = entry.key
        label.text = entry.title
        if (changed) {
            scroll.scrollTo(0, 0)
            links.removeAllViews()
        }
        val gap = context.dp(10)
        val radius = context.dp(9).toFloat()
        for ((index, link) in entry.links.withIndex()) {
            val button = links.getChildAt(index) as? android.widget.TextView
                ?: TvVideoStyle.action(context, link.title) { }.also {
                    links.addView(it, LayoutParams(-2, -2).apply { marginEnd = gap })
                }
            val tint = videoTint(link.title)
            button.text = link.title
            button.tag = "online_browse_" + (link.source ?: link.genre ?: link.destination)
            button.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), TvStyle.rounded(tint, radius, TvStyle.white, context.dp(3)))
                addState(intArrayOf(android.R.attr.state_pressed), TvStyle.rounded(TvStyle.raised, radius))
                addState(intArrayOf(), TvStyle.rounded(tint, radius))
            }
            button.maxWidth = context.dp(if (mobile) 190 else 240)
            button.minWidth = context.dp(if (mobile) 108 else 156)
            button.minimumHeight = context.dp(if (mobile) 52 else 56)
            button.ellipsize = TextUtils.TruncateAt.END
            button.contentDescription = "${entry.title}, ${link.title}"
            button.setOnClickListener { choose(link) }
        }
        while (links.childCount > entry.links.size) links.removeViewAt(links.childCount - 1)
    }
}
