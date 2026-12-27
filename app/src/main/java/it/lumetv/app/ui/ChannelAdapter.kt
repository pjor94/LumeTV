package it.lumetv.app.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.R
import it.lumetv.app.data.Programme
import it.lumetv.app.data.ProgrammeWindow
import it.lumetv.app.data.ChannelLogoRepository
import it.lumetv.core.Channel
import it.lumetv.app.ui.TvStyle.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChannelAdapter(
    private val logos: ChannelLogoRepository,
    private val favorite: (Channel) -> Boolean,
    private val choose: (Channel) -> Unit,
    private val toggleFavorite: (Channel) -> Unit,
) : RecyclerView.Adapter<ChannelAdapter.Holder>() {
    init { setHasStableIds(true) }
    var items = emptyList<Channel>()
    var catalog:ContinuousCatalog<Channel>?=null
    fun channelAt(position:Int):Channel?=if(position<items.size)items.getOrNull(position) else catalog?.peek(position-items.size)
    fun visibleRows(first:Int,last:Int)=(first..last.coerceAtMost(itemCount-1)).mapNotNull(::channelAt)
    fun positionOf(id:String?)=items.indexOfFirst {it.id==id}.takeIf {it>=0} ?: catalog?.indexOf {it.id==id}?.plus(items.size)
    var sourceNames = emptyMap<String, String>()
    var programmes: Map<String, List<Programme>> = emptyMap()
    var guideMode = false
    var channelCards = false
        set(value) {
            if (field == value) return
            field = value
            sizeLivePool()
        }
    private var live = TvChannelLayout()
    private var pool: RecyclerView.RecycledViewPool? = null

    internal fun applyLivePreferences(prefs: TvLivePreferences) {
        val previous = live.size
        live = TvChannelLayout(prefs)
        if (previous != live.size) sizeLivePool()
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        pool = recyclerView.recycledViewPool
        sizeLivePool()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        pool = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    /** A single screen of unbound cells per format, never a pool per density or source. */
    private fun sizeLivePool() {
        val target = pool ?: return
        for (size in TvLiveSize.entries) for (view in TvLiveView.entries) {
            val limit = when {
                !channelCards || size != live.size -> 0
                view != TvLiveView.GRID -> 6
                size == TvLiveSize.LARGE -> 8
                else -> 15
            }
            target.setMaxRecycledViews(TvChannelLayout.rowType(view, size), limit)
        }
    }

    var selectedChannelId: String? = null
    var onChannelFocus: (Channel, Int) -> Unit = { _, _ -> }
    var currentId: String? = null
    var guidePlaceholder = "Guida assente per questo canale · OK per la diretta"

    class Holder(val card: LinearLayout, val number: TextView, val badge: TextView, val name: TextView,
                 val show: TextView, val logo: ChannelLogoView, val after: TextView? = null,
                 val maxNameLines: Int = 2) : RecyclerView.ViewHolder(card)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        if (viewType >= TvChannelLayout.FIRST_CHANNEL_TYPE) return createLiveCard(parent)
        val context = parent.context
        val card = LinearLayout(context).apply {
            id = View.generateViewId()
            orientation = if (viewType == 1) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true; isClickable = true; isLongClickable = true
            TvStyle.buttonSemantics(this)
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setPadding(context.dp(18), context.dp(13), context.dp(18), context.dp(13))
            layoutParams = RecyclerView.LayoutParams(-1, context.dp(if (viewType == 1) 108 else 140)).apply {
                setMargins(context.dp(7), context.dp(7), context.dp(7), context.dp(7))
            }
        }
        val logo = ChannelLogoView(context, logos)
        val content = if (viewType == 1) LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            card.addView(logo, LinearLayout.LayoutParams(context.dp(76), context.dp(60)).apply { rightMargin = context.dp(20) })
            card.addView(this, LinearLayout.LayoutParams(0, -1, 1f))
        } else card
        val top = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val number = TvStyle.text(context, "", 12f, TvStyle.muted).apply {
            fontFeatureSettings = "tnum"; letterSpacing = 0.06f
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        val badge = TvStyle.text(context, "", 10f, TvStyle.accent, true)
        top.addView(number, LinearLayout.LayoutParams(0, -2, 1f)); top.addView(badge)
        content.addView(top)
        if (viewType == 0) {
            val brand = FrameLayout(context)
            brand.addView(logo, FrameLayout.LayoutParams(context.dp(76), context.dp(48), Gravity.START or Gravity.CENTER_VERTICAL))
            content.addView(brand, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val name = TvStyle.text(context, "", if (viewType == 1) 23f else 21f, bold = true).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
        }
        content.addView(name, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(if (viewType == 1) 6 else 0) })
        val show = TvStyle.text(context, "", 12f, TvStyle.muted).apply {
            maxLines = if (viewType == 1) 2 else 1; ellipsize = TextUtils.TruncateAt.END
        }
        content.addView(show, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(5) })
        card.setOnFocusChangeListener { view, focused ->
            number.setTextColor(if (focused) TvStyle.white else TvStyle.muted)
            show.setTextColor(if (focused) TvStyle.white else TvStyle.muted)
            view.elevation = if (focused) context.dp(8).toFloat() else 0f
            TvStyle.focusMotion(view, focused, if (viewType == 1) 1.012f else 1.04f)
        }
        return Holder(card, number, badge, name, show, logo)
    }

    private fun createLiveCard(parent: ViewGroup): Holder {
        val context = parent.context
        val config = context.resources.configuration
        val grid = live.grid
        val compact = live.size == TvLiveSize.COMPACT
        val large = live.size == TvLiveSize.LARGE
        val grouped = live.view == TvLiveView.GROUPS
        val titleSize = when { large -> 18f; compact -> 14f; else -> 16f }
        val textSize = when { large -> 15f; compact -> 12f; else -> 13f }
        val logoDp = when { large -> 43; compact -> 29; grouped -> 33; else -> 37 }
        val inset = context.dp(if (compact || config.screenWidthDp < 740) 6 else 9)
        val card = LinearLayout(context).apply {
            id = View.generateViewId()
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            isLongClickable = true
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            TvStyle.buttonSemantics(this)
            setPadding(inset, 0, inset, 0)
            background = StateListDrawable().apply {
                val radius = context.dp(if (grid) 12 else 9).toFloat()
                addState(intArrayOf(android.R.attr.state_focused, android.R.attr.state_pressed),
                    TvStyle.rounded(0xFFD4E5F8.toInt(), radius))
                addState(intArrayOf(android.R.attr.state_focused),
                    TvStyle.rounded(TvStyle.white, radius, TvStyle.accent, context.dp(2)))
                addState(intArrayOf(android.R.attr.state_pressed),
                    TvStyle.rounded(0xFF344862.toInt(), radius))
                addState(intArrayOf(android.R.attr.state_selected),
                    TvStyle.rounded(0xFF24374E.toInt(), radius, TvStyle.accent, context.dp(1)))
                addState(intArrayOf(), TvStyle.rounded(0xFF1A202B.toInt(), radius))
            }
        }
        val logo = ChannelLogoView(context, logos, compact = true, fallbackIcon = true)
        val logoPx = context.dp(logoDp)
        val number = TvStyle.text(context, "", if (grid) textSize - 1f else textSize, TvStyle.muted).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
            gravity = Gravity.CENTER
        }
        // A separate rail keeps six digits away from the title, even at large font scales.
        if (grid) {
            val brand = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(logo, LinearLayout.LayoutParams(logoPx, context.dp(logoDp - 5)))
                addView(number, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(2) })
            }
            card.addView(brand, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = inset })
        } else {
            number.minWidth = number.paint.measureText("000000").toInt() + 1
            card.addView(number, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = inset })
            card.addView(logo, LinearLayout.LayoutParams(logoPx, logoPx).apply { marginEnd = inset })
        }

        val name = TvStyle.text(context, "", titleSize, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val badge = TvStyle.text(context, "", textSize, TvStyle.accent).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        val copy = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(name, LinearLayout.LayoutParams(0, -2, 1f))
                addView(badge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(3) })
            }, LinearLayout.LayoutParams(-1, -2))
        }
        fun info() = TvStyle.text(context, "", textSize, TvStyle.muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val show = info()
        val after = if (live.nowNext) info() else null
        if (after == null) {
            copy.addView(show, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) })
            card.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        } else {
            // With no programme information the entire right column collapses into the name.
            card.addView(copy, LinearLayout.LayoutParams(0, -2, .4f))
            val times = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(show, LinearLayout.LayoutParams(-1, -2))
                addView(after, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(3) })
            }
            card.addView(times, LinearLayout.LayoutParams(0, -2, .6f).apply { marginStart = context.dp(10) })
        }

        // With the regular TV header the three densities fit 6/5/4 complete rows, or 8/7/6
        // in Groups. Let large type take precedence, never the presence of programme data.
        val base = when {
            grouped -> if (compact) 38 else if (large) 52 else 44
            compact -> 52
            large -> 78
            else -> 61
        }
        val height = maxOf(
            context.dp(base),
            name.lineHeight * 2 + context.dp(if (grouped) 4 else 8),
            if (grid) logoPx + number.lineHeight + context.dp(5) else logoPx + context.dp(6)
        )
        card.layoutParams = RecyclerView.LayoutParams(-1, height).apply {
            val gap = context.dp(if (grouped || compact) 2 else 3)
            setMargins(context.dp(4), gap, context.dp(4), gap)
        }

        val nameLines = if (grid && name.lineHeight * 3 <= height - context.dp(2)) 3 else 2
        val holder = Holder(card, number, badge, name, show, logo, after, nameLines)
        card.setOnFocusChangeListener { view, focused ->
            liveColors(holder)
            TvStyle.focusMotion(view, focused, if (grid) 1.012f else 1.005f)
            if (focused) notifyChannelFocus(holder)
        }
        return holder
    }

    private fun liveColors(holder: Holder) {
        val focused = holder.card.isFocused
        val secondary = if (focused) 0xFF344860.toInt() else 0xFFBEC9D9.toInt()
        holder.name.setTextColor(if (focused) TvStyle.background else TvStyle.white)
        holder.number.setTextColor(secondary)
        holder.show.setTextColor(secondary)
        holder.after?.setTextColor(secondary)
        if (holder.badge.isVisible) {
            holder.badge.compoundDrawablesRelative[0]?.setTint(if (focused) 0xFF175A96.toInt() else TvStyle.accent)
        }
    }

    private fun liveBadge(holder: Holder, channel: Channel, isFavorite: Boolean) {
        val icon = when {
            channel.id == currentId -> R.drawable.ic_tv_video_play
            isFavorite -> R.drawable.ic_mobile_heart
            else -> 0
        }
        val badge = holder.badge
        badge.isVisible = icon != 0
        if (icon == 0 || badge.tag == icon) return
        badge.tag = icon
        val extent = badge.context.dp(14)
        val drawable = ContextCompat.getDrawable(badge.context, icon)?.mutate()?.apply {
            setBounds(0, 0, extent, extent)
        }
        badge.setCompoundDrawablesRelative(drawable, null, null, null)
    }

    private fun notifyChannelFocus(holder: Holder) {
        val position = holder.bindingAdapterPosition
        if (position != RecyclerView.NO_POSITION) channelAt(position)?.let { onChannelFocus(it, position) }
    }

    override fun getItemViewType(position: Int) = when {
        guideMode -> 1
        channelCards -> live.rowType
        else -> 0
    }
    override fun getItemCount() = items.size+(catalog?.size ?: 0)
    override fun getItemId(position: Int) = if(position<items.size)items[position].id.take(15).toLong(16) else Long.MIN_VALUE+position
    override fun onBindViewHolder(holder: Holder, position: Int) {
        catalog?.ensure(position-items.size)
        val channel = channelAt(position)
        val liveCard = holder.itemViewType >= TvChannelLayout.FIRST_CHANNEL_TYPE
        if(channel==null) {
            val failed=catalog?.failedAt(position-items.size)==true
            holder.logo.unbind();holder.logo.visibility=View.INVISIBLE
            holder.number.text="";holder.badge.text="";holder.show.text="";holder.after?.text=""
            holder.name.text=if(failed)"Riprova a caricare" else "Caricamento…"
            holder.card.isSelected = false
            if (liveCard) {
                holder.badge.isVisible = false
                holder.number.isVisible = false
                holder.show.isVisible = false
                (holder.after?.parent as? View)?.isVisible = false
                liveColors(holder)
            } else {
                holder.name.textSize = 21f
                holder.card.background = TvStyle.focusBackground(holder.card.context)
            }
            holder.card.contentDescription="${holder.name.text}, canale ${position+1}"
            holder.card.setOnClickListener {if(failed)holder.bindingAdapterPosition.takeIf {it>=items.size}?.let {catalog?.retry(it-items.size)}}
            holder.card.isClickable=failed
            holder.card.setOnLongClickListener(null)
            return
        }
        holder.logo.visibility=View.VISIBLE
        holder.card.isClickable=true
        val context = holder.card.context
        holder.number.text = if (liveCard) live.number(channel.displayNumber) else {
            val sourceLabel = (if (channel.isPersonal) sourceNames[channel.sourceId] ?: "Lista personale" else channel.family).uppercase(Locale.ITALY)
            if (channel.displayNumber == null) sourceLabel else "%02d   /   %s".format(channel.number, sourceLabel)
        }
        val isFavorite = favorite(channel)
        holder.name.text = channel.name
        if (liveCard) {
            holder.number.isVisible = holder.number.text.isNotEmpty()
            liveBadge(holder, channel, isFavorite)
            liveColors(holder)
        } else {
            holder.badge.text = when {
                isFavorite -> "★"
                channel.id == currentId -> "●"
                else -> ""
            }
            val secondaryColor = if (holder.card.hasFocus()) TvStyle.white else TvStyle.muted
            holder.number.setTextColor(secondaryColor)
            holder.show.setTextColor(secondaryColor)
            holder.name.textSize = when { guideMode -> 23f; channel.name.length > 18 -> 17f; channel.name.length > 12 -> 19f; else -> 21f }
        }
        holder.logo.bind(channel)
        bindProgramme(holder, channel, isFavorite)
        if (!liveCard) {
            val tint = tint(channel)
            fun panel(focused: Boolean, pressed: Boolean = false) = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(if (pressed) TvStyle.raised else if (focused) brighten(tint) else tint,
                    if (pressed || focused) TvStyle.raised else TvStyle.surface)).apply {
                cornerRadius = context.dp(18).toFloat()
                setStroke(context.dp(1), if (pressed) TvStyle.accent else if (focused) TvStyle.white else 0x12FFFFFF)
            }
            holder.card.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), panel(false, pressed = true))
                addState(intArrayOf(android.R.attr.state_focused), panel(true))
                addState(intArrayOf(), panel(false))
            }
        }
        holder.card.setOnClickListener { choose(channel) }
        holder.card.setOnLongClickListener { toggleFavorite(channel); true }
        if (liveCard && holder.card.hasFocus()) onChannelFocus(channel, position)
        holder.card.isSelected = liveCard && channel.id == selectedChannelId
    }

    override fun onViewRecycled(holder: Holder) {
        holder.logo.unbind()
        if (holder.itemViewType >= TvChannelLayout.FIRST_CHANNEL_TYPE) {
            // Avoid retaining the source and playback data in channel action closures.
            holder.card.setOnClickListener(null)
            holder.card.setOnLongClickListener(null)
            holder.card.contentDescription = null
        }
        holder.card.animate().cancel()
        holder.card.scaleX = 1f; holder.card.scaleY = 1f; holder.card.elevation = 0f
        super.onViewRecycled(holder)
    }

    fun refreshLogos() = refresh("logo")
    fun refreshProgrammes() {
        // The grouped view in Auto updates just the selection panel, never the channel rows.
        if (!channelCards || live.rowProgrammes) refresh("programme")
    }

    private fun refresh(payload:String) {
        val pages=catalog.takeIf { channelCards }
        val fixed=if(pages==null)itemCount else items.size
        if(fixed>0)notifyItemRangeChanged(0,fixed,payload)
        pages?.forEachLoadedRange { start,count -> notifyItemRangeChanged(fixed+start,count,payload) }
    }

    private fun bindProgramme(holder: Holder, channel: Channel, isFavorite: Boolean = favorite(channel)) {
        val liveCard = holder.itemViewType >= TvChannelLayout.FIRST_CHANNEL_TYPE
        val entries = if (liveCard && !live.rowProgrammes) null else programmes[channel.epgId]
        val window = entries?.takeIf { it.isNotEmpty() }?.let { ProgrammeWindow.at(it, System.currentTimeMillis()) }
        val current = window?.current
        val next = window?.next
        val category = channel.groups.firstOrNull() ?: channel.group.ifBlank { channel.family }
        val label = when {
            guideMode -> listOfNotNull(current?.let { "ORA  ${it.title}" }, next?.let { "${time(it.start)}  ${it.title}" })
                .joinToString("\n").ifBlank { guidePlaceholder }
            liveCard -> when {
                current != null -> if (holder.after != null) "Ora · ${current.title}" else current.title
                next != null -> if (holder.after == null) "${time(next.start)}  ${next.title}" else ""
                live.programmes == TvLiveProgrammes.ALWAYS -> "Palinsesto non disponibile"
                else -> ""
            }
            else -> current?.title ?: when {
                channel.isVod -> "Video"
                channel.isRadio -> channel.group.ifBlank { "Ascolta la radio" }
                else -> "In diretta"
            }
        }
        if (!TextUtils.equals(holder.show.text, label)) holder.show.text = label
        if (liveCard) {
            val showProgrammes = label.isNotEmpty() || next != null
            holder.show.isVisible = label.isNotEmpty()
            holder.after?.apply {
                val following = next?.let { "Dopo · ${time(it.start)}  ${it.title}" }.orEmpty()
                if (!TextUtils.equals(text, following)) text = following
                isVisible = next != null
                (parent as View).isVisible = showProgrammes
            }
            // Reclaim the space for long names when the guide is absent or beside the name.
            val lines = if (showProgrammes && holder.after == null) 1 else holder.maxNameLines
            if (holder.name.maxLines != lines) {
                holder.name.maxLines = lines
                holder.name.ellipsize = if (lines == 1) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
            }
        }
        holder.card.contentDescription = listOfNotNull(
            channel.displayNumber?.takeIf { !liveCard || live.numbers }?.toString(), channel.name,
            label.ifBlank { category }, holder.after?.text?.takeIf { it.isNotBlank() },
            "canale corrente".takeIf { channel.id == currentId }, "preferito".takeIf { isFavorite },
        ).joinToString(", ")
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) super.onBindViewHolder(holder, position, payloads)
        else {
            channelAt(position)?.let {channel->
                if ("logo" in payloads) holder.logo.bind(channel)
                if ("programme" in payloads) bindProgramme(holder, channel)
            }
        }
    }

    private fun tint(channel: Channel): Int = when {
        channel.name == "Rai 1" -> 0xFF203953.toInt()
        channel.name == "Rai 2" -> 0xFF49272F.toInt()
        channel.name == "Rai 3" -> 0xFF203D35.toInt()
        channel.family == "Rai" -> 0xFF263043.toInt()
        channel.family == "Mediaset" -> 0xFF35303D.toInt()
        channel.name.startsWith("La7") -> 0xFF403720.toInt()
        else -> 0xFF26323C.toInt()
    }
    private fun brighten(color: Int) = Color.rgb((Color.red(color) * 1.35).toInt(), (Color.green(color) * 1.35).toInt(), (Color.blue(color) * 1.35).toInt())
    private val clock = SimpleDateFormat("HH:mm", Locale.ITALY)
    private fun time(value: Long) = clock.format(Date(value))
}
