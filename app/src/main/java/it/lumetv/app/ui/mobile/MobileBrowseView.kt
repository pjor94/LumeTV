package it.lumetv.app.ui.mobile

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Bundle
import android.os.Parcelable
import android.text.Editable
import android.text.InputFilter
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.ViewCompat
import it.lumetv.app.R
import it.lumetv.app.data.ChannelLogoRepository
import it.lumetv.app.data.ChannelPersonalization
import it.lumetv.app.data.DiscoveryEngine
import it.lumetv.app.data.DiscoveryPeriod
import it.lumetv.app.data.GuideSchedule
import it.lumetv.app.data.LiveMatching
import it.lumetv.app.data.LiveOrder
import it.lumetv.app.data.LivePreferences
import it.lumetv.app.data.PersonalCatalogQuery
import it.lumetv.app.data.Programme
import it.lumetv.app.data.ProgrammeWindow
import it.lumetv.app.data.RadioCatalog
import it.lumetv.app.ui.TvStyle
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.Channel
import kotlinx.coroutines.Job

enum class MobileSection(val label: String, val icon: Int) {
    CHANNELS("Canali", R.drawable.ic_mobile_channels),
    RADIO("Radio", R.drawable.ic_mobile_radio),
    FAVORITES("Preferiti", R.drawable.ic_mobile_heart),
    GUIDE("Guida", R.drawable.ic_mobile_guide),
    DISCOVER("Scopri", R.drawable.ic_mobile_discover),
}

/** Phone navigation and projections of the same catalog/EPG used by the TV interface. */
@SuppressLint("ViewConstructor")
class MobileBrowseView(
    context: Context,
    logos: ChannelLogoRepository,
    private val favorite: (Channel) -> Boolean,
    private val choose: (MobileBrowseItem) -> Unit,
    toggleFavorite: (Channel) -> Unit,
    private val refresh: () -> Unit,
    options: () -> Unit,
    showUpdates: () -> Unit,
) : LinearLayout(context) {
    var section = MobileSection.CHANNELS
        private set
    private var family = "Tutti"
    private var channelMode = "Tutti"
    private val live=LivePreferences(context)
    private val liveUi=context.getSharedPreferences("mobile_channels", Context.MODE_PRIVATE)
    private var compactRows=liveUi.getBoolean("compact", false)
    private var sourceId = context.getSharedPreferences("lume", Context.MODE_PRIVATE).getString("catalog_source", "builtin") ?: "builtin"
    private var sourceGroup: String? = live.group(sourceId)
    private var sourceNames = emptyMap<String, String>()
    private var videoAvailable=false
    private var videoSelected=false
    private var filtersExpanded=false
    private var restoringControls=false
    private val channelCount=java.text.NumberFormat.getIntegerInstance(java.util.Locale.ITALY)
    private var hasActiveFilters=false
    private val sectionStates=linkedMapOf<MobileSection,Bundle>()
    var sourceChooser: ((String, it.lumetv.core.MediaKind?, (String) -> Unit) -> Unit)? = null
    var openVideoLibrary:()->Unit={}
    var manageChannels:()->Unit={}
    var manageLive:(String,String?)->Unit={_,_->}
    var chooseLiveFilters:(String,(Int?,String?)->Unit)->Unit={_,_->}
    var openRemote:()->Unit={}
    var catalogPager:it.lumetv.app.ui.PersonalCatalog?=null
    var favoriteIds:()->Set<String> = {emptySet()}
    var choosePersonalGroup:((String,it.lumetv.core.MediaKind,(String)->Unit)->Unit)?=null
    var chooseLiveGroup:((String,(String)->Unit)->Unit)?=null
    var liveSearch:((String,String?,String,(String,String?)->Unit)->Unit)?=null
    var locateChannel:((Channel,PersonalCatalogQuery,(Int)->Unit)->Job)?=null
    var channelActions:(MobileBrowseItem)->Unit={}
    var choosePersonalChannel:((String,(Channel)->Unit)->Unit)?=null
    private var selectedPersonalGuide:Channel?=null
    var onProgrammeSearch:(Channel)->Unit={}
    var onGuideWindow:(List<Channel>,Long,Long)->Unit={_,_,_->}
    private var requestedGuide=""
    private var guideDay=0
    var trackModal: ((AlertDialog) -> Unit)? = null
    private val sourceControls = LinearLayout(context)
    private val details=LinearLayout(context).apply {orientation=VERTICAL;visibility=GONE}
    private val detailsScroll=android.widget.ScrollView(context).apply {addView(details);visibility=GONE;isSaveEnabled=false}
    private val filterSheet=FrameLayout(context).apply {
        visibility=GONE
        setBackgroundColor(0x88000000.toInt())
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { closeFilters() }
    }
    private val sheetHeader=LinearLayout(context).apply {gravity=Gravity.CENTER_VERTICAL}
    private val channelControls=LinearLayout(context).apply {orientation=VERTICAL}
    private val sourceButton = MobileStyle.button(context, "Lista: Catalogo Lume") {
        closeFilters()
        sourceChooser?.invoke(sourceId, if (section == MobileSection.RADIO) it.lumetv.core.MediaKind.RADIO else it.lumetv.core.MediaKind.TV) { selected ->
            sourceId = selected; sourceGroup = null; family = "Tutti"; guideChannelId = null;filtersExpanded=false
            if(section==MobileSection.CHANNELS){
                channelMode="Tutti"
                sourceGroup=live.group(selected)
            }
            context.getSharedPreferences("lume", Context.MODE_PRIVATE).edit().putString("catalog_source", selected).apply()
            buildFilters(); renderRows(true)
        }
    }
    private val groupButton = MobileStyle.button(context, "Tutti i gruppi") {
        if(section==MobileSection.CHANNELS && sourceId=="builtin"){
            closeFilters()
            val hidden=live.hidden(sourceId).toSet()
            val items=(listOf("Rai","Mediaset")+live.edits.groups(sourceId).keys).distinct().filterNot {it in hidden}
            AlertDialog.Builder(context).setTitle("Gruppi di Canali")
                .setSingleChoiceItems((listOf("Tutti i gruppi")+items).toTypedArray(),items.indexOf(sourceGroup ?: family)+1){dialog,n->
                    dialog.dismiss();selectGroup(items.getOrNull(n-1))
                }.setNegativeButton("Annulla",null).show().also {trackModal?.invoke(it)}
            return@button
        }
        if(section==MobileSection.CHANNELS && sourceId!="builtin"){
            closeFilters()
            chooseLiveGroup?.invoke(sourceId) { selectGroup(it.takeIf(String::isNotEmpty)) }
            return@button
        }
        if(sourceId!="builtin" && choosePersonalGroup!=null) {
            choosePersonalGroup?.invoke(sourceId,if(section==MobileSection.RADIO)it.lumetv.core.MediaKind.RADIO else it.lumetv.core.MediaKind.TV){selected->
                sourceGroup=selected.takeUnless {it=="Tutti i gruppi"};guideChannelId=null;filtersExpanded=false;renderRows(true)}
            return@button
        }
        val groups = it.lumetv.core.CatalogSelection.channels(channels, sourceId).filter { it.isRadio == (section == MobileSection.RADIO) }.flatMap { it.groups }.distinct().sorted()
        android.app.AlertDialog.Builder(context).setTitle("Scegli il gruppo")
            .setSingleChoiceItems((listOf("Tutti i gruppi") + groups).toTypedArray(), sourceGroup?.let { groups.indexOf(it) + 1 } ?: 0) { dialog, index ->
                sourceGroup = if (index == 0) null else groups[index - 1]; guideChannelId = null
                dialog.dismiss(); renderRows(true)
            }.setNegativeButton("Annulla", null).show().also { trackModal?.invoke(it) }
    }
    private var radioFilter = "Tutte"
    private var recentIds = emptyList<String>()
    private var period = DiscoveryPeriod.NOW
    private var discoveryFavorites = false
    private var guideEvening = false
    private var guideChannelId: String? = null
    private var channels = emptyList<Channel>()
    private var programmes = emptyMap<String, List<Programme>>()
    private var currentId: String? = null
    private var loaded = false
    private var catalogLoadingMessage:String?=null
    private var guideStatus = ""
    private var personalGuideMessages=emptyMap<String,String>()
    private var pendingScroll: Parcelable? = null
    private var pendingPosition:Int?=null
    private var pendingTop=0
    private data class LiveAnchor(val channel:Channel,val position:Int,val top:Int)
    private var pendingId:String?=null
    private var playbackAnchor:LiveAnchor?=null
    private var editingAnchor:LiveAnchor?=null
    private var locating:Job?=null
    private val heading = TvStyle.text(context, "Canali", 28f, bold = true)
    private val summary = TvStyle.text(context, "Carico i tuoi canali…", 13f, TvStyle.muted)
    private val search = EditText(context)
    private val searchRow=LinearLayout(context).apply {gravity=Gravity.CENTER_VERTICAL}
    private var headingCollapsed = false
    private val headingRow=LinearLayout(context).apply {gravity=Gravity.CENTER_VERTICAL}
    private val filterButton=MobileStyle.button(context,"Filtri") {
        if(section==MobileSection.CHANNELS){
            hideKeyboard()
            filtersExpanded=true
            adaptHeight()
            detailsScroll.scrollTo(0,0)
        }else{
            filtersExpanded=!filtersExpanded
            renderRows()
        }
    }
    private val clearButton=MobileStyle.icon(context,R.drawable.ic_mobile_close,"Azzera filtri"){
        if(section==MobileSection.CHANNELS)search.setText("") else clearFilters()
    }
    private val orderButton=MobileStyle.button(context,"Ordine") {chooseOrder()}
    private val qualityButton=MobileStyle.button(context,"Qualità e lingua") {
        closeFilters()
        val source=sourceId
        chooseLiveFilters(source){quality,market->
            if(section==MobileSection.CHANNELS && !videoSelected && sourceId==source) {
                live.setFilters(source,quality,market)
                renderRows(true)
            }
        }
    }
    private val sheetReset=MobileStyle.button(context,"Azzera filtri"){closeFilters();clearFilters()}
    private val refreshButton=MobileStyle.button(context,"Aggiorna catalogo",action=refresh)
    private val compactButton=MobileStyle.button(context,"Vista compatta") {
        compactRows=!compactRows
        liveUi.edit().putBoolean("compact",compactRows).apply()
        filtersExpanded=false
        renderRows()
    }
    private val searchOptions=MobileStyle.button(context,"Ricerca completa"){openLiveSearch()}.quickStyle()
    private val allGroups=MobileStyle.button(context,"Cerca in tutti i gruppi"){selectGroup(null)}.quickStyle()
    private val resetSearch=MobileStyle.button(context,"Azzera filtri"){clearFilters()}.quickStyle()
    private val scopeLabel=TvStyle.text(context,"",13f,TvStyle.muted).apply {maxLines=2;ellipsize=TextUtils.TruncateAt.END}
    private val brandToolbar:LinearLayout
    private val compactOptions=MobileStyle.icon(context,R.drawable.ic_mobile_more,"Opzioni",options).apply {visibility=GONE}
    private val compactRemote=MobileStyle.icon(context,R.drawable.ic_remote_controller,"Telecomando") {openRemote()}.apply {visibility=GONE}
    private val filters = LinearLayout(context)
    private val quickFilters = LinearLayout(context)
    private val quickScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled=false
        addView(quickFilters)
    }
    private val quickRow = LinearLayout(context).apply {gravity=Gravity.CENTER_VERTICAL}
    private val quickManage = MobileStyle.icon(context,R.drawable.ic_channel_manage,"Gestisci canali e preferiti"){manageChannels()}
    private val liveManage = MobileStyle.button(context,"Gestisci"){openManagement()}.quickStyle().apply {
        contentDescription="Gestisci canali e preferiti"
        setTextColor(TvStyle.accent)
    }
    private val guideSelector = LinearLayout(context)
    private val guideChannel = MobileStyle.button(context, "Scegli un canale") { chooseGuideChannel() }
    private val navigation = LinearLayout(context).apply {tag="mobile_navigation"}
    private val emptyTitle = TvStyle.text(context, "", 21f, bold = true)
    private val emptyCopy = TvStyle.text(context, "", 15f, TvStyle.muted)
    private val emptyAction = MobileStyle.button(context, "Aggiorna") {
        val selected = channels.firstOrNull { it.id == guideChannelId }
        if (section == MobileSection.GUIDE && selected != null) choose(MobileBrowseItem(selected, channelRow = true))
        else refresh()
    }
    private val empty = LinearLayout(context)
    private val updateNotice = MobileStyle.button(context, "Nuova versione disponibile", action = showUpdates).apply { visibility = GONE }
    private val adapter = MobileChannelAdapter(logos, favorite, {item->
        if(section==MobileSection.CHANNELS)preparePlayback(item.channel)
        choose(item)
    }, toggleFavorite)
    private val list = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context)
        adapter = this@MobileBrowseView.adapter
        itemAnimator = null
        clipToPadding = false
        setPadding(0, 0, 0, context.dp(12))
        addOnScrollListener(object:RecyclerView.OnScrollListener(){
        override fun onScrollStateChanged(view:RecyclerView, newState:Int) {
            if(newState==RecyclerView.SCROLL_STATE_DRAGGING && section==MobileSection.CHANNELS){
                locating?.cancel()
                editingAnchor=null
            }
        }
        override fun onScrolled(view:RecyclerView,dx:Int,dy:Int){
            val manager=layoutManager as LinearLayoutManager
            if (section == MobileSection.CHANNELS && !videoSelected && resources.configuration.screenHeightDp >= 480) {
                val collapse = when {
                    !view.canScrollVertically(-1) || dy < -context.dp(3) -> false
                    dy > 0 && manager.findFirstVisibleItemPosition() > 0 -> true
                    else -> headingCollapsed
                }
                if (collapse != headingCollapsed) {
                    headingCollapsed = collapse
                    headingRow.visibility = if (collapse) GONE else VISIBLE
                }
            }
            this@MobileBrowseView.adapter.catalog?.viewport((manager.findFirstVisibleItemPosition()-this@MobileBrowseView.adapter.items.size).coerceAtLeast(0),
                (manager.findLastVisibleItemPosition()-this@MobileBrowseView.adapter.items.size).coerceAtLeast(0))
            if(section!=MobileSection.GUIDE)requestVisibleGuide()
        }})
    }
    private val content: LinearLayout
    val videoContainer=FrameLayout(context)
    var onSectionSelected:()->Unit={}
    fun showVideo(value:Boolean){
        if(value)closeFilters()
        videoSelected=value;content.visibility=if(value)GONE else VISIBLE;updateNavigationSelection()
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(TvStyle.background)
        isFocusableInTouchMode = true
        val toolbar = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(20), context.dp(4), context.dp(8), 0)
        }
        brandToolbar=toolbar
        toolbar.addView(ImageView(context).apply {
            setImageResource(R.drawable.lume_wordmark)
            scaleType = ImageView.ScaleType.FIT_START
            contentDescription = "Lume TV"
        }, LayoutParams(context.dp(100), context.dp(36)))
        toolbar.addView(View(context), LayoutParams(0, 1, 1f))
        toolbar.addView(MobileStyle.icon(context,R.drawable.ic_remote_controller,"Telecomando") {openRemote()},
            LayoutParams(context.dp(48),context.dp(48)).apply {rightMargin=context.dp(8)})
        toolbar.addView(MobileStyle.icon(context, R.drawable.ic_mobile_refresh, "Aggiorna canali, guida TV e catalogo video", refresh), LayoutParams(context.dp(48), context.dp(48)))
        toolbar.addView(MobileStyle.icon(context, R.drawable.ic_mobile_more, "Opzioni", options), LayoutParams(context.dp(48), context.dp(48)))
        addView(toolbar, LayoutParams(-1, -2))

        content = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(20), context.dp(16), context.dp(20), 0)
        }
        headingRow.addView(heading,LayoutParams(0,-2,1f))
        heading.maxLines=1;heading.ellipsize=android.text.TextUtils.TruncateAt.END
        summary.maxWidth=context.dp(150);summary.maxLines=2;summary.ellipsize=android.text.TextUtils.TruncateAt.END
        headingRow.addView(summary,LayoutParams(-2,-2).apply {leftMargin=context.dp(12)})
        content.addView(headingRow)
        content.addView(updateNotice, LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        search.apply {
            textSize = 16f
            setTextColor(TvStyle.white); setHintTextColor(TvStyle.muted)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            filters = arrayOf(InputFilter.LengthFilter(120))
            isSaveEnabled = false
            background = TvStyle.rounded(TvStyle.surface, context.dp(12).toFloat())
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
            compoundDrawablePadding = context.dp(10)
            val icon = context.getDrawable(R.drawable.ic_mobile_search)!!.mutate().apply { setTint(TvStyle.muted) }
            setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {if(!restoringControls)renderRows(true)}
                override fun afterTextChanged(s: Editable?) = Unit
            })
            setOnFocusChangeListener { _,focused ->
                updateSearchActions()
                if(focused && section==MobileSection.CHANNELS)quickScroll.scrollTo(0,0)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    if(section==MobileSection.CHANNELS)rememberQuery()
                    hideKeyboard(); true
                } else false
            }
        }
        search.minimumHeight = context.dp(48)
        searchRow.addView(search,LayoutParams(0,context.dp(48),1f))
        searchRow.addView(filterButton,LayoutParams(-2,context.dp(48)))
        searchRow.addView(clearButton,LayoutParams(context.dp(48),context.dp(48)))
        searchRow.addView(compactRemote,LayoutParams(context.dp(48),context.dp(48)).apply {leftMargin=context.dp(8);rightMargin=context.dp(8)})
        searchRow.addView(compactOptions,LayoutParams(context.dp(48),context.dp(48)))
        content.addView(searchRow, LayoutParams(-1, -2).apply { topMargin = context.dp(8); bottomMargin = context.dp(4) })
        content.addView(scopeLabel,LayoutParams(-1,-2))
        quickRow.addView(quickScroll,LayoutParams(0,-2,1f))
        quickRow.addView(quickManage,LayoutParams(context.dp(48),context.dp(48)))
        quickRow.addView(liveManage,LayoutParams(-2,-2))
        content.addView(quickRow,LayoutParams(-1,-2))
        val filterScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(this@MobileBrowseView.filters)
        }
        sheetHeader.addView(TvStyle.text(context,"Filtri e vista",19f,bold=true).apply {
            ViewCompat.setAccessibilityHeading(this,true)
        },LayoutParams(0,-2,1f).apply {leftMargin=context.dp(16)})
        ViewCompat.setAccessibilityPaneTitle(filterSheet,"Filtri e vista")
        sheetHeader.addView(MobileStyle.icon(context,R.drawable.ic_mobile_close,"Chiudi filtri"){closeFilters()},LayoutParams(context.dp(48),context.dp(48)))
        details.addView(sheetHeader,LayoutParams(-1,-2))
        details.addView(filterScroll, LayoutParams(-1, -2))
        sourceControls.orientation=VERTICAL
        sourceControls.addView(sourceButton, LayoutParams(-1,-2))
        sourceControls.addView(groupButton, LayoutParams(-1,-2))
        details.addView(sourceControls, LayoutParams(-1, -2))
        fun divider() {
            channelControls.addView(View(context).apply {setBackgroundColor(TvStyle.raised)},
                LayoutParams(-1,context.dp(1)).apply {marginStart=context.dp(16);marginEnd=marginStart})
        }
        fun entry(button:TextView){
            button.sheetStyle(true)
            channelControls.addView(button,LayoutParams(-1,-2))
        }
        entry(qualityButton)
        entry(MobileStyle.button(context,"Cerca canali, gruppi e programmi"){openLiveSearch()})
        divider()
        entry(orderButton)
        entry(compactButton)
        divider()
        entry(MobileStyle.button(context,"Gestisci canali"){openManagement()})
        sheetReset.setTextColor(TvStyle.accent)
        channelControls.addView(sheetReset,LayoutParams(-1,-2))
        details.addView(channelControls,LayoutParams(-1,-2))
        details.addView(refreshButton,LayoutParams(-1,context.dp(48)))
        content.addView(detailsScroll, LayoutParams(-1, -2))
        guideSelector.gravity = Gravity.CENTER_VERTICAL
        guideChannel.apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        guideSelector.addView(guideChannel, LayoutParams(0, -2, 1f))
        guideSelector.addView(MobileStyle.icon(context, R.drawable.ic_mobile_play, "Guarda il canale selezionato") {
            channels.firstOrNull { it.id == guideChannelId }?.let { choose(MobileBrowseItem(it, channelRow = true)) }
        }, LayoutParams(context.dp(48), context.dp(48)))
        content.addView(guideSelector, LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
        val body = FrameLayout(context)
        body.addView(list, FrameLayout.LayoutParams(-1, -1))
        empty.apply {
            orientation = VERTICAL; gravity = Gravity.CENTER
            setPadding(context.dp(12), context.dp(16), context.dp(12), context.dp(24))
            emptyTitle.gravity = Gravity.CENTER
            emptyCopy.gravity = Gravity.CENTER
            addView(emptyTitle, LayoutParams(-1, -2))
            addView(emptyCopy, LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
            addView(emptyAction, LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
        }
        body.addView(empty, FrameLayout.LayoutParams(-1, -1))
        content.addView(body, LayoutParams(-1, 0, 1f).apply { topMargin = context.dp(8) })
        videoContainer.addView(content,FrameLayout.LayoutParams(-1,-1))
        videoContainer.addView(filterSheet,FrameLayout.LayoutParams(-1,-1))
        addView(videoContainer, LayoutParams(-1, 0, 1f))
        addView(View(context).apply { setBackgroundColor(TvStyle.raised) }, LayoutParams(-1, context.dp(1)))
        navigation.apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(4))
        }
        addView(navigation, LayoutParams(-1, -2))
        buildNavigation()
        buildFilters()
        adaptHeight()
        requestFocus()
    }

    private fun TextView.sheetStyle(enabled:Boolean) {
        gravity=if(enabled)Gravity.CENTER_VERTICAL or Gravity.START else Gravity.CENTER
        compoundDrawablePadding=if(enabled)context.dp(12) else 0
        setCompoundDrawablesRelativeWithIntrinsicBounds(0,0,if(enabled)R.drawable.ic_mobile_chevron else 0,0)
    }

    private fun TextView.quickStyle()=apply {
        setPaddingRelative(context.dp(10),paddingTop,context.dp(10),paddingBottom)
    }

    private fun openManagement(){
        closeFilters()
        hideKeyboard()
        editingAnchor=visibleAnchor()
        manageLive(sourceId,sourceGroup.takeUnless {channelMode=="Preferiti"})
    }

    fun submit(channels: List<Channel>, programmes: Map<String, List<Programme>>, currentId: String?, loaded: Boolean = true, recentIds: List<String> = emptyList()) {
        this.channels = ChannelPersonalization.get(context).visible(channels); this.programmes = programmes; this.currentId = currentId; this.loaded = loaded
        if(selectedPersonalGuide?.let {ChannelPersonalization.get(context).isHidden(it)}==true)selectedPersonalGuide=null
        this.recentIds = recentIds
        if (guideChannelId==null || selectedPersonalGuide?.id!=guideChannelId && channels.none { !it.isRadio && it.id == guideChannelId }) guideChannelId = currentId?.takeIf { id -> channels.any { !it.isRadio && it.id == id } }
            ?: channels.firstOrNull { !it.isRadio }?.id
        renderRows()
        restorePendingScroll()
    }

    fun setSourceNames(names: Map<String, String>) { sourceNames = names; adapter.sourceNames = names }

    fun navigate(value: MobileSection) {
        onSectionSelected()
        hideKeyboard()
        closeFilters()
        if(value==section)return
        cancelLiveRestore()
        val previous=Bundle();writeState(previous);sectionStates[section]=previous
        sectionStates[value]?.let {restoreState(it);return}
        if(section==MobileSection.CHANNELS)sourceGroup=null
        if (value == MobileSection.CHANNELS && family in listOf("TV", "Radio")) family = "Tutti"
        if (value == MobileSection.FAVORITES && family !in listOf("Tutti", "TV", "Radio")) family = "Tutti"
        section = value
        restoringControls=true;search.setText("");restoringControls=false
        buildNavigation(); buildFilters(); renderRows(true)
    }

    fun setGuideStatus(message: String) {
        if (message != guideStatus) {
            guideStatus=message
            // This status is displayed by Guide and Discover. A first Canali page is already bound.
            if(section!=MobileSection.CHANNELS)renderRows()
        }
    }
    fun setVideoAvailable(value:Boolean){
        if(videoAvailable==value)return
        val returnToChannels=videoSelected && !value
        videoAvailable=value
        if(returnToChannels)navigate(MobileSection.CHANNELS)
        buildNavigation()
    }
    fun setCatalogLoadingMessage(message:String?){if(catalogLoadingMessage!=message){catalogLoadingMessage=message;if(!loaded)renderRows()}}
    fun setPersonalGuideMessages(messages:Map<String,String>){
        if(personalGuideMessages!=messages){
            personalGuideMessages=messages
            if(section!=MobileSection.CHANNELS)renderRows()
        }
    }
    private fun clearFilters() {
        if(section==MobileSection.CHANNELS){live.setGroup(sourceId,null);live.setFilters(sourceId,null,null)}
        family="Tutti";channelMode="Tutti";radioFilter="Tutte";sourceGroup=null;guideDay=0;guideEvening=false;discoveryFavorites=false
        restoringControls=true;search.setText("");restoringControls=false
        catalogPager?.resetPosition();pendingPosition=0;pendingTop=0
        buildFilters();renderRows(true)
    }
    val isFiltering get()=section==MobileSection.CHANNELS && filtersExpanded && !videoSelected
    val isCompact get()=compactRows
    val initialChannelSource get()=sourceId.takeIf { section==MobileSection.CHANNELS && channelMode=="Tutti" && !videoSelected }
    fun closeFilters():Boolean {
        if(!isFiltering)return false
        filtersExpanded=false
        filterButton.isSelected=hasActiveFilters
        filterButton.background=MobileStyle.ripple(context,filterButton.isSelected)
        adaptHeight()
        return true
    }

    fun preparePlayback(channel:Channel){
        if(section!=MobileSection.CHANNELS || channel.isRadio || channel.isVod)return
        rememberQuery()
        live.selectGroupForZap(channel.sourceId,channelGroup(channel))
    }

    fun channelGroup(channel:Channel)=sourceGroup?.takeIf {
        channelMode!="Preferiti" && (it in channel.groups || !channel.isPersonal && it==channel.family)
    }

    private fun rememberQuery(){
        val q=search.text.toString().trim()
        if(q.isNotEmpty())live.remember(sourceId,q)
    }

    private fun openLiveSearch(){
        closeFilters()
        hideKeyboard()
        val source=sourceId
        val scope=sourceGroup ?: if(source=="builtin")family.takeUnless {it=="Tutti"} else null
        liveSearch?.invoke(source,scope.takeUnless {channelMode=="Preferiti"},search.text.toString().trim()) {text,group->
            if(section==MobileSection.CHANNELS && source==sourceId) {
                restoringControls=true
                search.setText(text);search.setSelection(search.length())
                restoringControls=false
                selectGroup(group)
            }
        }
    }

    private fun selectGroup(group:String?){
        sourceGroup=group
        channelMode="Tutti"
        family="Tutti"
        live.setGroup(sourceId,sourceGroup)
        filtersExpanded=false
        buildFilters()
        renderRows(true)
    }

    fun applyLiveFilters(source:String,quality:Int?,market:String?) {
        live.setFilters(source,quality,market)
        val switching=sourceId!=source
        sourceId=source
        context.getSharedPreferences("lume",Context.MODE_PRIVATE).edit().putString("catalog_source",source).apply()
        sourceGroup=live.group(source)
        channelMode="Tutti";family="Tutti"
        if(switching) {
            restoringControls=true;search.setText("");restoringControls=false
        }
        buildFilters();renderRows(true)
    }

    /** Look at visible holders only. A 200k playlist should cost no more here than a short one. */
    private fun visibleAnchor(preferred:Channel?=null):LiveAnchor? {
        if(section!=MobileSection.CHANNELS || videoSelected)return null
        val manager=list.layoutManager as LinearLayoutManager
        val first=manager.findFirstVisibleItemPosition()
        if(first<0)return null
        var fallback:LiveAnchor?=null
        for(index in first..manager.findLastVisibleItemPosition()){
            val row=manager.findViewByPosition(index) ?: continue
            val item=adapter.itemAt(index)?.channel ?: continue
            val anchor=LiveAnchor(item,index,manager.getDecoratedTop(row)-list.paddingTop)
            if(preferred==null || preferred.id==item.id)return anchor
            if(fallback==null)fallback=anchor
        }
        return fallback
    }

    fun rememberPlaybackPosition() {
        playbackAnchor=visibleAnchor()
    }

    fun restorePlaybackPosition() {
        val anchor=playbackAnchor ?: return
        playbackAnchor=null
        if(section==MobileSection.CHANNELS && !videoSelected)restoreAnchor(anchor,reload=false)
    }

    private fun cancelLiveRestore(){
        locating?.cancel()
        if(pendingId!=null){pendingId=null;pendingPosition=null}
        editingAnchor=null
    }

    private fun cachedPosition(id:String):Int? =
        adapter.catalog?.indexOf {it.id==id} ?: adapter.items.indexOfFirst {it.channel.id==id}.takeIf {it>=0}

    private fun restoreAnchor(anchor:LiveAnchor,reload:Boolean) {
        locating?.cancel()
        val source=sourceId
        val group=sourceGroup
        val mode=channelMode
        val term=search.text.toString().trim()
        fun apply(index:Int) {
            if(section!=MobileSection.CHANNELS || videoSelected || sourceId!=source || sourceGroup!=group ||
                channelMode!=mode || term!=search.text.toString().trim())return
            val target=if(index<0)anchor.position else index
            if(reload && (source!="builtin" || mode=="Preferiti")){
                // Invalidate only the active page. Keep positions for other groups and searches.
                catalogPager?.data?.close()
                catalogPager?.restore(target)
            }
            pendingId=anchor.channel.id
            pendingPosition=target
            pendingTop=anchor.top
            if(reload)renderRows()
            restorePendingScroll()
        }
        val locate=locateChannel
        val cached=if(reload)null else cachedPosition(anchor.channel.id)
        if(cached!=null)apply(cached)
        else if(anchor.channel.isPersonal && source==anchor.channel.sourceId && mode=="Tutti" && term.isBlank() && locate!=null) {
            val query=live.query(PersonalCatalogQuery(source=source,group=group,kind=anchor.channel.kind))
            locating=locate(anchor.channel,query,::apply)
        }else apply(anchor.position)
    }

    fun liveEdited(channel:Channel?=null){
        if(section!=MobileSection.CHANNELS || videoSelected)return
        val anchor=visibleAnchor(channel) ?: editingAnchor
        editingAnchor=anchor
        sourceGroup=live.group(sourceId)
        buildFilters()
        if(anchor!=null)restoreAnchor(anchor,reload=true)
        else renderRows()
    }

    fun refreshPinned(){
        if(section!=MobileSection.CHANNELS || videoSelected || sourceId=="builtin")return
        if(sourceGroup?.let {it in live.hidden(sourceId)}==true)selectGroup(null) else buildFilters()
    }

    private fun chooseOrder(){
        val entries=LiveOrder.entries
        AlertDialog.Builder(context).setTitle("Ordine dei canali")
            .setSingleChoiceItems(entries.map {it.label}.toTypedArray(),entries.indexOf(live.order(sourceId,sourceGroup))) {dialog,index->
                dialog.dismiss()
                closeFilters()
                if(entries[index]!=live.order(sourceId,sourceGroup))reorder(entries[index])
            }.apply {
                if (adapter.itemCount > 50) setNeutralButton("Vai alla posizione") { _, _ ->
                    val jump = it.lumetv.app.ui.showLivePosition(context, adapter.itemCount) { index ->
                        closeFilters()
                        if (adapter.itemCount > 0) {
                            val target = index.coerceAtMost(adapter.itemCount - 1)
                            adapter.catalog?.ensure(target - adapter.items.size)
                            (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(target, 0)
                        }
                    }
                    trackModal?.invoke(jump)
                }
            }.setNegativeButton("Annulla",null).show().also { trackModal?.invoke(it) }
    }

    /** Preserve the first visible channel by ID without walking preceding pages.
     * At the top the user wants to see the beginning of the new order. */
    private fun reorder(order:LiveOrder) {
        val anchor=visibleAnchor()?.takeIf {it.position>0 && search.text.isNullOrBlank()}
        live.setOrder(sourceId,order,sourceGroup)
        if(anchor!=null)restoreAnchor(anchor,reload=true)
        else {
            if(sourceId!="builtin")catalogPager?.restore(0)
            renderRows(true)
        }
    }

    private fun updateSearchActions(){
        val active=section==MobileSection.CHANNELS && (search.hasFocus() || !search.text.isNullOrBlank())
        searchOptions.visibility=if(active)VISIBLE else GONE
        allGroups.visibility=if(active && channelMode!="Preferiti" && (sourceGroup!=null || family!="Tutti"))VISIBLE else GONE
        resetSearch.visibility=if(active && !search.text.isNullOrBlank())VISIBLE else GONE
    }
    fun showUpdate(version: String?) {
        updateNotice.text = version?.let { "Lume TV $it è disponibile · Aggiorna" }.orEmpty()
        updateNotice.visibility = if (version == null) GONE else VISIBLE
    }
    fun refreshLogos() { adapter.refresh() }
    fun reloadCatalog(){renderRows(true)}
    fun catalogChanged(change:it.lumetv.app.ui.ContinuousCatalog.Change){post {
        val pages=adapter.catalog
        if(!change.sizeChanged && pages!=null && pages.size>0 && section==MobileSection.CHANNELS && !videoSelected) {
            // Filling a prefetched block must not rebuild filters or re-issue the current query.
            val count=minOf(change.count,pages.size-change.start)
            if(count>0)adapter.notifyItemRangeChanged(change.start,count)
            requestVisibleGuide()
        }else renderRows(catalogChange=change)
        restorePendingScroll()
    }}
    private fun restorePendingScroll(){
        if(!loaded || adapter.catalog?.let {it.loading && it.size==0}==true)return
        if(section==MobileSection.CHANNELS && channelMode=="Recenti" && sourceId!="builtin" && catalogPager?.loading==true)return
        if(adapter.itemCount==0){
            if(pendingId!=null){pendingId=null;pendingPosition=null;pendingScroll=null}
            return
        }
        pendingPosition?.let {position->
            // If hidden or no longer a match, keep its neighbour in the same visual slot.
            val target=(pendingId?.let(::cachedPosition) ?: position).coerceIn(0,adapter.itemCount-1)
            adapter.catalog?.ensure(target)
            (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(target,pendingTop)
            pendingId=null;pendingPosition=null;pendingScroll=null;return
        }
        pendingScroll?.let {list.layoutManager?.onRestoreInstanceState(it);pendingScroll=null}
    }
    val isSearching get() = search.hasFocus()
    fun tick() { renderRows() }
    fun closeSearch(): Boolean {
        if (!search.hasFocus() && search.text.isNullOrEmpty()) return false
        search.setText(""); hideKeyboard(); return true
    }

    fun saveState(out: Bundle) {
        writeState(out)
        val history=Bundle();sectionStates.forEach {(key,value)->history.putBundle(key.name,value)}
        out.putBundle("mobile_sections",history)
    }
    private fun writeState(out:Bundle) {
        out.putString("mobile_source", sourceId); out.putString("mobile_source_group", sourceGroup)
        out.putString("mobile_radio_filter", radioFilter)
        out.putString("mobile_section", section.name); out.putString("mobile_family", family)
        out.putString("mobile_channel_mode",channelMode)
        out.putString("mobile_period", period.name); out.putString("mobile_query", search.text.toString())
        out.putString("mobile_guide_channel", guideChannelId); out.putBoolean("mobile_evening", guideEvening)
        out.putBoolean("mobile_discovery_favorites", discoveryFavorites)
        out.putBoolean("mobile_filters_expanded",filtersExpanded)
        out.putParcelable("mobile_scroll", list.layoutManager?.onSaveInstanceState())
        val manager=list.layoutManager as LinearLayoutManager
        val position=manager.findFirstVisibleItemPosition().coerceAtLeast(0)
        out.putInt("mobile_list_position",position)
        out.putInt("mobile_list_top",manager.findViewByPosition(position)?.let {manager.getDecoratedTop(it)-list.paddingTop} ?: 0)
    }

    @Suppress("DEPRECATION")
    fun restoreState(state: Bundle?) {
        if (state == null) return
        sourceId = state.getString("mobile_source") ?: sourceId; sourceGroup = state.getString("mobile_source_group")
        section = MobileSection.entries.firstOrNull { it.name == state.getString("mobile_section") } ?: MobileSection.CHANNELS
        period = DiscoveryPeriod.entries.firstOrNull { it.name == state.getString("mobile_period") } ?: DiscoveryPeriod.NOW
        family = state.getString("mobile_family")?.takeIf { it in listOf("Tutti", "TV", "Radio", "Rai", "Mediaset", "Recenti") } ?: "Tutti"
        channelMode=state.getString("mobile_channel_mode")?.takeIf {it in listOf("Tutti","Preferiti","Recenti")} ?: if(family=="Recenti")"Recenti" else "Tutti"
        if(family=="Recenti")family="Tutti"
        if (section == MobileSection.CHANNELS) {
            if(sourceId=="builtin" && family in listOf("Rai","Mediaset") && sourceGroup==null)sourceGroup=family
            family="Tutti"
        }
        if (section == MobileSection.FAVORITES && family !in listOf("Tutti", "TV", "Radio")) family = "Tutti"
        radioFilter = state.getString("mobile_radio_filter")?.takeIf { it in listOf("Tutte", "Preferite", "Recenti") } ?: "Tutte"
        guideChannelId = state.getString("mobile_guide_channel")
        guideEvening = state.getBoolean("mobile_evening"); discoveryFavorites = state.getBoolean("mobile_discovery_favorites")
        filtersExpanded=state.getBoolean("mobile_filters_expanded")
        state.getBundle("mobile_sections")?.let {history->MobileSection.entries.forEach {key->history.getBundle(key.name)?.let {sectionStates[key]=it}}}
        restoringControls=true;search.setText(state.getString("mobile_query", ""));restoringControls=false
        pendingScroll = state.getParcelable("mobile_scroll")
        pendingPosition=state.getInt("mobile_list_position").takeIf {state.containsKey("mobile_list_position")}
        pendingTop=state.getInt("mobile_list_top")
        buildNavigation(); buildFilters(); renderRows();restorePendingScroll();adaptHeight()
    }

    private fun buildNavigation() {
        navigation.removeAllViews()
        fun item(label:String,icon:Int,action:()->Unit) {
            val selected = if(label=="Video")videoSelected else !videoSelected && label==navigationSection()
            val item = LinearLayout(context).apply {
                orientation = VERTICAL; gravity = Gravity.CENTER
                setPadding(0, context.dp(7), 0, context.dp(7))
                minimumHeight = context.dp(60)
                isSelected = selected; isFocusable = true; isClickable = true
                tag=label;contentDescription = label
                TvStyle.buttonSemantics(this)
                background = MobileStyle.ripple(context, selected)
                addView(ImageView(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(if (selected) TvStyle.accent else TvStyle.muted)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LayoutParams(context.dp(22), context.dp(22)))
                addView(TvStyle.text(context, label, 12f, if (selected) TvStyle.accent else TvStyle.muted, selected).apply {
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LayoutParams(-2, -2).apply { topMargin = context.dp(5) })
                setOnClickListener { action() }
            }
            val margin=context.dp(if(videoAvailable)1 else 3)
            navigation.addView(item, LayoutParams(0, -2, 1f).apply { leftMargin=margin;rightMargin=margin })
        }
        MobileSection.entries.filterNot {it==MobileSection.FAVORITES}.forEach { destination ->
            item(destination.label,destination.icon){navigate(destination)}
            if(destination==MobileSection.CHANNELS && videoAvailable)item("Video",R.drawable.ic_mobile_play){if(videoAvailable)openVideoLibrary()}
        }
        heading.text = when (section) { MobileSection.GUIDE -> "Guida TV"; MobileSection.DISCOVER -> "Cosa guardare"; else -> section.label }
        search.hint = when (section) {
            MobileSection.GUIDE, MobileSection.DISCOVER -> "Cerca un programma"
            MobileSection.RADIO -> "Cerca una radio o una città"
            else -> "Cerca un canale"
        }
        search.contentDescription = search.hint
        guideSelector.visibility = if (section == MobileSection.GUIDE) VISIBLE else GONE
        adaptHeight()
    }

    private fun updateNavigationSelection() {
        // Keep the actual controls attached: Video's host restores focus to its originating tab.
        for(index in 0 until navigation.childCount) {
            val item=navigation.getChildAt(index) as LinearLayout
            val selected=if(item.tag=="Video")videoSelected else !videoSelected && item.tag==navigationSection()
            if(item.isSelected==selected)continue
            item.isSelected=selected;item.background=MobileStyle.ripple(context,selected)
            val color=if(selected)TvStyle.accent else TvStyle.muted
            (item.getChildAt(0) as ImageView).imageTintList=ColorStateList.valueOf(color)
            (item.getChildAt(1) as TextView).apply {setTextColor(color);typeface=android.graphics.Typeface.create(if(selected)"sans-serif-medium" else "sans-serif",android.graphics.Typeface.NORMAL)}
        }
    }
    private fun navigationSection()=if(section==MobileSection.FAVORITES)MobileSection.CHANNELS.label else section.label

    private fun buildFilters() {
        filters.removeAllViews()
        quickFilters.removeAllViews()
        val liveSection=section==MobileSection.CHANNELS
        quickManage.visibility=if(liveSection)GONE else VISIBLE
        liveManage.visibility=if(liveSection)VISIBLE else GONE
        if(liveSection && sourceGroup?.let {it in live.hidden(sourceId)}==true)sourceGroup=null
        sourceButton.sheetStyle(liveSection)
        groupButton.sheetStyle(liveSection)
        quickRow.visibility=if(section in listOf(MobileSection.CHANNELS,MobileSection.RADIO,MobileSection.FAVORITES))VISIBLE else GONE
        if(section==MobileSection.CHANNELS){
            for(action in listOf(searchOptions,allGroups,resetSearch))quickFilters.addView(action,LayoutParams(-2,-2))
            updateSearchActions()
            quickFilters.addView(MobileStyle.button(context,"Gruppi",sourceGroup!=null && channelMode=="Tutti"){groupButton.performClick()}.quickStyle(),
                LayoutParams(-2,-2).apply {rightMargin=context.dp(4)})
        }
        if(section in listOf(MobileSection.CHANNELS,MobileSection.RADIO))listOf("Tutti","Preferiti","Recenti").forEach {label->
            val selected=if(section==MobileSection.RADIO)when(radioFilter){"Tutte"->"Tutti";"Preferite"->"Preferiti";else->radioFilter} else channelMode
            val active=selected==label && !(section==MobileSection.CHANNELS && label=="Tutti" && sourceGroup!=null)
            quickFilters.addView(MobileStyle.button(context,label,active){
                if(section==MobileSection.RADIO)radioFilter=when(label){"Tutti"->"Tutte";"Preferiti"->"Preferite";else->label}
                else if(label=="Tutti"){selectGroup(null);return@button}
                else {channelMode=label;family="Tutti"}
                filtersExpanded=false;buildFilters();renderRows(true)
            }.apply {if(liveSection)quickStyle()},LayoutParams(-2,-2).apply {rightMargin=context.dp(4)})
        }
        if(section==MobileSection.CHANNELS && sourceId!="builtin"){
            val hidden=live.hidden(sourceId).toSet()
            (listOfNotNull(sourceGroup)+live.pinned(sourceId)).distinct().filterNot {it in hidden}.forEach { name->
                quickFilters.addView(MobileStyle.button(context,name,sourceGroup==name && channelMode=="Tutti"){selectGroup(name)}.apply {
                    maxWidth=context.dp(200);maxLines=1;ellipsize=TextUtils.TruncateAt.END
                    contentDescription="Gruppo $name"
                },LayoutParams(-2,-2).apply {rightMargin=context.dp(4)})
            }
        }
        if(section==MobileSection.FAVORITES)listOf("Tutti","TV","Radio").forEach {label->
            quickFilters.addView(MobileStyle.button(context,label,family==label){family=label;buildFilters();renderRows(true)},LayoutParams(-2,-2).apply {rightMargin=context.dp(4)})
        }
        fun chip(label: String, selected: Boolean, action: () -> Unit) {
            filters.addView(MobileStyle.button(context, label, selected) { action();filtersExpanded=false; buildFilters(); renderRows(true) },
                LayoutParams(-2, -2).apply { rightMargin = context.dp(6) })
        }
        when (section) {
            MobileSection.CHANNELS, MobileSection.RADIO, MobileSection.FAVORITES -> Unit
            MobileSection.GUIDE -> {
                chip("Da adesso", !guideEvening && guideDay==0) { guideEvening = false;guideDay=0 }
                chip("Stasera", guideEvening) { guideEvening = true;guideDay=0 }
                if(sourceId!="builtin")chip(if(guideDay==0)"Scegli giorno" else dayLabel(guideDay),guideDay!=0) {
                    val days=(-7..2).toList()
                    AlertDialog.Builder(context).setTitle("Giorno della guida").setItems(days.map(::dayLabel).toTypedArray()){_,n->guideDay=days[n];guideEvening=false;buildFilters();renderRows(true)}.setNegativeButton("Chiudi",null).show()
                }
                if(sourceId!="builtin")chip("Cerca nella guida",false){channels.firstOrNull {it.id==guideChannelId}?.let(onProgrammeSearch)}
            }
            MobileSection.DISCOVER -> {
                listOf("Ora", "Tra poco", "Stasera").forEachIndexed { index, label ->
                    chip(label, period.ordinal == index) { period = DiscoveryPeriod.entries[index] }
                }
                chip("Solo preferiti", discoveryFavorites) { discoveryFavorites = !discoveryFavorites }
            }
        }
    }

    private fun renderRows(resetScroll: Boolean = false,catalogChange:it.lumetv.app.ui.ContinuousCatalog.Change?=null) {
        if(resetScroll && section==MobileSection.CHANNELS)cancelLiveRestore()
        if (loaded && sourceId != "builtin" && sourceId !in sourceNames) {
            sourceId = "builtin"; sourceGroup = null
            context.getSharedPreferences("lume", Context.MODE_PRIVATE).edit().putString("catalog_source", sourceId).apply()
            buildFilters()
        }
        if (sourceId=="builtin" && sourceGroup != null && section!=MobileSection.CHANNELS && it.lumetv.core.CatalogSelection.channels(channels, sourceId)
                .none { it.isRadio == (section == MobileSection.RADIO) && sourceGroup in it.groups }) sourceGroup = null
        val favoritesMode=section==MobileSection.FAVORITES || section==MobileSection.CHANNELS && channelMode=="Preferiti" || section==MobileSection.RADIO && radioFilter=="Preferite"
        val recentMode=section==MobileSection.CHANNELS && channelMode=="Recenti" || section==MobileSection.RADIO && radioFilter=="Recenti"
        val paged=sourceId!="builtin" || favoritesMode
        val queryText=search.text.toString().trim()
        val kind=when {section==MobileSection.RADIO || section==MobileSection.FAVORITES && family=="Radio"->it.lumetv.core.MediaKind.RADIO
            section!=MobileSection.FAVORITES || family=="TV"->it.lumetv.core.MediaKind.TV;else->null}
        val restricted=when {favoritesMode->favoriteIds();recentMode->recentIds.toSet();else->null}
        val request=PersonalCatalogQuery(source=sourceId.takeUnless {favoritesMode},kind=kind,
            text=if(section in listOf(MobileSection.GUIDE,MobileSection.DISCOVER))"" else queryText,group=sourceGroup.takeUnless {favoritesMode},ids=restricted,
            favoriteOrder=favoritesMode,includeBuiltin=favoritesMode)
        val channelsView=section==MobileSection.CHANNELS
        val catalogReset=if(paged)catalogPager?.bind(if(channelsView && !favoritesMode && !recentMode)live.query(request) else request)
        else {catalogPager?.hide();false}
        if(catalogReset==true && pendingPosition==null){pendingPosition=catalogPager?.offset ?: 0;pendingTop=0}
        val continuous=paged && catalogPager!=null && section in listOf(MobileSection.CHANNELS,MobileSection.RADIO,MobileSection.FAVORITES) &&
            !recentMode
        val catalog = if(continuous && channelsView)emptyList() else if(paged && catalogPager!=null) {
            catalogPager!!.rows
        } else if(section==MobileSection.FAVORITES)channels else it.lumetv.core.CatalogSelection.channels(channels,sourceId,sourceGroup.takeUnless {channelsView}).filterNot {it.isVod}
        sourceControls.visibility = if (favoritesMode || !channelsView && sourceNames.isEmpty()) GONE else VISIBLE
        sourceButton.visibility = if(channelsView && sourceNames.isEmpty())GONE else VISIBLE
        sourceButton.text = "Lista: " + (sourceNames[sourceId] ?: "Catalogo Lume")
        sourceButton.maxLines = 2; sourceButton.ellipsize = TextUtils.TruncateAt.END
        groupButton.maxLines = 2; groupButton.ellipsize = TextUtils.TruncateAt.END
        groupButton.text = sourceGroup?.let {if(channelsView)"Gruppo · $it" else it} ?: "Tutti i gruppi"
        groupButton.visibility = if (!channelsView && sourceId == "builtin") GONE else VISIBLE
        val channelQuality=if(channelsView && !favoritesMode && !recentMode)live.quality(sourceId) else null
        val channelMarket=if(channelsView && !favoritesMode && !recentMode)live.market(sourceId) else null
        val activeFilters=listOfNotNull(channelQuality,channelMarket).size+(if(queryText.isNotEmpty())1 else 0)+(if(sourceGroup!=null && !favoritesMode)1 else 0)+
            (if(section==MobileSection.RADIO && radioFilter!="Tutte" || section==MobileSection.CHANNELS && (family!="Tutti" || channelMode!="Tutti") || section==MobileSection.FAVORITES && family!="Tutti")1 else 0)
        hasActiveFilters=activeFilters>0
        filterButton.text=if(activeFilters==0)"Filtri" else "Filtri ($activeFilters)"
        val selected=filtersExpanded || activeFilters>0
        if(!channelsView || filterButton.isSelected!=selected){
            filterButton.isSelected=selected
            filterButton.background=MobileStyle.ripple(context,selected)
        }
        clearButton.contentDescription=if(channelsView)"Cancella ricerca" else "Azzera filtri"
        clearButton.visibility=if(if(channelsView)search.length()>0 else activeFilters>0)VISIBLE else GONE
        val order=if(channelsView && !favoritesMode && !recentMode)live.order(sourceId,sourceGroup) else null
        if(channelsView){
            updateSearchActions()
            sheetReset.visibility=if(hasActiveFilters)VISIBLE else GONE
            qualityButton.visibility=if(order!=null)VISIBLE else GONE
            qualityButton.text=listOfNotNull("Qualità e lingua",channelQuality?.let(LiveMatching::qualityLabel),
                channelMarket?.uppercase()).joinToString(" · ")
            orderButton.visibility=if(order!=null)VISIBLE else GONE
            orderButton.text=if(order==LiveOrder.ORIGINAL)"Ordina · Originale" else "Ordina · ${order?.label.orEmpty()}"
            orderButton.contentDescription="Ordine dei canali · ${order?.label.orEmpty()}"
            compactButton.text=if(compactRows)"Passa alla vista estesa" else "Passa alla vista compatta"
        }
        val scope=if(favoritesMode)"Preferiti · Tutte le liste attive" else sourceNames[sourceId] ?: "Catalogo Lume"
        scopeLabel.text=if(channelsView){
            // The search field already shows the query. Prioritize filters and order over long list names.
            listOfNotNull(channelQuality?.let(LiveMatching::qualityLabel),channelMarket?.uppercase(),
                channelMode.takeIf {it=="Recenti"},order?.takeUnless {it==LiveOrder.ORIGINAL}?.label,
                sourceGroup.takeUnless {favoritesMode},scope).joinToString(" · ")
        }else listOfNotNull(scope,sourceGroup.takeUnless {favoritesMode},queryText.takeIf {it.isNotEmpty()}?.let {"Ricerca: $it"},
            family.takeIf {section==MobileSection.FAVORITES && it!="Tutti"},radioFilter.takeIf {section==MobileSection.RADIO && it=="Recenti"}).joinToString(" · ")
        scopeLabel.contentDescription=scopeLabel.text
        adaptHeight()
        if (!(continuous && channelsView) && (guideChannelId==null || selectedPersonalGuide?.id!=guideChannelId && catalog.none { !it.isRadio && it.id == guideChannelId })) guideChannelId = catalog.firstOrNull { !it.isRadio }?.id
        val query = search.text.toString().trim()
        val now = System.currentTimeMillis()
        val selectedChannel = selectedPersonalGuide?.takeIf {it.id==guideChannelId && it.sourceId==sourceId} ?: catalog.firstOrNull { it.id == guideChannelId }
        val rows = when (section) {
            MobileSection.CHANNELS, MobileSection.FAVORITES -> catalog.filter { channel ->
                (section == MobileSection.FAVORITES || !channel.isRadio) &&
                    (!favoritesMode || favorite(channel)) && (!recentMode || channel.id in recentIds) &&
                    (family == "Tutti" || family == "Recenti" && channel.id in recentIds || family == "TV" && !channel.isRadio || family == "Radio" && channel.isRadio || channel.family == family) &&
                    (channelsView || query.isBlank() || channel.name.contains(query, true) || channel.number.toString() == query)
            }.let {rows->if(channelsView && !paged)live.rows(rows,sourceId,queryText,group=sourceGroup) else rows}
                .let { rows -> if (recentMode) rows.sortedBy { recentIds.indexOf(it.id) } else rows }
                .map {
                    val window=ProgrammeWindow.at(programmes[it.epgId].orEmpty(), now)
                    MobileBrowseItem(it,window.current,true,window.next)
                }
            MobileSection.RADIO -> catalog.filter { it.isRadio &&
                (radioFilter != "Preferite" || favorite(it)) && (radioFilter != "Recenti" || it.id in recentIds) &&
                (query.isBlank() || RadioCatalog.matches(it, query))
            }.let { rows -> if (radioFilter == "Recenti") rows.sortedBy { recentIds.indexOf(it.id) } else rows }
                .map { MobileBrowseItem(it, channelRow = true) }
            MobileSection.GUIDE -> selectedChannel?.let { channel ->
                val start = guideStart(now)
                GuideSchedule.normalize(programmes[channel.epgId].orEmpty()).filter {
                    it.end > start && it.start<start+86_400_000L && (query.isBlank() || it.title.contains(query, true) || it.description.contains(query, true))
                }.map { MobileBrowseItem(channel, it) }
            }.orEmpty()
            MobileSection.DISCOVER -> DiscoveryEngine.select(catalog.filterNot(Channel::isRadio), programmes,
                channels.filter(favorite).map { it.id }.toSet(), period, discoveryFavorites, query, now)
                .map { MobileBrowseItem(it.channel, it.programme) }
        }
        val fixedRows=if(continuous)emptyList() else rows
        adapter.catalog=if(continuous)catalogPager?.data else null
        adapter.windowFor={channel->ProgrammeWindow.at(programmes[channel.epgId].orEmpty(),System.currentTimeMillis())}
        adapter.compact=channelsView && compactRows
        adapter.channelActions=if(channelsView){ item->
            editingAnchor=visibleAnchor(item.channel)
            channelActions(item)
        }else null
        val rowCount=fixedRows.size+(adapter.catalog?.size ?: 0)
        guideChannel.text = selectedChannel?.name?.let { "$it · Cambia" } ?: "Scegli un canale"
        val count = when (section) {
            MobileSection.CHANNELS -> if(rowCount==1)"1 canale" else "${channelCount.format(rowCount)} canali"
            MobileSection.FAVORITES -> if (rowCount == 1) "1 canale" else "$rowCount canali"
            MobileSection.RADIO -> if (rowCount == 1) "1 radio" else "$rowCount radio"
            else -> if (rows.size == 1) "1 programma" else "${rows.size} programmi"
        }
        val initialLoading=paged && catalogPager?.loading==true && rowCount==0
        val catalogError=paged && catalogPager?.error?.isNotBlank()==true && rowCount==0
        summary.text = if (!loaded || initialLoading) catalogLoadingMessage ?: "Carico i tuoi canali…" else count +
            if (sourceId=="builtin" && guideStatus.isNotBlank() && section in listOf(MobileSection.GUIDE, MobileSection.DISCOVER)) " · $guideStatus" else ""
        adapter.items = fixedRows
        if(continuous && catalogChange!=null && !catalogChange.sizeChanged) {
            val start=fixedRows.size+catalogChange.start
            val amount=catalogChange.count.coerceAtMost(adapter.itemCount-start)
            if(amount>0)adapter.notifyItemRangeChanged(start,amount)
        } else adapter.notifyDataSetChanged()
        if (resetScroll && !continuous)list.scrollToPosition(0)
        list.visibility = if (rowCount==0) GONE else VISIBLE
        empty.visibility = if (rowCount==0) VISIBLE else GONE
        emptyTitle.text = when {
            catalogError -> "Impossibile aprire la lista"
            !loaded || initialLoading -> if(catalogLoadingMessage!=null)"Aggiorno il catalogo…" else "Un momento…"
            query.isNotBlank() -> "Nessun risultato"
            recentMode -> if(channelsView)"Nessun canale recente" else "Ancora nessun ascolto recente"
            section == MobileSection.RADIO && radioFilter == "Preferite" -> "Le tue radio preferite, qui"
            favoritesMode -> "I tuoi canali, qui"
            section == MobileSection.GUIDE || section == MobileSection.DISCOVER -> "Nessun programma disponibile"
            else -> "Nessun canale disponibile"
        }
        emptyCopy.text = when {
            catalogError -> "Riprova a caricare i canali."
            !loaded || initialLoading -> catalogLoadingMessage ?: "Sto aprendo il catalogo salvato sul dispositivo."
            channelsView && query.isNotBlank() && sourceGroup!=null && !favoritesMode -> "Non ci sono corrispondenze nel gruppo selezionato."
            query.isNotBlank() -> "Prova a cercare un altro nome."
            channelsView && recentMode -> "Qui troverai le tue ultime dirette."
            recentMode -> "Le emittenti riprodotte compariranno qui."
            section == MobileSection.RADIO && radioFilter == "Preferite" -> "Tocca il cuore accanto a una radio per ritrovarla qui."
            favoritesMode -> "Tocca il cuore accanto a un canale per ritrovarlo nei preferiti."
            sourceId != "builtin" && section in listOf(MobileSection.GUIDE, MobileSection.DISCOVER) -> personalGuideMessages[sourceId] ?: "Nessun programma in questa fascia. Controlla la guida della lista e aggiorna."
            section == MobileSection.GUIDE || section == MobileSection.DISCOVER -> guideStatus.ifBlank { "Il palinsesto può non essere disponibile per questa selezione. La diretta resta accessibile dai Canali." }
            else -> "Controlla la connessione e aggiorna il catalogo."
        }
        emptyAction.visibility = if(catalogError)VISIBLE else if (!loaded || initialLoading || query.isNotBlank() || recentMode || favoritesMode ||
            section == MobileSection.RADIO && radioFilter == "Preferite" || sourceId != "builtin" && section == MobileSection.DISCOVER) GONE else VISIBLE
        emptyAction.text = if(catalogError)"Riprova" else if (section == MobileSection.GUIDE && selectedChannel != null) "Guarda ${selectedChannel.name}" else "Aggiorna"
        emptyAction.setOnClickListener {if(catalogError)catalogPager?.data?.retry() else if(section==MobileSection.GUIDE && selectedChannel!=null)choose(MobileBrowseItem(selectedChannel,channelRow=true)) else refresh()}
        if(channelsView && rowCount==0 && loaded && !initialLoading && !catalogError && activeFilters>0){
            val scoped=sourceGroup!=null || family!="Tutti" || favoritesMode || recentMode
            emptyAction.visibility=VISIBLE
            emptyAction.text=when {
                channelQuality!=null || channelMarket!=null->if(query.isEmpty())"Rimuovi filtri qualità e lingua" else "Ricerca completa"
                !scoped->"Cancella ricerca"
                query.isBlank()->"Mostra tutti i canali"
                else->"Cerca in tutti i gruppi"
            }
            emptyAction.setOnClickListener {
                if(channelQuality!=null || channelMarket!=null) {
                    if(query.isNotEmpty())openLiveSearch()
                    else {live.setFilters(sourceId,null,null);renderRows(true)}
                }else if(scoped)selectGroup(null) else search.setText("")
            }
        }
        if(section!=MobileSection.GUIDE){list.post {requestVisibleGuide()};return}
        val requested=listOfNotNull(selectedChannel)
        val from=if(section==MobileSection.GUIDE)guideStart(now) else now/1_800_000*1_800_000
        val until=from+if(section==MobileSection.GUIDE)86_400_000L else GuideSchedule.WINDOW
        val key=requested.joinToString {it.id}+from
        if(key!=requestedGuide){requestedGuide=key;onGuideWindow(requested,from,until)}
    }
    private fun requestVisibleGuide() {
        val manager=list.layoutManager as LinearLayoutManager
        val firstVisible=manager.findFirstVisibleItemPosition()
        val lastVisible=manager.findLastVisibleItemPosition()
        val channelsView=section==MobileSection.CHANNELS
        if(channelsView && (!isShown || videoSelected || firstVisible<0 || lastVisible<firstVisible))return
        val first=firstVisible.coerceAtLeast(0)
        val last=if(channelsView)lastVisible else lastVisible.coerceAtLeast(first+9)
        val requested=adapter.visibleRows(first,last.coerceAtMost(first+79)).map {it.channel}.distinctBy {it.id}
        val from=System.currentTimeMillis()/1_800_000*1_800_000
        val key=requested.joinToString {it.id}+from
        if(key!=requestedGuide){requestedGuide=key;onGuideWindow(requested,from,from+GuideSchedule.WINDOW)}
    }
    fun invalidateChannelWindow(){if(section==MobileSection.CHANNELS)requestedGuide=""}
    fun reloadGuideWindow(){
        requestedGuide=""
        if(section==MobileSection.CHANNELS)list.post {requestVisibleGuide()} else renderRows()
    }
    private fun guideStart(now:Long):Long=if(guideEvening)GuideSchedule.evening(now) else if(guideDay==0 || sourceId=="builtin")now/1_800_000*1_800_000 else
        java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault()).toLocalDate().plusDays(guideDay.toLong()).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    private fun dayLabel(offset:Int)=java.time.LocalDate.now().plusDays(offset.toLong()).format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM",java.util.Locale.ITALY))

    private fun chooseGuideChannel() {
        if(sourceId!="builtin" && choosePersonalChannel!=null) {
            choosePersonalChannel?.invoke(sourceId){channel->selectedPersonalGuide=channel;guideChannelId=channel.id;renderRows(true)}
            return
        }
        val channels = it.lumetv.core.CatalogSelection.channels(channels, sourceId, sourceGroup).filter {!it.isRadio && !it.isVod}
        if (channels.isEmpty()) return
        AlertDialog.Builder(context).setTitle("Guida del canale")
            .setSingleChoiceItems(channels.map { (if (it.displayNumber == null) "" else "${it.number} · ") + it.name }.toTypedArray(),
                channels.indexOfFirst { it.id == guideChannelId }) { dialog, index ->
                guideChannelId = channels[index].id; dialog.dismiss(); renderRows(true)
            }.setNegativeButton("Chiudi", null).show()
    }

    fun hideKeyboard() {
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(windowToken, 0)
        search.clearFocus(); requestFocus()
    }

    fun setMiniPlayer(view: View) {
        if (view.parent === this) return
        (view.parent as? ViewGroup)?.removeView(view)
        addView(view, childCount - 2, LayoutParams(-1, -2).apply {
            leftMargin = context.dp(12); rightMargin = context.dp(12); bottomMargin = context.dp(8)
        })
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        adaptHeight()
    }

    private fun adaptHeight() {
        val compact = resources.configuration.screenHeightDp < 480
        brandToolbar.visibility=if(compact)GONE else VISIBLE
        if (section != MobileSection.CHANNELS) headingCollapsed = false
        headingRow.visibility=if(compact || headingCollapsed)GONE else VISIBLE
        compactOptions.visibility=if(compact)VISIBLE else GONE
        compactRemote.visibility=if(compact)VISIBLE else GONE
        scopeLabel.maxLines=if(compact)1 else 2
        val liveSheet=section==MobileSection.CHANNELS
        val controlHeight=if(liveSheet)LayoutParams.WRAP_CONTENT else context.dp(48)
        if(search.layoutParams.height!=controlHeight){
            search.layoutParams=search.layoutParams.apply {height=controlHeight}
            filterButton.layoutParams=filterButton.layoutParams.apply {height=controlHeight}
        }
        // The portrait toolbar already exposes refresh. Keep a way to reach it in landscape.
        refreshButton.visibility=if(liveSheet && !compact)GONE else VISIBLE
        if(liveSheet && detailsScroll.parent!==filterSheet){
            content.removeView(detailsScroll)
            detailsScroll.background=TvStyle.rounded(TvStyle.surface,context.dp(20).toFloat())
            detailsScroll.setPadding(context.dp(8),context.dp(8),context.dp(8),context.dp(12))
            filterSheet.addView(detailsScroll,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        }else if(!liveSheet && detailsScroll.parent!==content){
            filterSheet.removeView(detailsScroll)
            detailsScroll.background=null
            detailsScroll.setPadding(0,0,0,0)
            content.addView(detailsScroll,content.indexOfChild(quickRow)+1,LayoutParams(-1,-2))
        }
        sheetHeader.visibility=if(liveSheet)VISIBLE else GONE
        channelControls.visibility=sheetHeader.visibility
        filterSheet.visibility=if(isFiltering)VISIBLE else GONE
        content.importantForAccessibility=if(isFiltering)IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        brandToolbar.importantForAccessibility=content.importantForAccessibility
        navigation.importantForAccessibility=content.importantForAccessibility
        details.visibility=if(filtersExpanded)VISIBLE else GONE
        detailsScroll.visibility=details.visibility
        detailsScroll.layoutParams?.let {val height=if(compact && !liveSheet)context.dp(minOf(160,resources.configuration.screenHeightDp/2)) else LayoutParams.WRAP_CONTENT;if(it.height!=height){it.height=height;detailsScroll.layoutParams=it}}
        for(index in 0 until navigation.childCount) {
            val item=navigation.getChildAt(index) as? LinearLayout ?: continue
            item.minimumHeight=context.dp(if(compact)48 else 60)
            if(item.childCount>1)item.getChildAt(1).visibility=if(compact)GONE else VISIBLE
        }
        content.setPadding(context.dp(20), context.dp(if (compact) 0 else 16), context.dp(20), 0)
    }
}
