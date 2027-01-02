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
import it.lumetv.app.R
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.ui.mobile.MobileStyle
import it.lumetv.core.Channel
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

    private val services=OnlineSettings.get(activity)
    private var disposed=false
    private var restoring:Job?=null
    private val screens=mutableListOf<Screen>()
    private val listing get() = screens.asReversed().firstNotNullOfOrNull { it.panel }
    private val title=TvStyle.text(activity,"Video",28f,bold=true).apply {
        maxLines=1
        ellipsize=TextUtils.TruncateAt.END
        ViewCompat.setAccessibilityHeading(this,true)
    }
    val view=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL;setBackgroundColor(if(mobile)TvStyle.background else android.graphics.Color.TRANSPARENT);tag=TAG
        clipChildren=false;clipToPadding=false
        setPadding(activity.dp(if(mobile)20 else 0),activity.dp(if(mobile)8 else 0),activity.dp(if(mobile)20 else 0),0)}
    private val body=FrameLayout(activity)
    private val backButton=(if(mobile)MobileStyle.icon(activity,R.drawable.ic_mobile_back,"Indietro"){if(!back())host.back()}
        else TvVideoStyle.action(activity,"Video",R.drawable.ic_mobile_back,quiet=true){if(!back())host.back()}).apply {
        tag="video_back";visibility=View.GONE
        if(!mobile)contentDescription="Torna ai video"
    }

    private val header=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL}
    private val status=TvStyle.text(activity,"",14f,TvStyle.muted).apply {
        visibility=View.GONE
        minimumHeight=activity.dp(32)
        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private data class MetadataChoice(val candidate:VodTitleCandidate?)
    private inner class Screen(val kind:String, val root:View, val label:String="Video",
                               val item:VideoItem?=null, val panel:UnifiedVideoPanel?=null) {
        var load:Job?=null
        var watchLoad:Job?=null
        var selection:TitleSelection?=null
        var refresh:()->Unit={}
        var dispose:()->Unit={}
        var save:(Bundle)->Unit={}
        var focus:View?=null
        var historyChanged:()->Unit={}
        var onHide:()->Unit={}
        var onShow:()->Unit={}
        var interceptBack:()->Boolean={false}
    }

    init {
        header.addView(backButton,LinearLayout.LayoutParams(if(mobile)activity.dp(48) else -2,activity.dp(if(mobile)48 else 42)))
        if(mobile)header.addView(title,LinearLayout.LayoutParams(0,-2,1f))
        view.addView(header,LinearLayout.LayoutParams(-1,-2))
        view.addView(status)
        view.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        val compatible=saved?.takeIf { it.getString("video_profile",profiles.active.value.id)==profiles.active.value.id }
        @Suppress("DEPRECATION")
        val routes=compatible?.getParcelableArrayList<Bundle>("video_routes").orEmpty()
        val root=routes.firstOrNull()?.takeIf {it.getString("kind")=="online"}
        val legacy=compatible?.takeIf { root==null && it.getBoolean("video_personal_home") }
        val home=legacy?.let { state ->
            Bundle().apply {
                putString("online_filter",VideoRules.PERSONAL)
                putString("online_options",VideoRules.encode(readQuery(state)).toString())
                state.getBundle("video_home")?.let { old ->
                    putInt("online_position",old.getInt("anchor_position"))
                    putInt("online_top",old.getInt("anchor_top"))
                    old.getString("anchor_key")?.let {putString("online_key","heading/$it")}
                }
            }
        }
        showUnified(root ?: home)
        val visit=profiles.selection
        restoring=work.launch {
            var legacyEpisodes=-1
            for((index,route) in routes.withIndex()) {
                if(disposed || visit!=profiles.selection)break
                if(route===root || index==legacyEpisodes)continue
                when(route.getString("kind")) {
                    "online" -> showUnified(route)
                    "grid" -> {
                        val query=readQuery(route)
                        if (query.series==null) {
                            val state=Bundle().apply {
                                putInt("online_position",route.getInt("position"))
                                putInt("online_top",route.getInt("top"))
                                val key=route.getString("focus_key") ?: route.getString("rotation_key")
                                key?.let {putString("online_key","p/$it")}
                                putBoolean("online_focus",route.getString("focus_key")!=null)
                            }
                            showUnified(state,query,route.getString("label","Video"))
                        }
                    }
                    "detail" -> if(restoreDetail(route, routes.getOrNull(index+1),visit))legacyEpisodes=index+1
                }
            }
        }
        work.launch {repository.videoCatalogVersion.drop(1).collect {
            if(!repository.hasVideoDestination(activity)){host.close();return@collect}
            val sources=repository.videoSources.value
            if(screens.any { row ->
                row.selection?.personal?.any {it.source !in sources}==true ||
                    row.item!=null && row.selection?.service==null && row.item.source !in sources
            }) resetProfile() else refresh()
        }}
        work.launch {services.enabled.collect { enabled ->
            if(!repository.hasVideoDestination(activity)) {
                if(host.isOpen || host.parked)host.close()
            } else if(screens.any { row -> row.selection?.online?.sources?.any {it !in enabled}==true }) resetProfile()
        }}
        work.launch {repository.videoFavoritesVersion.drop(1).collect {if(host.isOpen)refresh()}}
        work.launch {RakutenProgress.get(activity).version.drop(1).debounce(350).collect {
            if(host.isOpen && screens.lastOrNull()?.selection?.service==OnlineSource.RAKUTEN)
                screens.last().refresh()
        }}
        work.launch {history.version.drop(1).debounce(350).collect {if(host.isOpen)screens.lastOrNull()?.historyChanged?.invoke()}}

    }

    // Only the catalogue and its detail pages own navigation. A pre-14 standalone
    // episode grid is restored as the season selector inside the series detail.
    private suspend fun restoreDetail(route:Bundle,next:Bundle?,visit:Long):Boolean {
        val sources=listing?.allowedLists().orEmpty()
        val selected=listing?.allowedServices().orEmpty()
        val hidden=listing?.currentQuery()?.hiddenOnly==true
        val origin=screens.lastOrNull()
        try {
            if(route.containsKey("selected_edition")) {
                val restored=TitleSelection.restore(route,repository,services) ?: return false
                if(restored.online?.sources?.all {it in selected}==false ||
                    restored.personal.any {it.source !in sources} || profiles.selection!=visit || screens.lastOrNull()!==origin) return false
                details(restored.display(),route,restored)
                return false
            }
            val source=route.getString("source")?.takeIf {it in sources} ?: return false
            val key=route.getString("series").orEmpty()
            val id=route.getString("id") ?: return false
            val query=VideoQuery(source=source, series=key.ifEmpty {null}, id=id.takeIf {key.isEmpty()},
                includeHidden=hidden, collapseSeries=key.isNotEmpty(), limit=1)
            val item=repository.videos(query).rows.firstOrNull() ?: return false
            if(screens.lastOrNull()!==origin || profiles.selection!=visit)return false
            val episodePage=next?.takeIf {it.getString("kind")=="grid" && item.isSeries &&
                readQuery(it).let {q->q.series==item.series && q.source==item.source}}
            val state=if(episodePage!=null)Bundle(route).apply {
                putBundle("video_inline_episodes",Bundle(episodePage).apply {
                    readQuery(episodePage).season?.let {putInt("season",it)}
                    putBoolean("list_focus",true)
                })
            } else route
            details(item,state)
            return episodePage!=null
        } catch(e:CancellationException){throw e}
        catch(_:Exception){return false}
    }

    private fun button(label:String,action:()->Unit)=CatalogPanelStyle.button(activity,mobile,label,action)
    private fun hideKeyboard(){(activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(view.windowToken,0)}
    private fun selectors()=PersonalCatalogPanels(activity,scope,host)
    private fun message(value:String,error:Boolean=false) {
        status.text=value;status.visibility=if(value.isBlank())View.GONE else View.VISIBLE
        status.isClickable=error;status.isFocusable=error;status.setOnClickListener {refresh()}
    }
    private fun push(screen:Screen) {
        screens.lastOrNull()?.let {if(it.root.visibility==View.VISIBLE)it.focus=it.root.findFocus();it.onHide();it.load?.cancel();it.watchLoad?.cancel();it.root.visibility=View.GONE}
        screens+=screen;body.addView(screen.root,FrameLayout.LayoutParams(-1,-1));navigation()
    }

    private fun removeTop() {
        disposeScreen(screens.removeAt(screens.lastIndex))
    }

    private fun disposeScreen(old:Screen) {
        old.load?.cancel()
        old.watchLoad?.cancel()
        old.onHide()
        old.dispose()
        body.removeView(old.root)
    }

    private fun navigation() {
        val current=screens.lastOrNull() ?: return
        val detail=current.kind=="detail"
        header.visibility=if(detail)View.VISIBLE else View.GONE
        backButton.visibility=header.visibility
        title.text=current.label
        message("")
        backdrop?.show(when {
            !detail->null
            current.item?.isSeries==true->TvVideoBackdrop.Page.SERIES
            else->TvVideoBackdrop.Page.FILM
        })
        ViewCompat.setAccessibilityPaneTitle(view,if(detail)current.label else "Catalogo video")
    }

    fun back():Boolean {
        hideKeyboard()
        if(screens.lastOrNull()?.interceptBack?.invoke()==true)return true
        if(screens.size<=1)return false
        removeTop()
        val previous=screens.last()
        previous.root.visibility=View.VISIBLE
        navigation()
        previous.onShow()
        previous.refresh()
        previous.root.post {previous.focus?.takeIf {it.isShown}?.requestFocus()}
        return true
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


    fun allowedLists() = listing?.allowedLists()

    private fun showUnified(saved:Bundle?=null, rule:VideoQuery?=null, label:String="Video") {
        if(disposed)return
        hideKeyboard()
        val panel=UnifiedVideoPanel(activity,work,mobile,repository,artwork,saved,beforeTrailer,
            ::quickOptions,::profileMenu,::openTitle,catalog,::saveFromPreview)
        if(rule!=null)panel.openRule(rule,label,remember=false)
        val screen=Screen("online",panel.view,panel=panel)
        panel.onSelectionChanged={
            // A service change in a filmography or saga invalidates every detail and
            // source picker below it. The current catalogue becomes the new root.
            if(screens.lastOrNull()===screen) {
                while(screens.size>1) {
                    val old=screens.removeAt(0)
                    disposeScreen(old)
                }
            }
        }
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

    private fun profileMenu() {
        VideoProfileDialog.show(activity,work) { if(!disposed)resetProfile() }
    }

    private fun resetProfile() {
        restoring?.cancel()
        catalog.clear()
        menus.close()
        while(screens.isNotEmpty())removeTop()
        backdrop?.artwork(null,true)
        showUnified()
    }

    private fun hideVideo(item:VideoItem) {
        val key="vod14.hiddenTitles"
        val current=prefs.getStringSet(key,emptySet()).orEmpty()
        val restore=item.key in current
        prefs.edit().putStringSet(key,if(restore)current-item.key else current+item.key).apply()
        menus.toast(if(restore)"Titolo di nuovo visibile" else "Nascosto. Puoi ripristinarlo da Raccolte.")
        val origin=listing ?: return
        while(screens.lastOrNull()?.kind=="detail")removeTop()
        origin.view.visibility=View.VISIBLE
        navigation()
        origin.invalidateCatalog()
        origin.resume()
    }

    /** All poster grids push the same full page. Only the active edition owns playback and progress. */
    internal fun openTitle(entry:VideoEntry.Card, autoplay:Boolean=false) {
        val current=listing ?: return
        if(disposed)return
        val allowed=current.allowedServices()
        val remote=entry.online?.let { row ->
            val ids=row.sources.intersect(allowed)
            if(ids.isEmpty())null else if(ids==row.sources)row else {
                val same= row.nativeIds.keys.firstOrNull() in ids
                row.copy(sources=ids,nativeIds=row.nativeIds.filterKeys {it in ids},
                    facts=if(same)row.facts else NativeFacts(),genres=if(same)row.genres else emptyList())
            }
        }
        val personal=entry.personal.filter { it.source in current.allowedLists() }
        if(profiles.active.value.kids) {
            val item=personal.firstOrNull() ?: return
            val visit=profiles.selection
            val origin=screens.lastOrNull()
            work.launch {
                val query=VideoQuery(source=item.source,series=item.series.takeIf {item.isSeries},
                    id=item.id.takeUnless {item.isSeries},collapseSeries=item.isSeries,limit=1,
                    includeHidden=current.currentQuery().hiddenOnly)
                val allowed=repository.videos(query).rows.firstOrNull() ?: return@launch
                if(visit!=profiles.selection || screens.lastOrNull()!==origin || !host.isOpen)return@launch
                if(autoplay && !allowed.isSeries)play(allowed,false) else details(allowed)
            }
            return
        }
        val preferred=when {
            entry.point!=null -> OnlineSource.RAKUTEN.name
            autoplay || entry.continuing -> personal.firstOrNull { it.resume>0 }?.key
            else -> null
        }
        val selection=TitleSelection.create(remote,personal,services,preferred) ?: run {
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
        val origin=listing ?: return
        val sources=origin.allowedLists()
        val providers=origin.allowedServices()
        val showingHidden=origin.currentQuery().hiddenOnly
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
            if(current())showUnified(rule=selection.copy(sources=sources),label=label)
        },{selection->
            if(tvSeries && host.currentView!==view)host.back()
            details(selection)
        },catalog,{ card ->
            if(tvSeries && host.currentView!==view)host.back()
            if(current())openTitle(card)
        },sources,providers)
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
                        VideoVersions(activity,work,repository,mobile,sources) {alternative->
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
                        origin.useSavedPriority()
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
                            val expanded = catalog.alternatives(remote,providers)
                            if (current() && expanded != editions?.online && expanded.sources.all(services::active)) {
                                editions = (editions ?: selection).copy(online = expanded)
                                screen.selection = editions
                                bind()
                            }
                        }
                    }
                }
                if(editions?.personal.isNullOrEmpty() && sources.isNotEmpty() && copyJob?.isActive!=true) {
                    copyJob=work.launch {
                        val found=try {repository.libraryCopy(remote,sources)}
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
                            val page=try {repository.videos(VideoQuery(sources=sources,versionKey=current.versionKey,details=false,limit=1))}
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
        val visit=profiles.selection
        work.launch {try {
            val channel=repository.channel(item.id,item.source)
            if(visit!=profiles.selection || origin!==screens.lastOrNull() || !host.isOpen)return@launch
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

    fun save(out:Bundle) {
        out.putString("video_profile",profiles.active.value.id)
        out.putParcelableArrayList("video_routes",ArrayList(screens.map {screen->Bundle().apply {
            putString("kind",screen.kind)
            putString("label",screen.label)
            screen.save(this)
            screen.item?.let {putString("source",it.source);putString("id",it.id);putString("series",it.series)}
        }}))
    }

    fun close() {
        disposed=true
        menus.close()
        while(screens.isNotEmpty())removeTop()
        backdrop?.show(null)
        jobs.cancel()
        artwork.close()
    }

    companion object {
        const val TAG="lume_video_catalog"
        private fun readQuery(saved:Bundle?)=saved?.getString("video_rule")?.let {
            runCatching {VideoRules.decode(org.json.JSONObject(it))}.getOrNull()
        } ?: VideoQuery(source=saved?.getString("video_source"),group=saved?.getString("video_group"),text=saved?.getString("video_query").orEmpty(),
            genre=saved?.getString("video_genre"),groupAliases=saved?.getStringArrayList("video_aliases").orEmpty(),
            kind=saved?.getString("video_kind")?.let {runCatching {VodKind.valueOf(it)}.getOrNull()},shelf=saved?.getString("video_shelf")?.let {runCatching {VideoShelf.valueOf(it)}.getOrNull()} ?: VideoShelf.ALL,
            order=saved?.getString("video_order")?.let {runCatching {VideoOrder.valueOf(it)}.getOrNull()} ?: VideoOrder.PLAYLIST,series=saved?.getString("video_series"),season=saved?.getInt("video_season")?.takeIf {saved.containsKey("video_season")},collapseSeries=saved?.getBoolean("video_collapse",true) ?: true)
    }
}
