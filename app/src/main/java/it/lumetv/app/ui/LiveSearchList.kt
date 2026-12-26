package it.lumetv.app.ui

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.ui.TvStyle.dp

internal data class LiveResult(
    val title:String,
    val detail:String="",
    val match:String="",
    val action:(()->Unit)?=null,
)

/** Only append while guide results arrive. This keeps D-pad focus on the channel already selected. */
internal class LiveSearchList(private val mobile:Boolean):RecyclerView.Adapter<LiveSearchList.Holder>() {
    class Holder(view:View):RecyclerView.ViewHolder(view)
    private val rows=mutableListOf<LiveResult>()
    override fun getItemCount()=rows.size
    override fun getItemViewType(position:Int)=if(rows[position].action==null)0 else 1
    override fun onCreateViewHolder(parent:ViewGroup,viewType:Int):Holder {
        val context=parent.context
        val row=if(viewType==0) TvStyle.text(context,"",if(mobile)14f else 16f,TvStyle.accent,true).apply {
            setPadding(context.dp(8),context.dp(14),context.dp(8),context.dp(6))
            gravity=Gravity.CENTER_VERTICAL
            ViewCompat.setAccessibilityHeading(this,true)
        } else OptionsRowView(context,mobile,""){}.apply {
            titleView.maxLines=2
            titleView.ellipsize=TextUtils.TruncateAt.END
            summaryView.maxLines=2
            summaryView.ellipsize=TextUtils.TruncateAt.END
            minimumHeight=context.dp(if(mobile)56 else 54)
        }
        row.layoutParams=RecyclerView.LayoutParams(-1,-2)
        return Holder(row)
    }
    override fun onBindViewHolder(holder:Holder,position:Int) {
        val result=rows[position]
        val view=holder.itemView
        if(view is TextView) {
            view.text=result.title
            return
        }
        val row=view as OptionsRowView
        row.bind(result.title,result.detail)
        row.setOnClickListener {
            val current=holder.bindingAdapterPosition
            if(current!=RecyclerView.NO_POSITION)rows.getOrNull(current)?.action?.invoke()
        }
        if(result.match.isNotBlank()) {
            val title=SpannableString(result.title)
            for(word in result.match.split(' ').filter(String::isNotBlank).distinct().take(10)) {
                val at=result.title.indexOf(word,ignoreCase=true)
                if(at>=0)title.setSpan(StyleSpan(Typeface.BOLD),at,at+word.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            row.titleView.text=title
        }
    }
    fun clear() {
        val old=rows.size
        rows.clear()
        if(old>0)notifyItemRangeRemoved(0,old)
    }
    fun append(items:List<LiveResult>) {
        if(items.isEmpty())return
        val start=rows.size
        rows+=items
        notifyItemRangeInserted(start,items.size)
    }
    fun append(item:LiveResult)=append(listOf(item))
}
