package it.lumetv.app.ui

import android.content.Context
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.ui.TvStyle.dp
import kotlinx.coroutines.CoroutineScope

/** The same recycled, bounded list is used by video, group and guide selectors. */
internal class ContinuousPicker<T>(context:Context,scope:CoroutineScope,private val mobile:Boolean,initialDelay:Long,
    private val label:(T)->String,private val choose:(T)->Unit) {
    constructor(context:Context,scope:CoroutineScope,mobile:Boolean,label:(T)->String,choose:(T)->Unit):
        this(context,scope,mobile,120L,label,choose)
    var onLongClick:((T)->Unit)?=null
    var resultLabel:((Int)->String)?=null
    var rowSummary:((T,Int)->String)?=null
    var description:((T)->String)?=null
    val view=LinearLayout(context).apply {orientation=LinearLayout.VERTICAL}
    private val count=TvStyle.text(context,"Carico…",14f,TvStyle.muted)
    private var closed=false
    private var pendingPosition:Int?=null
    private var selectedPosition:Int?=null
    private var pendingFocus:Int?=null
    private val adapter:RecyclerView.Adapter<Holder> = object:RecyclerView.Adapter<Holder>() {
        init {setHasStableIds(true)}
        override fun getItemCount()=catalog.size
        override fun getItemId(position:Int)=position.toLong()
        override fun onCreateViewHolder(parent:ViewGroup,type:Int):Holder {
            val row=OptionsRowView(context,mobile,""){}.apply {
                titleView.maxLines=3
                layoutParams=RecyclerView.LayoutParams(-1,-2)
            }
            return Holder(row)
        }
        override fun onBindViewHolder(holder:Holder,position:Int) {
            catalog.ensure(position)
            val item=catalog.peek(position)
            val failed=catalog.failedAt(position)
            val secondary=item?.let {rowSummary?.invoke(it,position)}.orEmpty()
            holder.row.bind(item?.let(label) ?: if(failed)"Riprova a caricare" else "Caricamento…",secondary)
            holder.row.contentDescription=item?.let(description ?: label)?.let {title->
                if(secondary.isEmpty())title else "$title · $secondary"
            } ?: "${if(failed)"Riprova a caricare" else "Caricamento"}, elemento ${position+1}"
            holder.row.setOnClickListener {
                val current=holder.bindingAdapterPosition
                if(current!=RecyclerView.NO_POSITION) {
                    val selected=catalog.peek(current)
                    if(selected!=null){selectedPosition=current;choose(selected)} else if(catalog.failedAt(current))catalog.retry(current)
                }
            }
            if (onLongClick!=null) {
                holder.row.setOnLongClickListener {
                    val current=holder.bindingAdapterPosition
                    val selected=if (current>=0) catalog.peek(current) else null
                    if (selected!=null) onLongClick?.invoke(selected)
                    selected!=null
                }
            }
            holder.row.isClickable=item!=null || failed
        }
    }
    private class Holder(val row:OptionsRowView):RecyclerView.ViewHolder(row)
    val list:RecyclerView=RecyclerView(context).apply {
        layoutManager=LinearLayoutManager(context);adapter=this@ContinuousPicker.adapter
        // Only rows can show D-pad focus. An empty container would be an invisible stop.
        if(!mobile)isFocusable=false
        itemAnimator=null;clipToPadding=false
        addOnScrollListener(object:RecyclerView.OnScrollListener(){override fun onScrolled(view:RecyclerView,dx:Int,dy:Int){
            val manager=layoutManager as LinearLayoutManager
            catalog.viewport(manager.findFirstVisibleItemPosition().coerceAtLeast(0),manager.findLastVisibleItemPosition().coerceAtLeast(0))
        }})
    }
    val catalog:ContinuousCatalog<T> = ContinuousCatalog<T>(scope,50,initialDelay) {change->list.post {
        if(!closed) {
            if(change.sizeChanged)adapter.notifyDataSetChanged()
            else if(change.start<catalog.size)adapter.notifyItemRangeChanged(change.start,change.count.coerceAtMost(catalog.size-change.start))
            count.text=when {
                catalog.size>0 -> resultLabel?.invoke(catalog.size) ?: "${catalog.size} risultati"
                catalog.hasError -> "Impossibile caricare. Premi qui per riprovare."
                else -> "Nessun risultato"
            }
            count.isFocusable=catalog.hasError && catalog.size==0;count.isClickable=count.isFocusable
            count.minimumHeight=context.dp(if(count.isFocusable)48 else 32)
            count.background=if(count.isFocusable)TvStyle.focusBackground(context) else null
            if(catalog.size>0)pendingPosition?.let {position->
                pendingPosition=null
                (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position.coerceAtMost(catalog.size-1),0)
            }
            pendingFocus?.let {position->list.doOnNextLayout {
                if(!closed && pendingFocus==position && catalog.size>0) {
                    pendingFocus=null
                    list.findViewHolderForAdapterPosition(position.coerceAtMost(catalog.size-1))?.itemView?.requestFocus()
                }
            }}
        }
    }}
    init {
        count.minimumHeight=context.dp(32)
        count.setOnClickListener {catalog.retry()}
        view.addView(count,LinearLayout.LayoutParams(-1,-2))
        view.addView(list,LinearLayout.LayoutParams(-1,0,1f))
    }
    fun bind(key:Any,position:Int=0,restoreFocus:Boolean=false,load:suspend(Int)->Pair<List<T>,Int>) {
        if(catalog.bind(key,position,load=load)) {
            pendingPosition=position
            pendingFocus=selectedPosition.takeIf {restoreFocus && !mobile}
            count.text="Carico…";count.isClickable=false;count.isFocusable=false
            adapter.notifyDataSetChanged();list.scrollToPosition(position)
        }
    }
    fun close(){closed=true;catalog.close()}
    fun focusOnLoad(position:Int){if(!mobile)pendingFocus=position}
}
