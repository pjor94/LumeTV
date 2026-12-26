package it.lumetv.app.ui

import it.lumetv.app.data.VideoItem
import it.lumetv.core.VodKind
import java.util.Locale

internal data class SavePresentation(val label:String,val description:String,val active:Boolean)

/** A saved episode and a followed show are distinct user choices, including on the same profile. */
internal fun VideoItem.savePresentation(mobile:Boolean):SavePresentation {
    if(isSeries) return if(seriesSaved)SavePresentation("Serie seguita","Non seguire più la serie",true)
        else SavePresentation("Segui serie","Segui serie",false)
    if(kind==VodKind.EPISODE) return if(episodeSaved)SavePresentation("Rimuovi episodio","Rimuovi episodio dalla mia lista",true)
        else SavePresentation("Salva episodio","Salva episodio nella mia lista",false)
    val action=if(saved)"Rimuovi dalla mia lista" else "Aggiungi alla mia lista"
    return SavePresentation(if(mobile)action else if(saved)"Nella mia lista" else "La mia lista",action,saved)
}

internal fun Double.videoScore()=String.format(Locale.ITALY,"%.1f",this)

private val episodeCode=Regex("""(?i)\b(?:s\s*(\d{1,2})\s*e\s*(\d{1,3})|(\d{1,2})\s*x\s*(\d{1,3}))\b""")

/** Collapse only a redundant, verified episode code. The underlying title stays untouched. */
internal fun VideoItem.episodeHeading():String {
    if(isSeries || (season ?: 0)<=0 || (episode ?: 0)<=0)return displayTitle
    val code="S$season E$episode"
    val cleaned=episodeCode.replace(displayTitle) {match->
        val s=match.groupValues[1].ifBlank {match.groupValues[3]}.toIntOrNull()
        val e=match.groupValues[2].ifBlank {match.groupValues[4]}.toIntOrNull()
        if(s==season && e==episode)"" else match.value
    }.trim(' ', '-', '·', '–', '|', ':').replace("  "," ")
    return if(cleaned.isBlank())code else "$code · $cleaned"
}

internal fun VideoItem.posterBadge():String? {
    val labels=buildList {
        if(saved)add("✓")
        when {
            versions>1->add("$versions versioni")
            quality.isNotBlank()->add(quality)
            rating!=null && rating>0->add("★ ${rating.videoScore()}")
        }
    }
    return labels.joinToString(" ").ifBlank { null }
}
