package it.lumetv.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.*
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.VodKind

/** Optional rows are requested only when the shelf comes on screen. */
internal fun discoveryRows(base:VideoQuery, rules:List<VideoRule>, groups:List<VideoCategory>,
                           recommendedGenre:String?, recentGroup:VideoCategory?):List<VideoShelfRow> = buildList {
    fun shelf(id:String,title:String,q:VideoQuery) {
        add(VideoShelfRow(id,title,q,VideoPage(emptyList(),0,false),loading=true))
    }
    for(rule in rules) {
        if(base.source!=null && rule.query.source!=null && rule.query.source!=base.source)continue
        shelf("rule:"+rule.name,rule.name,rule.query.copy(source=rule.query.source ?: base.source))
    }
    val movies=base.copy(kind=VodKind.MOVIE)
    if(recommendedGenre!=null) {
        shelf("picks","Per te · $recommendedGenre",movies.copy(genre=recommendedGenre,
            watchState=VideoWatchState.UNWATCHED,order=VideoOrder.YEAR_DESC))
    } else if(recentGroup!=null) {
        shelf("picks","Per te · ${recentGroup.label}",base.inCategory(recentGroup).copy(watchState=VideoWatchState.UNWATCHED))
    }
    shelf("released","Uscite recenti",movies.copy(yearFrom=java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)-1,order=VideoOrder.YEAR_DESC))
    shelf("updates","Serie seguite · ultimi aggiornamenti",base.copy(kind=VodKind.EPISODE,shelf=VideoShelf.SAVED,order=VideoOrder.ADDED))
    shelf("short","Film entro 90 minuti",movies.copy(maxMinutes=90,watchState=VideoWatchState.UNWATCHED))
    shelf("time","Finisci in 30 minuti",base.copy(shelf=VideoShelf.CONTINUE,maxRemainingMinutes=30,collapseSeries=false))
    shelf("rated","I più votati degli ultimi 5 anni",movies.copy(yearFrom=java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)-4,
        minRating=7.0,order=VideoOrder.RATING))
    shelf("unseen","Serie da iniziare",base.copy(kind=VodKind.EPISODE,watchState=VideoWatchState.UNWATCHED))
    shelf("again","Da rivedere",movies.copy(watchState=VideoWatchState.WATCHED,order=VideoOrder.LAST_WATCHED))
    groups.forEach {group->shelf("group:${group.name}",group.label,base.inCategory(group))}
}

/** Prefer unseen preview cards. The query behind "Mostra tutto" always retains the full result. */
internal fun arrangeVideoRows(rows:List<VideoShelfRow>,order:List<String>,hidden:Set<String>):List<VideoShelfRow> {
    val ranks=order.withIndex().associate {it.value to it.index}
    val seen=hashSetOf<String>()
    return rows.filterNot {it.key in hidden}.sortedBy {ranks[it.key] ?: Int.MAX_VALUE}.map {row->
        if(row.loading)return@map row
        val cards=row.page.rows
        val fresh=cards.filter {seen.add(it.versionKey.ifEmpty {it.key})}
        if(fresh.isEmpty() || fresh.size==cards.size || row.key in listOf("continue","saved","next") || row.key.startsWith("rule:"))row
        else row.copy(page=row.page.copy(rows=fresh,total=maxOf(row.page.total,cards.size)))
    }
}

/** Phone keeps primary actions visible and uses the same cached image as the TV backdrop. */
internal class PhoneVideoHero(context:Context, play:()->Unit, details:()->Unit):FrameLayout(context) {
    private val image=ImageView(context).apply {scaleType=ImageView.ScaleType.CENTER_CROP}
    private val title=TvStyle.text(context,"",25f,bold=true).apply {maxLines=2;ellipsize=TextUtils.TruncateAt.END;tag="video_featured_title"}
    private val meta=TvStyle.text(context,"",14f,TvStyle.white).apply {maxLines=1;ellipsize=TextUtils.TruncateAt.END}
    private val primary=TvVideoStyle.action(context,"Guarda",primary=true,choose=play)
    private val copy=LinearLayout(context)
    init {
        tag="video_featured"
        val radius=context.dp(18).toFloat()
        background=TvStyle.rounded(TvStyle.surface,radius)
        clipToOutline=true
        addView(image,LayoutParams(-1,-1))
        copy.apply {
            orientation=LinearLayout.VERTICAL
            gravity=Gravity.BOTTOM
            background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(0x22050810,0xCC0A101C.toInt(),0xFA101622.toInt()))
            addView(title);addView(meta,LinearLayout.LayoutParams(-1,-2).apply {topMargin=context.dp(4)})
            val buttons=LinearLayout(context)
            buttons.addView(primary,LinearLayout.LayoutParams(0,context.dp(48),1f))
            buttons.addView(TvVideoStyle.action(context,"Dettagli",choose=details),LinearLayout.LayoutParams(0,context.dp(48),1f).apply {marginStart=context.dp(8)})
            addView(buttons,LinearLayout.LayoutParams(-1,-2).apply {topMargin=context.dp(14)})
        }
        addView(copy,LayoutParams(-1,-2))
        adapt(resources.configuration)
    }
    // A zero-height item is recycled by LinearLayoutManager and loses the top anchor on rotation.
    private fun adapt(config:android.content.res.Configuration) {
        val compact=config.screenHeightDp<480
        copy.minimumHeight=context.dp(if(compact)112 else 184)
        copy.setPadding(context.dp(16),context.dp(if(compact)8 else 28),context.dp(16),context.dp(12))
        title.maxLines=if(compact)1 else 2
        title.textSize=if(compact)21f else 25f
        meta.visibility=if(compact || meta.text.isBlank())GONE else VISIBLE
    }
    override fun onConfigurationChanged(newConfig:android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        adapt(newConfig)
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        adapt(resources.configuration)
    }
    fun bind(item:VideoItem,info:String) {
        title.text=item.displayTitle
        meta.text=info;meta.visibility=if(resources.configuration.screenHeightDp<480 || info.isBlank())GONE else VISIBLE
        primary.text=if(item.resume>0)"Riprendi" else "Guarda"
        primary.contentDescription=primary.text.toString()+" "+item.displayTitle
    }
    fun artwork(bitmap:Bitmap?){image.setImageBitmap(bitmap)}
}
