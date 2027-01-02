package it.lumetv.app.data

import android.content.Context
import it.lumetv.app.integration.IntegrationStore
import it.lumetv.app.ui.VideoRule
import it.lumetv.app.ui.VideoRules
import it.lumetv.core.Channel
import it.lumetv.core.PlaybackMode
import it.lumetv.core.PlaybackTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A user-initiated merge between two active adult profiles. IDs are local to each installation.
 * Reuse the paired-player's exact source and stream matching, including its ambiguity checks. */
internal class VideoSyncData(
    context:Context, private val profile:VideoProfile,
    private val repo:PersonalPlaylistRepository=PersonalPlaylistRepository.get(context)
) {
    private val profiles=VideoProfiles.get(context)
    private val history=PersonalPlaybackStore.get(context)
    private val selection=profiles.selection
    val active get()=!profile.kids && profiles.active.value==profile && selection==profiles.selection
    private fun checkProfile(){check(active)}
    private suspend fun reference(id:String,source:String?=null):Pair<String,WatchReference>? {
        val channel=repo.channel(id,source)?.takeIf {it.isPersonal && it.isVod} ?: return null
        return try {channel.sourceId to repo.watchReference(channel)}catch(_:WatchMatchException){null}
    }
    private suspend fun resolve(value:JSONObject):Channel? {
        val ref=WatchReference.read(value)
        require(ref.vod && ref.builtin.isEmpty())
        return try {repo.resolveWatch(ref).takeIf {it.isVod}}catch(_:WatchMatchException){null}
    }
    suspend fun export():ByteArray=withContext(Dispatchers.IO){
        val prefs=profiles.prefs
        checkProfile()
        val progress=history.syncRows(profile.id).associateBy {it.target.channelId}
        val favorites=prefs.getStringSet("favorites",emptySet()).orEmpty()
        val dates=VideoSaves.dates(prefs)
        val followed=linkedMapOf<String,String>()
        for(key in prefs.getStringSet("video_saved_series",emptySet()).orEmpty()){
            ensureActive();checkProfile()
            val source=key.substringBefore(':')
            val series=key.substringAfter(':',"")
            if(source !in repo.videoSources.value || series.isBlank())continue
            val row=repo.videos(VideoQuery(source=source,series=series,collapseSeries=false,details=false,limit=1)).rows.firstOrNull() ?: continue
            followed[row.id]=key
        }
        val entries=JSONArray()
        for(id in progress.keys+favorites+followed.keys){
            ensureActive();checkProfile()
            val watch=progress[id]
            val (source,ref)=reference(id,watch?.source ?: followed[id]?.substringBefore(':')) ?: continue
            val item=JSONObject().put("ref",ref.json()).put("favorite",id in favorites).put("series",id in followed)
            if(id in favorites)dates[source+":"+id]?.let {item.put("favoriteAt",it)}
            followed[id]?.let {key->dates[key]?.let {item.put("seriesAt",it)}}
            if(watch!=null){
                val p=watch.value
                item.put("watch",JSONArray().put(p.position).put(p.duration).put(p.completed).put(p.hidden).put(watch.updated))
            }
            entries.put(item)
            require(entries.length()<=15_000)
        }
        val rules=JSONArray()
        val sources=mutableMapOf<String,WatchReference>()
        for(rule in VideoRules.collections(prefs)){
            ensureActive();checkProfile()
            // The paired-player v1 format carries one exact playlist reference or all personal
            // lists. Never send local IDs, or turn a mixed/multi-list rule into a broader rule.
            val q=rule.query
            val services=VideoRules.ruleServices(q) ?: continue
            val ids=VideoRules.personalSources(services)
            if(services!=setOf(VideoRules.PERSONAL) &&
                (ids?.size!=1 || services!=setOf(VideoRules.personalKey(ids.single()))))continue
            val source=q.source ?: ids?.singleOrNull() ?: q.sources?.singleOrNull()
            if(q.sources!=null && (source==null || q.sources!=setOf(source)))continue
            if(ids!=null && source !in ids)continue
            val query=VideoRules.encode(q.copy(source=null,sources=null,services=null,unified=false))
            val encoded=JSONObject().put("name",rule.name).put("query",query)
            if(source!=null){
                if(source !in repo.videoSources.value)continue
                val ref=sources[source] ?: run {
                    val first=repo.videos(VideoQuery(source=source,details=false,limit=1)).rows.firstOrNull()
                    first?.let {reference(it.id,source)?.second}
                } ?: continue
                sources[source]=ref
                encoded.put("source",ref.json())
            }
            rules.put(encoded)
        }
        checkProfile()
        JSONObject().put("version",1).put("entries",entries).put("collections",rules)
            .toString().toByteArray(Charsets.UTF_8).also {require(it.size<=MAX_BYTES)}
    }
    suspend fun merge(bytes:ByteArray,authorized:()->Unit={}):VideoSyncResult=withContext(Dispatchers.IO) {
        val prefs=profiles.prefs
        checkProfile();authorized()
        require(bytes.size<=MAX_BYTES)
        val data=JSONObject(bytes.toString(Charsets.UTF_8))
        require(data.getInt("version")==1)
        val entries=data.getJSONArray("entries")
        val rules=data.getJSONArray("collections")
        require(entries.length()<=15_000 && rules.length()<=24)
        val progress=mutableListOf<BackupWatch>()
        val favorites=linkedSetOf<String>()
        val series=linkedSetOf<String>()
        val favoriteDates=mutableMapOf<String,Pair<String,Long>>()
        val seriesDates=mutableMapOf<String,Long>()
        val collections=mutableListOf<VideoRule>()
        var skipped=0
        val now=System.currentTimeMillis()
        for(i in 0 until entries.length()){
            ensureActive();checkProfile()
            val row=entries.getJSONObject(i)
            val channel=resolve(row.getJSONObject("ref"))
            if(channel==null){skipped++;continue}
            if(row.getBoolean("favorite")){
                favorites.add(channel.id)
                val date=row.optLong("favoriteAt")
                if(date>0L)favoriteDates[channel.id]=(channel.sourceId+":"+channel.id) to date.coerceAtMost(now)
            }
            if(row.getBoolean("series")){
                val item=repo.videos(VideoQuery(source=channel.sourceId,id=channel.id,collapseSeries=false,details=false,limit=1)).rows.firstOrNull()
                if(item!=null && item.seriesId.isNotBlank()){
                    val key=item.source+":"+item.seriesId
                    series.add(key)
                    val date=row.optLong("seriesAt")
                    if(date>0L)seriesDates[key]=date.coerceAtMost(now)
                }else skipped++
            }
            row.optJSONArray("watch")?.let {a->
                val point=WatchPosition(a.getLong(0),a.getLong(1),a.getBoolean(2),a.getBoolean(3))
                val stamp=a.getLong(4)
                require(point.position in 0L..MAX_TIME && point.duration in 0L..MAX_TIME && stamp>=0)
                progress+=BackupWatch(channel.sourceId,PlaybackTarget(channel.id,PlaybackMode.VOD),point,stamp.coerceAtMost(now))
            }
        }
        for(i in 0 until rules.length()){
            ensureActive();checkProfile()
            val row=rules.getJSONObject(i)
            val source=if(row.has("source"))resolve(row.getJSONObject("source"))?.sourceId else null
            if(row.has("source") && source==null){skipped++;continue}
            val name=row.getString("name").trim().take(60)
            val decoded=VideoRules.decode(row.getJSONObject("query"))
            if(decoded.unified || decoded.sources!=null || decoded.source!=null){skipped++;continue}
            if(name.isNotEmpty())collections+=VideoRule(name,decoded.copy(source=source))
        }
        ensureActive();checkProfile();authorized()
        val watched=history.mergeVideoRows(profile.id,progress)
        val added=synchronized(IntegrationStore.cacheLock){
            val old=prefs.getStringSet("favorites",emptySet()).orEmpty()
            val followed=prefs.getStringSet("video_saved_series",emptySet()).orEmpty()
            val next=old+favorites
            val nextSeries=followed+(series-followed).take((5000-followed.size).coerceAtLeast(0))
            val editor=prefs.edit().putStringSet("favorites",next).putStringSet("video_saved_series",nextSeries)
            val dates=JSONObject(VideoSaves.dates(prefs))
            for(id in next-old)favoriteDates[id]?.let {(key,date)->dates.put(key,date)}
            for(key in nextSeries-followed)seriesDates[key]?.let {dates.put(key,it)}
            if(dates.length()>0)editor.putString(VideoSaves.DATES,dates.toString())
            check(editor.commit())
            next.size-old.size+nextSeries.size-followed.size
        }
        val current=VideoRules.collections(prefs)
        val merged=(current+collections).distinctBy {it.name}.take(24)
        if(merged!=current)VideoRules.save(prefs,merged)
        profiles.changed()
        VideoSyncResult(watched,added,merged.size-current.size,skipped)
    }
    companion object {
        const val MAX_BYTES=6*1024*1024
        private const val MAX_TIME=30L*24*60*60*1000
    }
}
internal data class VideoSyncResult(val watches:Int,val favorites:Int,val collections:Int,val skipped:Int) {
    fun summary()="Avanzamenti aggiornati · $watches\nPreferiti e serie aggiunti · $favorites\nRaccolte aggiunte · $collections"+
        if(skipped>0)"\nVoci senza corrispondenza · $skipped" else ""
}
