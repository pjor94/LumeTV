package it.lumetv.app.ui.mobile

import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.R
import it.lumetv.app.data.ChannelLogoRepository
import it.lumetv.app.data.Programme
import it.lumetv.app.data.ProgrammeWindow
import it.lumetv.app.ui.ChannelLogoView
import it.lumetv.app.ui.TvStyle
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.Channel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MobileBrowseItem(val channel: Channel, val programme: Programme? = null, val channelRow: Boolean = false,
                            val next: Programme? = null)

class MobileChannelAdapter(
    private val logos: ChannelLogoRepository,
    private val favorite: (Channel) -> Boolean,
    private val choose: (MobileBrowseItem) -> Unit,
    private val toggleFavorite: (Channel) -> Unit,
) : RecyclerView.Adapter<MobileChannelAdapter.Holder>() {
    var items = emptyList<MobileBrowseItem>()
    var catalog:it.lumetv.app.ui.ContinuousCatalog<Channel>?=null
    var windowFor:(Channel)->ProgrammeWindow?={null}
    var channelActions:((MobileBrowseItem)->Unit)?=null
    var compact=false
    fun itemAt(position:Int):MobileBrowseItem?=if(position<items.size)items.getOrNull(position)
        else catalog?.peek(position-items.size)?.let {channel->
            val window=windowFor(channel)
            MobileBrowseItem(channel,window?.current,true,window?.next)
        }
    fun visibleRows(first:Int,last:Int)=(first..last.coerceAtMost(itemCount-1)).mapNotNull(::itemAt)
    var sourceNames = emptyMap<String, String>()
    init { setHasStableIds(true) }

    class Holder(val row: LinearLayout, val logo: ChannelLogoView, val title: TextView,
                 val subtitle: TextView, val timing: TextView, val progress: ProgressBar,
                 val next:TextView, val favorite: ImageButton) : RecyclerView.ViewHolder(row)

    // Keep TV placeholders in the Canali pool only. A recycled Guide/Radio row
    // retains its original artwork treatment.
    override fun getItemViewType(position:Int)=if(channelActions!=null)1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val context = parent.context
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(100)
            setPadding(context.dp(8), context.dp(14), 0, context.dp(14))
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            isClickable = true; isFocusable = true
            background = MobileStyle.ripple(context)
            TvStyle.buttonSemantics(this)
            if(viewType==1){
                ViewCompat.replaceAccessibilityAction(this,AccessibilityActionCompat.ACTION_LONG_CLICK,
                    "Azioni del canale"){ view,_->view.isLongClickable && view.performLongClick() }
            }
        }
        val logo = ChannelLogoView(context, logos, compact = true, fallbackIcon=viewType==1)
        val size=context.dp(if(viewType==1)40 else 48)
        row.addView(logo, LinearLayout.LayoutParams(size,size))
        val copy = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(14), 0, context.dp(4), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val title = TvStyle.text(context, "", 16f, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        val subtitle = TvStyle.text(context, "", 13f, TvStyle.muted).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        val timing = TvStyle.text(context, "", 12f, TvStyle.accent).apply { fontFeatureSettings = "tnum" }
        val next = TvStyle.text(context,"",12f,TvStyle.muted).apply {maxLines=1;ellipsize=TextUtils.TruncateAt.END}
        val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(TvStyle.accent)
            progressBackgroundTintList = ColorStateList.valueOf(TvStyle.raised)
        }
        copy.addView(title)
        copy.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(5) })
        copy.addView(timing, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(5) })
        copy.addView(progress, LinearLayout.LayoutParams(-1, context.dp(2)).apply { topMargin = context.dp(8) })
        copy.addView(next, LinearLayout.LayoutParams(-1,-2).apply {topMargin=context.dp(6)})
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        val star = MobileStyle.icon(context, R.drawable.ic_mobile_heart, "Aggiungi ai preferiti") {}
        row.addView(star, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
        return Holder(row, logo, title, subtitle, timing, progress, next, star)
    }

    override fun getItemCount() = items.size+(catalog?.size ?: 0)
    override fun getItemId(position: Int): Long = if(position>=items.size)Long.MIN_VALUE+position else items[position].let {
        it.channel.id.take(15).toLong(16) xor if (it.channelRow) 0L else it.programme?.start ?: 0L
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        catalog?.ensure(position-items.size)
        val item = itemAt(position)
        val context=holder.row.context
        val padding=context.dp(when {compact->6;channelActions!=null->10;else->14})
        holder.row.minimumHeight=context.dp(when {compact->64;channelActions!=null->80;else->100})
        holder.row.setPadding(context.dp(8),padding,0,padding)
        holder.title.maxLines=if(compact)1 else 2
        holder.title.ellipsize=if(compact)TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
        holder.subtitle.maxLines=if(compact)1 else 2
        holder.next.visibility=View.GONE
        holder.next.text=""
        if(item==null) {
            val failed=catalog?.failedAt(position-items.size)==true
            holder.logo.unbind();holder.logo.visibility=View.INVISIBLE;holder.favorite.visibility=View.INVISIBLE
            holder.title.text=if(failed)"Riprova a caricare" else "Caricamento…"
            holder.subtitle.text="";holder.timing.visibility=View.GONE;holder.progress.visibility=View.GONE
            holder.row.contentDescription="${holder.title.text}, elemento ${position+1}"
            holder.row.setOnClickListener {if(failed)holder.bindingAdapterPosition.takeIf {it>=items.size}?.let {catalog?.retry(it-items.size)}}
            holder.row.isClickable=failed
            holder.row.setOnLongClickListener(null)
            holder.row.isLongClickable=false
            return
        }
        holder.logo.visibility=View.VISIBLE;holder.favorite.visibility=View.VISIBLE
        holder.row.isClickable=true
        val channel = item.channel
        val programme = item.programme
        val now = System.currentTimeMillis()
        val live = programme != null && programme.start <= now && programme.end > now
        val number = channel.displayNumber?.let { "$it · " }.orEmpty()
        holder.title.text = if (item.channelRow) number + channel.name else programme?.title.orEmpty()
        val liveChannel=channelActions!=null && item.channelRow && !channel.isRadio && !channel.isVod
        holder.subtitle.text = if (item.channelRow) programme?.title ?: if(channel.isVod)"Guarda il video" else if (channel.isRadio) channel.group.ifBlank { "Ascolta la radio" } else channel.groups.firstOrNull().takeIf {liveChannel} ?: "Guarda la diretta" else number + channel.name
        if (item.channelRow && channel.isPersonal && (!liveChannel || programme==null)) holder.subtitle.text = listOfNotNull(sourceNames[channel.sourceId], holder.subtitle.text.toString()).joinToString(" · ")
        holder.timing.text = programme?.let { (if (live) "In onda · " else "") + time(it.start) + " – " + time(it.end) }.orEmpty()
        holder.timing.visibility = if (compact || programme == null) View.GONE else View.VISIBLE
        holder.progress.visibility = if (live && !compact) View.VISIBLE else View.GONE
        if(liveChannel && item.next!=null) {
            holder.next.text="Dopo · ${time(item.next.start)} · ${item.next.title}"
            holder.next.visibility=if(compact)View.GONE else View.VISIBLE
        }
        if (live) holder.progress.progress = ((now - programme.start).toDouble() /
            (programme.end - programme.start).coerceAtLeast(1) * 1000).toInt().coerceIn(0, 1000)
        holder.logo.bind(channel)
        val preferred = favorite(channel)
        holder.favorite.imageTintList = ColorStateList.valueOf(if (preferred) TvStyle.accent else TvStyle.muted)
        holder.favorite.background = MobileStyle.ripple(holder.row.context, preferred)
        holder.favorite.isSelected = preferred
        holder.favorite.contentDescription = (if (preferred) "Rimuovi ${channel.name} dai preferiti" else "Aggiungi ${channel.name} ai preferiti")
        holder.favorite.setOnClickListener { toggleFavorite(channel) }
        holder.row.contentDescription = listOf(holder.title.text, holder.subtitle.text, holder.timing.text, holder.next.text,
            if (preferred) "Preferito" else "").filter { it.isNotBlank() }.joinToString(", ")
        holder.row.setOnClickListener { choose(item) }
        holder.row.setOnLongClickListener {
            if(liveChannel)channelActions?.invoke(item) else toggleFavorite(channel)
            true
        }
    }

    override fun onViewRecycled(holder: Holder) { holder.logo.unbind(); super.onViewRecycled(holder) }
    fun refresh() {
        val pages=catalog.takeIf { channelActions!=null }
        val fixed=if(pages==null)itemCount else items.size
        if(fixed>0)notifyItemRangeChanged(0,fixed)
        pages?.forEachLoadedRange { start,count -> notifyItemRangeChanged(fixed+start,count) }
    }
    private val clock=SimpleDateFormat("HH:mm", Locale.ITALY)
    private fun time(value: Long) = clock.format(Date(value))
}
