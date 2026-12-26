package it.lumetv.app.data

import it.lumetv.core.Channel
import java.util.Locale

/** Conservative hints from explicit provider labels. Never assume a stream's negotiated quality. */
internal object LiveMatching {
    private val format = Regex("""(?:^|[^a-z0-9])(?:(4k|uhd|ultra[ ._-]*hd|2160p)|(fhd|full[ ._-]*hd|1080[pi])|(hd|720p)|(sd|576[pi]|480p))(?=$|[^a-z0-9])""",RegexOption.IGNORE_CASE)
    private val codecs = Regex("""\b(?:hevc|h[ ._-]*26[45]|mpeg[ ._-]*[24]|avc|hdr10?|50fps|60fps)\b""",RegexOption.IGNORE_CASE)
    private val markets = mapOf(
        "IT" to "it","ITA" to "it","ITALIA" to "it","ITALY" to "it","ITALIANO" to "it",
        "EN" to "en","UK" to "en","US" to "en","USA" to "en","ENG" to "en","ENGLISH" to "en",
        "FR" to "fr","FRA" to "fr","FRANCE" to "fr","DE" to "de","DEU" to "de","GERMANY" to "de",
        "ES" to "es","ESP" to "es","SPAIN" to "es","PT" to "pt","POR" to "pt","BR" to "pt",
        "PL" to "pl","POL" to "pl","TR" to "tr","TUR" to "tr","AR" to "ar","ARA" to "ar"
    )
    private val prefix = Regex("""^\s*[\[({|]*\s*([a-zA-Z]{2,8})(?=\s+|[:|}\])_-])""")
    private val suffix = Regex("""[\[({|:]\s*([a-zA-Z]{2,8})\s*[\])}|]?\s*$""")
    fun market(name:String):String? {
        val first=name.firstOrNull() ?: return null
        if(first.lowercaseChar() in "abdefgipstuw[" || first in "({| "){
            val token=prefix.find(name)?.groups?.get(1)
            if(token!=null && (token.value.length<=3 || name.getOrNull(token.range.last+1)!=' ')){
                markets[token.value.uppercase(Locale.ROOT)]?.let {return it}
            }
        }
        if(name.none { it in "[({|:" })return null
        return suffix.find(name)?.let { markets[it.groupValues[1].uppercase(Locale.ROOT)] }
    }

    private fun hasFormat(name:String):Boolean {
        for(i in 1 until name.length) {
            when(name[i]){
                'd','D' -> if(name[i-1] in "HhSs")return true
                'k','K' -> if(name[i-1]=='4')return true
                'p','P','i','I' -> if(name[i-1]=='0' || name[i-1]=='6')return true
            }
        }
        return false
    }

    fun quality(name:String):Int {
        if(!hasFormat(name))return 0
        val match=format.find(name) ?: return 0
        return when {
            match.groups[1]!=null -> 2160
            match.groups[2]!=null -> 1080
            match.groups[3]!=null -> 720
            else -> 576
        }
    }

    fun qualityLabel(value:Int)=when(value){
        2160 -> "4K"
        1080 -> "Full HD"
        720 -> "HD"
        576 -> "SD"
        else -> "Non indicata"
    }

    /** Keep language, regional edition and +1 distinct. Grouping is always opt-in. */
    fun base(name:String):String {
        val withQuality=hasFormat(name)
        if(!withQuality && name.none {it in "hHmM+vVpP"})return LiveCatalogIndex.compact(name)
        val stripped=codecs.replace(if(withQuality)format.replace(name," ")else name," ").replace("+"," plus ")
        return LiveCatalogIndex.compact(stripped).ifEmpty {LiveCatalogIndex.compact(name)}
    }

    /** Only the numbering wizard treats an explicit Italian tag as optional. */
    fun italianKey(name:String):String? {
        val tag=market(name)
        if(tag!=null && tag!="it")return null
        var value=name
        if(tag=="it"){
            prefix.find(value)?.takeIf {markets[it.groupValues[1].uppercase(Locale.ROOT)]=="it"}?.let {
                value=value.removeRange(it.range)
            }
            suffix.find(value)?.takeIf {markets[it.groupValues[1].uppercase(Locale.ROOT)]=="it"}?.let {
                value=value.removeRange(it.range)
            }
        }
        val key=base(value)
        return when {
            key=="raiuno" -> "rai1"
            key=="raidue" -> "rai2"
            key=="raitre" -> "rai3"
            key.startsWith("rai3tgr") -> "rai3"+key.removePrefix("rai3tgr")
            key=="retequattro" -> "rete4"
            key=="canalecinque" -> "canale5"
            key=="italiauno" -> "italia1"
            else -> key.ifEmpty {null}
        }
    }
}

/** At most one proposal per number in the current built-in TV catalogue. No stream URLs. */
internal class ItalianNumbering(reference:List<Channel>, preferredRegion:String?=null) {
    data class Pick(val id:String,val name:String,val previous:Int?,val number:Int,val quality:Int)
    private val numbers=buildMap<String,Int> {
        for(channel in reference) {
            if(channel.isVod || channel.isRadio || channel.isPersonal)continue
            val number=channel.displayNumber?.takeIf {it>0} ?: continue
            val key=LiveMatching.italianKey(channel.name) ?: continue
            // Some catalogues list a simulcast again in the 500 range.
            put(key,minOf(number,get(key) ?: number))
        }
    }
    private val picks=mutableMapOf<Int,Pick>()
    private var region:Pick?=null
    private val requested=preferredRegion?.let(LiveMatching::italianKey)

    fun accept(id:String,name:String,previous:Int?) {
        val key=LiveMatching.italianKey(name) ?: return
        val number=numbers[key] ?: return
        val quality=LiveMatching.quality(name)
        if(key==requested && quality>(region?.quality ?: -1))region=Pick(id,name,previous,3,quality)
        if(quality>(picks[number]?.quality ?: -1))picks[number]=Pick(id,name,previous,number,quality)
    }

    fun result():List<Pick> {
        val preferred=region ?: return picks.values.sortedBy {it.number}
        return (picks.values.filterNot {it.number==3 || it.id==preferred.id}+preferred).sortedBy {it.number}
    }
}
