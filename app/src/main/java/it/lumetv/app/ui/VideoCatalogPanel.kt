package it.lumetv.app.ui

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.R
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.ui.mobile.MobileStyle
import it.lumetv.core.Channel
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.core.view.doOnNextLayout
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleCandidate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** A media library inside the app shell. The existing player still owns every playback session. */
@OptIn(FlowPreview::class)
internal class VideoCatalogPanel(private val activity:ComponentActivity,private val scope:CoroutineScope,
    private val repository:PersonalPlaylistRepository,private val artwork:VideoArtworkRepository,
    private val toggleFavorite:(Channel)->Unit,private val choose:(Channel,Boolean)->Unit,
    private val mobile:Boolean,private val host:CatalogPanelHost,saved:Bundle?=null,private val watchOnTv:((Channel)->Unit)?=null,
    private val backdrop:TvVideoBackdrop?=null,private val beforeTrailer:()->Unit={},
    private val catalog:OnlineCatalog=OnlineCatalog(OnlineSettings.get(activity))) {
    private val jobs=SupervisorJob(scope.coroutineContext[Job])
    private val work=CoroutineScope(scope.coroutineContext+jobs)
    private val history=PersonalPlaybackStore.get(activity)
    private val online=repository.videoMetadata
    private val profiles=VideoProfiles.get(activity)
    private val prefs get()=profiles.prefs
    private val menus=VideoMenu(activity,mobile,work)
    private var layoutVersion=0L
    private var homeOptions:List<Pair<String,String>> = emptyList()
    private var voiceLauncher:androidx.activity.result.ActivityResultLauncher<android.content.Intent>?=null
    // Home owns the source only. Each grid carries its own complete search and filter state.
    private var base=VideoQuery(source=saved?.getString("video_source"),details=false)
    private var groupOrder=VideoCategoryOrder(activity)
    private var genreOrder=VideoCategoryOrder(activity,genres=true)
    private var categoriesKey:Any?=null
    private var categories:List<VideoCategory> = emptyList()
    private val arrivalsSource = MutableStateFlow(base.source)
    private var hasArrivals = false
    private var disposed=false
    private var binding=false
    private data class MetadataChoice(val candidate:VodTitleCandidate?)
    private var searchJob:Job?=null
    private var filtersOpen=saved?.getBoolean("video_filters")==true
    private var compact=mobile && activity.resources.configuration.screenHeightDp<480
    private val gridMemory=linkedMapOf<String,Bundle>()
    private val screens=mutableListOf<Screen>()
    private val title=TvStyle.text(activity,"Video",if(mobile)28f else 26f,bold=true).apply {maxLines=1;ellipsize=TextUtils.TruncateAt.END;ViewCompat.setAccessibilityHeading(this,true)}
    val view=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL;setBackgroundColor(if(mobile)TvStyle.background else android.graphics.Color.TRANSPARENT);tag=TAG
        clipChildren=false;clipToPadding=false
        setPadding(activity.dp(if(mobile)20 else 0),activity.dp(if(mobile)8 else 0),activity.dp(if(mobile)20 else 0),0)}
    private val body=FrameLayout(activity)
    private val backButton=(if(mobile)MobileStyle.icon(activity,R.drawable.ic_mobile_back,"Indietro"){if(!back())host.back()}
        else TvVideoStyle.action(activity,"Video",R.drawable.ic_mobile_back,quiet=true){if(!back())host.back()}).apply {
        tag="video_back";visibility=View.GONE
        if(!mobile)contentDescription="Torna ai video"
    }
    private val searchButton=if(mobile)button("Cerca",::toggleSearch) else TvVideoStyle.action(activity,"Cerca",R.drawable.ic_mobile_search,choose=::toggleSearch)
    private fun headerAction(label:String,action:()->Unit)=
        if(mobile)button(label,action) else TvVideoStyle.action(activity,label,choose=action)
    private val filterButton=headerAction("Filtri"){
        val open=!filtersOpen
        commitSearch()
        filtersOpen=open
        if(open)hideKeyboard()
        navigation()
        if(open && !mobile)filters.post {if(filters.isShown)filters.requestFocus()}
    }.apply {
        setOnLongClickListener {menus.filters(commitSearch(),repository,::applyQuery);true}
    }
    private val search:EditText=CatalogPanelStyle.search(activity,"Cerca un video",fullWidthFocus=!mobile) {
        if(!binding) {
            searchJob?.cancel()
            screens.lastOrNull()?.cancelSearch?.invoke()
            queueSearch()
        }
    }.apply {
        visibility=View.GONE
        hint="Titolo, serie o persona"
        setOnEditorActionListener {_,action,event->
            when {
                action==EditorInfo.IME_ACTION_SEARCH -> {submitSearch();true}
                event?.keyCode==KeyEvent.KEYCODE_ENTER -> {if(event.action==KeyEvent.ACTION_UP)submitSearch();true}
                else -> false
            }
        }
        setOnKeyListener {_,key,event->
            if(!mobile && key==KeyEvent.KEYCODE_DPAD_DOWN && event.action==KeyEvent.ACTION_DOWN){
                if(event.repeatCount==0)searchDown()
                true
            } else false
        }
    }
    private val filters=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL;visibility=if(filtersOpen)View.VISIBLE else View.GONE}
    private val tabs=HorizontalScrollView(activity).apply {isHorizontalScrollBarEnabled=false}
    private val header=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL;clipChildren=false;clipToPadding=false}
    private val categoryButtons=linkedMapOf<String,TextView>()
    private val services=OnlineSettings.get(activity)
    private val catalogButton=headerAction("Tutti i video"){
        if (personalOnly() || services.enabled.value.isEmpty()) pickPersonalServices() else showUnified()
    }.apply { tag="video_online" }
    private val gridServices=button("Servizi", ::pickPersonalServices).apply {
        tag="video_personal_services"
        visibility=View.GONE
    }
    private val sourceButton=button("Tutte le liste"){chooseSource()}
    private val genreButton=button("Generi"){chooseGroup(genres=true)}
    private val orderButton=headerAction("Ordina"){chooseOrder()}.apply {tag="video_order"}
    private val searchTools=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL}
    private val searchToolsScroll=HorizontalScrollView(activity).apply {
        isHorizontalScrollBarEnabled=false;visibility=View.GONE;addView(searchTools)
    }
    private val activeFilters=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL}
    private val summary=HorizontalScrollView(activity).apply {
        isHorizontalScrollBarEnabled=false
        visibility=View.GONE
        addView(activeFilters)
    }
    private val status=TvStyle.text(activity,"",14f,TvStyle.muted).apply {visibility=View.GONE;minimumHeight=activity.dp(32);accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE}
    private inner class Screen(val kind:String,val root:View,val query:VideoQuery=base,val label:String="Video",val item:VideoItem?=null) {
        var load:Job?=null
        var watchLoad:Job?=null
        var selection:TitleSelection?=null
        var refresh:()->Unit={}
        var dispose:()->Unit={}
        var save:(Bundle)->Unit={}
        var focus:View?=null
        var restore:()->Unit={}
        var historyChanged:()->Unit={}
        var onHide:()->Unit={}
        var onShow:()->Unit={}
        var interceptBack:()->Boolean={false}
        var firstResult:()->Unit={}
        var cancelSearch:()->Unit={}
    }
    init {
        saved?.getBundle("video_grid_memory")?.let {memory->memory.keySet().take(12).forEach {key->memory.getBundle(key)?.let {gridMemory[key]=it}}}
        header.addView(backButton,LinearLayout.LayoutParams(if(mobile)activity.dp(48) else -2,activity.dp(if(mobile)48 else 42)))
        if(mobile)header.addView(title,LinearLayout.LayoutParams(0,-2,1f))
        else header.addView(tabs,LinearLayout.LayoutParams(0,activity.dp(44),1f))
        header.addView(catalogButton,LinearLayout.LayoutParams(-2,activity.dp(if(mobile)48 else 42)))
        if(mobile)catalogButton.setPadding(activity.dp(6),0,activity.dp(6),0)
        header.addView(searchButton,LinearLayout.LayoutParams(-2,activity.dp(if(mobile)48 else 42)))
        header.addView(orderButton,LinearLayout.LayoutParams(-2,activity.dp(if(mobile)48 else 42)).apply {if(!mobile)marginStart=activity.dp(6)})
        if(mobile)listOf(orderButton,searchButton,filterButton).forEach {
            it.setPadding(activity.dp(7),0,activity.dp(7),0)
            it.minimumWidth=activity.dp(48)
        }
        header.addView(filterButton,LinearLayout.LayoutParams(-2,activity.dp(if(mobile)48 else 42)).apply {if(!mobile)marginStart=activity.dp(6)})
        view.addView(header,LinearLayout.LayoutParams(-1,-2))
        if(!mobile)view.addView(title,LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(6);bottomMargin=activity.dp(5)})
        if(mobile)header.addView(search,2,LinearLayout.LayoutParams(0,activity.dp(48),1f))
        else view.addView(search,LinearLayout.LayoutParams(-1,activity.dp(48)).apply {topMargin=activity.dp(6)})
        view.addView(searchToolsScroll,LinearLayout.LayoutParams(-1,activity.dp(if(mobile)48 else 38)))
        val controls=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL}
        controls.addView(button("Raccolte"){
            filtersOpen=false;navigation();collectionsMenu()
        })
        controls.addView(button("Anno e altri filtri"){
            menus.filters(commitSearch(),repository,::applyQuery)
        }.apply {tag="video_advanced_filters"})
        controls.addView(genreButton);controls.addView(sourceButton)
        controls.addView(button("Salva raccolta"){saveCollection()})
        controls.addView(button("Profili"){profileMenu()})
        controls.addView(button("Azzera filtri"){applyQuery(filteredQuery().allVideos())})
        filters.addView(HorizontalScrollView(activity).apply {isHorizontalScrollBarEnabled=false;addView(controls)},LinearLayout.LayoutParams(-1,activity.dp(48)))
        view.addView(filters)
        val categories=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL;clipChildren=false;clipToPadding=false}
        fun category(label:String,action:()->Unit){
            val control=button(label,action).apply {
                val pad=activity.dp(if(mobile)6 else 12)
                setPadding(pad,0,pad,0)
                if(label==ALL_CATEGORIES)maxWidth=activity.dp(240)
            }
            categoryButtons[label]=control
            if(mobile)categories.addView(control)
            else categories.addView(control,LinearLayout.LayoutParams(-2,activity.dp(37)).apply {marginEnd=activity.dp(5)})
        }
        fun selectType(type:VodKind?) {
            val current=filteredQuery()
            val next=current.changeType(type)
            applyQuery(if(type==null && !next.isScoped && next.text.isEmpty())next.copy(order=VideoOrder.PLAYLIST)
                else VideoRules.preferred(prefs,if(current.kind==type || current.text.isNotBlank())next else next.copy(order=VideoOrder.PLAYLIST)))
        }
        // Keep the search, order and filter buttons on screen even on a narrow phone.
        categories.addView(gridServices,LinearLayout.LayoutParams(-2,activity.dp(if(mobile)48 else 37)))
        category("Tutti"){selectType(null)}
        category("Film"){selectType(VodKind.MOVIE)}
        category("Serie"){selectType(VodKind.EPISODE)}
        if(mobile)category(ALL_CATEGORIES){chooseGroup()}
        category("La mia lista"){applyQuery(VideoRules.preferred(prefs,filteredQuery().toggleSaved()))}
        if(!mobile)category(ALL_CATEGORIES){chooseGroup()}
        category(ARRIVALS_LABEL,::showArrivals)
        tabs.addView(categories)
        if(mobile)view.addView(tabs,LinearLayout.LayoutParams(-1,activity.dp(48)))
        view.addView(summary,LinearLayout.LayoutParams(-1,activity.dp(if(mobile)48 else 38)));view.addView(status)
        view.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        view.addOnLayoutChangeListener {_,_,_,_,_,_,_,_,_->val next=mobile && activity.resources.configuration.screenHeightDp<480;if(compact!=next){compact=next;navigation()}}
        binding=true;search.setText(base.text);binding=false;labels()
        home(saved=saved?.getBundle("video_home"))
        work.launch {
            @Suppress("DEPRECATION") val routes=saved?.getParcelableArrayList<Bundle>("video_routes").orEmpty()
            if (repository.videoSources.value.isEmpty() && routes.none { it.getString("kind")=="online" } ||
                routes.isEmpty() && saved?.getBoolean("video_personal_home") != true) showUnified()
            var legacyEpisodes=-1
            for((index,route) in routes.withIndex()) {
                if(index==legacyEpisodes)continue
                if(route.getString("kind")=="online")showUnified(route)
                else if(route.getString("kind")=="grid")grid(readQuery(route),route.getString("label","Video"),saved=route)
                else if(route.getString("kind")=="detail" && route.containsKey("selected_edition")) {
                    if(!profiles.active.value.kids && saved?.getString("video_profile")==profiles.active.value.id) {
                        val selection=TitleSelection.restore(route,repository,services)
                        if(selection!=null)details(selection.display(),route,selection)
                    }
                }
                else if(route.getString("kind")=="detail") {
                    val showHidden=currentQuery().hiddenOnly
                    val item=repository.videos(VideoQuery(source=route.getString("source"),id=route.getString("id"),collapseSeries=false,limit=1,includeHidden=showHidden)).rows.firstOrNull()
                    if(item!=null) {
                        val key=route.getString("series").orEmpty()
                        val restored=if(key.isNotEmpty())repository.videos(VideoQuery(source=item.source,series=key,limit=1,includeHidden=showHidden)).rows.firstOrNull() ?: item else item
                        val oldSeriesRoute=routes.getOrNull(index+1)?.takeIf {next->
                            !mobile && restored.isSeries && next.getString("kind")=="grid" &&
                                readQuery(next).let {it.series==restored.series && it.source==restored.source}
                        }
                        val detailState=if(oldSeriesRoute!=null){
                            legacyEpisodes=index+1
                            Bundle(route).apply {putBundle("video_inline_episodes",Bundle(oldSeriesRoute).apply {
                                readQuery(oldSeriesRoute).season?.let {putInt("season",it)}
                                putBoolean("list_focus",true)
                            })}
                        } else route
                        details(restored,detailState)
                    }
                }
            }
        }
        work.launch {repository.videoCatalogVersion.drop(1).collect {
            if(!repository.hasVideoDestination(activity)){host.close();return@collect}
            if(repository.videoSources.value.isEmpty()) {
                if(screens.any { !it.selection?.personal.isNullOrEmpty() } ||
                    screens.lastOrNull()?.kind!="online" && screens.lastOrNull()?.selection?.service==null) {
                    base=VideoQuery(details=false)
                    home(reset=true)
                    showUnified()
                }
                return@collect
            }
            if(screens.any { it.selection?.personal?.any { row -> row.source !in repository.videoSources.value } == true ||
                it.query.source!=null && it.query.source !in repository.videoSources.value }){
                base=VideoQuery(details=false);home(reset=true);showUnified()
            }
            else if(host.isOpen)refresh()
        }}
        work.launch {
            combine(arrivalsSource, repository.videoCatalogVersion, profiles.active) { source, version, _ -> source to version }
                .collectLatest { (source, version) ->
                    if (arrivalsSource.value != source || repository.videoCatalogVersion.value != version) return@collectLatest
                    val query = arrivalsQuery(source)
                    val cached = repository.cachedVideos(query, preview = true)
                    hasArrivals = cached?.rows?.isNotEmpty() == true
                    updateCategoryVisibility()
                    if (cached != null) return@collectLatest
                    // The home loader normally reads this same shelf. Reuse its result when available.
                    if(screens.lastOrNull()?.kind=="home")delay(250)
                    val page = try {
                        repository.cachedVideos(query, preview = true) ?: repository.videoPreview(query)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        return@collectLatest
                    }
                    if (arrivalsSource.value == source && repository.videoCatalogVersion.value == version) {
                        hasArrivals = page.rows.isNotEmpty()
                        updateCategoryVisibility()
                    }
                }
        }
        work.launch {services.enabled.collect { enabled ->
            if(!repository.hasVideoDestination(activity)) {
                if(host.isOpen || host.parked)host.close()
            } else if(screens.any { it.selection?.online?.sources?.any { service -> service !in enabled }==true }) {
                menus.close()
                personalHome()
                showUnified()
            } else if(enabled.isEmpty() && screens.lastOrNull()?.kind=="online" && repository.videoSources.value.isNotEmpty()) {
                personalHome()
            } else adjustVideoHeader()
        }}
        work.launch {repository.videoFavoritesVersion.drop(1).collect {if(host.isOpen)refresh()}}
        work.launch {RakutenProgress.get(activity).version.drop(1).debounce(350).collect {
            if(host.isOpen && screens.lastOrNull()?.selection?.service==OnlineSource.RAKUTEN)
                screens.last().refresh()
        }}
        work.launch {history.version.drop(1).debounce(350).collect {if(host.isOpen)screens.lastOrNull()?.historyChanged?.invoke()}}
        work.launch {
            var lastMessage=""
            repository.videoProgress.collect {progress->
                if(progress==null) {
                    if(lastMessage.isNotEmpty() && status.text==lastMessage)message("")
                    lastMessage=""
                }else if(host.isOpen && screens.lastOrNull()?.kind !in setOf("detail","online")) {
                    val name=progress.name.take(36)
                    lastMessage=if(progress.processed>=progress.total)"Organizzo serie e categorie · $name"
                        else "Preparo i video… ${progress.processed} / ${progress.total} · $name"
                    message(lastMessage)
                }
            }
        }
    }
    private fun button(label:String,action:()->Unit)=CatalogPanelStyle.button(activity,mobile,label,action)
    private fun toggleSearch() {
        if(search.visibility==View.VISIBLE)closeSearch() else editSearch()
    }
    private fun queueSearch() {
        val length=search.text.trim().length
        if(length>0)searchToolsScroll.visibility=View.GONE
        searchJob=work.launch {
            // Short fragments can match most of a large library. Wait for the next key.
            delay(when(length){0->60L;1,2->280L;else->160L})
            applyQuery(filteredQuery())
        }
    }
    private fun searchDown() {
        if(search.text.isNotBlank())return submitSearch()
        hideKeyboard()
        commitSearch()
        if(searchToolsScroll.isShown)searchTools.getChildAt(0)?.requestFocus()
        else screens.lastOrNull()?.firstResult?.invoke()
    }
    private var voiceProfile:String?=null
    private fun speak() {
        hideKeyboard()
        try {
            val launcher=voiceLauncher ?: activity.activityResultRegistry.register("vod_voice",
                androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {result->
                if(disposed || !host.isOpen || !search.isShown || voiceProfile!=profiles.active.value.id ||
                    result.resultCode!=android.app.Activity.RESULT_OK)return@register
                val value=result.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()?.trim()?.takeIf {it.isNotBlank()} ?: return@register
                syncSearch(value.take(300));submitSearch()
            }.also {voiceLauncher=it}
            voiceProfile=profiles.active.value.id
            launcher.launch(android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT,"Cerca un film, una serie o una persona"))
        } catch(_:android.content.ActivityNotFoundException){menus.toast("Ricerca vocale non disponibile. Usa la tastiera.")}
        catch(_:SecurityException){menus.toast("Ricerca vocale non autorizzata sul dispositivo.")}
    }
    private fun searchActions() {
        searchTools.removeAllViews()
        searchToolsScroll.scrollTo(0,0)
        fun action(label:String,key:String,click:()->Unit) {
            searchTools.addView(button(label,click).apply {
                tag=key;maxWidth=activity.dp(224)
                if(key=="video_recent_search")contentDescription="Ricerca recente, $label"
            },LinearLayout.LayoutParams(-2,activity.dp(if(mobile)48 else 38)))
        }
        action("Voce","video_voice_search",::speak)
        action("Cast e regia","video_cast_search") {
            hideKeyboard()
            menus.prompt("Cast e regia","Nome della persona",search.text.toString(),"Cerca") {name->
                val q=filteredQuery().copy(text="",person=name,personId=null)
                search.visibility=View.GONE;hideKeyboard();applyQuery(q)
            }
        }
        val history=VideoRules.history(prefs)
        history.forEach {value->action(value,"video_recent_search"){syncSearch(value);submitSearch()}}
        if(history.isNotEmpty())action("Cancella cronologia","video_clear_search_history"){
            VideoRules.clearHistory(prefs);searchActions()
            if(!mobile)search.requestFocus()
        }
    }
    private fun editSearch() {
        filtersOpen=false;filters.visibility=View.GONE
        searchActions()
        search.visibility=View.VISIBLE
        search.requestFocus()
        search.setSelection(search.length())
        labels()
        if(mobile)search.post {
            if(search.hasFocus() && search.isShown)
                (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .showSoftInput(search,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }
    private fun closeSearch() {
        if(searchJob?.isActive==true)applyQuery(filteredQuery())
        search.visibility=View.GONE
        hideKeyboard()
        labels()
    }
    private fun submitSearch() {
        hideKeyboard()
        val raw=commitSearch()
        if(raw.text.isBlank())return
        VideoRules.remember(prefs,raw.text)
        searchActions()
        screens.lastOrNull()?.firstResult?.invoke()
    }
    // A selector opened during the typing delay must operate on the visible text, even if dismissed.
    private fun commitSearch() = filteredQuery().also { query ->
        if(searchJob?.isActive==true || query!=currentQuery())applyQuery(query)
    }
    private fun syncSearch(text:String) {
        if(search.text.toString().trim()==text)return
        binding=true
        search.setText(text)
        search.setSelection(search.length())
        binding=false
    }
    private fun hideKeyboard(){(activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(view.windowToken,0)}
    private fun selectors()=PersonalCatalogPanels(activity,scope,host)
    private fun message(value:String,error:Boolean=false) {
        status.text=value;status.visibility=if(value.isBlank())View.GONE else View.VISIBLE
        status.isClickable=error;status.isFocusable=error;status.setOnClickListener {refresh()}
    }
    private fun labels() {
        val q=currentQuery()
        val category=categoryButtons[ALL_CATEGORIES]
        val group=q.group?.let { videoGroupLabel(q) }
        category?.text=group ?: if(mobile)"Categorie" else ALL_CATEGORIES
        category?.contentDescription=group?.let {"Cambia categoria, $it"} ?: ALL_CATEGORIES
        sourceButton.text=sourceName(q.source)
        sourceButton.contentDescription="Lista dei video: ${sourceButton.text}"
        genreButton.text=q.genre ?: "Generi"
        genreButton.contentDescription="Genere: ${genreButton.text}"
        orderButton.contentDescription="Ordina · "+q.order.label(q)
        val editing=search.visibility==View.VISIBLE
        searchToolsScroll.visibility=if(editing && search.text.isBlank() && !filtersOpen)View.VISIBLE else View.GONE
        activeFilters.removeAllViews()
        fun removable(label:String,description:String,remove:()->Unit) {
            val control=button(label,remove).apply {
                contentDescription=description
                val side=activity.dp(16)
                val icon=activity.getDrawable(R.drawable.ic_mobile_close)?.mutate()?.apply {
                    setBounds(0,0,side,side)
                    setTintList(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused),intArrayOf()),
                        intArrayOf(if(mobile)TvStyle.white else TvStyle.background,TvStyle.muted)))
                }
                compoundDrawablePadding=activity.dp(8)
                setCompoundDrawablesRelative(null,null,icon,null)
                maxWidth=activity.dp(300)
                setPadding(activity.dp(10),0,activity.dp(10),0)
            }
            activeFilters.addView(control,LinearLayout.LayoutParams(-2,-1))
        }
        q.source?.let {removable(sourceName(it),"Rimuovi lista ${sourceName(it)}"){applyQuery(filteredQuery().copy(source=null))}}
        group?.let {removable(it,"Rimuovi categoria $it"){applyQuery(filteredQuery().withoutCategory())}}
        q.genre?.let {removable(it,"Rimuovi genere $it"){applyQuery(filteredQuery().copy(genre=null))}}
        if(q.order!=VideoOrder.PLAYLIST)removable(q.order.label(q),"Ripristina ordinamento"){
            val next=filteredQuery().copy(order=VideoOrder.PLAYLIST);VideoRules.rememberOrder(prefs,next);applyQuery(next)
        }
        fun chip(value:String?,clear:VideoQuery.()->VideoQuery) {
            if(value!=null)removable(value,"Rimuovi $value"){applyQuery(filteredQuery().clear())}
        }
        chip(q.periodLabel()){copy(yearFrom=null,yearTo=null,unknownYear=false)}
        chip(q.durationLabel()){copy(minMinutes=null,maxMinutes=null,maxRemainingMinutes=null)}
        chip(q.watchState?.label()){copy(watchState=null)}
        chip(q.quality){copy(quality=null)}
        chip(q.language?.uppercase()){copy(language=null)}
        chip(q.minRating?.let {"★ $it+"}){copy(minRating=null)}
        chip(q.person ?: q.personId?.let {"Persona"}){copy(person=null,personId=null)}
        chip(q.collectionId?.let {"Saga"}){copy(collectionId=null)}
        chip("Correlati".takeIf {q.tmdbIds.isNotEmpty()}){copy(tmdbIds=emptyList())}
        chip("La mia lista".takeIf {q.savedOnly || q.shelf==VideoShelf.SAVED}){toggleSaved()}
        chip("Nascosti".takeIf {q.hiddenOnly}){copy(hiddenOnly=false,includeHidden=false)}
        if(q.text.isNotBlank() && search.visibility!=View.VISIBLE)removable("Ricerca: ${q.text}","Cancella ricerca ${q.text}"){applyQuery(q.refine(""))}
        val show=activeFilters.childCount>0 && !filtersOpen && screens.lastOrNull()?.kind!="detail" && q.series==null
        // On a phone the result row carries the scope while the keyboard is present.
        summary.visibility=if(show && !(mobile && editing && q.text.isNotBlank()))View.VISIBLE else View.GONE
        summary.scrollTo(0,0)
        adjustVideoHeader()
    }
    private fun push(screen:Screen) {
        screens.lastOrNull()?.let {if(it.root.visibility==View.VISIBLE)it.focus=it.root.findFocus();it.onHide();it.load?.cancel();it.watchLoad?.cancel();it.root.visibility=View.GONE}
        screens+=screen;body.addView(screen.root,FrameLayout.LayoutParams(-1,-1));navigation()
    }
    private fun removeTop(){val old=screens.removeAt(screens.lastIndex)
        if(old.kind=="grid"){gridMemory[old.query.toString()]=Bundle().also(old.save);while(gridMemory.size>12)gridMemory.remove(gridMemory.keys.first())}
        old.load?.cancel();old.watchLoad?.cancel();old.onHide();old.dispose();body.removeView(old.root)}
    private fun updateCategoryVisibility() {
        if (!hasArrivals && categoryButtons[ARRIVALS_LABEL]?.hasFocus() == true) {
            categoryButtons[ALL_CATEGORIES]?.requestFocus()
        }
        categoryButtons[ARRIVALS_LABEL]?.visibility=if(hasArrivals)View.VISIBLE else View.GONE
    }
    private fun adjustVideoHeader() {
        val current=screens.lastOrNull() ?: return
        val personal = personalOnly() || services.enabled.value.isEmpty()
        val allowServices = !profiles.active.value.kids && search.visibility != View.VISIBLE && !filtersOpen
        catalogButton.text = if (personal) "Servizi" else "Tutti i video"
        catalogButton.visibility=if(current.kind=="home" && allowServices)View.VISIBLE else View.GONE
        gridServices.visibility=if(current.kind=="grid" && current.query.series==null && allowServices && personal)
            View.VISIBLE else View.GONE
        if(current.kind=="detail" || current.kind=="online" || current.query.series!=null)return
        val editing=search.visibility==View.VISIBLE
        val home=current.kind=="home" && !editing && !filtersOpen
        filterButton.text=if(current.kind=="home" && !editing)"Altro" else "Filtri"
        orderButton.visibility=if(home)View.GONE else View.VISIBLE
        if(mobile) {
            tabs.visibility=if(editing)View.GONE else View.VISIBLE
            title.visibility=if(compact || editing)View.GONE else View.VISIBLE
            val back=screens.size>1
            backButton.visibility=if(back)View.VISIBLE else View.GONE
            searchButton.visibility=if(back && editing)View.GONE else View.VISIBLE
            searchButton.text=if(editing)"Chiudi" else "Cerca"
            if(editing && activity.resources.configuration.screenWidthDp<400 && !filtersOpen)orderButton.visibility=View.GONE
        }
    }

    private fun navigation() {
        val current=screens.lastOrNull() ?: return
        val unified=current.kind=="online"
        header.visibility=if(unified)View.GONE else View.VISIBLE
        if(unified) {
            for(control in listOf(title,tabs,filters,summary,search,searchToolsScroll,status))control.visibility=View.GONE
            backdrop?.show(null)
            ViewCompat.setAccessibilityPaneTitle(view,"Catalogo video")
            return
        }
        title.text=if(current.kind=="home")"Video" else current.label
        val detail=current.kind=="detail" || current.query.series!=null
        backButton.visibility=if(if(mobile)screens.size>1 else detail)View.VISIBLE else View.GONE
        searchButton.visibility=if(detail)View.GONE else View.VISIBLE;filterButton.visibility=if(detail)View.GONE else View.VISIBLE
        if(mobile) {
            // In landscape keep Film/Serie directly reachable without taking a second row.
            val inline=compact && !detail
            title.visibility=if(inline)View.GONE else View.VISIBLE
            if (inline && tabs.parent!==header) {
                view.removeView(tabs)
                header.addView(tabs,2,LinearLayout.LayoutParams(0,activity.dp(48),1f))
            } else if(!inline && tabs.parent===header) {
                header.removeView(tabs)
                view.addView(tabs,view.indexOfChild(summary),LinearLayout.LayoutParams(-1,activity.dp(48)))
            }
        }
        orderButton.visibility=if(detail)View.GONE else View.VISIBLE
        tabs.visibility=if(detail)View.GONE else View.VISIBLE
        if(!detail) {
            syncSearch(current.query.text)
            if (arrivalsSource.value != current.query.source) {
                hasArrivals = false
                arrivalsSource.value = current.query.source
            }
        }
        updateCategoryVisibility()
        filters.visibility=if(!detail && filtersOpen)View.VISIBLE else View.GONE
        if(detail){search.visibility=View.GONE;searchToolsScroll.visibility=View.GONE}
        if(!mobile)title.visibility=if(!detail && current.kind=="grid" && current.query.group==null)View.VISIBLE else View.GONE
        if(!detail){
            val selected=when {
                current.query.shelf==VideoShelf.ARRIVALS->ARRIVALS_LABEL
                current.query.shelf==VideoShelf.SAVED && current.query.kind==null->"La mia lista"
                current.query.shelf==VideoShelf.CONTINUE->null
                current.query.kind==VodKind.MOVIE->"Film"
                current.query.kind==VodKind.EPISODE->"Serie"
                else->"Tutti"
            }
            categoryButtons.forEach {(label,control)->
                val active=label==selected || label==ALL_CATEGORIES && current.query.group!=null ||
                    label=="La mia lista" && (current.query.savedOnly || current.query.shelf==VideoShelf.SAVED)
                if(mobile) {
                    control.isSelected=active
                    control.background=MobileStyle.ripple(activity,active)
                    control.setTextColor(if(active)TvStyle.accent else TvStyle.white)
                } else TvStyle.setButtonSelected(control,active)
            }
        }
        backdrop?.show(when(current.kind){
            "home"->TvVideoBackdrop.Page.HOME
            "detail"->if(current.item?.isSeries==true)TvVideoBackdrop.Page.SERIES else TvVideoBackdrop.Page.FILM
            else->null
        })
        labels()
        message("");ViewCompat.setAccessibilityPaneTitle(view,title.text)
    }
    fun back():Boolean {
        hideKeyboard()
        if(search.visibility==View.VISIBLE){closeSearch();searchButton.requestFocus();return true}
        if(filtersOpen && filters.isShown){filtersOpen=false;navigation();filterButton.requestFocus();return true}
        if(screens.lastOrNull()?.interceptBack?.invoke()==true)return true
        if(screens.lastOrNull()?.kind=="online")return false
        if(screens.size<=1)return false
        removeTop();val previous=screens.last();previous.root.visibility=View.VISIBLE;navigation();previous.restore();previous.onShow();previous.refresh()
        previous.root.post {previous.focus?.takeIf {it.isShown}?.requestFocus()};return true
    }
    fun refresh(){if(!disposed)screens.lastOrNull()?.let {it.onShow();it.refresh()}}
    private var savingVideo:Job?=null
    private fun saveFromPreview(item:VideoItem) {
        if(savingVideo?.isActive==true)return
        val profile=profiles.selection
        savingVideo=work.launch {
            try {
                if(item.isSeries)repository.toggleSavedSeries(item)
                else {
                    val channel=repository.channel(item.id,item.source) ?: error("Video assente")
                    if(profiles.selection==profile && host.isOpen)toggleFavorite(channel)
                }
            }catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){menus.toast("Impossibile aggiornare la tua lista. Riprova.")}
        }
    }

    private fun quickOptions(item:VideoItem) {
        val options=linkedMapOf<String,()->Unit>("Dettagli" to {details(item)})
        if(!item.isSeries && item.resume>0) {
            options["Riprendi da ${videoTime(item.resume)}"]={play(item,false)}
            options["Dall’inizio"]={play(item,true)}
            options[if(item.hiddenFromContinue)"Mostra in Continua a guardare" else "Rimuovi da Continua a guardare"]={
                work.launch {
                    try {repository.setContinueHidden(item,!item.hiddenFromContinue)}
                    catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){menus.toast("Impossibile aggiornare Continua a guardare.")}
                }
                Unit
            }
        }
        options[item.savePresentation(false).description]={saveFromPreview(item)}
        menus.choices(item.displayTitle,options.keys.toList()){options.values.elementAt(it).invoke()}
    }

    private fun personalOnly() = repository.videoSources.value.isNotEmpty() &&
        VideoRules.services(prefs) == setOf(VideoRules.PERSONAL)

    private fun pickPersonalServices() {
        if (profiles.active.value.kids) return
        if (services.enabled.value.isEmpty()) {
            OnlineServices.show(activity, beforeTrailer)
            return
        }
        if (!personalOnly()) return
        val visit = profiles.selection
        val screen = screens.lastOrNull() ?: return
        fun current() = !disposed && screen === screens.lastOrNull() && profiles.selection == visit &&
            !profiles.active.value.kids && personalOnly()
        val options = OnlineSource.entries.filter(services::active).associateTo(linkedMapOf()) { it.name to it.label }
        options[VideoRules.PERSONAL] = "Le mie liste"
        menus.services(options, setOf(VideoRules.PERSONAL), manage = {
            if (current()) OnlineServices.show(activity, beforeTrailer)
        }) { picked ->
            if (!current() || services.enabled.value.isEmpty()) return@services
            VideoRules.setServices(prefs, picked)
            if (personalOnly()) return@services
            val tab = when (screen.query.kind) {
                VodKind.MOVIE -> "MOVIE"
                VodKind.EPISODE -> "TV"
                else -> "ALL"
            }
            while (screens.size > 1) removeTop()
            showUnified(Bundle().apply { putString("online_tab", tab) })
        }
    }

    private fun personalHome(kind: VodKind? = null) {
        while(screens.size>1)removeTop()
        val previous=screens.firstOrNull() ?: return
        if (kind != null) {
            val next = VideoRules.preferred(prefs, base.changeType(kind))
            grid(next, queryLabel(next))
            return
        }
        previous.root.visibility=View.VISIBLE
        navigation()
        previous.onShow()
        previous.refresh()
        previous.root.post { if(!mobile && previous.root.isShown)catalogButton.takeIf {it.isShown}?.requestFocus()
            ?: categoryButtons["Tutti"]?.requestFocus() }
    }

    private fun showUnified(saved:Bundle?=null) {
        if(disposed || screens.lastOrNull()?.kind=="online")return
        if(repository.videoSources.value.isNotEmpty() && (services.enabled.value.isEmpty() || profiles.active.value.kids || personalOnly()))return
        searchJob?.cancel()
        filtersOpen=false
        hideKeyboard()
        val panel=UnifiedVideoPanel(activity,work,mobile,repository,artwork,saved,beforeTrailer,
            ::personalHome,::profileMenu,::openTitle,catalog,::saveFromPreview)
        val screen=Screen("online",panel.view,VideoQuery(details=false))
        screen.interceptBack=panel::back
        screen.dispose=panel::close
        screen.save=panel::save
        screen.refresh=panel::refresh
        screen.historyChanged=panel::refresh
        screen.onHide=panel::pause
        screen.onShow=panel::resume
        push(screen)
        panel.resume()
    }

    private fun home(reset:Boolean=false,saved:Bundle?=null) {
        if(disposed)return
        while(screens.size>1)removeTop()
        if(screens.isNotEmpty() && !reset){screens.first().onShow();screens.first().refresh();return}
        while(screens.isNotEmpty())removeTop()
        val list=RecyclerView(activity).apply {
            tag="video_home";layoutManager=LinearLayoutManager(activity);itemAnimator=null
            clipChildren=false;clipToPadding=false
            // The TV shell already provides the bottom safe area.
            setPadding(0,0,0,activity.dp(if(mobile)16 else 6))
        }
        var focusedKey=saved?.getString("focus_key")
        var featured:VideoItem?=null
        fun playFeatured() {
            val item=featured ?: return
            if(!item.isSeries)play(item,false)
            else work.launch {
                val target=try {repository.seriesPlaybackTarget(item)}catch(e:CancellationException){throw e}
                    catch(_:Exception){null}
                if(featured==item && list.isShown) {
                    if(target==null)details(item) else play(target,false)
                }
            }
        }
        fun saveFeatured(){featured?.let(::saveFromPreview)}
        val hero=if(mobile)null else TvVideoHero(activity,::playFeatured,::saveFeatured){featured?.let {details(it)}}
        val phoneHero=if(!mobile)null else PhoneVideoHero(activity,::playFeatured,::saveFeatured){featured?.let {details(it)}}
        var hiddenRows=VideoRules.hidden(prefs)
        var order=VideoRules.layout(prefs)
        var shortcuts:List<VideoCategory> = emptyList()
        var spotlightVisible=true
        var featuredSignature:String?=null
        var featuredJob:Job?=null
        var offerEntryFocus=hero!=null && focusedKey==null && (saved?.getInt("anchor_position") ?: 0)==0
        // New rows can arrive above RecyclerView's current anchor while Android is rotating.
        // Keep the spotlight at the top until the viewer actually starts browsing.
        var keepFirst=mobile && (saved==null || saved.getString("anchor_key")=="featured" && saved.getInt("anchor_top")==0)
        fun alignFirst() {
            if(!keepFirst || !list.isShown || list.adapter?.itemCount==0)return
            val manager=list.layoutManager as LinearLayoutManager
            val header=manager.findViewByPosition(0)
            if(header==null || manager.getDecoratedTop(header)!=list.paddingTop)
                manager.scrollToPositionWithOffset(0,0)
        }
        if(mobile) {
            // Rotation remeasures the nested rows more than once. A layout-driven settle is not
            // a swipe. Reconcile the top after RecyclerView has consumed its pending adapter updates.
            list.addOnLayoutChangeListener {_,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom->
                if(keepFirst && (right-left!=oldRight-oldLeft || bottom-top!=oldBottom-oldTop))
                    list.postOnAnimation {
                        if(keepFirst && list.isShown) {
                            list.stopScroll()
                            alignFirst()
                        }
                    }
            }
            list.setOnGenericMotionListener {_,_->keepFirst=false;false}
        }
        lateinit var screen:Screen
        lateinit var adapter:VideoShelfAdapter
        val pending=mutableMapOf<String,Job>()
        var rawRows:List<VideoShelfRow> = emptyList()
        var catalogVersion=repository.videoCatalogVersion.value
        var loadedKey:Any?=null;var restored=saved==null;var seenHistory=history.version.value
        fun key():Any=listOf(repository.videoCacheKey(base),repository.videoFavoritesVersion.value,groupOrder.priority(),layoutVersion)
        fun highlight(item:VideoItem,immediate:Boolean=false) {
            if(hero==null && phoneHero==null)return
            if(screen!==screens.lastOrNull())return
            val previous=featured
            featured=item
            if(!spotlightVisible)return
            val target=if(mobile)activity.resources.displayMetrics.widthPixels.coerceIn(480,1080) else activity.dp(700)
            val signature=artwork.bindingKey(item,true,target)
            if(featuredSignature==signature) {
                if(previous!=item){hero?.bindActions(item);phoneHero?.bindActions(item)}
                return
            }
            val first=featuredSignature==null
            featuredSignature=signature
            featuredJob?.cancel()
            // The Details action and displayed title always describe the same selection.
            hero?.bind(item,metadata(item),item.description)
            phoneHero?.bind(item,metadata(item))
            phoneHero?.artwork(null)
            featuredJob=work.launch {
                if(!immediate && !first)delay(185)
                val detail=try {if(item.detailsLoaded)item else repository.videoDetails(item) ?: item}
                    catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){item}
                val cached=if(online.enabled && online.configured)try {repository.videoLookup(detail)?.let {online.cached(it)}}
                    catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){null} else null
                if(featuredSignature==signature && screen===screens.lastOrNull()){
                    hero?.bind(item,metadata(detail,cached),detail.description.ifBlank {cached?.overview.orEmpty()})
                    phoneHero?.bind(item,metadata(detail,cached))
                    if(backdrop!=null || phoneHero!=null)loadBackdrop(detail,target) { bitmap->
                        if(featuredSignature==signature && screen===screens.lastOrNull()) {
                            backdrop?.artwork(bitmap,true)
                            phoneHero?.artwork(bitmap)
                        }
                    }
                }
            }
        }
        fun publishRows(input:List<VideoShelfRow>,complete:Boolean=false) {
            rawRows=input
            val rows=arrangeVideoRows(input,order,hiddenRows).toMutableList()
            val candidate=videoSpotlight(rows)
                ?.takeIf {complete || rows.any {row->!row.wide && row.page.rows.isNotEmpty()}}
            val selected=featured
            if(candidate!=null) {
                // In-flight requests must not rotate the title or change the action under a finger.
                val match=selected?.let {old->rows.firstNotNullOfOrNull {row->row.page.rows.find {it.key==old.key}}}
                when {
                    match!=null->highlight(match,immediate=true)
                    selected==null || complete->highlight(candidate,immediate=true)
                }
                if(offerEntryFocus) {
                    // Host pushes the panel after the first synchronous cache hit.
                    list.doOnNextLayout {
                        list.post {
                            val focus=activity.currentFocus
                            if(offerEntryFocus && !filtersOpen && !search.isShown && screen===screens.lastOrNull() &&
                                hero?.watch?.isShown==true && (focus==null || focus===categoryButtons["Tutti"] || focus.tag=="Video"))
                                hero.watch.requestFocus()
                            offerEntryFocus=false
                        }
                    }
                }
            }else if(complete && featured!=null){
                featured=null;featuredSignature=null;featuredJob?.cancel()
                backdrop?.artwork(null,true)
            }
            if(shortcuts.isNotEmpty() && rows.isNotEmpty() && "browse" !in hiddenRows){
                rows.add(browsePosition(rows,order),VideoShelfRow("browse",BROWSE_LABEL,base,VideoPage(emptyList(),0),shortcuts=shortcuts))
            }
            adapter.featuredReady=featured!=null
            adapter.submit(rows)
            if(keepFirst)list.doOnNextLayout {if(keepFirst)list.post {alignFirst()}}
        }
        fun fetch(row:VideoShelfRow) {
            if(screen!==screens.lastOrNull() || pending[row.key]?.isActive==true)return
            pending[row.key]=work.launch {
                yield()
                try {
                    val page=repository.videoPreview(row.query)
                    if(screen===screens.lastOrNull()) {
                        val next=rawRows.toMutableList();val index=next.indexOfFirst {it.key==row.key && it.query==row.query}
                        if(index>=0){if(page.rows.isEmpty())next.removeAt(index) else next[index]=row.copy(page=page,loading=false);publishRows(next)}
                    }
                }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){
                    if(screen===screens.lastOrNull()){
                        publishRows(rawRows.filterNot {it.key==row.key && it.loading})
                        loadedKey=null
                    }
                }
            }
        }
        adapter=VideoShelfAdapter(activity,mobile,artwork,{item,row->
            restored=true;focusedKey=item.key
            if(!mobile && row.wide && !item.isSeries) {
                adapter.restoreFocusKey=item.key
                adapter.restoreFocusShelf=row.key
                play(item,false)
            } else details(item)
        },{row->restored=true;row.query.group?.let(groupOrder::visit);grid(if(row.key in setOf("movies","series","saved","continue"))VideoRules.preferred(prefs,row.query) else row.query,row.title)},{item->focusedKey=item.key;highlight(item)},::fetch,
            interact={restored=true;offerEntryFocus=false},featured=hero ?: phoneHero,
            resume={item->focusedKey=item.key;play(item,false)},options=::quickOptions,
            browse={category->if(category==null)chooseGroup(genres=true) else {
                groupOrder.visit(category.name)
                applyQuery(VideoRules.preferred(prefs,base.inCategory(category)))
            }})
        if(!mobile)adapter.restoreFocusKey=focusedKey
        adapter.restore(saved);list.adapter=adapter
        screen=Screen("home",list);push(screen)
        fun restoreScroll(complete:Boolean=false) {
            if(restored || screen!==screens.lastOrNull())return
            val manager=list.layoutManager as LinearLayoutManager
            val key=saved?.getString("anchor_key")
            val position=adapter.positionOfKey(key)
            if(position>=0 || complete && saved?.containsKey("anchor_position")==true && adapter.itemCount>0) {
                restored=true;manager.scrollToPositionWithOffset(if(position>=0)position else saved!!.getInt("anchor_position").coerceIn(0,adapter.itemCount-1),saved?.getInt("anchor_top") ?: 0)
            } else if(complete) {
                @Suppress("DEPRECATION") val state=saved?.getParcelable<android.os.Parcelable>("scroll")
                restored=true;manager.onRestoreInstanceState(state)
            }
        }
        list.addOnScrollListener(object:RecyclerView.OnScrollListener(){
            override fun onScrolled(view:RecyclerView,dx:Int,dy:Int){
                if(dy!=0)restored=true
                if(screen===screens.lastOrNull()){
                    val manager=list.layoutManager as LinearLayoutManager
                    val header=if(adapter.hasFeatured)manager.findViewByPosition(0) else null
                    val fraction=if(header!=null && header.height>0)
                        (header.bottom.toFloat()/header.height).coerceIn(0f,1f)
                        else if(manager.findFirstVisibleItemPosition()>0)0f else 1f
                    backdrop?.homeVisibility(fraction)
                    if(spotlightVisible!=(fraction>0f)){
                        spotlightVisible=fraction>0f
                        if(!spotlightVisible) {
                            featuredJob?.cancel()
                            featuredSignature=null
                            phoneHero?.artwork(null)
                            backdrop?.artwork(null,false)
                        }else featured?.let {highlight(it,immediate=true)}
                    }
                }
            }
            override fun onScrollStateChanged(view:RecyclerView,state:Int){if(state==RecyclerView.SCROLL_STATE_DRAGGING){restored=true;keepFirst=false}}
        })
        list.addOnItemTouchListener(object:RecyclerView.SimpleOnItemTouchListener(){
            override fun onInterceptTouchEvent(view:RecyclerView,event:android.view.MotionEvent):Boolean {
                if(event.actionMasked==android.view.MotionEvent.ACTION_DOWN){restored=true;keepFirst=false}
                return false
            }
        })
        screen.save={out->
            val manager=list.layoutManager as LinearLayoutManager;val position=manager.findFirstVisibleItemPosition().coerceAtLeast(0)
            out.putParcelable("scroll",manager.onSaveInstanceState());out.putString("focus_key",focusedKey)
            out.putString("anchor_key",adapter.keyAt(position));out.putInt("anchor_position",position)
            out.putInt("anchor_top",manager.findViewByPosition(position)?.let {manager.getDecoratedTop(it)-list.paddingTop} ?: 0)
            adapter.save(list,out)
        }
        screen.restore={restoreScroll();if(!mobile){adapter.restoreFocusKey=focusedKey.takeUnless {screen.focus?.isShown==true};adapter.restoreFocusShelf=adapter.focusedShelf}}
        screen.onHide={pending.values.forEach(Job::cancel);featuredJob?.cancel();featuredSignature=null;adapter.pause(list)}
        screen.onShow={adapter.resume(list);featured?.let {highlight(it,immediate=true)}}
        screen.dispose={pending.values.forEach(Job::cancel);list.adapter=null}
        screen.historyChanged={
            // Re-evaluate only history-dependent rules. Cached static shelves are restored together.
            loadedKey=null
            screen.refresh()
        }
        screen.refresh=refresh@ {
            val epoch=key()
            if(loadedKey==epoch) {if(seenHistory!=history.version.value)screen.historyChanged();screen.onShow();return@refresh}
            screen.load?.cancel()
            pending.values.forEach(Job::cancel);pending.clear()
            if(catalogVersion!=repository.videoCatalogVersion.value) {
                catalogVersion=repository.videoCatalogVersion.value
                screen.watchLoad?.cancel()
                pending.values.forEach(Job::cancel)
                pending.clear()
                shortcuts=emptyList()
                publishRows(emptyList(),complete=true)
            }
            screen.load=work.launch {
                val request=base
                hiddenRows=VideoRules.hidden(prefs)
                val preferred=VideoRules.layout(prefs)
                val rules=VideoRules.collections(prefs)
                order=preferred
                val shelves=buildList {
                    fun shelf(id:String,label:String,q:VideoQuery,wide:Boolean=false) {
                        add(VideoShelfRow(id,label,q,VideoPage(emptyList(),0,false),wide))
                    }
                    shelf("continue","Continua a guardare",request.copy(shelf=VideoShelf.CONTINUE,collapseSeries=false),true)
                    shelf("next","Prossima puntata",request.copy(shelf=VideoShelf.NEXT,collapseSeries=false),true)
                    shelf("saved","La mia lista",VideoRules.preferred(prefs,request.copy(shelf=VideoShelf.SAVED)))
                    if(request.group==null)shelf("arrivals",ARRIVALS_LABEL,arrivalsQuery().copy(text=request.text))
                    shelf("movies","Film",request.copy(kind=VodKind.MOVIE))
                    shelf("series","Serie",request.copy(kind=VodKind.EPISODE))
                    shelf("all","Dalle tue liste",request)
                }
                homeOptions=shelves.map {it.key to it.title}
                // Keep the active row and its nested RecyclerView attached during history refresh.
                // Otherwise a partial cache hit removes the selected card before it can regain focus.
                val refreshing=adapter.rows.any {it.page.rows.isNotEmpty()}
                val rows=mutableListOf<VideoShelfRow>()
                val missing=mutableListOf<VideoShelfRow>()
                fun publish(complete:Boolean=false) {
                    if(screen!==screens.lastOrNull() || key()!=epoch || refreshing && !complete)return
                    val order=shelves.map {it.key}
                    publishRows(rows.sortedBy {order.indexOf(it.key).takeIf {i->i>=0} ?: order.size},complete)
                    restoreScroll()
                }
                for(row in shelves) {
                    if(row.key in hiddenRows)continue
                    val cached=repository.cachedVideos(row.query,true)
                    if(cached==null)missing+=row
                    else if(cached.rows.isNotEmpty())rows+=row.copy(page=cached)
                }
                // Restore every valid shelf in one pass, without waiting behind uncached ones.
                if(rows.isNotEmpty()) {publish();message("")}
                else if(adapter.rows.isEmpty())message("Carico le raccolte…")
                val early=launch {
                    repository.initialVideoVersion.collectLatest {
                        if(refreshing || rows.isNotEmpty() || screen!==screens.lastOrNull() || key()!=epoch)return@collectLatest
                        val previews=mutableListOf<VideoShelfRow>()
                        repository.initialVideos(request)?.let {page->
                            val films=page.rows.all {it.kind==VodKind.MOVIE}
                            val shelf=shelves.first {it.key==if(films)"movies" else "all"}
                            if(shelf.key !in hiddenRows)previews+=shelf.copy(page=page)
                            publishRows(previews.toList())
                            if(status.text=="Carico le raccolte…")message("")
                            restoreScroll()
                        }
                        for(source in repository.readyVideoSources(request)) {
                            val query=request.copy(source=source.id)
                            val page=try {repository.videoPreview(query)}
                                catch(cancelled:CancellationException){throw cancelled}
                                catch(_:Exception){continue}
                            if(refreshing || rows.isNotEmpty() || screen!==screens.lastOrNull() || key()!=epoch)return@collectLatest
                            if(page.rows.isNotEmpty()) {
                                previews+=VideoShelfRow("source:${source.id}",source.name,query,page)
                                publishRows(previews.toList())
                                restoreScroll()
                            }
                        }
                    }
                }
                try {
                    // On a fresh entry, make one catalog page selectable without first running
                    // every optional shelf query. Publication still respects the viewer's order.
                    if(!refreshing && rows.isEmpty() && saved==null) {
                        val first=preferred.firstOrNull {key->missing.any {it.key==key}} ?: "movies"
                        val index=missing.indexOfFirst {it.key==first}
                        if(index>0)missing.add(0,missing.removeAt(index))
                    }
                    for(row in missing) {
                        val page=repository.videoPreview(row.query)
                        if(page.rows.isNotEmpty()) {
                            rows+=row.copy(page=page)
                            publish()
                            if(repository.videoProgress.value==null)message("")
                        }
                    }
                    early.cancel()
                    rows.removeAll {it.key.startsWith("group:")}
                    val available=categoryChoices(base)
                    val groups=withContext(Dispatchers.Default) {
                        groupOrder.sorted(available).asSequence().filterNot {it.name==VIDEO_ARRIVALS_GROUP || groupOrder.hidden(it.name)}.take(6).toList()
                    }
                    // Never start recommendation queries before the first interactive page.
                    val picks=if("picks" in hiddenRows) {
                        // Keep the visibility switch available without reading any personal signals.
                        VideoShelfRow("picks","Per te",request,VideoPage(emptyList(),0,false))
                    } else {
                        suspend fun preview(q:VideoQuery):List<VideoItem> = try {
                            (repository.cachedVideos(q,true) ?: repository.videoPreview(q)).rows
                        } catch(e:CancellationException){throw e} catch(_:Exception){emptyList()}
                        val current=videoSeeds(rows)
                        val seeds=if(current.isEmpty() && withContext(Dispatchers.IO) {
                            history.cachedPositions()?.values?.any {it.completed && !it.hidden}==true
                        }) {
                            videoSeeds(rows,preview(request.copy(watchState=VideoWatchState.WATCHED,
                                order=VideoOrder.LAST_WATCHED,collapseSeries=false)))
                        } else current
                        // Resolve only sampled IDs, without a count, a whole season or online metadata.
                        val samples=seeds.mapNotNull {item->
                            if(item.detailsLoaded)item
                            else preview(VideoQuery(source=item.source,id=item.id,collapseSeries=false)).firstOrNull()
                        }
                        videoPicks(request,samples,groups,groupOrder.priority(),genreOrder.priority(),genreOrder::hidden)
                    }
                    val extra=discoveryRows(request,rules,groups,picks)
                    val pinned=groups.filter {groupOrder.pinned(it.name)}.map {"group:"+it.name}
                    val standard=listOf("continue","next","saved")+rules.map {"rule:"+it.name}+pinned+
                        listOf("picks","arrivals","movies","series","released","updates","short","time","rated","unseen","again","all")
                    order=(preferred+standard).distinct()
                    shortcuts=groups
                    homeOptions=(shelves+extra).map {it.key to it.title}.toMutableList().apply {
                        if(shortcuts.isNotEmpty())add(2,"browse" to BROWSE_LABEL)
                        val ranks=order.withIndex().associate {it.value to it.index}
                        sortBy {pair->ranks[pair.first] ?: if(pair.first=="browse")ranks.getValue("next") else Int.MAX_VALUE}
                    }
                    for(row in extra) {
                        if(row.key in hiddenRows)continue
                        val cached=repository.cachedVideos(row.query,true)
                        if(cached==null)rows+=row
                        else if(cached.rows.isNotEmpty())rows+=row.copy(page=cached,loading=false)
                    }
                    if(!disposed && screen===screens.lastOrNull() && key()==epoch) {
                        publish(complete=true);loadedKey=epoch;seenHistory=history.version.value
                        message(if(rows.isEmpty())"Nessun video disponibile con questi filtri. Apri Filtri per modificare la selezione." else "")
                        restoreScroll(complete=true)
                        if(featured==null)adapter.rows.firstOrNull()?.page?.rows?.firstOrNull()?.let {highlight(it)}
                    }
                }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){if(screen===screens.lastOrNull())message("Preparazione interrotta. Premi qui per riprovare.",true)}
                finally {early.cancel()}
            }
        }
        screen.refresh()
    }
    private fun grid(input:VideoQuery,label:String,replace:Boolean=false,saved:Bundle?=null,seriesItem:VideoItem?=null,seasonPage:Pair<List<Int>,Int>?=null) {
        val query=input.copy(details=mobile && input.series!=null)
        if(disposed)return
        // Editing an expanded search replaces only its results. Preserve the original scope,
        // text, scroll and selection, including across configuration changes.
        val searching=query.text.isNotBlank() && query.series==null
        val expanded=searching && !query.isScoped && screens.lastOrNull()?.let {
            it.kind=="grid" && !it.query.isScoped && it.query.text.isNotBlank()
        }==true && screens.getOrNull(screens.lastIndex-1)?.let {it.kind=="grid" && it.query.isScoped}==true
        if(replace && (expanded || query.shelf==VideoShelf.ARRIVALS) && screens.size>1)removeTop()
        else if(replace)while(screens.size>1)removeTop()
        val root=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL;tag="video_grid"}
        val count=TvStyle.text(activity,"Carico i video…",14f,TvStyle.muted).apply {
            gravity=Gravity.CENTER_VERTICAL
            accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
            minimumHeight=activity.dp(30)
            tag="video_result_count"
        }
        val toolbar=LinearLayout(activity).apply {
            gravity=Gravity.CENTER_VERTICAL
            // Leave room around the TV pills when D-pad focus enlarges them.
            if(!mobile)setPadding(0,activity.dp(2),activity.dp(10),activity.dp(2))
        }
        val rowHeight=activity.dp(if(mobile)48 else 38)
        toolbar.addView(count,LinearLayout.LayoutParams(-2,-2))
        val origin=screens.lastOrNull()?.takeIf {
            searching && !query.isScoped && it.kind=="grid" && it.query.isScoped && it.query.text.isNotBlank()
        }
        val global=button("Cerca in tutti i video"){
            hideKeyboard()
            searchJob?.cancel()
            if(origin==null) {
                // Keep the original result set, refinements and scroll position under this search.
                val next=query.allVideos()
                grid(next,queryLabel(next))
            } else {
                removeTop()
                origin.root.visibility=View.VISIBLE
                navigation();origin.restore();origin.onShow();origin.refresh()
                if(!mobile)origin.root.post {
                    if(origin===screens.lastOrNull())origin.focus?.takeIf {it.isShown}?.requestFocus()
                }
            }
        }.apply {
            tag=if(origin==null)"video_global_search" else "video_restore_scope"
            visibility=if(searching && (query.isScoped || origin!=null))View.VISIBLE else View.GONE
            if(origin!=null)text="Torna a ${searchScopeLabel(origin.query)}"
            else if(visibility==View.VISIBLE && mobile) {
                text="In ${searchScopeLabel(query)}  ×"
                contentDescription="Cerca in tutti i video, ora in ${searchScopeLabel(query)}"
            }
        }
        val phrase=if(searching)VideoPhrase.parse(query) else null
        fun usePhrase() {
            if(phrase==null)return
            hideKeyboard()
            search.visibility=View.GONE
            syncSearch("")
            applyQuery(phrase)
        }
        val interpret=button("Usa come filtri",::usePhrase).apply {
            visibility=if(phrase==null)View.GONE else View.VISIBLE
            tag="video_interpret_search"
        }
        val suggestion=button(""){}.apply {visibility=View.GONE;tag="video_category_suggestion"}
        val correction=button(""){}.apply {visibility=View.GONE;tag="video_spelling_suggestion"}
        fun addAction(action:TextView) {
            val side=activity.dp(if(mobile)8 else 16)
            action.setPadding(side,0,side,0)
            action.maxWidth=activity.dp(if(mobile)232 else 380)
            toolbar.addView(action,LinearLayout.LayoutParams(-2,rowHeight).apply {
                marginStart=activity.dp(if(mobile)4 else 14)
            })
        }
        if(searching) {
            // A single scrollable line leaves room for the first match above the phone keyboard.
            listOf(correction,global,suggestion,interpret).forEach(::addAction)
            if(mobile)for((kind,name) in listOf(VodKind.MOVIE to "Film",VodKind.EPISODE to "Serie")) {
                if(query.kind!=kind)addAction(button(name){applyQuery(query.changeType(kind))})
            }
            if(query.text.any(Char::isLetter))addAction(button("Cast e regia"){
                hideKeyboard()
                search.visibility=View.GONE
                applyQuery(query.copy(text="",person=query.text,personId=null))
            })
        }
        root.addView(HorizontalScrollView(activity).apply {isHorizontalScrollBarEnabled=false;addView(toolbar)},LinearLayout.LayoutParams(-1,-2))
        val recovery=button(if(query.text.isBlank())"Azzera filtri" else "Modifica ricerca"){
            if(query.text.isBlank())applyQuery(query.allVideos()) else editSearch()
        }.apply {visibility=View.GONE;tag="video_search_recovery"}
        root.addView(recovery,LinearLayout.LayoutParams(-2,rowHeight))
        val actualSeries=seriesItem ?: query.series?.let {VideoItem("",query.source.orEmpty(),label,VodKind.EPISODE,series=it,seriesTitle=label)}
        var availableSeasons=seasonPage
        var seasonsVersion=seasonPage?.let {repository.videoCatalogVersion.value}
        fun chooseSeason(season:Int?) {
            if(disposed || screens.lastOrNull()?.root!==root || season==query.season)return
            removeTop();screens.last().root.visibility=View.VISIBLE
            grid(query.copy(season=season),label,seriesItem=actualSeries,seasonPage=availableSeasons.takeIf {seasonsVersion==repository.videoCatalogVersion.value})
        }
        val seasons=actualSeries?.let {series->VideoSeasonSelector(activity,mobile,::chooseSeason) {
            selectors().paged("Scegli la stagione",load={q,o->repository.videoSeasons(series,q,o)},label={VideoSeasonSelector.label(it)}) {chooseSeason(it)}
        }.also {selector->root.addView(selector,LinearLayout.LayoutParams(-1,-2));seasonPage?.let {selector.submit(it,query.season)}}}
        val episodeList=actualSeries!=null
        val list=RecyclerView(activity).apply {tag="video_grid_results";layoutManager=GridLayoutManager(activity,if(episodeList)1 else if(mobile)3 else 6);itemAnimator=null;clipChildren=false;clipToPadding=false;isFocusable=true}
        val restored=saved ?: gridMemory[query.toString()]
        var focusedKey=restored?.getString("focus_key")
        var rotationKey=if(restored?.containsKey("rotation_anchor_set")==true)restored.getString("rotation_key") else focusedKey
        var resizing=false;var viewportWidth=0;var viewportHeight=0;var resizeEpoch=0
        val posters=VideoPosterAdapter(activity,mobile,artwork,if(episodeList)92 else if(mobile)106 else 128,false,
            wide=episodeList,episodeRows=episodeList,
            choose={item->
                focusedKey=item.key;rotationKey=item.key
                if(!query.hiddenOnly && (episodeList || !mobile && query.shelf==VideoShelf.CONTINUE && item.resume>0))
                    play(item,false) else details(item)
            },
            episodeInfo=if(episodeList) {episode->focusedKey=episode.key;rotationKey=episode.key;details(episode)} else null,
            focus={item->if(!resizing){
                focusedKey=item.key;rotationKey=item.key
                if(!mobile && title.isShown && query.text.isBlank() && query.series==null) {
                    title.text=listOfNotNull(item.displayTitle,item.year?.toString(),item.genres.firstOrNull()).joinToString(" · ")
                }
            }},
            directResume=!query.hiddenOnly && query.shelf==VideoShelf.CONTINUE,
            resumeAction={item->focusedKey=item.key;rotationKey=item.key;play(item,false)},
            options=if(query.hiddenOnly)null else ::quickOptions)
        if(!mobile && !search.hasFocus())posters.restoreFocusKey=focusedKey
        val screen=Screen("grid",root,query,label,actualSeries)
        var position=restored?.getInt("position") ?: 0;var top=restored?.getInt("top") ?: 0
        var resizeAnchor=position
        var waitingForFirst=false
        var resultsReady=false
        var partialCount=false
        var firstResults=CompletableDeferred<Unit>()
        fun focusFirst() {
            if(screen!==screens.lastOrNull() || !root.isShown)return
            waitingForFirst=!resultsReady
            if(!resultsReady)return
            // Never replace a literal match (including a title like “Horror”) with filters.
            if(posters.itemCount==0 && !count.isFocusable && phrase!=null)return usePhrase()
            if(mobile)return
            if(posters.itemCount==0){
                when {
                    count.isFocusable->count.requestFocus()
                    correction.isShown->correction.requestFocus()
                    global.isShown->global.requestFocus()
                    suggestion.isShown->suggestion.requestFocus()
                    recovery.isShown->recovery.requestFocus()
                }
                return
            }
            posters.restoreFocusKey=null
            rotationKey=null
            resizeAnchor=0
            position=0
            top=0
            resizeEpoch++
            resizing=false
            (list.layoutManager as GridLayoutManager).scrollToPositionWithOffset(0,0)
            fun focus(){
                if(list.isShown && screen===screens.lastOrNull())list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
            list.doOnNextLayout { focus() }
            focus()
        }
        screen.firstResult=::focusFirst
        val catalog=ContinuousCatalog<VideoItem>(work,50,initialDelay=0) {change->list.post {
            if(screen in screens && !disposed) {
                val loadFailed = catalogError(list)
                if (screen === screens.lastOrNull() && query.shelf == VideoShelf.ARRIVALS &&
                    query.text.isBlank() && query.genre==null && posters.itemCount == 0 && !loadFailed && posters.catalog?.loading == false) {
                    base=VideoQuery(source=query.source,details=false)
                    home(reset = true)
                    return@post
                }
                if(change.sizeChanged)posters.notifyDataSetChanged() else if(change.start<posters.itemCount)posters.notifyItemRangeChanged(change.start,change.count.coerceAtMost(posters.itemCount-change.start))
                if(change.sizeChanged && posters.itemCount>0 && !(searching && resultsReady && change.start>0)){
                    val target=posters.catalog?.indexOf {it.key==rotationKey} ?: position.coerceAtMost(posters.itemCount-1)
                    (list.layoutManager as GridLayoutManager).scrollToPositionWithOffset(target,if(target==position)top else 0);position=0;top=0
                }
                // Range updates retain their positions. Reapplying an old layout state here can
                // override a newer scroll or rotation anchor while a prefetched block completes.
                count.text=when {
                    partialCount && posters.itemCount>0->"Più di 50 titoli"
                    posters.itemCount>0->"${posters.itemCount} ${if(query.series!=null)if(posters.itemCount==1)"episodio" else "episodi" else if(posters.itemCount==1)"titolo" else "titoli"}"
                    loadFailed->"Impossibile caricare i video. Premi qui per riprovare."
                    query.text.isNotBlank()->"Nessun risultato"
                    else->"Nessun video con questi filtri."
                }
                count.isFocusable=posters.itemCount==0 && loadFailed;count.isClickable=count.isFocusable
                count.minimumHeight=activity.dp(if(count.isFocusable)48 else 30)
                recovery.visibility=if(posters.itemCount==0 && !loadFailed && query.series==null)View.VISIBLE else View.GONE
                resultsReady=true
                if(!loadFailed)firstResults.complete(Unit)
                if(waitingForFirst)focusFirst()
            }
        }}
        fun compactCards(height:Int)=episodeList || mobile && (activity.resources.configuration.screenHeightDp<480 ||
            query.text.isNotBlank() && height<activity.dp(180))
        posters.catalog=catalog;list.adapter=posters
        list.addOnScrollListener(object:RecyclerView.OnScrollListener(){override fun onScrolled(v:RecyclerView,dx:Int,dy:Int){
            val manager=list.layoutManager as GridLayoutManager
            val first=manager.findFirstVisibleItemPosition().coerceAtLeast(0);val last=manager.findLastVisibleItemPosition().coerceAtLeast(first)
            // Keep the pre-rotation title while Android remeasures the old card shape.
            if(!resizing && list.width==viewportWidth && list.height==viewportHeight && posters.wide==compactCards(list.height))
                resizeAnchor=catalog.indexOf {it.key==rotationKey}?.takeIf {it in first..last} ?: first
            catalog.viewport(first,last)
        }
            override fun onScrollStateChanged(view:RecyclerView,state:Int){if(state==RecyclerView.SCROLL_STATE_DRAGGING){rotationKey=null;resizeEpoch++;resizing=false}}
        })
        list.addOnLayoutChangeListener {_,left,topEdge,right,bottom,oldLeft,oldTop,oldRight,oldBottom->
            val short=compactCards(bottom-topEdge)
            if((right-left!=oldRight-oldLeft || bottom-topEdge!=oldBottom-oldTop || posters.wide!=short) && right>left) {
                val manager=list.layoutManager as GridLayoutManager
                val anchor=catalog.indexOf {it.key==rotationKey} ?: resizeAnchor
                val epoch=++resizeEpoch;resizing=true;viewportWidth=right-left;viewportHeight=bottom-topEdge
                val available=(right-left)/activity.resources.displayMetrics.density
                val minimum=if(short)156 else if(mobile)if(activity.resources.configuration.fontScale>1.2f)138 else 112 else if(activity.resources.configuration.fontScale>1.2f)156 else 136
                val columns=if(episodeList)1 else (available/minimum).toInt().coerceIn(2,8)
                val width=if(episodeList)if(available<390)82 else 116 else (available/columns).toInt()-14
                manager.spanCount=columns;posters.width=width;posters.wide=short;posters.notifyDataSetChanged()
                list.post {
                    if(epoch==resizeEpoch && screen in screens && list.isShown)manager.scrollToPositionWithOffset(anchor,0)
                    list.postOnAnimation {if(epoch==resizeEpoch)resizing=false}
                }
            }
        }
        count.setOnClickListener {catalog.retry()};count.isFocusable=false;count.isClickable=false
        root.addView(list,LinearLayout.LayoutParams(-1,0,1f));push(screen)
        if(!mobile && search.visibility!=View.VISIBLE && host.isOpen)list.requestFocus()
        var searchExtras:Job?=null
        var extrasVersion:Any?=null
        fun updateSearchActions(){
            if(!searching || query.text.length<2)return
            val version=repository.videoCacheKey(query)
            if(extrasVersion==version && searchExtras?.isCancelled==false)return
            searchExtras?.cancel()
            extrasVersion=version
            suggestion.visibility=View.GONE
            correction.visibility=View.GONE
            searchExtras=work.launch {
                // Optional shortcuts should never hold up the first poster or the main count.
                delay(400)
                firstResults.await()
                if(posters.itemCount==0)launch {
                    try {
                        for(sample in VideoPhrase.probes(query.text)) {
                            val candidates=repository.videoSearchPreview(query.copy(text=sample,order=VideoOrder.PLAYLIST))
                            val closest=withContext(Dispatchers.Default) {
                                VideoPhrase.correction(query.text,candidates.rows.map {it.displayTitle})
                            } ?: continue
                            if(posters.itemCount!=0 || screen!==screens.lastOrNull())break
                            correction.text="Intendevi $closest?"
                            correction.visibility=View.VISIBLE
                            correction.setOnClickListener {
                                hideKeyboard()
                                syncSearch(closest);applyQuery(query.refine(closest));VideoRules.remember(prefs,closest)
                            }
                            break
                        }
                    }catch(e:CancellationException){throw e}catch(_:Exception){}
                }
                if(query.shelf!=VideoShelf.ARRIVALS)try {
                    val options=categoryChoices(query)
                    val match=withContext(Dispatchers.Default) {
                        val matches=VideoCategory.matching(query.text)
                        fun allowed(category:VideoCategory)=category.name!=query.group && !groupOrder.hidden(category.name)
                        options.firstOrNull {allowed(it) && it.label.equals(query.text,true)}
                            ?: options.firstOrNull {allowed(it) && matches(it)}
                    }
                    if(match!=null && screen===screens.lastOrNull()) {
                        suggestion.visibility=View.VISIBLE
                        suggestion.text="Apri categoria ${match.label}"
                        suggestion.setOnClickListener {
                            groupOrder.visit(match.name)
                            closeSearch()
                            applyQuery(VideoRules.preferred(prefs,query.refine("").inCategory(match)))
                        }
                    }
                }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){}
            }
        }
        screen.cancelSearch={waitingForFirst=false;searchExtras?.cancel();catalog.pause()}
        screen.onHide={screen.cancelSearch();posters.pause(list)}
        screen.onShow={catalog.resume();posters.resume(list)}
        screen.dispose={catalog.close();list.adapter=null}
        screen.save={out->val manager=list.layoutManager as GridLayoutManager;val p=manager.findFirstVisibleItemPosition().coerceAtLeast(0);out.putInt("position",p);out.putString("focus_key",focusedKey);out.putBoolean("rotation_anchor_set",true);out.putString("rotation_key",rotationKey);out.putInt("top",manager.findViewByPosition(p)?.let {manager.getDecoratedTop(it)-list.paddingTop} ?: 0)}
        screen.restore={if(!mobile)posters.restoreFocusKey=focusedKey}
        var decoration:Any?=null
        screen.refresh={
            if(actualSeries!=null && seasonsVersion!=repository.videoCatalogVersion.value && screen.load?.isActive!=true) {
                val version=repository.videoCatalogVersion.value
                screen.load=work.launch {
                    try {
                        val page=repository.videoSeasons(actualSeries)
                        if(screen===screens.lastOrNull() && !disposed){availableSeasons=page;seasonsVersion=version;seasons?.submit(page,query.season)}
                    }catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){if(screen===screens.lastOrNull())seasons?.retry {screen.refresh()}}
                }
            }
            if(catalog.size>0){val manager=list.layoutManager as GridLayoutManager;position=manager.findFirstVisibleItemPosition().coerceAtLeast(0);top=manager.findViewByPosition(position)?.let {manager.getDecoratedTop(it)-list.paddingTop} ?: 0}
            val seed=repository.cachedVideos(query.copy(offset=position/50*50,limit=50))?.let {it.rows to it.total}
            val changed=catalog.bind(query to repository.videoCacheKey(query),position,seed){offset->
                if(searching && offset==0 && catalog.size==0) {
                    // The 51st match schedules the ordinary next block with its exact count.
                    // A narrower search never needs to scan the entire library twice.
                    val page=repository.videoSearchPreview(query)
                    partialCount=page.rows.size>catalog.blockSize
                    page.rows.take(catalog.blockSize) to page.rows.size
                } else {
                    val page=repository.videos(query.copy(offset=offset,limit=catalog.blockSize))
                    partialCount=false
                    page.rows to page.total
                }
            }
            if(changed && searching) {
                resultsReady=false
                firstResults=CompletableDeferred()
                if(seed!=null)partialCount=false
            }
            updateSearchActions()
            val nextDecoration=repository.videoFavoritesVersion.value to history.version.value
            if(changed)posters.notifyDataSetChanged() else {
                catalog.resume()
                if(decoration!=nextDecoration){screen.watchLoad?.cancel();screen.watchLoad=work.launch {catalog.refreshLoaded()}}
            }
            decoration=nextDecoration
        }
        screen.historyChanged={screen.refresh()}
        screen.refresh();message("")
    }
    private fun catalogError(list:RecyclerView)=(list.adapter as? VideoPosterAdapter)?.catalog?.hasError==true
    /** All poster grids push the same full page. Only the active edition owns playback and progress. */
    internal fun openTitle(entry:VideoEntry.Card, autoplay:Boolean=false) {
        if(disposed || profiles.active.value.kids)return
        val personal=entry.personal.filter { it.source in repository.videoSources.value }
        val preferred=when {
            entry.point!=null -> OnlineSource.RAKUTEN.name
            autoplay || entry.continuing -> personal.firstOrNull { it.resume>0 }?.key
            else -> null
        }
        val selection=TitleSelection.create(entry.online,personal,services,preferred) ?: run {
            // A saved card can outlive its account session while the grid stays visible.
            entry.online?.sources?.firstOrNull { OnlineSettings.needsAccount(it) }?.let {
                menus.toast("Accedi di nuovo a ${it.label} in Servizi video.")
            }
            return
        }
        val item=selection.display()
        if(autoplay && selection.local!=null && !item.isSeries) {
            play(item,false)
            return
        }
        details(item,selection=selection.takeIf { it.online!=null || it.size>1 },autoplay=autoplay)
    }

    private fun details(item:VideoItem,saved:Bundle?=null,selection:TitleSelection?=null,autoplay:Boolean=false) {
        if(disposed)return
        val selected=selection?.service
        val remote=selection?.online?.takeIf { selected!=null }
        var nativeEdition=selection?.nativeDetails
        val visit=profiles.selection
        var editions=selection
        val showingHidden=screens.lastOrNull()?.query?.hiddenOnly==true
        val inlineSeries=item.isSeries && !showingHidden
        val tvSeries=inlineSeries && !mobile
        val compactTv=!mobile && (activity.resources.configuration.screenHeightDp<510 || activity.resources.configuration.fontScale>1.15f)
        val phoneSeries=if(inlineSeries && mobile)VideoSeriesScroll(activity).apply {isFillViewport=true} else null
        val scroll:FrameLayout?=if(tvSeries)null else phoneSeries ?: ScrollView(activity).apply {
            isFillViewport=true
            if(!mobile)isVerticalScrollBarEnabled=false
        }
        val content=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            clipChildren=false;clipToPadding=false
            setPadding(activity.dp(4),0,activity.dp(4),activity.dp(if(tvSeries)3 else 20))
        }
        val presentation=if(!mobile && !inlineSeries)LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            clipChildren=false;clipToPadding=false
            minimumHeight=activity.dp((activity.resources.configuration.screenHeightDp-127).coerceAtLeast(350))
            content.addView(this,LinearLayout.LayoutParams(-1,-2))
        }else content
        presentation.setPadding(presentation.paddingLeft,activity.dp(when {
                mobile->12
                inlineSeries->7
                compactTv->28
                else->53
            }),presentation.paddingRight,presentation.paddingBottom)
        scroll?.addView(content,FrameLayout.LayoutParams(-1,-2))
        val root=(scroll ?: content).apply {tag="video_detail"}
        var explicitEpisode=saved?.getString("detail_explicit_episode")
        val offerSeries=!item.isSeries && item.seriesId.isNotBlank() && screens.none {
            it.kind=="detail" && it.item?.source==item.source && it.item.series==item.seriesId
        }
        val screen=Screen("detail",root,label=if(item.isSeries)"Serie" else "Dettagli",item=item)
        screen.selection=selection
        push(screen)
        fun current() = !disposed && screen===screens.lastOrNull() && profiles.selection==visit
        val playback=if(remote!=null && selected!=null)OnlineVideoPlayback(activity,work,menus,catalog,
            remote,selected,{current() && host.isOpen}) { channel,restart ->
            if(current() && host.isOpen && services.authorized(channel)){
                hideKeyboard();screen.onHide();host.park();choose(channel,restart)
            }
        } else null
        var point:RakutenProgress.Entry?=null
        var playWhenReady=autoplay
        var copyJob:Job?=null
        var offerJob:Job?=null
        backdrop?.artwork(null,false)
        fun syncBackdrop() {
            if(!mobile && !inlineSeries && current()) {
                val y=scroll?.scrollY ?: 0
                backdrop?.filmScroll((y.toFloat()/activity.dp(210)).coerceIn(0f,1f))
            }
        }
        if(!mobile && !inlineSeries)scroll?.setOnScrollChangeListener { _,_,_,_,_ -> syncBackdrop() }
        syncBackdrop()
        val query=if(item.isSeries)VideoQuery(source=item.source,series=item.series,limit=1,includeHidden=showingHidden)
            else VideoQuery(source=item.source,id=item.id,collapseSeries=false,limit=1,includeHidden=showingHidden)
        var value=if(remote==null)repository.cachedVideos(query)?.rows?.firstOrNull() ?: item
            else item.copy(saved=OnlineFavorites.contains(activity,remote))
        var target=value;var targetReady=remote!=null || !item.isSeries;var stamp:Any?=null;var actionStamp:Any?=null
        var nextEpisode:VideoItem?=null;var editing=false
        var editingFocus:String?=null
        var seasons:Pair<List<Int>,Int>?=null
        var seasonStamp:Any?=null
        var targetPosition=0
        var onlineState:VideoMetadataState?=null
        var trailerPlayer:TrailerPlayerDialog?=null
        var onlineInput:VideoLookup?=null
        var onlineJob:Job?=null
        var onlineStamp:Any?=null
        var startOnline:()->Unit={}
        var imageJob:Job?=null;var imageBinding:Any?=null
        var backdropJob:Job?=null
        val episodesState=saved?.getBundle("video_inline_episodes")
        var firstFocus=episodesState?.getBoolean("list_focus")!=true
        var scrollPosition=saved?.getInt("detail_scroll") ?: 0;var scrollRestored=false
        val image=if(mobile)ImageView(activity).apply {scaleType=ImageView.ScaleType.FIT_CENTER;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO} else null
        val scene=if(mobile)VideoHeaderImage(activity) else null
        val copy=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
        val copyWidth=activity.dp((activity.resources.configuration.screenWidthDp*.49f).toInt().coerceAtLeast(250))
        val name=if(mobile)TvStyle.text(activity,"",24f,bold=true).apply {maxLines=5;ellipsize=TextUtils.TruncateAt.END;ViewCompat.setAccessibilityHeading(this,true)}
            else TvVideoStyle.title(activity,when {
                inlineSeries && compactTv->34f
                inlineSeries->48f
                compactTv->45f
                else->63f
            }).apply {
                maxWidth=activity.dp(activity.resources.configuration.screenWidthDp*58/100)
                if(tvSeries && compactTv)maxLines=1
            }
        name.breakStrategy=videoBreakStrategy
        val meta=TvStyle.text(activity,"",if(mobile)14f else 15f,TvStyle.muted,bold=!mobile).apply {
            if(!mobile){maxWidth=copyWidth;maxLines=if(tvSeries && compactTv)1 else 2;ellipsize=TextUtils.TruncateAt.END}
        }
        val source=TvStyle.text(activity,"",13f,TvStyle.muted)
        copy.addView(name,LinearLayout.LayoutParams(if(mobile)-1 else -2,-2))
        copy.addView(meta,LinearLayout.LayoutParams(if(mobile)-1 else -2,-2).apply {topMargin=activity.dp(10)})
        if(image!=null && scene!=null){
            val row=LinearLayout(activity).apply {
                gravity=Gravity.CENTER_VERTICAL;orientation=LinearLayout.HORIZONTAL
                val inset=activity.dp(12)
                setPadding(inset,activity.dp(18),inset,activity.dp(18))
                background=android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(0xB00B1018.toInt(),0xEC0B1018.toInt()))
            }
            val poster=FrameLayout(activity).apply {background=TvStyle.rounded(TvStyle.surface,activity.dp(12).toFloat());clipToOutline=true}
            val posterLabel=when {
                item.isSeries->"Serie"
                item.kind==VodKind.EPISODE->"Episodio"
                item.kind==VodKind.MOVIE->"Film"
                else->"Video"
            }
            poster.addView(TvStyle.text(activity,listOfNotNull(posterLabel,item.year?.toString()).joinToString("\n"),14f,TvStyle.accent,bold=true).apply {
                maxLines=4;ellipsize=TextUtils.TruncateAt.END;gravity=Gravity.CENTER
                setPadding(activity.dp(6),0,activity.dp(6),0)
                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },FrameLayout.LayoutParams(-1,-1))
            poster.addView(image,FrameLayout.LayoutParams(-1,-1))
            val posterWidth=if(activity.resources.configuration.screenWidthDp<400)88 else 108
            row.addView(poster,LinearLayout.LayoutParams(activity.dp(posterWidth),activity.dp(posterWidth*3/2)).apply {marginEnd=activity.dp(12)})
            copy.addView(source,LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(10)})
            row.addView(copy,LinearLayout.LayoutParams(0,-2,1f))
            presentation.addView(FrameLayout(activity).apply {
                background=TvStyle.rounded(TvStyle.surface,activity.dp(16).toFloat())
                clipToOutline=true
                addView(scene,FrameLayout.LayoutParams(-1,-1))
                addView(row,FrameLayout.LayoutParams(-1,-2))
            }, LinearLayout.LayoutParams(-1,-2))
        }else presentation.addView(copy)
        var plotExpanded=saved?.getBoolean("detail_plot_expanded")==true
        val plot=TvStyle.text(activity,"",if(mobile)16f else 17f).apply {
            tag="video_plot"
            maxLines=if(mobile && plotExpanded)Int.MAX_VALUE else 3
            ellipsize=TextUtils.TruncateAt.END
            setLineSpacing(activity.dp(3).toFloat(),1f)
            if(!mobile)maxWidth=copyWidth
            visibility=View.GONE
        }
        if(!inlineSeries && !mobile)presentation.addView(plot,LinearLayout.LayoutParams(-2,-2).apply {topMargin=activity.dp(14)})
        val actions=LinearLayout(activity).apply {orientation=if(mobile)LinearLayout.VERTICAL else LinearLayout.HORIZONTAL;clipChildren=false;clipToPadding=false}
        val extraActions=LinearLayout(activity).apply {orientation=actions.orientation;clipChildren=false;clipToPadding=false}
        fun actionBar(row:LinearLayout)=HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled=false;isFocusable=false;clipChildren=false;clipToPadding=false
            setPadding(activity.dp(2),activity.dp(2),activity.dp(2),activity.dp(2));addView(row)
        }
        val actionArea:View=if(mobile)actions else actionBar(actions)
        presentation.addView(actionArea,LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(if(mobile)12 else if(inlineSeries)10 else 15)})
        val extraArea:View=(if(mobile)extraActions else actionBar(extraActions)).apply {
            visibility=if(saved?.getBoolean("detail_extra")==true)View.VISIBLE else View.GONE
            presentation.addView(this,LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(5)})
        }
        fun closeExtra(restoreFocus:Boolean):Boolean{
            if(!extraArea.isShown)return false
            extraArea.visibility=View.GONE
            val more=actions.findViewWithTag<View>("video_more_actions")
            more?.isSelected=false
            if(restoreFocus && !mobile)more?.requestFocus()
            return true
        }
        screen.interceptBack={closeExtra(true)}
        val resume=TvStyle.text(activity,"",14f,TvStyle.muted).apply {tag="video_resume";visibility=View.GONE;maxLines=4;ellipsize=TextUtils.TruncateAt.END}
        val progress=ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal).apply {
            tag="video_detail_progress"
            max=1000
            progressTintList=ColorStateList.valueOf(TvStyle.accent)
            progressBackgroundTintList=ColorStateList.valueOf(TvStyle.raised)
            visibility=View.GONE
        }
        if(tvSeries)resume.maxLines=1
        val watchRow=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL;visibility=View.GONE}
        watchRow.addView(progress,LinearLayout.LayoutParams(activity.dp(if(mobile)78 else 111),activity.dp(5)).apply {marginEnd=activity.dp(10)})
        watchRow.addView(resume,LinearLayout.LayoutParams(-2,-2))
        presentation.addView(watchRow,LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(if(inlineSeries)5 else 10)})
        val plotToggle=if(mobile){
            presentation.addView(plot,LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(16)})
            val toggle=button("") {
                plotExpanded=!plotExpanded
                plot.maxLines=if(plotExpanded)Int.MAX_VALUE else 3
            }.apply {
                tag="video_plot_toggle";visibility=View.GONE
                setTextColor(TvStyle.accent)
            }
            plot.addOnLayoutChangeListener {_,_,_,_,_,_,_,_,_->
                val truncated=plot.layout?.let {it.lineCount>0 && it.getEllipsisCount(it.lineCount-1)>0}==true
                val label=if(plotExpanded)"Mostra meno" else "Trama completa"
                if(toggle.text.toString()!=label)toggle.text=label
                toggle.visibility=if(plot.visibility==View.VISIBLE && (truncated || plotExpanded && plot.lineCount>3))View.VISIBLE else View.GONE
            }
            presentation.addView(toggle,LinearLayout.LayoutParams(-2,-2))
            toggle
        }else null
        val serviceEpisodes=if(inlineSeries && remote!=null && selected!=null)
            OnlineVideoEpisodes(activity,mobile,work,catalog,saved) { provider,row,restart ->
                if(provider==selected && current())playback?.play(restart,episode=row)
            }.also {
                phoneSeries?.episodes=it.view
                val params=if(mobile)LinearLayout.LayoutParams(-1,-2) else LinearLayout.LayoutParams(-1,0,1f)
                content.addView(it.view,params.apply {topMargin=activity.dp(if(mobile)18 else 9)})
            } else null
        val episodes=if(inlineSeries && remote==null)TvVideoEpisodes(activity,phoneSeries,repository,artwork,work,episodesState,scrollPosition,
            openEpisode={explicitEpisode=null;stamp=null;play(it,false)},episodeInfo={details(it)}) {series,chooseSeason->
            selectors().paged("Scegli la stagione",load={text,offset->repository.videoSeasons(series,text,offset)},label={VideoSeasonSelector.label(it)},choose=chooseSeason)
        }.also {
            val params=if(mobile)LinearLayout.LayoutParams(-1,-2) else LinearLayout.LayoutParams(-1,0,1f)
            content.addView(it.view,params.apply {topMargin=activity.dp(if(mobile)18 else 9)})
        } else null
        val credits=VideoDiscovery(activity,work,repository,artwork,mobile,{selection,label->
            if(tvSeries && host.currentView!==view)host.back()
            grid(selection,label)
        },{selection->
            if(tvSeries && host.currentView!==view)host.back()
            details(selection)
        },catalog,{ card ->
            if(tvSeries && host.currentView!==view)host.back()
            if(current())openTitle(card)
        })
        val onlineStatus=TvStyle.text(activity,"",13f,TvStyle.muted).apply {
            tag="video_metadata_status";visibility=View.GONE;accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val serviceFacts=TvStyle.text(activity,"",15f,TvStyle.muted).apply {
            tag="video_service_facts"
            visibility=View.GONE
            setLineSpacing(activity.dp(4).toFloat(),1f)
        }
        val correct=button("Correggi abbinamento") {
            val input=onlineInput
            if(input!=null || remote!=null) {
                val type=remote?.type ?: requireNotNull(input).query.type
                selectors().paged<MetadataChoice>("Associa il titolo",searchHint=if(type==VodMediaType.MOVIE)"Cerca un film su TMDB" else "Cerca una serie su TMDB",load={text,offset->
                    val rows=if(offset==0) {
                        val suggestions=if(remote!=null)online.suggestions(remote,text) else online.suggestions(requireNotNull(input),text)
                        listOf(MetadataChoice(null))+suggestions.map {MetadataChoice(it)}
                    }else emptyList()
                    rows to rows.size
                },label={choice->choice.candidate?.let {it.title+(it.year?.let {year->" ($year)"} ?: "")} ?: "Non associare questo titolo"}) {choice->
                    if(current())work.launch {
                        try {
                            if(remote!=null)online.choose(remote,choice.candidate)
                            else online.choose(requireNotNull(input),choice.candidate)
                        }catch(cancelled:CancellationException){throw cancelled}
                        catch(_:Exception){if(current())message("Impossibile salvare l’associazione. Riprova.",true)}
                    }
                }
            }
        }.apply {tag="video_metadata_match";visibility=View.GONE;maxLines=2;ellipsize=null}
        if(!tvSeries){
            if(!mobile && selection==null)content.addView(source,LinearLayout.LayoutParams(-2,-2).apply {topMargin=activity.dp(25)})
            content.addView(serviceFacts,LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(16)})
            content.addView(credits,LinearLayout.LayoutParams(-1,-2))
            content.addView(onlineStatus,LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(16)})
            content.addView(correct,LinearLayout.LayoutParams(if(mobile)-1 else -2,-2).apply {topMargin=activity.dp(4)})
        }
        fun showInformation(){
            val info=LinearLayout(activity).apply {
                orientation=LinearLayout.VERTICAL
                setPadding(activity.dp(8),activity.dp(12),activity.dp(8),activity.dp(20))
                setBackgroundColor(TvStyle.background)
            }
            val page=ScrollView(activity).apply {
                isFillViewport=true
                addView(info,FrameLayout.LayoutParams(-1,-2))
            }
            info.addView(TvVideoStyle.title(activity,32f).apply {text=value.displayTitle;maxLines=Int.MAX_VALUE})
            if(tvSeries){
                if(meta.text.isNotBlank())info.addView(TvStyle.text(activity,meta.text.toString(),15f,TvStyle.muted),
                    LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(8)})
                credits.bind(value,onlineState?.details,editions?.personal.orEmpty())
                for(field in listOf(plot,source,serviceFacts,credits,onlineStatus,correct)){
                    (field.parent as? android.view.ViewGroup)?.removeView(field)
                    if(field===plot){plot.maxLines=Int.MAX_VALUE;plot.maxWidth=Int.MAX_VALUE}
                    info.addView(field,LinearLayout.LayoutParams(if(field===correct)-2 else -1,-2).apply {topMargin=activity.dp(12)})
                }
            }else info.addView(TvStyle.text(activity,plot.text.toString(),17f),
                LinearLayout.LayoutParams(-1,-2).apply {topMargin=activity.dp(12)})
            info.addView(TvVideoStyle.action(activity,"Indietro",R.drawable.ic_mobile_back){host.back()},
                LinearLayout.LayoutParams(-2,-2).apply {topMargin=activity.dp(15)})
            host.push(page)
        }
        fun bind() {
            if(screen!==screens.lastOrNull())return
            fun change(edit:suspend()->Unit) {
                if(editing)return
                if(!mobile)editingFocus=(actions.findFocus() ?: extraActions.findFocus())?.tag as? String
                editing=true;bind()
                work.launch {
                    try {edit();stamp=null;screen.refresh()}
                    catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){message("Impossibile aggiornare lo stato del video. Riprova.",true)}
                    finally {editing=false;bind()}
                }
            }
            val extra=onlineState?.details
            val trailers=TrailerPlaybackQueue.candidates(extra?.trailers.orEmpty())
            val official=extra?.trailers?.firstOrNull {TmdbTrailers.officialUrl(it)!=null}
            if(!online.enabled || onlineState?.status==VideoMetadataStatus.EXCLUDED)trailerPlayer?.dismiss()
            name.text=value.displayTitle
            val edition=editions
            val options=edition?.options(repository).orEmpty()
            val activeLabel=options[edition?.selected].orEmpty()
            val numbered=seasons?.let {it.second-if(0 in it.first)1 else 0} ?: 0
            meta.text=listOfNotNull(
                "${numbered} ${if(numbered==1)"stagione" else "stagioni"}".takeIf {value.isSeries && numbered>0},
                nativeEdition?.facts?.startYear?.takeIf { value.isSeries && value.year == null && extra?.year == null }?.let { "Dal $it" },
                metadata(value,extra).takeIf(String::isNotBlank),
                activeLabel.takeIf { !mobile && it.isNotBlank() }
            ).joinToString(" · ")
            meta.visibility=if(meta.text.isBlank())View.GONE else View.VISIBLE
            source.text=if(remote!=null)activeLabel else listOfNotNull(repository.state.value.firstOrNull {it.id==value.source}?.name,
                value.quality.takeIf(String::isNotBlank),value.language.takeIf(String::isNotBlank),
                "Serie seguita".takeIf {!value.isSeries && value.seriesSaved}).joinToString(" · ")
            source.visibility=if(source.text.isBlank())View.GONE else View.VISIBLE
            serviceFacts.text=nativeEdition?.facts?.detailText(extra).orEmpty()
            serviceFacts.visibility=if(serviceFacts.text.isBlank())View.GONE else View.VISIBLE
            val description=value.description.ifBlank { selection?.online?.description.orEmpty() }.ifBlank {
                extra?.overview?.takeIf(String::isNotBlank)?.let {if(extra.type==VodMediaType.TV && !value.isSeries)"Trama della serie\n$it" else it}.orEmpty()
            }
            if(plot.text.toString()!=description)plot.text=description
            plot.visibility=if(description.isBlank())View.GONE else View.VISIBLE
            if(description.isBlank())plotToggle?.visibility=View.GONE
            if(!showingHidden && (!tvSeries || credits.isAttachedToWindow))credits.bind(value,extra,editions?.personal.orEmpty())
            onlineStatus.text=when(onlineState?.status) {
                VideoMetadataStatus.LOADING->"Carico le informazioni…"
                VideoMetadataStatus.READY->"Informazioni da TMDB"+if(value.description.isBlank() && extra?.overviewLanguage=="en" && extra.overview.isNotBlank())" · Trama in inglese" else ""
                VideoMetadataStatus.AMBIGUOUS->"Abbinamento incerto. Scegli il titolo corretto su TMDB."
                VideoMetadataStatus.NOT_FOUND->"Titolo non trovato. Puoi cercarlo con un altro nome."
                VideoMetadataStatus.EXCLUDED->"Ricerca online disattivata per questo titolo."
                VideoMetadataStatus.ERROR->onlineState?.message.orEmpty()
                VideoMetadataStatus.UNAVAILABLE->if(extra!=null)"Informazioni salvate da TMDB" else ""
                else->""
            }
            onlineStatus.visibility=if(onlineStatus.text.isBlank())View.GONE else View.VISIBLE
            correct.text=if(onlineState?.status in setOf(VideoMetadataStatus.AMBIGUOUS,VideoMetadataStatus.NOT_FOUND,VideoMetadataStatus.EXCLUDED))"Associa il titolo" else "Correggi abbinamento"
            correct.visibility=if((onlineInput!=null || remote!=null) && online.configured && online.enabled)View.VISIBLE else View.GONE
            val artworkTarget=activity.dp(if(mobile)162 else 720)
            val binding=if(remote!=null)listOf(remote.key,extra?.posterPath,extra?.backdropPath)
                else artwork.bindingKey(value,!mobile,artworkTarget)
            if(binding!=imageBinding || imageJob==null) {
                imageJob?.cancel()
                backdropJob?.cancel()
                if(binding!=imageBinding){
                    image?.setImageDrawable(null)
                    scene?.setImageDrawable(null)
                }
                imageBinding=binding
                val current=value
                if(remote!=null) {
                    imageJob=work.launch {
                        val card=VideoEntry.Card(remote,selection.personal)
                        if(scene!=null)launch {
                            card.artwork(activity,artwork,true,extra){ bitmap ->
                                if(screen===screens.lastOrNull() && imageBinding==binding && bitmap.width>bitmap.height)
                                    scene.setImageBitmap(bitmap)
                            }
                        }
                        card.artwork(activity,artwork,image==null,extra){ bitmap ->
                            if(screen===screens.lastOrNull() && imageBinding==binding){
                                if(image!=null)image.setImageBitmap(bitmap) else backdrop?.artwork(bitmap,true)
                            }
                        }
                    }
                } else {
                    if(scene!=null)backdropJob=artwork.request(current,true,768) {bitmap->
                        if(screen===screens.lastOrNull() && imageBinding==binding && bitmap!=null && bitmap.width>bitmap.height)
                            scene.setImageBitmap(bitmap)
                    }
                    imageJob=if(image!=null)artwork.request(current,targetPx=artworkTarget){bitmap->
                        if(screen in screens && imageBinding==binding && bitmap!=null)image.setImageBitmap(bitmap)
                    }else if(backdrop!=null)work.launch {
                        loadBackdrop(current,artworkTarget) {bitmap->
                            if(screen===screens.lastOrNull() && imageBinding==binding)backdrop.artwork(bitmap,true)
                        }
                    }else null
                }
            }
            if(showingHidden){
                watchRow.visibility=View.GONE
                if(actions.childCount==0){
                    val label="Mostra di nuovo"
                    val restore=if(mobile)button(label){hideVideo(value)}
                        else TvVideoStyle.action(activity,label,0,true){hideVideo(value)}
                    restore.tag="video_hide_title"
                    actions.addView(restore,LinearLayout.LayoutParams(if(mobile)-1 else -2,-2))
                    if(!mobile)restore.post {if(screen===screens.lastOrNull() && host.isOpen)restore.requestFocus()}
                }
                return
            }
            val elapsed=if(remote!=null)point?.positionMs ?: 0L else target.resume
            val nextAction=listOf(value.saved,targetReady,target.id,target.season,target.episode,elapsed>0,target.completed,
                value.isSeries,value.seriesSaved,value.episodeSaved,value.versionKey,value.versions,
                value.hiddenFromContinue,nextEpisode?.id,editing,description.isNotBlank(),trailers,official,options,point?.id)
            if(actionStamp!=nextAction) {
                val hadFocus=actions.hasFocus() || extraActions.hasFocus()
                val focusTag=(actions.findFocus() ?: extraActions.findFocus())?.tag
                actions.removeAllViews();extraActions.removeAllViews()
                fun action(label:String,tag:String,secondary:Boolean=false,icon:Int=0,choose:()->Unit):TextView{
                    val bar=if(secondary && !(mobile && tag=="video_restart"))extraActions else actions
                    return (if(mobile)button(label,choose) else TvVideoStyle.action(activity,label,icon,tag=="video_play",choose=choose)).apply {
                        this.tag=tag
                        isEnabled=!editing && (tag!="video_play" && tag!="video_watch_tv" || targetReady && (remote!=null || !target.isSeries))
                        if(mobile){minimumHeight=activity.dp(48);maxLines=3;ellipsize=null}
                        bar.addView(this,LinearLayout.LayoutParams(if(mobile)-1 else -2,-2).apply {
                            if(bar.childCount>0){
                                if(mobile)topMargin=activity.dp(4) else marginStart=activity.dp(9)
                            }
                        })
                    }
                }
                val resumeLabel=when {
                    remote!=null && item.isSeries && point==null -> "Episodi"
                    target.completed -> "Riguarda"
                    elapsed>0 -> "Riprendi"
                    remote!=null && point!=null -> "Continua"
                    else -> "Guarda"
                }
                val episode=if(targetReady && target.kind==VodKind.EPISODE && (target.season ?: 0)>0 && (target.episode ?: 0)>0)
                    " S${target.season} E${target.episode}" else ""
                val play=action(resumeLabel+episode,"video_play",icon=R.drawable.ic_tv_video_play){
                    when {
                        playback==null -> play(target,false)
                        serviceEpisodes!=null && point==null -> {
                            if(mobile)phoneSeries?.smoothScrollTo(0,serviceEpisodes.view.top)
                            else serviceEpisodes.view.requestFocus()
                        }
                        else -> playback.play(false,point)
                    }
                }.apply {
                    val title=if(value.isSeries && targetReady && !target.isSeries)target.title else value.displayTitle
                    contentDescription=listOf(resumeLabel+episode,title,activeLabel).filter(String::isNotBlank).joinToString(", ")
                }
                if(edition!=null && options.size>1) {
                    action(if(mobile)"Cambia fonte · ${options.size} disponibili" else "Fonti (${options.size})","video_sources") {
                        if(current())menus.choices("Dove guardare",options.values.toList(),options.keys.indexOf(edition.selected)) { index ->
                            val key=options.keys.elementAt(index)
                            if(current() && key!=edition.selected) {
                                val next=TitleSelection.create(edition.online,edition.personal.filter { it.source in repository.videoSources.value },
                                    services,key)?.takeIf { it.selected==key }
                                if(next!=null) {
                                    val state=Bundle()
                                    serviceEpisodes?.save(state)
                                    removeTop()
                                    details(next.display(),state,next)
                                } else menus.toast("Fonte non disponibile")
                            }
                        }
                    }.apply {contentDescription="Cambia fonte, $activeLabel"}
                }
                if(offerSeries)action("Vai alla serie","video_open_series") {
                    val episodeItem=value
                    work.launch {
                        try {
                            val series=repository.videos(VideoQuery(source=episodeItem.source,series=episodeItem.seriesId,limit=1)).rows.firstOrNull()
                            if(screen!==screens.lastOrNull() || !host.isOpen)return@launch
                            if(series==null)message("Questa serie non è più disponibile.")
                            else details(series,Bundle().apply {putString("detail_explicit_episode",episodeItem.id)})
                        }catch(cancelled:CancellationException){throw cancelled}
                        catch(_:Exception){if(screen===screens.lastOrNull())message("Impossibile aprire la serie. Riprova.")}
                    }
                }
                if(value.versionKey.isNotEmpty() && value.versions>1) {
                    action("Versioni (${value.versions})","video_versions") {
                        VideoVersions(activity,work,repository,mobile) {alternative->
                            if(screen===screens.lastOrNull() && host.isOpen)details(alternative)
                        }.show(value)
                    }
                }
                trailers.firstOrNull()?.let {trailer->
                    action(trailer.label,"video_trailer",icon=R.drawable.ic_tv_video_play){
                        if(trailerPlayer?.isShowing!=true){
                            hideKeyboard();beforeTrailer()
                            TrailerPlayerDialog(activity,value.displayTitle,extra?.trailers ?: trailers,mobile).also {dialog->
                                trailerPlayer=dialog
                                dialog.setOnDismissListener {
                                    if(trailerPlayer===dialog)trailerPlayer=null
                                    if(screen===screens.lastOrNull() && activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
                                        root.findViewWithTag<View>("video_trailer")?.takeIf {it.isShown}?.requestFocus()
                                }
                                dialog.show()
                            }
                        }
                    }.apply {isEnabled=!editing;contentDescription="${trailer.label}: ${value.displayTitle}"}
                }
                if(official!=null && trailers.isEmpty() && !VideoProfiles.get(activity).active.value.kids) {
                    action("Trailer ufficiale su ${official.site}","video_trailer_official") {
                        openOfficialTrailer(activity,official)
                    }
                }
                if(remote==null && mobile && watchOnTv!=null)action("Guarda sulla TV","video_watch_tv") {
                    val chosen=target
                    work.launch {try {
                        val channel=repository.channel(chosen.id,chosen.source)
                        if(screen!==screens.lastOrNull() || !host.isOpen)return@launch
                        if(channel==null){message("Il video non è più disponibile.");return@launch}
                        hideKeyboard();watchOnTv.invoke(channel)
                    }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){message("Impossibile aprire Guarda sulla TV. Riprova.",true)}}
                }
                if(elapsed>0)action("Dall’inizio","video_restart",secondary=true){
                    if(playback!=null)playback.play(true,point) else play(target,true)
                }
                nextEpisode?.let {next->action("Guarda episodio successivo","video_next",secondary=true){play(next,false)}.contentDescription="Guarda episodio successivo: ${next.title}"}
                if(remote!=null) {
                    action(if(value.saved)"Rimuovi dai preferiti" else "Salva nei preferiti","video_saved",
                        icon=if(value.saved)R.drawable.ic_mobile_heart else R.drawable.ic_remote_plus) {
                        if(current() && selected!=null && services.active(selected)){
                            value=value.copy(saved=OnlineFavorites.toggle(activity,remote))
                            bind()
                        }
                    }.isSelected=value.saved
                } else {
                    val save=value.savePresentation(mobile)
                    action(save.label,"video_saved",icon=if(save.active)R.drawable.ic_mobile_heart else R.drawable.ic_remote_plus) {
                        val chosen=value
                        change {
                            if(chosen.isSeries)repository.toggleSavedSeries(chosen)
                            else repository.channel(chosen.id,chosen.source)?.let(toggleFavorite)
                                ?: error("Titolo non disponibile")
                        }
                    }.apply {contentDescription=save.description}
                    if(save.active)action("Porta in cima alla mia lista","video_priority",secondary=true) {
                        val previous=VideoSaves.order(prefs)
                        val ordered=listOf(value.key)+(previous-value.key)
                        prefs.edit().putString(VideoSaves.ORDER,org.json.JSONArray(ordered).toString()).apply()
                        VideoRules.rememberOrder(prefs,VideoQuery(shelf=VideoShelf.SAVED,order=VideoOrder.CUSTOM))
                        menus.toast("Spostato in cima · Ordine personale")
                    }
                    if(!value.isSeries){
                        action(if(value.completed)"Segna come non visto" else "Segna come visto","video_watched",secondary=true) {
                            change {repository.setVideoCompleted(value,!value.completed)}
                        }
                        if(value.resume>0)action(if(value.hiddenFromContinue)"Mostra in Continua a guardare" else "Rimuovi da Continua a guardare","video_continue",secondary=true) {
                            change {repository.setContinueHidden(value,!value.hiddenFromContinue)}
                        }
                    }
                }
                if(!mobile && (tvSeries || description.isNotBlank())){
                    action(if(tvSeries)"Informazioni" else "Trama completa","video_information",
                        secondary=!tvSeries,icon=R.drawable.ic_tv_video_info,choose=::showInformation)
                }
                if(remote==null && (value.isSeries || value.kind==VodKind.MOVIE)) {
                    action("Nascondi questo titolo","video_hide_title",secondary=true){hideVideo(value)}
                }
                if(extraActions.childCount>0){
                    action(if(mobile)"Altro" else "","video_more_actions",icon=R.drawable.ic_mobile_more){
                        if(!closeExtra(true)){
                            extraArea.visibility=View.VISIBLE
                            actions.findViewWithTag<View>("video_more_actions")?.isSelected=true
                            if(!mobile)extraArea.post {if(extraArea.isShown)extraActions.getChildAt(0)?.requestFocus()}
                        }
                    }.apply {contentDescription="Altre opzioni";isSelected=extraArea.visibility==View.VISIBLE}
                }else extraArea.visibility=View.GONE
                if(mobile)actions.groupVideoActions()
                actionStamp=nextAction
                if(!mobile && !editing && targetReady && (hadFocus || firstFocus || editingFocus!=null))play.post {if(screen===screens.lastOrNull() && host.isOpen && play.isShown){
                    val restoreTag=editingFocus ?: focusTag ?: saved?.getString("detail_focus")
                    val focus=restoreTag?.let {root.findViewWithTag<View>(it)}?.takeIf {it.isEnabled && it.isShown}
                        ?: play.takeIf {it.isEnabled} ?: actions.findViewWithTag<View>("video_saved")
                    focus?.requestFocus();firstFocus=false;editingFocus=null
                }}
            }
            val duration=target.watchedDuration.takeIf {it>0} ?: target.duration
            resume.text=listOfNotNull(when {
                remote!=null && elapsed>0->"Riprendi da ${videoTime(elapsed)}"
                remote!=null -> null
                elapsed>0 && !mobile && !tvSeries->videoRemaining(elapsed,duration) ?: "Riprendi da ${videoTime(elapsed)}"
                elapsed>0->"Riprendi da ${videoTime(elapsed)}"+(if(value.isSeries)" · ${target.title}" else "")
                value.isSeries && targetReady && target.isSeries->"Nessun episodio riproducibile"
                value.isSeries && targetReady->if(target.completed)"Episodi già visti · ${target.title}" else "Da vedere · ${target.title}"
                value.completed->"Visto"
                else->null
            },"Rimosso da Continua a guardare".takeIf {value.hiddenFromContinue && !value.isSeries},nextEpisode?.let {"Prossimo · ${it.title}"}).joinToString("\n")
            resume.visibility=if(resume.text.isBlank())View.GONE else View.VISIBLE
            watchRow.visibility=resume.visibility
            progress.let {bar->
                val playingProgress=duration>0 && elapsed>0
                bar.visibility=if(playingProgress)View.VISIBLE else View.GONE
                if(playingProgress)bar.progress=(elapsed.toDouble()/duration*1000).toInt().coerceIn(0,1000)
            }
            episodes?.bind(value,target,seasons,history.version.value,targetPosition)
            if(scroll!=null && !inlineSeries && !scrollRestored && (remote!=null || value.detailsLoaded))scroll.post {scroll.scrollTo(0,scrollPosition);scrollRestored=true}
        }
        startOnline={
            val next=remote?.key ?: repository.videoCacheKey(query)
            if(onlineJob?.isActive!=true || onlineStamp!=next) {
                onlineJob?.cancel();onlineStamp=next
                onlineJob=work.launch {
                    try {
                        val metadata=if(remote!=null)online.observe(remote) else {
                            val input=repository.videoLookup(value)
                            onlineInput=input
                            input?.let(online::observe)
                        }
                        if(metadata==null){onlineState=null;bind()}
                        else metadata.collect {state->if(current()){onlineState=state;bind()}}
                    }catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){onlineState=VideoMetadataState(VideoMetadataStatus.ERROR,message="Informazioni online non disponibili. Riprova riaprendo la scheda.");bind()}
                }
            }
        }
        screen.onHide={screen.load?.cancel();playback?.cancel();copyJob?.cancel();offerJob?.cancel();trailerPlayer?.dismiss();imageJob?.cancel();imageJob=null;backdropJob?.cancel();onlineJob?.cancel();onlineJob=null;episodes?.hide();credits.clear()}
        screen.onShow={syncBackdrop();episodes?.show();bind();startOnline()}
        screen.dispose={trailerPlayer?.dismiss();imageJob?.cancel();backdropJob?.cancel();onlineJob?.cancel();episodes?.close();serviceEpisodes?.close();credits.clear()}
        screen.save={out->
            scroll?.let {out.putInt("detail_scroll",it.scrollY)}
            explicitEpisode?.let {out.putString("detail_explicit_episode",it)}
            if(mobile)out.putBoolean("detail_plot_expanded",plotExpanded)
            out.putBoolean("detail_extra",extraArea.visibility==View.VISIBLE)
            (root.findFocus()?.tag as? String)?.let {out.putString("detail_focus",it)}
            episodes?.save()?.let {out.putBundle("video_inline_episodes",it)}
            editions?.save(out)
            serviceEpisodes?.save(out)
        }
        screen.refresh=refresh@ {
            if(remote!=null && selected!=null) {
                if(!current() || !services.active(selected))return@refresh
                value=value.copy(saved=OnlineFavorites.contains(activity,remote))
                bind()
                startOnline()
                serviceEpisodes?.bind(remote,selected)
                if (offerJob?.isActive != true && (remote.year != null || nativeEdition == null)) {
                    offerJob = work.launch {
                        if (nativeEdition == null) {
                            val single = remote.copy(sources = setOf(selected),
                                nativeIds = remote.nativeIds.filterKeys { it == selected },
                                facts = NativeFacts(), genres = emptyList())
                            val edition = try { catalog.hydrate(single) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { single }
                            if (!current() || !services.active(selected)) return@launch
                            nativeEdition = edition
                            value = selection.display(edition).copy(saved = value.saved)
                            bind()
                        }
                        if (remote.year == null) return@launch
                        catalog.updates.collectLatest {
                            val expanded = catalog.alternatives(remote)
                            if (current() && expanded != editions?.online && expanded.sources.all(services::active)) {
                                editions = (editions ?: selection).copy(online = expanded)
                                screen.selection = editions
                                bind()
                            }
                        }
                    }
                }
                if(editions?.personal.isNullOrEmpty() && repository.videoSources.value.isNotEmpty() && copyJob?.isActive!=true) {
                    copyJob=work.launch {
                        val found=try {repository.libraryCopy(remote)}
                            catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){null}
                        if(current() && found!=null && found.video.source in repository.videoSources.value) {
                            editions=(editions ?: selection).copy(personal=listOf(found.video))
                            screen.selection=editions
                            bind()
                        }
                    }
                }
                screen.load?.cancel()
                screen.load=work.launch {
                    point=if(selected==OnlineSource.RAKUTEN)try {
                        val id=remote.nativeIds[selected]
                        val store=RakutenProgress.get(activity)
                        when {
                            id==null -> null
                            item.isSeries -> store.latest(id)
                            else -> store.read(id)
                        }
                    } catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){null} else null
                    if(!current())return@launch
                    target=value.copy(position=point?.positionMs ?: 0L,watchedDuration=point?.durationMs ?: 0L,
                        season=point?.seasonNumber,episode=point?.episodeNumber)
                    bind()
                    if(playWhenReady) {
                        playWhenReady=false
                        if(!item.isSeries || point!=null)playback?.play(false,point)
                    }
                }
                return@refresh
            }
            val catalogStamp=repository.videoCacheKey(query)
            val nextStamp=listOf(catalogStamp,repository.videoFavoritesVersion.value,history.version.value)
            if(stamp==nextStamp){bind();return@refresh}
            val cached=repository.cachedVideos(query)?.rows?.firstOrNull()
            if(cached!=null){value=cached;if(!value.isSeries)target=value;bind()}
            screen.load?.cancel();screen.load=work.launch {
                try {
                    val current=cached ?: (if(showingHidden)repository.videos(query).rows.firstOrNull() else repository.videoDetails(item))
                        ?: run {content.visibility=View.GONE;message("Il titolo non è più disponibile. Torna ai video per aggiornare la selezione.");return@launch}
                    val selected=if(current.isSeries && !showingHidden){
                        explicitEpisode?.let {id->
                            repository.videos(VideoQuery(source=current.source,id=id,collapseSeries=false,limit=1)).rows
                                .firstOrNull {it.seriesId==current.series}
                        } ?: repository.seriesPlaybackTarget(current) ?: current
                    }else current
                    if(screen!==screens.lastOrNull())return@launch
                    // Play only needs the chosen title. Season counts, a deep anchor, other
                    // editions and the next episode may arrive after the primary action.
                    val editions=if(current.versionKey==item.versionKey)maxOf(item.versions,current.versions) else current.versions
                    value=current.copy(versions=editions);target=selected;targetReady=true
                    if(playWhenReady && !selected.isSeries) {
                        playWhenReady=false
                        play(selected,false)
                    }
                    val cachedSeasons=seasons.takeIf {catalogStamp==seasonStamp}
                    if(episodes!=null)seasons=null
                    content.visibility=View.VISIBLE;message("");bind()
                    if(episodes!=null){
                        val page=cachedSeasons ?: try {repository.videoSeasons(current)}
                            catch(cancelled:CancellationException){throw cancelled}
                            catch(_:Exception){
                                episodes.retrySeasons {screen.refresh()}
                                startOnline()
                                return@launch
                            }
                        val season=VideoSeasonSelector.initialSeason(page.first,selected,page.second)
                        targetPosition=if(!selected.isSeries && episodes.needsAnchor(season))try {
                            repository.episodePosition(selected,season)
                        }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){0} else 0
                        seasons=page;seasonStamp=catalogStamp
                    }
                    val following=if(!current.isSeries && current.seriesId.isNotBlank())try {
                        repository.nextEpisode(current.source,current.id)
                    }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){null} else null
                    if(screen===screens.lastOrNull()) {
                        nextEpisode=following;bind()
                        startOnline()
                        if(!showingHidden && editions<=1 && current.versionKey.isNotBlank()) {
                            val page=try {repository.videos(VideoQuery(versionKey=current.versionKey,details=false,limit=1))}
                                catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){null}
                            if(page!=null && page.total>1 && screen===screens.lastOrNull()) {
                                value=value.copy(versions=page.total);bind()
                            }
                        }
                        stamp=nextStamp
                    }
                }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){message("Impossibile aprire il titolo. Premi qui per riprovare.",true)}
            }
        }
        screen.historyChanged={screen.refresh()}
        bind();screen.refresh()
    }
    private fun metadata(item:VideoItem,extra:TmdbMetadata?=null)=listOfNotNull(
        if(!item.isSeries && (item.season ?: 0)>0 && (item.episode ?: 0)>0)"Stagione ${item.season} · Episodio ${item.episode}" else null,
        item.seriesTitle.takeIf {!item.isSeries && it.isNotBlank() && !item.title.contains(it,ignoreCase=true)},
        (item.year ?: extra?.year?.takeIf {item.isSeries || item.kind==VodKind.MOVIE})?.toString(),
        if(item.isSeries && item.episodes>0)"${item.episodes} ${if(item.episodes==1)"episodio" else "episodi"}" else null,
        ((item.duration/60_000).takeIf {it>0 && !item.isSeries}
            ?: extra?.runtimeMinutes?.takeIf {it>0 && !item.isSeries && item.kind==VodKind.MOVIE}?.toLong())?.let {
            when {it<60L->"$it min";it%60L==0L->"${it/60} h";else->"${it/60} h ${it%60} min"}
        },
        (extra?.rating ?: item.rating)?.takeIf {it>0}?.let {"★ ${it.videoScore()}/10"},
        item.genres.ifEmpty {extra?.genres.orEmpty()}.take(3).joinToString(" · ").takeIf(String::isNotBlank)).joinToString(" · ")
    private fun play(item:VideoItem,start:Boolean) {
        if(item.isSeries)return
        val origin=screens.lastOrNull() ?: return
        work.launch {try {
            val channel=repository.channel(item.id,item.source)
            if(origin!==screens.lastOrNull() || !host.isOpen)return@launch
            if(channel==null){message("Il video non è più disponibile.");return@launch}
            // Only a successful playback start may replace a saved resume point.
            hideKeyboard();origin.onHide();host.park();choose(channel,start)
        }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){message("Impossibile aprire il video. Riprova.",true)}}
    }
    private suspend fun loadBackdrop(item:VideoItem,target:Int,display:(Bitmap?)->Unit) {
        var hasArtwork=false
        suspend fun load(wide:Boolean){
            val request=artwork.request(item,wide,target){bitmap->
                if(bitmap!=null){hasArtwork=true;display(bitmap)}
            }
            try {request.join()} finally {request.cancel()}
        }
        load(true)
        if(!hasArtwork)load(false)
        if(!hasArtwork)display(null)
    }
    private fun currentQuery(): VideoQuery = screens.lastOrNull()?.takeIf { it.kind=="grid" }?.query ?: base
    private fun filteredQuery(): VideoQuery {
        val current=currentQuery()
        if(search.visibility!=View.VISIBLE)return current
        val next=current.refine(search.text.toString())
        return when {
            current.text.isBlank() && next.text.isNotBlank()->next.copy(order=VideoOrder.PLAYLIST)
            current.text.isNotBlank() && next.text.isBlank()->VideoRules.preferred(prefs,next)
            else->next
        }
    }

    private fun applyQuery(next: VideoQuery) {
        if(disposed) return
        searchJob?.cancel()
        filtersOpen=false
        if(next.isHome) {
            val changed=base!=next
            base=next
            if(!changed && screens.size>1) {
                while(screens.size>2)removeTop()
                removeTop()
                val home=screens.first()
                home.root.visibility=View.VISIBLE
                navigation()
                home.restore()
                home.refresh()
                if(!mobile && !search.hasFocus())home.root.post {home.focus?.takeIf {it.isShown}?.requestFocus()}
            } else if(changed)home(reset=true) else navigation()
        } else if(next!=currentQuery())grid(next,queryLabel(next),replace=true)
        else {navigation();screens.lastOrNull()?.refresh?.invoke()}
    }

    private fun queryLabel(query:VideoQuery)=when {
        query.text.isNotBlank()->"Risultati"
        query.shelf==VideoShelf.ARRIVALS->ARRIVALS_LABEL
        query.group!=null->videoGroupLabel(query)
        query.shelf==VideoShelf.SAVED->"La mia lista"
        query.shelf==VideoShelf.CONTINUE->"Continua a guardare"
        query.shelf==VideoShelf.NEXT->"Prossima puntata"
        query.hiddenOnly->"Titoli nascosti"
        query.kind==VodKind.MOVIE->"Film"
        query.kind==VodKind.EPISODE->"Serie"
        else->"Tutti i video"
    }
    private fun searchScopeLabel(q:VideoQuery)=when {
        q.group!=null->videoGroupLabel(q)
        q.genre!=null->q.genre
        q.kind!=null || q.shelf!=VideoShelf.ALL || q.hiddenOnly->queryLabel(q.refine(""))
        q.source!=null->sourceName(q.source)
        else->"risultati filtrati"
    }
    private fun arrivalsQuery(source:String?=base.source) = VideoQuery(
        source = source, kind = VodKind.MOVIE, shelf = VideoShelf.ARRIVALS, details = false
    )
    private fun showArrivals() {
        if (!hasArrivals || currentQuery().shelf==VideoShelf.ARRIVALS) return
        closeSearch()
        filtersOpen=false
        // Keep the originating grid underneath, including its text, category, sort and anchor.
        grid(arrivalsQuery(currentQuery().source),ARRIVALS_LABEL)
    }
    private fun sourceName(id:String?):String {
        val sources=repository.state.value.filter {it.id in repository.videoSources.value}
        val selected=sources.firstOrNull {it.id==id} ?: return "Tutte le liste"
        val same=sources.filter {it.name==selected.name}
        return if(same.size==1)selected.name else "${selected.name} · ${same.indexOf(selected)+1}"
    }
    private fun chooseSource() {
        val query=commitSearch()
        selectors().paged("Lista dei video",load={text,offset->
            val rows=listOf("")+repository.state.value.filter {it.id in repository.videoSources.value}.map {it.id}
            val filtered=rows.filter {sourceName(it).contains(text,true)}
            filtered.drop(offset).take(50) to filtered.size
        },label={id->sourceName(id)}) {
            applyQuery(query.copy(source=it.ifEmpty {null}))
        }
    }

    // One bounded snapshot for suggestions while typing. The picker itself requests contextual counts.
    private suspend fun categoryChoices(query: VideoQuery): List<VideoCategory> {
        val scope=query.withoutCategory().copy(text="",order=VideoOrder.PLAYLIST)
        val key=repository.videoCacheKey(scope) to scope
        if(key==categoriesKey)return categories
        val values=repository.videoCategories(scope)
        categoriesKey=key
        categories=values
        return values
    }
    private fun chooseGroup(genres: Boolean=false) {
        val current=commitSearch()
        val query=if(!genres && current.shelf==VideoShelf.ARRIVALS)current.inCollection(null) else current
        VideoCategoryPicker(activity,work,host,mobile,repository,query,genres,if(genres)genreOrder else groupOrder,::refreshLayout,::applyQuery).show()
    }

    private fun profileMenu() {
        VideoProfileDialog.show(activity,work) {
            if(!disposed)resetProfile()
        }
    }

    private fun resetProfile() {
        catalog.clear()
        menus.close()
        searchJob?.cancel()
        search.visibility=View.GONE
        searchTools.removeAllViews()
        filtersOpen=false
        categoriesKey=null;categories=emptyList()
        groupOrder=VideoCategoryOrder(activity)
        genreOrder=VideoCategoryOrder(activity,genres=true)
        gridMemory.clear();homeOptions=emptyList()
        hasArrivals=false;updateCategoryVisibility()
        base=VideoQuery(details=false)
        backdrop?.artwork(null,true)
        home(reset=true)
        showUnified()
        gridMemory.clear()
    }

    private fun refreshLayout() {
        layoutVersion++
        screens.firstOrNull()?.takeIf {it===screens.lastOrNull()}?.refresh?.invoke()
    }

    private fun hideVideo(item:VideoItem) {
        val key="vod14.hiddenTitles"
        val current=prefs.getStringSet(key,emptySet()).orEmpty()
        if(item.key in current) {
            prefs.edit().putStringSet(key,current-item.key).apply()
            menus.toast("Titolo di nuovo visibile")
        } else {
            prefs.edit().putStringSet(key,current+item.key).apply()
            menus.toast("Nascosto. Puoi ripristinarlo da Raccolte.")
        }
        layoutVersion++
        home(reset=true)
    }

    private fun saveCollection() {
        val query=commitSearch()
        if(query.isHome || query.hiddenOnly) {
            menus.toast("Scegli un genere, un filtro o un ordine prima di salvare.")
            return
        }
        menus.prompt("Salva raccolta","Nome della raccolta"){name->
            val rules=VideoRules.collections(prefs)
            fun save() {
                if(rules.size>=24 && rules.none {it.name==name}) {
                    menus.toast("Hai già 24 raccolte. Rimuovine una prima di continuare.")
                    return
                }
                VideoRules.save(prefs,listOf(VideoRule(name,query.copy(offset=0,limit=50,details=false)))+rules)
                filtersOpen=false;navigation();refreshLayout()
                menus.toast("Raccolta salvata · $name")
            }
            if(rules.any {it.name==name})menus.choices(name,listOf("Sostituisci raccolta","Annulla")){if(it==0)save()}
            else save()
        }
    }

    private fun collectionsMenu() {
        val rules=VideoRules.collections(prefs)
        val actions=mutableListOf<Pair<String,()->Unit>>()
        fun entry(name:String,block:()->Unit) {actions+=name to block}
        fun open(query:VideoQuery,label:String) {
            closeSearch();filtersOpen=false
            if(!query.isHome)grid(query,label) else applyQuery(query)
        }
        if(!currentQuery().isHome)entry("Salva raccolta",::saveCollection)
        rules.forEach {rule->entry(rule.name){open(rule.query,rule.name)}}
        entry("Stasera · Commedie entro 90 min"){
            open(base.copy(kind=VodKind.MOVIE,genre="Commedia",yearFrom=2020,maxMinutes=90,
                watchState=VideoWatchState.UNWATCHED,order=VideoOrder.YEAR_DESC),"Stasera")
        }
        entry("Finisci in 30 minuti"){
            open(base.copy(shelf=VideoShelf.CONTINUE,collapseSeries=false,maxRemainingMinutes=30),"Finisci in 30 minuti")
        }
        entry("Episodi salvati"){
            open(base.copy(shelf=VideoShelf.SAVED,kind=VodKind.EPISODE,collapseSeries=false,episodeFavoritesOnly=true),"Episodi salvati")
        }
        entry("Cronologia di visione"){
            open(base.copy(watchState=VideoWatchState.WATCHED,order=VideoOrder.LAST_WATCHED,collapseSeries=false),"Visti")
        }
        if(prefs.getStringSet("vod14.hiddenTitles",emptySet()).orEmpty().isNotEmpty())entry("Titoli nascosti"){
            open(base.copy(includeHidden=true,hiddenOnly=true),"Titoli nascosti")
        }
        entry("Personalizza la home",::customizeHome)
        if(rules.isNotEmpty())entry("Gestisci raccolte"){
            menus.choices("Gestisci raccolte",rules.map {it.name}){index->
                val rule=rules[index]
                menus.choices(rule.name,listOf("Rinomina","Elimina raccolta","Annulla")){choice->
                    fun change(newName:String?) {
                        if(newName!=null && rules.any {it.name==newName}) {menus.toast("Nome già in uso");return}
                        val updated=rules.toMutableList()
                        if(newName==null)updated.removeAt(index) else updated[index]=rule.copy(name=newName)
                        VideoRules.save(prefs,updated);refreshLayout()
                    }
                    if(choice==0)menus.prompt("Rinomina","Nome della raccolta",rule.name){change(it)}
                    if(choice==1)change(null)
                }
            }
        }
        entry("Profili · "+profiles.active.value.name,::profileMenu)
        menus.choices("Raccolte",actions.map {it.first}){actions[it].second()}
    }

    private fun customizeHome() {
        val hidden=VideoRules.hidden(prefs)
        val order=VideoRules.layout(prefs)
        val sorted=homeOptions.sortedBy {order.indexOf(it.first).takeIf {i->i>=0} ?: Int.MAX_VALUE}
        val labels=sorted.map {(key,label)->if(key in hidden)"$label · nascosta" else label}
        menus.choices("Personalizza home",labels+"Ripristina ordine e visibilità"){index->
            if(index==sorted.size) {
                VideoRules.setLayout(prefs,emptyList(),emptySet());refreshLayout()
            } else {
                val (key,title)=sorted[index]
                val choices=listOf("Sposta in cima","Sposta su","Sposta giù",if(key in hidden)"Mostra" else "Nascondi")
                menus.choices(title,choices){action->
                    val keys=sorted.map {it.first}.toMutableList()
                    var removed=hidden
                    if(action==3) {
                        removed=if(key in hidden)hidden-key else hidden+key
                        if(listOf("all","movies","series").all {it in removed}) {
                            menus.toast("Mantieni almeno una riga tra Film, Serie e Dalle tue liste")
                            return@choices
                        }
                    } else {
                        keys.removeAt(index)
                        keys.add(when(action){0->0;1->(index-1).coerceAtLeast(0);else->(index+1).coerceAtMost(keys.size)},key)
                    }
                    VideoRules.setLayout(prefs,keys,removed);refreshLayout()
                }
            }
        }
    }
    private fun chooseOrder() {
        val query=commitSearch()
        menus.order(query) { next->
            VideoRules.rememberOrder(prefs,next)
            applyQuery(next)
        }
    }
    // An ambiguous label or a source-specific choice must retain its original group name.
    private fun videoGroupLabel(query:VideoQuery):String =
        categories.firstOrNull {it.name==query.group && it.aliases==query.groupAliases}?.label ?: query.group.orEmpty()
    fun save(out:Bundle) {
        out.putBoolean("video_personal_home",screens.lastOrNull()?.kind=="home")
        out.putString("video_profile",profiles.active.value.id)
        writeQuery(out,base);out.putBoolean("video_filters",filtersOpen)
        out.putBundle("video_grid_memory",Bundle().apply {gridMemory.forEach {(key,value)->putBundle(key,value)}})
        screens.firstOrNull()?.let {screen->out.putBundle("video_home",Bundle().also(screen.save))}
        out.putParcelableArrayList("video_routes",ArrayList(screens.drop(1).map {screen->Bundle().apply {
            putString("kind",screen.kind);putString("label",screen.label);writeQuery(this,screen.query);screen.save(this)
            screen.item?.let {putString("source",it.source);putString("id",it.id);putString("series",it.series)}
        }}))
    }
    fun close(){disposed=true;menus.close();voiceLauncher?.unregister();while(screens.isNotEmpty())removeTop();backdrop?.show(null);jobs.cancel();artwork.close()}
    companion object {
        const val TAG="lume_video_catalog"
        private const val ARRIVALS_LABEL="Nuovi arrivi"
        private const val ALL_CATEGORIES="Tutte le categorie"
        private fun readQuery(saved:Bundle?)=saved?.getString("video_rule")?.let {
            runCatching {VideoRules.decode(org.json.JSONObject(it))}.getOrNull()
        } ?: VideoQuery(source=saved?.getString("video_source"),group=saved?.getString("video_group"),text=saved?.getString("video_query").orEmpty(),
            genre=saved?.getString("video_genre"),groupAliases=saved?.getStringArrayList("video_aliases").orEmpty(),
            kind=saved?.getString("video_kind")?.let {runCatching {VodKind.valueOf(it)}.getOrNull()},shelf=saved?.getString("video_shelf")?.let {runCatching {VideoShelf.valueOf(it)}.getOrNull()} ?: VideoShelf.ALL,
            order=saved?.getString("video_order")?.let {runCatching {VideoOrder.valueOf(it)}.getOrNull()} ?: VideoOrder.PLAYLIST,series=saved?.getString("video_series"),season=saved?.getInt("video_season")?.takeIf {saved.containsKey("video_season")},collapseSeries=saved?.getBoolean("video_collapse",true) ?: true)
        private fun writeQuery(out:Bundle,q:VideoQuery) {
            out.putString("video_rule",VideoRules.encode(q).toString())
            out.putString("video_genre",q.genre)
            out.putStringArrayList("video_aliases",ArrayList(q.groupAliases))
            out.putString("video_source",q.source);out.putString("video_group",q.group);out.putString("video_query",q.text);out.putString("video_kind",q.kind?.name);out.putString("video_shelf",q.shelf.name);out.putString("video_order",q.order.name);out.putString("video_series",q.series);q.season?.let {out.putInt("video_season",it)};out.putBoolean("video_collapse",q.collapseSeries)}
    }
}
