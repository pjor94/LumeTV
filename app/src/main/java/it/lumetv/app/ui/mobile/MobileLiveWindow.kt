package it.lumetv.app.ui.mobile

import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.GuideSchedule
import it.lumetv.app.data.PersonalGuideRepository
import it.lumetv.app.data.Programme
import it.lumetv.app.data.ProgrammeWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** The player's picker owns its small EPG window. Scrolling here never evicts the
 * guide used by the playing channel or by the catalogue behind it. */
internal class MobileLiveWindow(
    private val scope:CoroutineScope,
    private val guide:PersonalGuideRepository,
    private val list:RecyclerView,
    private val rows:MobileChannelAdapter,
) {
    private var task:Job?=null
    private var loaded=emptyMap<String,List<Programme>>()
    private var wanted=emptyList<String>()
    private var stamp=0L
    private var closed=false

    init {
        rows.windowFor={channel->ProgrammeWindow.at(loaded[channel.epgId].orEmpty(),System.currentTimeMillis())}
    }

    fun request(refresh:Boolean=false) {
        if(closed)return
        val manager=list.layoutManager as LinearLayoutManager
        val first=manager.findFirstVisibleItemPosition()
        val last=manager.findLastVisibleItemPosition()
        if(first<0 || last<first)return
        val channels=rows.visibleRows(first,last.coerceAtMost(first+31)).map {it.channel}
        val ids=channels.map {it.id}
        val now=System.currentTimeMillis()
        if(!refresh && ids==wanted && now-stamp in 0L..29_999L)return
        task?.cancel()
        wanted=ids
        stamp=now
        if(channels.isEmpty())return
        task=scope.launch {
            delay(65)
            val result=try {
                guide.window(channels,now,now+GuideSchedule.WINDOW)
            }catch(cancelled:CancellationException){
                throw cancelled
            }catch(_:Exception){
                wanted=emptyList()
                return@launch
            }
            ensureActive()
            loaded=result
            val count=(last-first+1).coerceAtMost(rows.itemCount-first)
            if(count>0)rows.notifyItemRangeChanged(first,count)
        }
    }

    fun close(){
        closed=true
        task?.cancel()
    }
}
