package it.lumetv.app.data

import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind

internal val String.isBuiltinTv get() = this == "builtin" || this == BUILTIN_TV_SOURCE

/** The bundled catalogue is small. Never use this path for playlist records. */
internal suspend fun ChannelRepository.searchableBuiltins(group:String?, ignoreFilters:Boolean=false):List<Channel> {
    val rows = personalization.visible(backupBuiltins()).filter { !it.isRadio && !it.isVod }
    return if(ignoreFilters) live.rows(rows,"builtin",group=group,quality=null,market=null)
        else live.rows(rows,"builtin",group=group)
}

/** A search override is scoped to the current panel. Preserve hidden channels,
 * manual numbering, variant choices, group membership and parental controls. */
internal fun LivePreferences.searchRequest(input:PersonalCatalogQuery,ignoreFilters:Boolean):PersonalCatalogQuery {
    val request=query(input)
    return if(ignoreFilters) request.copy(quality=null,market=null) else request
}

internal fun liveNumber(query:String):Int? =
    query.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..999999 }

/** A number can use the exact index without a second scan of channel titles. The explicit
 * text search is always available as a separate user action (e.g. 01 in a channel name). */
internal suspend fun ChannelRepository.liveChannelMatches(
    source:String, group:String?, query:String, byNumber:Boolean, offset:Int, size:Int,
    ignoreFilters:Boolean=false,
):LiveSearchSlice<Channel> {
    val number = liveNumber(query).takeIf { byNumber }
    if (!source.isBuiltinTv) {
        val q = live.searchRequest(PersonalCatalogQuery(source=source,kind=MediaKind.TV,group=group,offset=offset,
            text=if(number==null)query else "",number=number,limit=size+1,exactNumeric=byNumber,
            boundedSearch=true),ignoreFilters)
        val page = catalog(q)
        return LiveSearchSlice(page.rows.take(size),page.rows.size>size,page.total.takeIf { page.rows.size<=size })
    }
    val rows = searchableBuiltins(group,ignoreFilters)
    val matched = when {
        number!=null -> rows.filter { it.displayNumber == number }
        query.isBlank() -> rows
        else -> rows.map { it to LiveNames.rank(it.name,it.displayNumber,query) }
            .filter { it.second>=0 }.sortedBy { it.second }.map { it.first }
    }
    return LiveSearchSlice(matched.drop(offset).take(size),offset+size<matched.size,matched.size)
}

internal suspend fun ChannelRepository.liveGroupMatches(
    source:String, query:String, offset:Int, size:Int,
):LiveSearchSlice<Pair<String,Int>> {
    val hidden=live.hidden(source).toSet()
    if (!source.isBuiltinTv) {
        val q=PersonalCatalogQuery(source=source,kind=MediaKind.TV,text=query,offset=offset,limit=size)
        val (rows,total)=personal.liveGroups(q,hidden=hidden)
        return LiveSearchSlice(rows,offset+rows.size<total,total)
    }
    // A group is a navigation destination, just like personal.liveGroups above.
    // Show it even when its channels are currently excluded by a quality filter.
    val groups=searchableBuiltins(null,ignoreFilters=true)
        .flatMap { (listOf(it.family)+it.groups).distinct() }
        .filter { it !in hidden && LiveNames.rank(it,null,query)>=0 }
        .groupingBy { it }.eachCount().toList()
        .sortedBy { LiveNames.rank(it.first,null,query) }
    return LiveSearchSlice(groups.drop(offset).take(size),offset+size<groups.size,groups.size)
}

/** Limited typo correction from user history, pinned groups and small visible local samples.
 * No 200k-row fuzzy scan, network call or automatic submission of a suggested spelling. */
internal fun liveSuggestions(query:String, candidates:Sequence<String>):List<String> {
    val term=LiveNames.normalize(query).replace(" ","")
    if (term.length !in 3..48 || term.all(Char::isDigit)) return emptyList()
    return candidates.take(256).filter { it.length<=100 }.distinctBy { it.lowercase() }.filter { text->
        val name=LiveNames.normalize(text).replace(" ","")
        if (term==name || kotlin.math.abs(term.length-name.length)>1) return@filter false
        val short=if(term.length<name.length)term else name
        val long=if(term.length<name.length)name else term
        val i=short.indices.firstOrNull { short[it]!=long[it] } ?: short.length
        if (short.length!=long.length) short.substring(i)==long.substring(i+1)
        else short.substring(i+1)==long.substring(i+1) || (i+1<short.length &&
            short[i]==long[i+1] && short[i+1]==long[i] && short.substring(i+2)==long.substring(i+2))
    }.take(3).toList()
}
