package it.lumetv.app.ui

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import it.lumetv.app.MobileActivity
import it.lumetv.app.data.ChannelRepository
import it.lumetv.app.data.GuideRepository
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.Channel
import kotlinx.coroutines.CoroutineScope

/** Separate live-programme matches from the ordinary list of matching channel names.
 * The blank state is local history only, never a request for the entire guide. */
internal fun openLiveSearch(
    activity:ComponentActivity, scope:CoroutineScope, host:CatalogPanelHost,
    repository:ChannelRepository, guide:GuideRepository, source:String, group:String?, initial:String,
    apply:(String,String?)->Unit, watch:(Channel)->Unit,
) {
    val mobile=activity is MobileActivity
    val panel=CatalogPanelStyle.column(activity,mobile,"Cerca in Canali"){host.back()}
    val rowHeight=activity.dp(48)
    var selected=group
    lateinit var search:EditText
    fun term()=search.text.toString().trim()
    fun submit() {
        val query=term()
        repository.live.remember(source,query)
        host.back()
        apply(query,selected)
    }

    val history=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
    val recent=ScrollView(activity).apply {addView(history)}
    val heading=TvStyle.text(activity,"",15f,TvStyle.accent,true).apply {
        maxLines=1
        ellipsize=TextUtils.TruncateAt.END
        gravity=Gravity.CENTER_VERTICAL
        minimumHeight=activity.dp(36)
    }
    val programmes=ContinuousPicker<Pair<Channel,String>>(activity,scope,mobile,
        label={ (channel,title)->"$title  ·  ${channel.name}" },
        choose={ (channel,_)->
            repository.live.remember(source,term())
            repository.live.selectGroupForZap(source,selected)
            host.back()
            watch(channel)
        })
    val actions=LinearLayout(activity)
    val filter=CatalogPanelStyle.button(activity,mobile,"Cerca canali",::submit)
    val clear=CatalogPanelStyle.button(activity,mobile,"Cancella"){search.setText("");search.requestFocus()}
    lateinit var changeGroup:android.widget.TextView
    fun update(){
        val query=term()
        val blank=query.isEmpty()
        clear.visibility=if(search.length()==0)View.GONE else View.VISIBLE
        recent.visibility=if(blank)View.VISIBLE else View.GONE
        programmes.view.visibility=if(blank)View.GONE else View.VISIBLE
        changeGroup.text=if(selected==null)"Solo gruppo" else "Tutti i gruppi"
        heading.text=(if(blank)"Ricerche recenti" else "Programmi in onda")+
            (selected?.let {" · $it"} ?: if(group!=null)" · Tutti i gruppi" else "")
        if(blank){
            programmes.catalog.close()
            return
        }
        val scopeGroup=selected
        programmes.bind(query to scopeGroup) {offset->
            repository.liveProgrammes(guide,source,scopeGroup,query,offset)
        }
    }
    changeGroup=CatalogPanelStyle.button(activity,mobile,"Tutti i gruppi"){
        selected=if(selected==null)group else null
        update()
    }
    val input=LinearLayout(activity)
    search=CatalogPanelStyle.search(activity,"Nome, numero o programma",::update)
    search.setOnEditorActionListener {_,action,_->
        if(action==EditorInfo.IME_ACTION_SEARCH){submit();true} else false
    }
    input.addView(search,LayoutParams(0,rowHeight,1f))
    input.addView(clear,LayoutParams(-2,rowHeight))
    panel.addView(input)
    actions.addView(filter,LayoutParams(if(mobile)0 else -2,rowHeight,if(mobile)1f else 0f))
    if(group!=null)actions.addView(changeGroup,LayoutParams(if(mobile)0 else -2,rowHeight,if(mobile)1f else 0f))
    panel.addView(actions)
    panel.addView(heading)
    val coverage=guide.personal.state.value.firstOrNull { it.sourceId==source && it.matched>0 }
    if (coverage!=null) {
        val message="Canali associati alla guida della lista · "+java.text.NumberFormat.getIntegerInstance(java.util.Locale.ITALY).format(coverage.matched)
        panel.addView(TvStyle.text(activity,message,13f,TvStyle.muted))
    }
    panel.addView(recent,LayoutParams(-1,0,1f))
    panel.addView(programmes.view,LayoutParams(-1,0,1f))

    fun showHistory(){
        history.removeAllViews()
        val terms=repository.live.history(source)
        if(terms.isEmpty()){
            history.addView(TvStyle.text(activity,"Inserisci un nome per cercare un canale o un programma in onda.",15f,TvStyle.muted))
            return
        }
        terms.forEach {value->
            history.addView(CatalogPanelStyle.button(activity,mobile,value){
                search.setText(value)
                search.setSelection(search.length())
                filter.requestFocus()
            }.apply {gravity=Gravity.START or Gravity.CENTER_VERTICAL},LayoutParams(-1,rowHeight))
        }
        history.addView(CatalogPanelStyle.button(activity,mobile,"Cancella cronologia"){
            repository.live.clearHistory(source)
            showHistory()
            search.requestFocus()
        },LayoutParams(-2,rowHeight))
    }
    showHistory()
    host.push(panel,programmes::close)
    search.setText(initial)
    search.setSelection(search.length())
    panel.post {if(host.currentView===panel && !mobile)search.requestFocus()}
}
