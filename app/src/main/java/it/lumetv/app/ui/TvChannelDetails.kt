package it.lumetv.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import it.lumetv.app.R
import it.lumetv.app.data.ChannelLogoRepository
import it.lumetv.app.data.ProgrammeWindow
import it.lumetv.app.playback.PlaybackSnapshot
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.Channel
import it.lumetv.core.PlaybackMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Programme details follow catalog focus. The preview follows the existing playback session. */
@SuppressLint("ViewConstructor") // The player host and navigation callbacks are supplied programmatically.
internal class TvChannelDetails(
    context: Context,
    logos: ChannelLogoRepository,
    watchChannel: (Channel) -> Unit,
    showSchedule: (Channel) -> Unit,
    toggleFavorite: (Channel) -> Unit,
    openPlayback: () -> Unit,
    playbackActions: () -> Unit,
) : LinearLayout(context) {
    private var live = TvChannelLayout()
    internal fun applyLivePreferences(prefs: TvLivePreferences) {
        live = TvChannelLayout(prefs)
    }

    private val configuration = resources.configuration
    private val compact = configuration.screenHeightDp < 450
    private val narrow = configuration.screenWidthDp < 740
    private val largeText = configuration.fontScale > 1.15f
    private val tightSpacing = compact || largeText
    private val iconSchedule = narrow || largeText
    private val logoSize = context.dp(if (compact) 24 else 34)
    private val buttonHeight = context.dp(if (compact) 39 else 43)
    private val buttonWidth = context.dp(if (narrow) 38 else 44)
    private val topInset = context.dp(if (compact) 4 else 10)
    private val actionGap = context.dp(if (compact) 5 else if (largeText) 7 else 12)
    private var contentHeight = context.dp(configuration.screenHeightDp)
    private val time = SimpleDateFormat("HH:mm", Locale.ITALY)
    private var selection: Channel? = null
    private var playing: Channel? = null
    private var artworkId: String? = null
    private val detail = LinearLayout(context).apply { orientation = VERTICAL }
    private val identityLogo = ChannelLogoView(context, logos, compact = true, fallbackIcon = true)
    private val identity = label(if (narrow) 14f else 16f, TvStyle.white, bold = true).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val group = label(13f, TvStyle.accent).apply { tag = "tv_channel_group" }
    private val synopsis = label(if (narrow) 12f else 14f, 0xFFBEC9D9.toInt()).apply {
        tag = "tv_channel_synopsis"
        setLineSpacing(context.dp(2).toFloat(), 1f)
        maxLines = if (tightSpacing) 2 else 4
    }
    private val title = TvVideoStyle.title(context, when {
        compact && largeText -> 18f
        compact -> 20f
        tightSpacing -> 23f
        else -> 26f
    }, lines = if (tightSpacing) 2 else 3).apply { tag = "tv_channel_programme" }
    private val interval = label(if (narrow) 12f else 13f, bold = true).apply { fontFeatureSettings = "tnum" }
    private val remaining = label(if (narrow) 12f else 13f, TvStyle.accent).apply { gravity = Gravity.END }
    private val timing = row().apply {
        addView(interval, LayoutParams(0, -2, 1f))
        addView(remaining, LayoutParams(-2, -2).apply { marginStart = context.dp(5) })
    }
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        tag = "tv_channel_progress"
        max = 1000
        progressTintList = ColorStateList.valueOf(TvStyle.accent)
        progressBackgroundTintList = ColorStateList.valueOf(0x3CB4C9E2)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val nextTitle = label(if (narrow) 12f else 13f, TvStyle.white, bold = true).apply { tag = "tv_channel_next" }
    private val nextTime = label(12f).apply { fontFeatureSettings = "tnum" }
    private val nextRow = row().apply {
        gravity = Gravity.TOP
        addView(label(if (narrow) 11f else 12f, TvStyle.accent).apply { setText(R.string.tv_channel_next) },
            LayoutParams(-2, -2).apply { marginEnd = context.dp(if (narrow) 6 else 10) })
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            addView(nextTitle, LayoutParams(-1, -2))
            addView(nextTime, LayoutParams(-1, -2).apply { topMargin = context.dp(2) })
        }, LayoutParams(0, -2, 1f))
    }
    private val watch = action("Guarda", R.drawable.ic_tv_video_play, primary = true) { selection?.let(watchChannel) }
    private val schedule = action(
        if (iconSchedule) "" else "Guida", R.drawable.ic_mobile_guide
    ) { selection?.let(showSchedule) }.apply { tag = "tv_channel_schedule" }
    private val favorite = action("", R.drawable.ic_mobile_heart) { selection?.let(toggleFavorite) }

    private val preview = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val size = MeasureSpec.getSize(widthMeasureSpec)
            val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED)
                Int.MAX_VALUE else MeasureSpec.getSize(heightMeasureSpec)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(minOf(available, size * 9 / 16), MeasureSpec.EXACTLY))
        }
    }.apply {
        tag = "tv_channel_preview"
        val radius = context.dp(11).toFloat()
        background = TvStyle.rounded(0xFF192333.toInt(), radius)
        foreground = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused),
                TvStyle.rounded(Color.TRANSPARENT, radius, TvStyle.white, context.dp(2)))
            addState(intArrayOf(), TvStyle.rounded(Color.TRANSPARENT, radius, 0x35C2D1E7, context.dp(1)))
        }
        clipToOutline = true
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        TvStyle.buttonSemantics(this)
        setOnClickListener { openPlayback() }
        setOnLongClickListener { playbackActions(); true }
    }
    val playerSlot = FrameLayout(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    private val placeholder = ChannelLogoView(context, logos, fallbackIcon = true)
    private val previewState = TvStyle.text(context, "", 11f, TvStyle.white, true).apply {
        tag = "tv_channel_preview_state"
        setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
        background = TvStyle.rounded(0xE90E1724.toInt(), context.dp(5).toFloat())
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val previewName = label(if (narrow) 11f else 12f, TvStyle.white, bold = true).apply {
        tag = "tv_channel_preview_name"
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
    }
    private val expand = ImageView(context).apply {
        setImageResource(R.drawable.ic_mobile_expand)
        setPadding(context.dp(6), context.dp(6), context.dp(6), context.dp(6))
        background = TvStyle.rounded(0xDF0E1724.toInt(), context.dp(5).toFloat())
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        tag = "tv_channel_details"
        orientation = VERTICAL
        clipChildren = false
        // Let a playing preview shrink before the actions when the keyboard or search strip opens.
        addView(preview, LayoutParams(-1, 0, 1f))
        preview.addView(playerSlot, FrameLayout.LayoutParams(-1, -1))
        preview.addView(placeholder, FrameLayout.LayoutParams(context.dp(if (compact) 64 else 84),
            context.dp(if (compact) 44 else 58), Gravity.CENTER))
        preview.addView(row().apply {
            setPadding(context.dp(8), context.dp(7), context.dp(9), context.dp(9))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xC5080E19.toInt(), Color.TRANSPARENT))
            addView(previewState, LayoutParams(-2, -2))
            addView(previewName, LayoutParams(0, -2, 1f).apply { marginStart = context.dp(5) })
        }, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        preview.addView(expand, FrameLayout.LayoutParams(context.dp(28), context.dp(28),
            Gravity.BOTTOM or Gravity.END).apply {
            marginEnd = context.dp(7)
            bottomMargin = context.dp(7)
        })

        detail.addView(row().apply {
            addView(identityLogo, LayoutParams(logoSize, logoSize).apply { marginEnd = context.dp(8) })
            addView(identity, LayoutParams(0, -2, 1f))
        }, LayoutParams(-1, -2))
        detail.addView(group, detailParams(5))
        detail.addView(title, detailParams(if (compact) 0 else if (largeText) 2 else 4))
        detail.addView(timing, detailParams(if (compact) 2 else if (largeText) 3 else 6))
        detail.addView(progress, LayoutParams(-1, context.dp(4)).apply { topMargin = context.dp(if (compact) 3 else 4) })
        detail.addView(synopsis, detailParams(10))
        detail.addView(nextRow, detailParams(if (compact) 4 else if (largeText) 6 else 10))
        detail.addView(row().apply {
            clipChildren = false
            addView(watch, LayoutParams(0, -2, 1f))
            val spacing = context.dp(if (narrow) 5 else 8)
            addView(schedule, LayoutParams(if (iconSchedule) buttonWidth else 0, -2, if (iconSchedule) 0f else .9f).apply {
                marginStart = spacing
            })
            addView(favorite, LayoutParams(buttonWidth, -2).apply { marginStart = spacing })
        }, LayoutParams(-1, -2).apply { topMargin = actionGap })
        addView(detail, LayoutParams(-1, -2).apply { topMargin = topInset })
        bindPlayback(PlaybackSnapshot())
    }

    fun bindProgramme(channel: Channel?, window: ProgrammeWindow, isFavorite: Boolean, guideFeedback: String? = null) {
        if (selection != channel) {
            if (channel == null) identityLogo.unbind() else identityLogo.bind(channel)
        }
        selection = channel
        detail.isVisible = channel != null
        val guideVisible = live.programmes != TvLiveProgrammes.HIDDEN
        val programme = window.current.takeIf { guideVisible }
        val upcoming = window.next.takeIf { guideVisible }
        val number = live.number(channel?.displayNumber).takeIf { it.isNotEmpty() }
        val category = channel?.groups?.firstOrNull() ?: channel?.group?.takeIf(String::isNotBlank)
        identity.text = if (programme == null)
            listOfNotNull(number?.let { "Canale $it" }, category).joinToString(" · ").ifBlank { "In diretta" }
        else listOfNotNull(number, channel?.name).joinToString(" · ")
        group.text = if (programme == null) "" else listOfNotNull("In onda", category).joinToString(" · ")
        title.text = programme?.title ?: channel?.name.orEmpty()
        synopsis.text = when {
            !guideVisible -> ""
            programme != null -> programme.description.trim().take(500)
            upcoming != null -> "Programma in onda non indicato"
            guideFeedback != null -> guideFeedback
            live.programmes == TvLiveProgrammes.ALWAYS -> "Palinsesto non disponibile per questo canale."
            else -> ""
        }
        timing.isVisible = programme != null
        interval.text = programme?.let { formatTime(it.start) + "–" + formatTime(it.end) }.orEmpty()
        remaining.text = programme?.let {
            window.remainingMinutes.toString() + if (narrow || largeText) " min" else " min alla fine"
        }.orEmpty()
        progress.isVisible = programme != null
        progress.progress = window.progress
        nextTitle.text = upcoming?.title.orEmpty()
        nextTitle.contentDescription = upcoming?.let { it.title + ", " + formatTime(it.start) + "–" + formatTime(it.end) }
        nextTime.text = upcoming?.let { formatTime(it.start) + "–" + formatTime(it.end) }.orEmpty()
        watch.contentDescription = channel?.let { "Guarda " + it.name }
        if (schedule.hasFocus() && programme == null && upcoming == null) watch.requestFocus()
        schedule.isVisible = programme != null || upcoming != null
        schedule.contentDescription = channel?.let { "Palinsesto di " + it.name }
        favorite.isSelected = isFavorite
        favorite.contentDescription = if (isFavorite) "Rimuovi dai preferiti" else "Aggiungi ai preferiti"
        updateLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(heightMeasureSpec)
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED && contentHeight != available) {
            contentHeight = available
            updateLayout()
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun updateLayout() {
        val idle = playing == null
        if (idle && preview.hasFocus() && watch.isShown) watch.requestFocus()
        preview.isVisible = !idle
        // Search, the keyboard and larger fonts reduce space. Keep the primary action reachable
        // and trim the least important copy first, without changing the playback surface.
        val headerLines = if (idle && !tightSpacing) 2 else 1
        if (identity.maxLines != headerLines) identity.maxLines = headerLines
        var space = contentHeight - buttonHeight - actionGap - topInset -
            maxOf(logoSize, identity.lineHeight * headerLines) - context.dp(6)
        if (!idle) space -= minOf(contentHeight / 3, context.dp(118))
        if (timing.isVisible) space -= interval.lineHeight + context.dp(15)
        val maxTitle = if (idle) { if (tightSpacing) 2 else 3 } else if (tightSpacing) 1 else 2
        val lines = (space / title.lineHeight.coerceAtLeast(1)).coerceIn(1, maxTitle)
        if (title.maxLines != lines) title.maxLines = lines
        space -= title.lineHeight * lines

        val nextGap = context.dp(if (compact) 4 else if (largeText) 6 else 10)
        nextRow.isVisible = nextTitle.text.isNotBlank() && space >= nextGap + nextTitle.lineHeight
        if (nextRow.isVisible) {
            space -= nextGap + nextTitle.lineHeight
            val nextLines = if (space >= nextTitle.lineHeight && !tightSpacing) 2 else 1
            if (nextTitle.maxLines != nextLines) nextTitle.maxLines = nextLines
            if (nextLines == 2) space -= nextTitle.lineHeight
            nextTime.isVisible = !compact && space >= nextTime.lineHeight + context.dp(2)
            if (nextTime.isVisible) space -= nextTime.lineHeight + context.dp(2)
        }

        group.isVisible = idle && !tightSpacing && group.text.isNotBlank() && space >= group.lineHeight + context.dp(5)
        if (group.isVisible) space -= group.lineHeight + context.dp(5)
        val summaryLines = ((space - context.dp(10)) / synopsis.lineHeight.coerceAtLeast(1)).coerceAtMost(4)
        synopsis.isVisible = idle && synopsis.text.isNotBlank() && summaryLines > 0
        if (synopsis.isVisible && synopsis.maxLines != summaryLines) synopsis.maxLines = summaryLines
    }

    fun focusActions(): Boolean = if (watch.isShown) watch.requestFocus() else preview.requestFocus()

    fun hasEntryFocus(): Boolean = watch.hasFocus() || preview.hasFocus()

    fun bindPlayback(state: PlaybackSnapshot) {
        val channel = state.channel
        val previewChanged = preview.isVisible != (channel != null)
        playing = channel
        if (previewChanged) updateLayout()
        val video = channel != null && !state.audioOnly && !channel.isRadio && state.error == null
        playerSlot.visibility = if (video) VISIBLE else INVISIBLE
        placeholder.isVisible = channel != null && (!video || !state.ready)
        if (placeholder.isVisible) bindArtwork(channel) else if (channel == null) bindArtwork(null)
        val label = when {
            channel == null -> ""
            state.error != null -> "Interrotta"
            !state.wantsToPlay -> "In pausa"
            state.buffering -> "Caricamento…"
            channel.isRadio || state.audioOnly -> "In ascolto"
            state.mode == PlaybackMode.ARCHIVE -> "Archivio"
            state.mode == PlaybackMode.VOD -> "Video"
            else -> "In visione"
        }
        if (!TextUtils.equals(previewState.text, label)) previewState.text = label
        previewState.isVisible = channel != null
        val name = when {
            channel == null -> ""
            video && state.mode == PlaybackMode.LIVE && state.ready && state.options.videoFormat.isNotBlank() ->
                "${channel.name} · ${state.options.videoFormat}"
            else -> channel.name
        }
        if (!TextUtils.equals(previewName.text, name)) previewName.text = name
        expand.visibility = if (channel == null) INVISIBLE else VISIBLE
        preview.isFocusable = channel != null
        preview.isClickable = channel != null
        preview.isLongClickable = channel != null
        val description = channel?.let { "Apri " + it.name + " a schermo intero. " + label }
        if (!TextUtils.equals(preview.contentDescription, description)) preview.contentDescription = description
        preview.importantForAccessibility = if (channel == null) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun refreshLogo() {
        artworkId = null
        selection?.let(identityLogo::bind)
        if (placeholder.isVisible) bindArtwork(playing ?: selection)
    }

    private fun bindArtwork(channel: Channel?) {
        if (artworkId == channel?.id) return
        artworkId = channel?.id
        if (channel == null) placeholder.unbind() else placeholder.bind(channel)
    }

    private fun label(size: Float, color: Int = TvStyle.muted, bold: Boolean = false): TextView =
        TvStyle.text(context, "", size, color, bold).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

    private fun action(label: String, icon: Int, primary: Boolean = false, choose: () -> Unit) =
        TvVideoStyle.action(context, label, icon, choose = choose).apply {
            textSize = if (narrow) 12f else 13f
            minHeight = buttonHeight
            minWidth = 0
            val iconSize = context.dp(if (narrow) 15 else 18)
            val inset = if (label.isEmpty()) (buttonWidth - iconSize) / 2 else context.dp(if (narrow) 4 else 6)
            setPadding(inset, 0, inset, 0)
            compoundDrawablePadding = if (label.isEmpty()) 0 else context.dp(if (narrow) 4 else 6)
            ellipsize = TextUtils.TruncateAt.END
            val colors = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_selected), intArrayOf()),
                intArrayOf(TvStyle.background, TvStyle.accent, TvStyle.white)
            )
            setTextColor(colors)
            compoundDrawablesRelative[0]?.apply {
                setBounds(0, 0, iconSize, iconSize)
                setTintList(colors)
            }
            if (label.isNotEmpty()) {
                // Centre the icon and text together when Guarda expands into the guide slot.
                val contentWidth = iconSize + compoundDrawablePadding + paint.measureText(label) + context.dp(2)
                addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                    val width = right - left
                    if (width != oldRight - oldLeft) {
                        val margin = ((width - contentWidth) / 2).toInt().coerceAtLeast(inset)
                        if (paddingLeft != margin) setPadding(margin, 0, margin, 0)
                    }
                }
            }
            // Only the focused control is white, whether focus is in the grid or here.
            val radius = context.dp(10).toFloat()
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused, android.R.attr.state_pressed),
                    TvStyle.rounded(TvStyle.pressed, radius))
                addState(intArrayOf(android.R.attr.state_focused),
                    TvStyle.rounded(TvStyle.white, radius, TvStyle.accent, context.dp(2)))
                addState(intArrayOf(), TvStyle.rounded(if (primary) 0xFF304560.toInt() else 0xFF242C38.toInt(), radius))
            }
        }

    private fun formatTime(value: Long): String = time.format(Date(value))
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun detailParams(top: Int) = LayoutParams(-1, -2).apply { topMargin = context.dp(top) }
}
