package it.lumetv.app.ui

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.ListUpdateCallback
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp

internal data class VideoShelfRow(val key:String,val title:String,val query:VideoQuery,val page:VideoPage,val wide:Boolean=false,val loading:Boolean=false,val shortcuts:List<VideoCategory> = emptyList())

/** Only visible shelves create poster views and image requests; previews own at most 16 rows each. */
internal class VideoShelfAdapter(private val activity:androidx.activity.ComponentActivity,private val mobile:Boolean,
    private val artwork:VideoArtworkRepository,private val choose:(VideoItem,VideoShelfRow)->Unit,
    private val open:(VideoShelfRow)->Unit,private val focus:(VideoItem)->Unit,private val need:(VideoShelfRow)->Unit={},
    private val interact:()->Unit={},private val featured:View?=null,
    private val resume:(VideoItem)->Unit,private val options:(VideoItem)->Unit,
    private val browse:(VideoCategory?)->Unit) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    var rows:List<VideoShelfRow> = emptyList()
    var restoreFocusKey:String?=null
    var restoreFocusShelf:String?=null
    var focusedShelf:String?=null;private set
    private val positions=linkedMapOf<String,android.os.Parcelable?>()
    private val pool=RecyclerView.RecycledViewPool()
    private class FeaturedHolder(val frame:FrameLayout):RecyclerView.ViewHolder(frame)
    private class Shortcuts(val strip:LinearLayout):RecyclerView.ViewHolder(strip)
    inner class Holder(val root:LinearLayout,val heading:android.widget.TextView,val more:android.widget.TextView,val actions:android.widget.TextView,val list:RecyclerView):RecyclerView.ViewHolder(root) {var key="";var current:String?=null;var posters:VideoPosterAdapter?=null}
    init {setHasStableIds(true)}
    var featuredReady=false
    private var headerCount=0
    val hasFeatured get()=headerCount==1
    fun positionOfShelf(key:String)=rows.indexOfFirst {it.key==key}.let {if(it<0)it else it+headerCount}
    fun keyAt(position:Int)=if(headerCount==1 && position==0)FEATURED else rows.getOrNull(position-headerCount)?.key
    fun positionOfKey(key:String?)=if(key==FEATURED && headerCount==1)0 else positionOfShelf(key.orEmpty())
    override fun getItemCount()=rows.size+headerCount
    override fun getItemViewType(position:Int)=when {
        headerCount==1 && position==0->1
        rows[position-headerCount].shortcuts.isNotEmpty()->2
        else->0
    }
    override fun getItemId(position:Int):Long {var hash=-3750763034362895579L;keyAt(position).orEmpty().forEach {hash=(hash xor it.code.toLong())*1099511628211L};return hash}
    override fun onCreateViewHolder(parent:ViewGroup,type:Int):RecyclerView.ViewHolder {
        val context=activity
        if(type==2)return Shortcuts(LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            layoutParams=RecyclerView.LayoutParams(-1,-2)
            setPadding(context.dp(4),context.dp(10),0,context.dp(6))
        })
        if(type==1)return FeaturedHolder(FrameLayout(context).apply {
            layoutParams=RecyclerView.LayoutParams(-1,-2)
            clipChildren=false;clipToPadding=false
        })
        val root=LinearLayout(context).apply {orientation=LinearLayout.VERTICAL;clipChildren=false;clipToPadding=false;layoutParams=RecyclerView.LayoutParams(-1,-2)}
        val header=LinearLayout(context).apply {gravity=Gravity.CENTER_VERTICAL;setPadding(context.dp(4),context.dp(if(mobile)14 else 8),0,context.dp(if(mobile)3 else 5))}
        val heading=TvStyle.text(context,"",if(mobile)20f else 22f,bold=true).apply {maxLines=2;androidx.core.view.ViewCompat.setAccessibilityHeading(this,true)}
        val more=CatalogPanelStyle.button(context,mobile,"Mostra tutto"){}
        val actions=CatalogPanelStyle.button(context,mobile,"Opzioni"){}
        header.addView(heading,LinearLayout.LayoutParams(0,-2,1f));header.addView(actions,LinearLayout.LayoutParams(-2,context.dp(if(mobile)48 else 38)));header.addView(more,LinearLayout.LayoutParams(-2,context.dp(if(mobile)48 else 38)))
        root.addView(header)
        val list=RecyclerView(context).apply {layoutManager=LinearLayoutManager(context,RecyclerView.HORIZONTAL,false);itemAnimator=null;clipChildren=false;clipToPadding=false;setPadding(0,context.dp(4),context.dp(8),context.dp(6));setRecycledViewPool(pool)}
        root.addView(list,LinearLayout.LayoutParams(-1,-2))
        val holder=Holder(root,heading,more,actions,list);val focusMotion=more.onFocusChangeListener
        more.setOnFocusChangeListener {view,focused->
            focusMotion?.onFocusChange(view,focused)
            if(focused){restoreFocusKey=null;restoreFocusShelf=null;focusedShelf=holder.key;interact()}
        }
        return holder
    }
    override fun onBindViewHolder(viewHolder:RecyclerView.ViewHolder,position:Int) {
        if(viewHolder is FeaturedHolder){
            val hero=checkNotNull(featured)
            if(hero.parent!==viewHolder.frame){
                (hero.parent as? ViewGroup)?.removeView(hero)
                viewHolder.frame.addView(hero,FrameLayout.LayoutParams(-1,-2))
            }
            return
        }
        val row=rows[position-headerCount]
        if(viewHolder is Shortcuts) {
            val strip=viewHolder.strip
            strip.removeAllViews()
            strip.addView(TvStyle.text(activity,row.title,if(mobile)20f else 22f,bold=true).apply {
                androidx.core.view.ViewCompat.setAccessibilityHeading(this,true)
            })
            val buttons=LinearLayout(activity).apply {setPadding(0,activity.dp(10),0,activity.dp(4))}
            fun chip(label:String,category:VideoCategory?) {
                val control=TvVideoStyle.action(activity,label){interact();browse(category)}
                val tint=videoTint(label)
                control.background=android.graphics.drawable.StateListDrawable().apply {
                    val radius=activity.dp(9).toFloat()
                    addState(intArrayOf(android.R.attr.state_focused),TvStyle.rounded(tint,radius,TvStyle.white,activity.dp(3)))
                    addState(intArrayOf(android.R.attr.state_pressed),TvStyle.rounded(TvStyle.raised,radius))
                    addState(intArrayOf(),TvStyle.rounded(tint,radius))
                }
                control.maxWidth=activity.dp(if(mobile)190 else 240)
                control.minWidth=activity.dp(if(mobile)108 else 160)
                control.minimumHeight=activity.dp(if(mobile)54 else 60)
                control.ellipsize=android.text.TextUtils.TruncateAt.END
                control.contentDescription=if(category==null)"Esplora per genere" else "Apri categoria, $label"
                buttons.addView(control,LinearLayout.LayoutParams(-2,-2).apply {marginEnd=activity.dp(10)})
            }
            chip("Generi",null)
            row.shortcuts.forEach {chip(it.label,it)}
            strip.addView(android.widget.HorizontalScrollView(activity).apply {isHorizontalScrollBarEnabled=false;addView(buttons)})
            return
        }
        val holder=viewHolder as Holder
        val sameShelf=holder.key==row.key && holder.posters!=null && holder.list.adapter===holder.posters
        remember(holder);holder.key=row.key;holder.heading.text=row.title
        holder.more.contentDescription="Mostra tutto: ${row.title}";holder.more.setOnClickListener {open(row)}
        holder.more.visibility=if(mobile || row.key=="all" || row.page.rows.size>=16 || row.page.total>row.page.rows.size)View.VISIBLE else View.GONE
        if(!sameShelf)holder.current=null
        holder.actions.visibility=if(row.wide && row.page.rows.isNotEmpty() && !mobile)View.VISIBLE else View.GONE
        holder.actions.setOnClickListener {
            val items=holder.posters?.items.orEmpty()
            (items.find {it.key==holder.current} ?: items.firstOrNull())?.let(options)
        }
        val wideWidth=if(mobile)268 else ((activity.resources.configuration.screenWidthDp-92)/2-8).coerceIn(236,496)
        val adapter=if(sameShelf)holder.posters!! else VideoPosterAdapter(activity,mobile,artwork,if(row.wide)wideWidth else if(mobile)112 else 132,
            wide=row.wide,mayRestore={key->restoreFocusKey==key && (restoreFocusShelf==null || restoreFocusShelf==holder.key)},choose={choose(it,row)},
            resumeAction=resume,options=options,
            focus={item->holder.current=item.key;restoreFocusKey=null;restoreFocusShelf=null;focusedShelf=holder.key;interact();focus(item)})
        if(!holder.list.hasFocus())adapter.restoreFocusKey=restoreFocusKey.takeIf {restoreFocusShelf==null || restoreFocusShelf==row.key}
        holder.posters=adapter
        if(sameShelf && !row.loading && adapter.loadingCount==0)adapter.submit(row.page.rows) else {
            adapter.items=row.page.rows;adapter.loadingCount=if(row.loading)4 else 0
            if(sameShelf)adapter.notifyDataSetChanged()
        }
        if(!sameShelf) {
            holder.list.adapter=adapter
            positions[row.key]?.let {holder.list.layoutManager?.onRestoreInstanceState(it)}
        }
        holder.more.isEnabled=!row.loading && (row.page.rows.isNotEmpty() || row.page.total>0)
        holder.list.visibility=if(row.loading || row.page.rows.isNotEmpty())View.VISIBLE else View.GONE
        if(row.loading)holder.list.post {if(holder.key==row.key && holder.root.isShown)need(row)}
    }
    fun submit(next:List<VideoShelfRow>) {
        val old=rows;val previousOffset=headerCount;rows=next
        headerCount=if(featured!=null && featuredReady)1 else 0
        val offset=headerCount
        if(offset>previousOffset)notifyItemInserted(0)
        else if(offset<previousOffset)notifyItemRemoved(0)
        val diff=androidx.recyclerview.widget.DiffUtil.calculateDiff(object:androidx.recyclerview.widget.DiffUtil.Callback(){
            override fun getOldListSize()=old.size
            override fun getNewListSize()=next.size
            override fun areItemsTheSame(a:Int,b:Int)=old[a].key==next[b].key
            override fun areContentsTheSame(a:Int,b:Int)=old[a]==next[b]
            override fun getChangePayload(a:Int,b:Int):Any="metadata"
        })
        diff.dispatchUpdatesTo(object:ListUpdateCallback{
            override fun onInserted(position:Int,count:Int)=notifyItemRangeInserted(position+offset,count)
            override fun onRemoved(position:Int,count:Int)=notifyItemRangeRemoved(position+offset,count)
            override fun onMoved(fromPosition:Int,toPosition:Int)=notifyItemMoved(fromPosition+offset,toPosition+offset)
            override fun onChanged(position:Int,count:Int,payload:Any?)=notifyItemRangeChanged(position+offset,count,payload)
        })
    }
    fun pause(home:RecyclerView){for(i in 0 until home.childCount)(home.getChildViewHolder(home.getChildAt(i)) as? Holder)?.let {it.posters?.pause(it.list)}}
    fun resume(home:RecyclerView){for(i in 0 until home.childCount)(home.getChildViewHolder(home.getChildAt(i)) as? Holder)?.let {holder->
        holder.posters?.restoreFocusKey=restoreFocusKey.takeIf {restoreFocusShelf==null || restoreFocusShelf==holder.key}
        holder.posters?.resume(holder.list);rows.getOrNull(holder.bindingAdapterPosition-headerCount)?.takeIf {it.loading}?.let(need)
    }}
    private fun remember(holder:Holder){if(holder.key.isNotBlank()){positions[holder.key]=holder.list.layoutManager?.onSaveInstanceState();while(positions.size>24)positions.remove(positions.keys.first())}}
    override fun onViewRecycled(holder:RecyclerView.ViewHolder){
        if(holder is Holder){remember(holder);holder.list.adapter=null}
        super.onViewRecycled(holder)
    }
    fun save(list:RecyclerView,out:Bundle) {
        for(i in 0 until list.childCount)(list.getChildViewHolder(list.getChildAt(i)) as? Holder)?.let(::remember)
        out.putString("focus_shelf",focusedShelf)
        out.putBundle("shelves",Bundle().apply {positions.forEach {(key,value)->putParcelable(key,value)}})
    }
    @Suppress("DEPRECATION") fun restore(saved:Bundle?){restoreFocusShelf=saved?.getString("focus_shelf");focusedShelf=restoreFocusShelf;saved?.getBundle("shelves")?.let {b->b.keySet().take(24).forEach {positions[it]=b.getParcelable(it)}}}
    companion object {private const val FEATURED="featured"}
}
