package it.lumetv.app.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.StateListDrawable
import android.graphics.text.LineBreaker
import android.os.Build
import android.text.Layout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.R
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlin.math.abs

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
    choose: (VideoEntry.Card, Boolean) -> Unit, save: (VideoEntry.Card) -> Unit
) : FrameLayout(context) {
    private var entry: VideoEntry.Featured? = null
    private val image = VideoHighlightArt(context, mobile)
    var move: ((Int) -> Unit)? = null
    var interaction: (() -> Unit)? = null
    private val dots = VideoDots(context, mobile) { move?.invoke(it) }
    private var preview = false
    private var touching = false
    private var swiping = false
    private var vertical = false
    private var startX = 0f
    private var startY = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    val engaged get() = touching || hasFocus()
    // clearChildFocus is not called on every D-pad move between sibling subtrees.
    private val focusChanged = ViewTreeObserver.OnGlobalFocusChangeListener { _, _ -> interaction?.invoke() }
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
        entry?.let { choose(it.card, true) }
    }.apply { tag = "video_featured_play" }
    private val saved = TvVideoStyle.action(context, "La mia lista") {
        entry?.let { save(it.card) }
    }.apply { tag = "video_featured_save" }
    private val details = TvVideoStyle.action(context, if (mobile) "" else "Dettagli", R.drawable.ic_tv_video_info, quiet = !mobile) {
        entry?.let { choose(it.card, false) }
    }.apply { tag = "video_featured_info" }

    init {
        tag = "video_featured"
        layoutParams = RecyclerView.LayoutParams(-1, -2)
        addView(image, LayoutParams(-1, -1))
        if (mobile) {
            clipToOutline = true
            title.gravity = Gravity.CENTER
            meta.gravity = Gravity.CENTER
            setOnClickListener { entry?.let { choose(it.card, false) } }
        }
        copy.orientation = LinearLayout.VERTICAL
        copy.gravity = if (mobile) Gravity.BOTTOM else Gravity.CENTER_VERTICAL
        val width = if (mobile) -1 else -2
        copy.addView(title, LinearLayout.LayoutParams(width, -2))
        copy.addView(meta, LinearLayout.LayoutParams(width, -2).apply { topMargin = context.dp(6) })
        if (!mobile) copy.addView(plot, LinearLayout.LayoutParams(width, -2).apply { topMargin = context.dp(6) })
        val actions = LinearLayout(context).apply {
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false // Leave room for the focused button to scale on TV.
        }
        for (button in listOf(watch, saved, details)) {
            if (mobile) {
                button.minHeight = context.dp(48)
                button.setPadding(context.dp(4), 0, context.dp(4), 0)
            }
            button.ellipsize = TextUtils.TruncateAt.END
            val params = when {
                !mobile -> LinearLayout.LayoutParams(-2, -2)
                button === details -> LinearLayout.LayoutParams(context.dp(48), -2)
                else -> LinearLayout.LayoutParams(0, -2, 1f)
            }
            if (button !== watch) params.marginStart = context.dp(if (mobile) 6 else 10)
            actions.addView(button, params)
        }
        copy.addView(actions, LinearLayout.LayoutParams(width, -2).apply { topMargin = context.dp(11) })
        copy.addView(dots, LinearLayout.LayoutParams(if (mobile) -1 else context.dp(224), context.dp(if (mobile) 21 else 30)))
        dots.setOnClickListener { move?.invoke(1) }
        dots.isFocusable = !mobile
        addView(copy, LayoutParams(-1, -2))
        adapt(resources.configuration)
    }

    private fun adapt(config: Configuration) {
        val compact = config.screenHeightDp < 480
        val short = compact || config.fontScale > 1.15f
        val gap = context.dp(if (mobile) 8 else 10)
        copy.setPadding(gap, if (mobile && !compact) context.dp(32) else gap, gap, gap)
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
            meta.maxWidth = width
            plot.maxWidth = width
            plot.maxLines = if (short || config.screenHeightDp < 570) 1 else 2
            // Keep the controls and first shelf still as titles wrap and descriptions appear.
            // At large font sizes and on older TVs the copy can instead expand to fit.
            val fixed = !short && Build.VERSION.SDK_INT >= 26
            val height = context.dp(if (plot.maxLines == 1) 232 else 254)
            copy.layoutParams.height = if (fixed) maxOf(copy.minimumHeight, height) else -2
            title.gravity = Gravity.CENTER_VERTICAL
            title.layoutParams = LinearLayout.LayoutParams(width, if (fixed) 0 else -2, if (fixed) 1f else 0f)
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
        viewTreeObserver.addOnGlobalFocusChangeListener(focusChanged)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnGlobalFocusChangeListener(focusChanged)
        touching = false
        swiping = false
        super.onDetachedFromWindow()
    }

    fun bind(value: VideoEntry.Featured, position: Int = 0, count: Int = 1, previewing: Boolean = false) {
        entry = value
        preview = previewing
        dots.show(position, count)
        if (preview && count > 1) dots.visibility = INVISIBLE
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
        if (mobile) {
            saved.text = when {
                local?.isSeries == true && remote == null -> if (local.seriesSaved) "✓ Seguita" else "＋ Segui"
                value.saved -> "✓ Salvato"
                else -> "＋ Salva"
            }
        }
    }

    fun clearImage() {
        image.show(null, animated = false)
        background = videoPlaceholder(entry?.card?.key.orEmpty())
    }

    fun display(bitmap: Bitmap) = image.show(bitmap, animated = true)

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        interaction?.invoke()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        interaction?.invoke()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        interaction?.invoke()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!mobile && (dots.isVisible || preview)) {
            val left = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
            val right = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            if ((left && (dots.hasFocus() || watch.hasFocus())) ||
                (right && (dots.hasFocus() || details.hasFocus()))) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) move?.invoke(if (left) -1 else 1)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!mobile) return super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                vertical = false
                swiping = false
                touching = true
                interaction?.invoke()
            }
            MotionEvent.ACTION_MOVE -> if (!swiping && !vertical && dots.isVisible) {
                val dx = abs(event.x - startX)
                val dy = abs(event.y - startY)
                if (dy > slop && dy >= dx) vertical = true
                else if (dx > slop && dx > dy * 1.4f) {
                    swiping = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    // Cancel the original touch target, including Guarda and Dettagli.
                    val cancel = MotionEvent.obtain(event)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
            }
        }
        val handled = swiping || super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || event.actionMasked == MotionEvent.ACTION_UP) {
            val dx = event.x - startX
            if (swiping && event.actionMasked == MotionEvent.ACTION_UP && abs(dx) >= context.dp(36))
                move?.invoke(if (dx < 0) 1 else -1)
            touching = false
            swiping = false
            // Android posts clicks, so keep the title stable until the click has run.
            post { interaction?.invoke() }
        }
        return handled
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
            button.tag = "online_browse_" + (link.source ?: link.genre ?: link.rowKey ?: link.destination)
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
