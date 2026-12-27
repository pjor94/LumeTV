package it.lumetv.app.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.*
import it.lumetv.app.R
import it.lumetv.app.data.VideoItem
import it.lumetv.app.ui.TvStyle.dp

internal fun TextView.bindVideoSave(item: VideoItem) {
    val action = item.savePresentation(false)
    tag = "video_featured_save"
    val prefix = if (action.active) "✓ " else "＋ "
    val label = when {
        item.isSeries -> if (action.active) "Seguita" else "Segui"
        else -> "La mia lista"
    }
    text = listOf(prefix, label).joinToString("")
    contentDescription = action.description + ", " + item.displayTitle
}

/** Stable color per title, with enough contrast for text if artwork is missing or still loading. */
internal fun videoTint(key: String) = when (key.hashCode() and 3) {
    0 -> 0xFF25485C.toInt()
    1 -> 0xFF553A50.toInt()
    2 -> 0xFF22504D.toInt()
    else -> 0xFF594739.toInt()
}

internal fun videoPlaceholder(key: String) = GradientDrawable(
    GradientDrawable.Orientation.TL_BR, intArrayOf(videoTint(key), 0xFF111924.toInt())
)

/** Keep the spotlight independent from late shelf arrivals. Inspect only the bounded previews. */
internal fun videoSpotlight(rows: List<VideoShelfRow>): VideoItem? {
    val candidates = rows.asSequence().filterNot { it.loading || it.wide }.flatMap { it.page.rows.asSequence() }
    // Leave the first visible covers in the carousels. Never remove titles from a user's list.
    return candidates.drop(6).firstOrNull { !it.completed && it.resume == 0L }
        ?: candidates.firstOrNull { !it.completed && it.resume == 0L }
        ?: candidates.firstOrNull()
        ?: rows.firstNotNullOfOrNull { it.page.rows.firstOrNull() }
}

internal class PhoneVideoHero(context: Context, play: () -> Unit, save: () -> Unit, details: () -> Unit) : FrameLayout(context) {
    private val image = ImageView(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val title = TvVideoStyle.title(context, 32f).apply {
        typeface = Typeface.create("serif", Typeface.BOLD)
        gravity = Gravity.CENTER
        tag = "video_featured_title"
        includeFontPadding = false
    }
    private val meta = TvStyle.text(context, "", 14f, TvStyle.white).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val watch = TvVideoStyle.action(context, "Guarda", R.drawable.ic_tv_video_play, primary = true, choose = play)
    private val saved = TvVideoStyle.action(context, "", choose = save)
    private val info = TvVideoStyle.action(context, "", R.drawable.ic_tv_video_info, choose = details).apply {
        contentDescription = "Dettagli"
        tag = "video_featured_info"
    }
    private val copy = LinearLayout(context)

    init {
        tag = "video_featured"
        background = TvStyle.rounded(TvStyle.surface, context.dp(14).toFloat())
        clipToOutline = true
        addView(image, LayoutParams(-1, -1))
        copy.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00080D15, 0x29080D15, 0xDF080D15.toInt(), TvStyle.background))
            addView(title, LinearLayout.LayoutParams(-1,-2))
            addView(meta, LinearLayout.LayoutParams(-1,-2).apply { topMargin = context.dp(5) })
            val actions = LinearLayout(context)
            listOf(watch, saved).forEach {
                it.setPadding(context.dp(4), 0, context.dp(4), 0)
                it.minimumHeight = context.dp(48)
                it.ellipsize = TextUtils.TruncateAt.END
                actions.addView(it, LinearLayout.LayoutParams(0,-2,1f).apply { if (it === saved) marginStart = context.dp(8) })
            }
            addView(actions, LinearLayout.LayoutParams(-1,-2).apply { topMargin = context.dp(14) })
        }
        addView(copy, LayoutParams(-1,-2))
        addView(info, LayoutParams(context.dp(48), context.dp(48), Gravity.TOP or Gravity.END).apply {
            topMargin = context.dp(4)
            marginEnd = context.dp(4)
        })
        setOnClickListener { details() }
        adapt(resources.configuration)
    }

    private fun adapt(config: Configuration) {
        val compact = config.screenHeightDp < 480
        copy.minimumHeight = context.dp(if (compact) 122 else (config.screenHeightDp / 3).coerceIn(220, 312))
        copy.setPadding(context.dp(6), context.dp(if (compact) 4 else 54), context.dp(6), context.dp(8))
        title.maxLines = if (compact) 1 else 2
        title.textSize = if (compact) 22f else if (config.fontScale > 1.2f) 26f else 32f
        val side = context.dp(if (compact) 52 else 4)
        title.setPadding(side, 0, side, 0)
        meta.visibility = if (compact || meta.text.isBlank()) GONE else VISIBLE
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        adapt(newConfig)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        adapt(resources.configuration)
    }

    fun bindActions(item: VideoItem) {
        watch.text = if (item.resume > 0) "Riprendi" else "Guarda"
        watch.contentDescription = "${watch.text} ${item.displayTitle}"
        saved.bindVideoSave(item)
    }

    fun bind(item: VideoItem, info: String) {
        if (title.text != item.displayTitle) image.background = videoPlaceholder(item.key)
        title.text = item.displayTitle
        meta.text = info
        meta.visibility = if (resources.configuration.screenHeightDp < 480 || info.isBlank()) GONE else VISIBLE
        bindActions(item)
    }

    fun artwork(bitmap: Bitmap?) {
        image.scaleType = if (bitmap != null && bitmap.width >= bitmap.height) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
        image.setImageBitmap(bitmap)
    }
}
