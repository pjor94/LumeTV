package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodKind

internal data class VideoShelfRow(val key:String,val title:String,val query:VideoQuery,val page:VideoPage,val wide:Boolean=false,val loading:Boolean=false,val shortcuts:List<VideoCategory> = emptyList())

internal fun VideoItem.previewIdentity() = when {
    seriesId.isNotBlank() -> "$source:s:$seriesId"
    versionKey.isNotBlank() -> "v:$versionKey"
    else -> key
}

/** Sample only the current profile's visible shelves. Multiple episodes or editions get one vote. */
internal fun videoSeeds(rows:List<VideoShelfRow>, watched:List<VideoItem> = emptyList()):List<VideoItem> {
    val shelves=listOf("continue","saved","next").mapNotNull {key->rows.firstOrNull {it.key==key}?.page?.rows}
    val choices=buildList<VideoItem> {
        for(i in 0 until 16)for(shelf in shelves)shelf.getOrNull(i)?.let(::add)
        addAll(watched.take(16))
    }.filterNot {it.hiddenFromContinue}.distinctBy {it.previewIdentity()}
    val sample=choices.take(4)
    if(sample.size<4 || sample.any {it.kind!=sample.first().kind})return sample
    val other=choices.firstOrNull {it.kind!=sample.first().kind} ?: return sample
    return sample.take(3)+other
}

/** One lazy query, irrespective of how many signals contributed to the suggestion. */
internal fun videoPicks(base:VideoQuery, seeds:List<VideoItem>, groups:List<VideoCategory>,
                        preferredGroups:List<String>, preferredGenres:List<String>,
                        hiddenGenre:(String)->Boolean):VideoShelfRow? {
    val genreVotes=seeds.flatMap {item->
        item.genres.filter {it.isNotBlank() && !hiddenGenre(it)}.distinctBy {it.lowercase()}
    }
    val genre=genreVotes.groupBy {it.lowercase()}.values.maxByOrNull {votes->
        // Prefer a genre shared across titles. An explicit choice breaks ties.
        votes.size*2+if(preferredGenres.any {it.equals(votes.first(),ignoreCase=true)})1 else 0
    }?.first()
    val query=base.copy(watchState=VideoWatchState.UNWATCHED)
    fun picks(label:String,q:VideoQuery)=VideoShelfRow("picks","Per te · $label",q,VideoPage(emptyList(),0,false),loading=true)
    if(genre!=null) {
        val kind=seeds.map {it.kind}.distinct().singleOrNull()
        return picks(genre,query.copy(genre=genre,kind=kind,order=VideoOrder.YEAR_DESC))
    }
    val group=groups.map {group->
        val votes=seeds.count {item->item.groups.any {it==group.name || it in group.aliases}}
        group to (votes+if(group.name in preferredGroups)2 else 0)
    }.maxByOrNull {it.second}?.takeIf {it.second>0}?.first ?: return null
    return picks(group.label,query.inCategory(group))
}

/** Optional rows are requested only when the shelf comes on screen. */
internal fun discoveryRows(base:VideoQuery, rules:List<VideoRule>, groups:List<VideoCategory>,
                           picks:VideoShelfRow?):List<VideoShelfRow> = buildList {
    fun shelf(id:String,title:String,q:VideoQuery) {
        add(VideoShelfRow(id,title,q,VideoPage(emptyList(),0,false),loading=true))
    }
    for(rule in rules) {
        if(base.source!=null && rule.query.source!=null && rule.query.source!=base.source)continue
        shelf("rule:"+rule.name,rule.name,rule.query.copy(source=rule.query.source ?: base.source))
    }
    val movies=base.copy(kind=VodKind.MOVIE)
    if(picks!=null)add(picks)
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

private fun List<VideoItem>.alternateKinds():List<VideoItem> {
    val (series,films)=partition {it.kind==VodKind.EPISODE}
    if(series.isEmpty() || films.isEmpty())return this
    val first=if(first().kind==VodKind.EPISODE)series else films
    val second=if(first===series)films else series
    return buildList {
        for(i in 0 until maxOf(first.size,second.size)) {
            first.getOrNull(i)?.let(::add)
            second.getOrNull(i)?.let(::add)
        }
    }
}

/** Prefer unseen preview cards. The query behind "Mostra tutto" always retains the full result. */
internal fun arrangeVideoRows(rows:List<VideoShelfRow>,order:List<String>,hidden:Set<String>):List<VideoShelfRow> {
    val ranks=order.withIndex().associate {it.value to it.index}
    val seen=hashSetOf<String>()
    val visible=rows.filterNot {it.key in hidden}.sortedBy {ranks[it.key] ?: Int.MAX_VALUE}
    return visible.mapNotNull {row->
        if(row.loading || row.shortcuts.isNotEmpty())return@mapNotNull row
        val cards=row.page.rows
        val fresh=cards.filter {seen.add(it.previewIdentity())}
        // Keep "Mostra tutto" even if the first 16 results are already shown elsewhere.
        val shortcut=row.key=="all" || row.key.startsWith("group:")
        val preview=when {
            row.key=="continue" || row.key=="saved" || row.key=="next" || row.key.startsWith("rule:") -> cards
            row.key=="picks" -> fresh.alternateKinds()
            fresh.isNotEmpty() -> fresh
            row.key=="movies" || row.key=="series" -> cards
            else -> emptyList()
        }
        when {
            preview.isEmpty() && (!shortcut || cards.isEmpty() && row.page.total==0) -> null
            preview==cards -> row
            else -> row.copy(page=row.page.copy(rows=preview,total=maxOf(row.page.total,cards.size)))
        }
    }
}

internal const val BROWSE_LABEL="Esplora per categoria"

/** The default shortcut follows the first content, unless a viewer saves an explicit position. */
internal fun browsePosition(rows:List<VideoShelfRow>,order:List<String>):Int {
    val index=order.indexOf("browse")
    if(index<0)return rows.takeWhile {it.wide}.size.coerceAtLeast(1).coerceAtMost(rows.size)
    val before=order.take(index).toHashSet()
    return rows.count {it.key in before}
}
