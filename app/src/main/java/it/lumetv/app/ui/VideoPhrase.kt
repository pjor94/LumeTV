package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodKind

/** Interpret only complete, unambiguous requests. Free titles, including "1917", remain literal. */
internal object VideoPhrase {
    private val genres=mapOf("azione" to "Azione","commedie" to "Commedia","commedia" to "Commedia",
        "dramma" to "Dramma","drammatici" to "Dramma","thriller" to "Thriller","avventura" to "Avventura",
        "fantascienza" to "Fantascienza","animazione" to "Animazione","horror" to "Horror","fantasy" to "Fantasy",
        "documentari" to "Documentario","documentario" to "Documentario","romantici" to "Romance")
    private val period=Regex("""\b(anni\s+|dal\s+)?([0-9]{2}|[0-9]{4})\b""")
    private val time=Regex("""\b(sotto|entro|meno di|max)\s+([0-9]{1,3})\s*(minuti|min|ore|ora)\b""")
    private val states=mapOf("non visti" to VideoWatchState.UNWATCHED,"da iniziare" to VideoWatchState.UNWATCHED,
        "in corso" to VideoWatchState.IN_PROGRESS,"visti" to VideoWatchState.WATCHED).mapKeys {Regex("""\b${it.key}\b""")}
    fun parse(q:VideoQuery):VideoQuery? {
        var words=VideoSearch.fold(q.text).trim()
        if(words.isEmpty())return null
        var result=q.copy(text="",offset=0,details=false)
        if(words.startsWith("film di ") || words.startsWith("film con ") || words.startsWith("serie con ")) {
            val person=q.text.trim().split(Regex("\\s+"),limit=3).getOrNull(2)?.trim()?.takeIf {it.isNotBlank()} ?: return null
            return result.changeType(if(words.startsWith("serie "))VodKind.EPISODE else VodKind.MOVIE)
                .copy(person=person,personId=null)
        }
        var matched=false
        if(words.startsWith("film ") || words.startsWith("serie ")) {
            result=result.changeType(if(words.startsWith("film "))VodKind.MOVIE else VodKind.EPISODE)
            words=words.substringAfter(' ')
        }
        fun strip(range:IntRange){words=words.removeRange(range).trim().replace(Regex(" +")," ")}
        time.find(words)?.let {m->
            val minutes=m.groupValues[2].toInt()*(if(m.groupValues[3].startsWith("or"))60 else 1)
            if(minutes !in 1..1440)return null
            result=result.copy(maxMinutes=minutes,minMinutes=null)
            strip(m.range);matched=true
        }
        for((pattern,state) in states) {
            val match=pattern.find(words) ?: continue
            result=result.copy(watchState=state);strip(match.range);matched=true;break
        }
        val genre=genres.entries.firstOrNull {words==it.key || words.startsWith(it.key+" ")}
        if(genre!=null) {
            result=result.copy(genre=genre.value)
            words=words.removePrefix(genre.key).trim()
            matched=true
        }
        period.matchEntire(words)?.let {m->
            val prefix=m.groupValues[1].trim()
            val n=m.groupValues[2].toInt()
            val year=if(n<100 && prefix=="anni")n+if(n<40)2000 else 1900 else n
            if(year !in 1888..2100 || !matched && prefix.isBlank() && result.kind==q.kind)return null
            if(prefix=="anni" && year%10!=0)return null
            result=result.copy(yearFrom=year,yearTo=when(prefix){"anni"->year+9;"dal"->null;else->year},unknownYear=false)
            words="";matched=true
        }
        return result.takeIf {matched && words.isBlank()}
    }

    /** Probe the end first, so even a typo in the first letter can find a candidate.
     * The two fragments use ordinary scoped queries and never form a second index. */
    fun probes(text:String):List<String> {
        val value=VideoSearch.fold(text)
        if(value.length !in 4..70 || value.none(Char::isLetter) || VideoSearch.parse(text)?.specificEpisode==true)
            return emptyList()
        val middle=value.length/2
        return listOf(value.substring(middle),value.take(middle))
            .map(String::trim).filter {it.length>=2 && it.any(Char::isLetter)}.distinct()
    }

    /** Bounded correction on a small candidate page, without building a dictionary in memory. */
    fun correction(text:String,titles:List<String>):String? {
        val wanted=VideoSearch.fold(text)
        if(wanted.length !in 4..70 || wanted.all {it.isDigit()})return null
        val max=if(wanted.length>=8)2 else 1
        var best=max+1
        var choice:String?=null
        for(title in titles.take(100)) {
            val other=VideoSearch.fold(title)
            if(kotlin.math.abs(other.length-wanted.length)>max)continue
            var before=IntArray(wanted.length+1)
            var previous=IntArray(wanted.length+1){it}
            var row=IntArray(wanted.length+1)
            for(i in other.indices) {
                row[0]=i+1
                for(j in wanted.indices) {
                    row[j+1]=minOf(row[j]+1,previous[j+1]+1,previous[j]+(if(other[i]==wanted[j])0 else 1))
                    if(i>0 && j>0 && other[i]==wanted[j-1] && other[i-1]==wanted[j])
                        row[j+1]=minOf(row[j+1],before[j-1]+1)
                }
                val old=before;before=previous;previous=row;row=old
            }
            if(previous.last() in 1 until best){best=previous.last();choice=title}
        }
        return choice
    }
}
