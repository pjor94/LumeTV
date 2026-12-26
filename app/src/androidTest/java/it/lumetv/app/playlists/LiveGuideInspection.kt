package it.lumetv.app.playlists

import android.content.Context
import it.lumetv.app.data.*
import it.lumetv.core.MediaKind
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Synthetic catalogue only. No stream or network access. Run after LivePerformanceInspection. */
object LiveGuideInspection {
    fun run(context:Context):JSONObject=runBlocking(Dispatchers.IO) {
        val repo=PersonalPlaylistRepository.get(context)
        repo.local()
        val source=repo.state.value.single {it.name=="Dirette sintetiche" && it.count==200000}
        val settings=repo.settings(source.id)
        val feed="https://example.invalid/synthetic.xml"
        val target=File(context.cacheDir,"test-epg")
        val store=PersonalGuideStore(target)
        val xml=File(context.cacheDir,"live-200k.xml")
        val now=System.currentTimeMillis()
        val fmt=DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(ZoneOffset.UTC)
        val start=fmt.format(Instant.ofEpochMilli(now-300000))
        val stop=fmt.format(Instant.ofEpochMilli(now+3600000))
        val q=PersonalCatalogQuery(source=source.id,kind=MediaKind.TV)
        val first=repo.catalog(q).rows.first()
        val last=repo.catalog(q.copy(offset=199999)).rows.single()
        check(first.name=="Rai 1" && last.name=="Faro Sport")
        try {
            xml.bufferedWriter().use { writer ->
                writer.appendLine("<tv>")
                for(i in 1..200000) writer.appendLine("<channel id=\"ch$i\"><display-name>Rete $i</display-name></channel>")
                for(i in listOf(1,200000)) writer.appendLine("<programme channel=\"ch$i\" start=\"$start\" stop=\"$stop\"><title>Giornale $i</title></programme>")
                writer.appendLine("</tv>")
            }
            repo.setSettings(source.id,settings.copy(guide=settings.guide.copy(enabled=true,urls=listOf(feed))))
            val input=repo.guideInputs(source.id).single()
            check(input.candidates.isEmpty() && input.stream!=null && input.urls==listOf(feed))
            val measurements=mutableListOf<Double>()
            val begin=System.nanoTime()
            val load=async {
                xml.inputStream().use { body ->
                    store.stage(body,input,0,feed,emptyList(),now,{ensureActive()}).use { draft ->
                        check(draft.matches==2 && draft.rows==2) { "matches=${draft.matches} rows=${draft.rows}" }
                        store.commit(source.id,0,draft,GuideFeedState(0,urlHash="fixture"),now,7,48)
                    }
                }
            }
            while(load.isActive) {
                delay(300)
                val before=System.nanoTime()
                check(repo.next(first,1)?.number==2)
                measurements+=(System.nanoTime()-before)/1e6
            }
            load.await()
            val page=store.onAir(source.id,listOf(first.id,last.id),now)
            check(page.programmes[first.id]?.title=="Giornale 1" && page.programmes[last.id]?.title=="Giornale 200000")
            measurements.sort()
            JSONObject().put("channelDefinitions",200000).put("matched",page.programmes.size)
                .put("elapsedMs",(System.nanoTime()-begin)/1e6).put("zapSamples",measurements.size)
                .put("zapP95Ms",measurements[(measurements.size-1)*95/100]).put("zapMaxMs",measurements.last())
        } finally {
            repo.setSettings(source.id,settings)
            xml.delete()
            target.deleteRecursively()
        }
    }
}
