package it.lumetv.app

import androidx.core.view.doOnPreDraw
import it.lumetv.app.ui.TvNavigationPanel
import it.lumetv.app.ui.TvNavigationSounds
import it.lumetv.app.ui.navigationAlert
import it.lumetv.app.ui.withTvNavigation
import it.lumetv.app.ui.awaitLiveFrame
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import it.lumetv.app.integration.IntegrationStore
import it.lumetv.app.integration.LaunchRequest
import it.lumetv.app.integration.LaunchQueue
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.doOnLayout
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.app.playback.PlaybackSnapshot
import it.lumetv.app.ui.AudioPlaybackView
import it.lumetv.app.playback.TvPlayer
import it.lumetv.app.ui.ChannelAdapter
import it.lumetv.app.ui.CatalogBackdrop
import it.lumetv.app.ui.LiveBanner
import it.lumetv.app.ui.LiveChannelPanel
import it.lumetv.app.ui.liveChannelCount
import it.lumetv.app.ui.GuideView
import it.lumetv.app.ui.DiscoveryView
import it.lumetv.app.ui.TvStyle
import it.lumetv.app.ui.TvOption
import it.lumetv.app.ui.TvOptionsView
import it.lumetv.app.ui.TvChannelDetails
import it.lumetv.app.ui.TvChannelLayout
import it.lumetv.app.ui.TvLiveView
import it.lumetv.app.ui.TvLivePreferences
import it.lumetv.app.ui.TvLivePreferencesPanel
import it.lumetv.app.ui.TvLiveGroupRail
import it.lumetv.app.ui.TvLivePosition
import it.lumetv.app.ui.TvLiveOpening
import it.lumetv.app.ui.TvLiveProgrammes
import it.lumetv.app.ui.TvVideoBackdrop
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.update.UpdateController
import it.lumetv.core.Channel
import it.lumetv.core.ChannelNavigation
import it.lumetv.core.MediaKind
import it.lumetv.core.PlaybackMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class TvActivity : ComponentActivity() {
    internal lateinit var navigationSounds: TvNavigationSounds
        private set
    private val handler = Handler(Looper.getMainLooper())
    private val http = HttpClient()
    private lateinit var repository: ChannelRepository
    private lateinit var guide: GuideRepository
    private lateinit var logos: ChannelLogoRepository
    private lateinit var tvPlayer: TvPlayer
    private lateinit var playbackOptions: it.lumetv.app.ui.PlaybackOptionsPanel
    private lateinit var demandControls:it.lumetv.app.ui.OnDemandControls
    private var episodeEndFocus:String?=null
    private var personalGuideJob:kotlinx.coroutines.Job?=null
    private var personalGuideWindowKey=""
    private lateinit var audioView: AudioPlaybackView
    private lateinit var previewColumn: LinearLayout
    private lateinit var previewHolder: FrameLayout
    private lateinit var previewTitle: TextView
    private lateinit var previewParent: LinearLayout
    private lateinit var previewOpen: TextView
    private lateinit var previewStop: TextView
    // Keep the settings hierarchy out of a cold launch into the channel list.
    private val optionsView = lazy(LazyThreadSafetyMode.NONE) {
        TvOptionsView(this, ::chooseOption).apply {
            visibility = View.GONE
            catalogContent.addView(this, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(23) })
        }
    }
    private val options by optionsView
    private lateinit var playlists: it.lumetv.app.ui.PersonalPlaylistsScreen
    private lateinit var channelManagement: it.lumetv.app.ui.ChannelManagementScreen
    private lateinit var backup:it.lumetv.app.ui.PersonalBackupScreen
    private lateinit var companion:it.lumetv.app.ui.CompanionTvScreen
    private lateinit var catalogPanels:it.lumetv.app.ui.PersonalCatalogPanels
    private lateinit var videoContainer:FrameLayout
    private lateinit var videoBackdrop:TvVideoBackdrop
    private lateinit var liveCatalogContent:LinearLayout
    private lateinit var catalogTitleRow: LinearLayout
    private lateinit var legacyHeadingSlot: FrameLayout
    private lateinit var channelHeadingSlot: FrameLayout
    private lateinit var channelToolbarRule: View
    private lateinit var channelColumnRule: View
    private lateinit var channelDetails: TvChannelDetails
    private var catalogSelection: Channel? = null
    private var videoAvailable=false
    private var showingVideo=false
    private lateinit var homeSettings: it.lumetv.app.home.HomeChannelSettings
    private lateinit var sourceRow: LinearLayout
    private lateinit var sourceButton: TextView
    private lateinit var groupButton: TextView
    private var catalogSource = "builtin"
    private var catalogGroup: String? = null
    private lateinit var catalogContent: LinearLayout
    private var radioFilter = "Tutte"
    private var radioQuery = ""
    private lateinit var video: PlayerView
    private lateinit var root: FrameLayout
    private lateinit var catalog: FrameLayout
    private lateinit var grid: RecyclerView
    private lateinit var adapter: ChannelAdapter
    private lateinit var tabs: LinearLayout
    private lateinit var channelFilters: LinearLayout
    private lateinit var status: TextView
    private lateinit var empty: TextView
    private lateinit var heading: TextView
    private lateinit var clock: TextView
    private lateinit var syncStatus: TextView
    private lateinit var updateNotice: TextView
    private lateinit var updates: UpdateController
    private lateinit var banner: LiveBanner
    private lateinit var liveChannels: LiveChannelPanel
    private lateinit var guideView: GuideView
    private lateinit var discoveryView: DiscoveryView
    private lateinit var reminders: ProgrammeReminders
    private var reminderDialog: android.app.AlertDialog? = null
    private var exitDialog: android.app.AlertDialog? = null
    private lateinit var catalogFooter: LinearLayout
    private lateinit var channelHints: TextView
    private lateinit var defaultHints: String
    private var liveChannelsReturnFocus: View? = null
    private lateinit var loading: LinearLayout
    private lateinit var loadingTitle: TextView
    private lateinit var errorBox: LinearLayout
    private val launchQueue = LaunchQueue()
    private var playerReady = false
    private var openingSavedChannels = false
    private var activeSessionSeen = false
    private var explicitRequestSeen = false
    private var initialPlaybackCancelled = false
    private var launchMessage: String? = null
    private var integrationDialog: android.app.AlertDialog? = null
    private val catalogDialogs = mutableSetOf<android.app.Dialog>()
    internal fun trackVideoDialog(dialog: androidx.activity.ComponentDialog) {
        if (!catalogDialogs.add(dialog)) return
        dialog.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                catalogDialogs.remove(dialog)
            }
        })
    }
    private var guideJob: Job? = null
    private var openingLiveGuide = false
    private var requestedGuideRefresh = false
    private var pendingGuideWindow: (() -> Unit)? = null
    private var catalogJob: Job? = null
    private var catalogLoaded = false
    private var guideLoading = false
    private var channels = emptyList<Channel>()
    private var launchGeneration=0
    private lateinit var personalPager:it.lumetv.app.ui.PersonalCatalog
    private var catalogFocusPosition=0
    private var pendingCatalogScroll:android.os.Parcelable?=null
    private var pendingCatalogFocus:Int?=null
    private var personalQuery=""
    private lateinit var personalSearch:android.widget.TextView
    private lateinit var catalogSearchRow:LinearLayout
    private lateinit var catalogSearchField:android.widget.EditText
    private lateinit var resetFilters:TextView
    private lateinit var liveTools:it.lumetv.app.ui.LiveTools
    private lateinit var sortButton:TextView
    private lateinit var moreChannels:TextView
    private lateinit var viewButton:TextView
    private lateinit var searchTools:TextView
    private lateinit var voiceButton:TextView
    private val livePreferences by lazy { TvLivePreferences(this) }
    private val livePosition by lazy { TvLivePosition(this, handler) }
    private lateinit var channelBody: LinearLayout
    private var groupRail: TvLiveGroupRail? = null
    private var liveLayout = TvChannelLayout()
    private var catalogOpeningFilter: String? = null
    internal val reduceNavigationMotion: Boolean
        get() = showingCatalog && (showingOptions || (!showingVideo && currentFilter in channelSections)) &&
            livePreferences.reducedMotion
    private val deferredGuide = Runnable { requestVisibleProgrammes() }
    private var beforeSearch = ""
    private var focusResultOnLoad = false
    private var restoringChannel: Job? = null
    private var wantedChannelId: String? = null
    private val typeAhead = Runnable {
        if (catalogSearchRow.isShown && currentFilter in channelSections && !showingVideo && !showingOptions)
            setLiveQuery(catalogSearchField.text.toString().trim())
    }
    private val voice = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && currentFilter in channelSections && catalogSearchRow.isShown) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                ?.trim()?.takeIf(String::isNotBlank)?.let { text ->
                    catalogSearchField.setText(text.take(300))
                    applyCatalogSearch()
                }
        }
    }
    private lateinit var catalogControls:android.widget.HorizontalScrollView
    private val sectionContexts=linkedMapOf<String,Bundle>()
    private var programmes = emptyMap<String, List<Programme>>()
    private var current: Channel? = null
    private var currentFilter = "Tutti"
    private var lastChannelFilter = "Tutti"
    private val channelSections = listOf("Tutti", "Rai", "Mediaset", "Preferiti", "Recenti")
    private var showingCatalog = true
    private var showingOptions = false
    private var failed = false
    private var digits = ""
    private val hideBanner = Runnable { dismissBanner(animated = true) }
    private val bannerTick = object : Runnable {
        override fun run() {
            if (!showingCatalog && banner.showsProgramme) {
                updateChannelBanner()
                handler.postDelayed(this, 1_000)
            }
        }
    }
    private fun isLiveInput() = if (showingCatalog) !showingOptions && !showingVideo && currentFilter in channelSections
        else current?.kind == MediaKind.TV && tvPlayer.snapshot.mode == PlaybackMode.LIVE

    private fun cancelChannelNumber() {
        handler.removeCallbacks(numberAction)
        digits = ""
        if (showingCatalog) status.text = if (currentFilter in channelSections) liveStatus(adapter.itemCount) else liveChannelCount(adapter.itemCount)
        else dismissBanner()
    }

    private val numberAction = Runnable {
        val number = digits.toIntOrNull()
        digits = ""
        if(number!=null)lifecycleScope.launch {selectNumber(number)}
    }
    private suspend fun selectNumber(number:Int) {
        val source=if(showingCatalog)catalogSource else current?.sourceId ?: "builtin"
        val generation = launchGeneration
        val found=if(source!="builtin" && source.startsWith("user_"))repository.personal.catalog(
            it.lumetv.app.data.PersonalCatalogQuery(source=source,kind=it.lumetv.core.MediaKind.TV,number=number)).rows
            else (if(currentFilter in channelSections || !showingCatalog)
                repository.live.rows(repository.personalization.visible(channels).filter {!it.isRadio && !it.isVod && !it.isPersonal},
                    "builtin",quality=null,market=null)
                else channelsForCatalog()).filter {!it.isRadio && it.displayNumber==number}
        val candidates=if(currentFilter in channelSections || !showingCatalog)found.filter {
            repository.live.edits.entry(it.sourceId,it.id).number==number
        }.ifEmpty {found} else found
        if (generation != launchGeneration || digits.isNotEmpty() || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (candidates.size > 1) {
            trackDialog(android.app.AlertDialog.Builder(this).setTitle("Scegli il canale $number")
                .setItems(candidates.map { candidate ->
                    candidate.name + candidate.groups.firstOrNull()?.let { " · $it" }.orEmpty() + " · " + (repository.personal.state.value.firstOrNull { it.id == candidate.sourceId }?.name ?: "Catalogo Lume")
                }.toTypedArray()) { _, index ->
                    if (showingCatalog && currentFilter == "Guida TV") guideView.selectChannel(candidates[index].id)
                    else if (showingCatalog && currentFilter == "Cosa guardare") discoveryView.selectChannel(candidates[index].id)
                    else selectChannel(candidates[index])
                }.setNegativeButton("Annulla", null).show())
            return
        }
        val channel = candidates.singleOrNull()
        if (channel != null) {
            if (showingCatalog && currentFilter == "Guida TV") guideView.selectChannel(channel.id)
            else if (showingCatalog && currentFilter == "Cosa guardare") discoveryView.selectChannel(channel.id)
            else selectChannel(channel)
        } else if (showingCatalog && currentFilter == "Guida TV") guideView.showMessage("Canale $number non presente")
        else if (showingCatalog && currentFilter == "Cosa guardare") discoveryView.showMessage("Canale $number non presente")
        else if (showingCatalog && currentFilter in channelSections) status.text = "Canale $number non presente"
        else showBanner("Canale $number non presente", "Scegli un canale dall’elenco")
    }
    private val tick = object : Runnable {
        override fun run() {
            clock.text = SimpleDateFormat("HH:mm", Locale.ITALY).format(Date())
            liveChannels.refreshProgrammes()
            if (showingCatalog && currentFilter in channelSections) {
                adapter.refreshProgrammes()
                bindChannelProgramme()
            }
            if (showingCatalog && currentFilter == "Guida TV") { guideView.tick(); updateGuideStatus() }
            if (showingCatalog && currentFilter == "Cosa guardare") { discoveryView.tick(); updateGuideStatus() }
            checkProgrammeReminders()
            updates.maybePrompt()
            handler.postDelayed(this, 30_000)
        }
    }
    private val catalogTick = object : Runnable {
        override fun run() {
            if (catalogLoaded) { refreshCatalog(false); refreshGuide() }
            handler.postDelayed(this, 15 * 60_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        navigationSounds = TvNavigationSounds(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        repository = ChannelRepository(this, http)
        if(savedInstanceState==null && (intent.dataString==null || intent.dataString=="lumetv://catalog") &&
            !intent.getBooleanExtra("open_player",false)) {
            val savedSource=getSharedPreferences("lume",MODE_PRIVATE).getString("catalog_source",null)
            if (savedSource != null && savedSource.startsWith("user_")) {
                openingSavedChannels = intent.dataString == "lumetv://catalog" || repository.lastChannelId == null
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) { repository.warmLivePage(savedSource) }
            }
        }
        liveTools=it.lumetv.app.ui.LiveTools(this,repository,::trackDialog,::refreshLiveEdits,::selectChannel) { source,quality,market->
            repository.live.setFilters(source,quality,market)
            if(currentFilter in channelSections){
                currentFilter="Tutti"
                catalogSource=source
                getSharedPreferences("lume", MODE_PRIVATE).edit().putString("catalog_source",source).apply()
                personalQuery=""
                catalogGroup=repository.live.group(source)
                personalPager.resetPosition()
                buildTabs()
                updateCatalog(false)
            }
        }
        catalogSource = savedInstanceState?.getString("catalog_source")
            ?: getSharedPreferences("lume", MODE_PRIVATE).getString("catalog_source", "builtin") ?: "builtin"
        catalogGroup = if (savedInstanceState == null) repository.live.group(catalogSource)
            else savedInstanceState.getString("catalog_group")
        liveLayout = TvChannelLayout(livePreferences)
        wantedChannelId = savedInstanceState?.getString("catalog_selected_id")
        personalQuery=savedInstanceState?.getString("personal_search").orEmpty()
        reminders = ProgrammeReminders(this)
        logos = ChannelLogoRepository(this, http, lifecycleScope)
        guide = GuideRepository(this, http, logos::updateSources)
        tvPlayer = TvPlayer(this, http)
        radioFilter = savedInstanceState?.getString("radio_filter") ?: "Tutte"
        radioQuery = savedInstanceState?.getString("radio_query").orEmpty()
        savedInstanceState?.getBundle("tv_sections")?.let {states->states.keySet().forEach {key->states.getBundle(key)?.let {sectionContexts[key]=it}}}
        currentFilter = savedInstanceState?.getString("filter") ?: "Tutti"
        lastChannelFilter = savedInstanceState?.getString("channel_filter")?.takeIf { it in channelSections } ?: "Tutti"
        showingOptions = savedInstanceState?.getBoolean("tv_options", false) ?: false
        buildUi()
        catalogPanels=it.lumetv.app.ui.PersonalCatalogPanels(this,lifecycleScope)
        val videoProfiles=it.lumetv.app.data.VideoProfiles.get(this)
        lifecycleScope.launch {
            videoProfiles.active.map {it.id}.distinctUntilChanged().drop(1).collect {
                if(tvPlayer.snapshot.channel?.isVod==true)tvPlayer.stop()
                if(current?.isVod==true)current=null
            }
        }
        catalogPanels.beforeTrailer=tvPlayer::pauseForCatalog
        catalogPanels.tvLiveFilters = ::chooseChannelFilters
        catalogPanels.attachVideo(videoContainer,videoBackdrop){active->
            showingVideo=active;liveCatalogContent.visibility=if(active)View.GONE else View.VISIBLE
            if (currentFilter in channelSections) {
                bindGroupRail()
                if (active) handler.removeCallbacks(deferredGuide) else scheduleLiveGuide()
            }
            updateTabSelection()
            if (!active && showingCatalog) updatePreview()
        }
        catalogPanels.restoreState(savedInstanceState)
        lifecycleScope.launch {repository.personal.classification.collect {state->if(!catalogLoaded){
            status.text=state?.let {"Classifico ${it.name}… ${it.processed} / ${it.total} voci"} ?: "Carico i tuoi canali…"
            empty.text=status.text;empty.visibility=if(state!=null)View.VISIBLE else View.GONE
        }}}
        lifecycleScope.launch {repository.personal.videoDestination(this@TvActivity).collect {available->
            if(videoAvailable!=available) {
                val returnToChannels=showingVideo && !available
                videoAvailable=available
                if(returnToChannels){catalogPanels.dismiss();rememberCatalogContext();restoreCatalogContext("Canali")}
                buildTabs()
                if(returnToChannels){updateCatalog(restoreFocus=false);tabs.findViewWithTag<View>("Canali")?.requestFocus()}
            }
            if(catalogLoaded)restoreVideoPanel()
        }}
        playlists = it.lumetv.app.ui.PersonalPlaylistsScreen(this, lifecycleScope, repository.personal, false,
            { if (showingOptions) focusOptions() }, ::openPlayback, { tvPlayer.stop() })
        root.addView(playlists, FrameLayout.LayoutParams(-1, -1))
        channelManagement=it.lumetv.app.ui.ChannelManagementScreen(this,lifecycleScope,repository,false)
        root.addView(channelManagement,FrameLayout.LayoutParams(-1,-1))
        liveTools.manageFavorites = {
            catalogPanels.dismiss()
            channelManagement.show()
        }
        backup=it.lumetv.app.ui.PersonalBackupScreen(this,lifecycleScope,repository.personal,false,
            {tvPlayer.refreshPreferences();renderOptions()},::focusOptions)
        root.addView(backup,FrameLayout.LayoutParams(-1,-1))
        backup.onIdle={if(launchQueue.pending!=null)consumeLaunchRequest()}
        val companionController=it.lumetv.app.companion.CompanionTvController(this,lifecycleScope,tvPlayer,::zap,::navigateFromPhone,repository,::watchFromPhone)
        companion=it.lumetv.app.ui.CompanionTvScreen(this,lifecycleScope,companionController,::focusOptions)
        root.addView(companion,FrameLayout.LayoutParams(-1,-1))
        playbackOptions = it.lumetv.app.ui.PlaybackOptionsPanel(this, false, tvPlayer) {
            if (!root.hasFocus()) root.requestFocus()
            if (!showingCatalog && tvPlayer.snapshot.mode != it.lumetv.core.PlaybackMode.LIVE) demandControls.render(tvPlayer.snapshot)
        }
        root.addView(playbackOptions, FrameLayout.LayoutParams(-1, -1))
        banner.onPlaybackOptions = ::showPlaybackOptions
        banner.onDetailsOpened = {
            handler.removeCallbacks(hideBanner)
            handler.removeCallbacks(bannerTick)
        }
        audioView.onPlaybackOptions = ::showPlaybackOptions
        demandControls.onPlaybackOptions = ::showPlaybackOptions
        playlists.restoreState(savedInstanceState)
        homeSettings = it.lumetv.app.home.HomeChannelSettings(this, lifecycleScope, ::trackDialog,
            { showingOptions && !playlists.isShowing }, ::renderOptions, { status.text = it })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                it.lumetv.app.home.HomeChannels.revisions.collect { if (showingOptions) renderOptions() }
            }
        }
        lifecycleScope.launch {
            repository.personal.version.collect {
                if (catalogLoaded) {
                    groupRail?.invalidateGroups()
                    channels = channels.filterNot { it.isPersonal } + repository.personal.cached()
                    buildTabs(); updateCatalog(restoreFocus = false)
                    liveChannels.update(channelsForPlayback(), programmes, current?.id)
                    liveChannels.invalidatePersonalGuide()
                }
            }
        }
        lifecycleScope.launch {
            guide.personal.liveRevisions.collect { liveChannels.invalidatePersonalGuide() }
        }
        lifecycleScope.launch {
            repository.personalization.revision.collect {
                if (catalogLoaded) {
                    groupRail?.invalidateGroups()
                    updateCatalog(restoreFocus = false)
                    liveChannels.update(channelsForPlayback(), programmes, current?.id)
                }
            }
        }
        channelManagement.restoreState(savedInstanceState)
        backup.restoreState(savedInstanceState)
        if (showingOptions || savedInstanceState?.containsKey("tv_options_selection") == true) {
            options.restoreState(savedInstanceState)
            linkOptionsNavigation()
        }
        personalQuery=savedInstanceState?.getString("personal_search").orEmpty()
        personalPager.restore(savedInstanceState?.getInt("personal_page_offset") ?: 0)
        catalogFocusPosition=savedInstanceState?.getInt("personal_catalog_focus") ?: 0
        @Suppress("DEPRECATION")
        val savedCatalogScroll:android.os.Parcelable?=savedInstanceState?.getParcelable("personal_catalog_scroll")
        pendingCatalogScroll=savedCatalogScroll
        pendingCatalogFocus=savedCatalogScroll?.let {catalogFocusPosition}
        if (showingOptions) {
            options.visibility = View.VISIBLE
            options.setPreview(previewColumn)
            suspendCoveredCatalog()
        }
        guideView.restoreState(savedInstanceState)
        discoveryView.restoreState(savedInstanceState)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                logos.revisions.collect {
                    adapter.refreshLogos()
                    channelDetails.refreshLogo()
                    liveChannels.refreshLogos()
                    guideView.refreshLogos()
                    discoveryView.refreshLogos()
                    banner.refreshLogo()
                }
            }
        }
        updates = UpdateController(this, savedInstanceState, {
            catalogLoaded && showingCatalog && !showingOptions && digits.isEmpty() && reminderDialog?.isShowing != true &&
                exitDialog?.isShowing != true && integrationDialog?.isShowing != true &&
                catalogDialogs.none { it.isShowing } && !channelManagement.isShowing && !backup.isShowing && !companion.isShowing && !catalogPanels.isShowing && !guideView.hasDetails && !discoveryView.hasDetails &&
                !(currentFilter == "Cosa guardare" && discoveryView.isEditing)
        }, { previous ->
            if (previous != null && previous !== root && previous !== grid && previous.isAttachedToWindow && previous.isShown)
                previous.requestFocusFromTouch()
            else if (showingOptions) focusOptions()
            else { root.requestFocusFromTouch(); focusFirstChannel() }
        }) { version ->
            updateNotice.contentDescription = "Aggiorna Lume TV alla versione $version"
            updateNotice.visibility = if (version != null) View.VISIBLE else View.GONE
            if (showingOptions) renderOptions()
        }
        if (showingOptions) renderOptions()
        explicitRequestSeen = savedInstanceState?.getBoolean("explicit_consumed") == true
        if (!explicitRequestSeen && intent.action == Intent.ACTION_VIEW) {
            explicitRequestSeen = true
            launchQueue.replace(LaunchRequest.parse(intent.dataString))
        }
        tvPlayer.onChanged = ::renderPlayback
        tvPlayer.onConnected = {
            playerReady = true
            if (!consumeLaunchRequest() && catalogLoaded && !showingCatalog) {
                if(tvPlayer.snapshot.channel!=null)openPlayback() else current?.let(::selectChannel)
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (playbackOptions.back()) return
                if (companion.handleBack()) return
                if (backup.handleBack()) return
                if (channelManagement.handleBack()) return
                val wasVideo=showingVideo
                if (catalogPanels.handleBack()) {
                    if(wasVideo && !showingVideo)tabs.findViewWithTag<View>("Video")?.requestFocus()
                }
                else if (digits.isNotEmpty() && isLiveInput()) cancelChannelNumber()
                else if (catalogSearchRow.visibility==View.VISIBLE) cancelCatalogSearch()
                else if (playlists.handleBack()) Unit
                else if (showingOptions) { if (!options.back()) closeOptions() }
                else if (groupRail?.hasFocus() == true) focusFirstChannel()
                else if (liveChannels.isOpen) closeLiveChannels()
                else if (banner.isInfoOpen) dismissBanner(animated = true)
                else if (showingCatalog && currentFilter == "Cosa guardare" && discoveryView.handleBack()) Unit
                else if (!showingCatalog && ::demandControls.isInitialized && demandControls.handleBack()) Unit
                else if (!showingCatalog) {showCatalog();catalogPanels.resume()}
                else if (currentFilter == "Guida TV" || currentFilter == "Cosa guardare") {
                    currentFilter = "Tutti"; buildTabs(); updateCatalog(); focusFirstChannel()
                } else showExitConfirmation()
            }
        })
        lifecycleScope.launch {
            // Only Canali can paint its first page without a guide. Keep the existing bootstrap
            // for Guide, Discover, Radio, options and restored Video routes.
            val pending = launchQueue.pending
            val opening = livePreferences.opening
            val openChannels = savedInstanceState == null && (pending == LaunchRequest.Catalog ||
                pending == null && !intent.getBooleanExtra("open_player", false)) &&
                currentFilter == "Tutti" && !showingOptions
            if (openChannels) {
                if (opening == TvLiveOpening.FAVORITES) {
                    currentFilter = "Preferiti"
                    buildTabs()
                }
                if (pending == LaunchRequest.Catalog) catalogOpeningFilter = currentFilter
            }
            openingLiveGuide = currentFilter in channelSections && !showingOptions && !showingVideo &&
                savedInstanceState?.getBoolean("video_open") != true && (pending == null ||
                pending == LaunchRequest.Catalog || pending == LaunchRequest.Favorites || pending == LaunchRequest.Last ||
                pending is LaunchRequest.ChannelId)
            if(openingLiveGuide)launch {logos.local();adapter.refreshLogos()} else logos.local()
            val initial = if (openingLiveGuide && currentFilter=="Tutti" && (pending==LaunchRequest.Catalog ||
                pending==null && repository.lastChannelId==null && savedInstanceState==null))
                repository.savedLivePage(catalogSource) else null
            channels = initial ?: repository.local()
            if (!openingLiveGuide) programmes = guide.local()
            if (isFinishing || isDestroyed) return@launch
            if (openChannels && opening == TvLiveOpening.LAST && pending == launchQueue.pending) {
                val anchor = livePosition.resolve(repository, catalogSource, catalogGroup)
                if (anchor != null && pending == launchQueue.pending && currentFilter == "Tutti" &&
                    catalogSource == anchor.source && catalogGroup == anchor.group && !showingOptions) {
                    if (anchor.section in channelSections && currentFilter != anchor.section &&
                        (catalogSource == "builtin" || anchor.section == "Preferiti" || anchor.section == "Recenti")) {
                        currentFilter = anchor.section
                        if (currentFilter == "Rai" || currentFilter == "Mediaset") catalogGroup = null
                        if (pending == LaunchRequest.Catalog) catalogOpeningFilter = currentFilter
                        buildTabs()
                    }
                    if (catalogSource != "builtin" || currentFilter == "Preferiti")
                        personalPager.restore(anchor.position)
                    catalogFocusPosition = anchor.position
                    wantedChannelId = anchor.channel
                    focusResultOnLoad = true
                }
            }
            catalogLoaded = true
            restoreVideoPanel()
            updateCatalog()
            if (launchQueue.pending != null) {
                consumeLaunchRequest()
            } else if (!explicitRequestSeen || savedInstanceState != null) {
                val previous = savedInstanceState?.getString("channel") ?: repository.lastChannelId
                val active=tvPlayer.snapshot.channel
                current = active ?: repository.find(previous)
                // Respect the TV start setting for live TV without overriding explicit routes,
                // Radio/Video playback, a restored Activity or an existing playback session.
                val startInChannels = openChannels && active == null && current?.isVod != true &&
                    current?.isRadio != true && opening != TvLiveOpening.RESUME
                showingCatalog = showingOptions || initialPlaybackCancelled || startInChannels ||
                    (savedInstanceState?.getBoolean("catalog") ?: (current == null))
                if (current != null && !showingCatalog && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && playerReady) {
                    if(active!=null)openPlayback() else selectChannel(current!!)
                }
                else if(backup.isShowing)backup.focusSelection()
                else if(channelManagement.isShowing)channelManagement.focusSelection()
                else if (showingOptions) focusOptions() else focusFirstChannel()
            }
            if (initial!=null) {
                root.awaitLiveFrame()
                if (isFinishing || isDestroyed) return@launch
                val complete=repository.local()
                if (isFinishing || isDestroyed) return@launch
                if (channels===initial) channels=complete
                if (showingCatalog && (catalogSource=="builtin" || currentFilter!="Tutti")) updateCatalog(false)
            }
            if (openingLiveGuide) {
                // The latest requested window replaces the generic first 100 personal entries.
                // Launch requests and the first visible block have already been dispatched.
                programmes = try { guide.local(includePersonal = false) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { emptyMap() }
                openingLiveGuide = false
                if (isFinishing || isDestroyed) return@launch
                val queued = pendingGuideWindow
                pendingGuideWindow = null
                when {
                    !showingCatalog -> {
                        if (banner.showsProgramme) updateChannelBanner()
                        current?.takeIf { it.isPersonal && !it.isVod }?.let {
                            val now = System.currentTimeMillis()
                            loadPersonalGuideWindow(listOf(it), now, now + GuideSchedule.WINDOW)
                        }
                    }
                    currentFilter in channelSections -> {
                        adapter.programmes = programmes
                        adapter.refreshProgrammes()
                        bindChannelProgramme()
                        requestVisibleProgrammes()
                    }
                    else -> {
                        updateCatalog(false)
                        if (currentFilter == "Guida TV" || currentFilter == "Cosa guardare") {
                            queued?.invoke()
                            guideView.reloadWindow()
                        }
                    }
                }
            }
            refreshCatalog(false)
            refreshGuide(requestedGuideRefresh)
            requestedGuideRefresh = false
            root.post { updates.maybePrompt() }
        }
    }

    override fun onStart() {
        super.onStart()
        updates.onStart()
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) { OnlineIndexJob.schedule(applicationContext) }
        if (openingSavedChannels) {
            // Creating the playback service takes time on the UI thread. Let the initial
            // Canali frame through first. TvPlayer queues any early channel selection.
            openingSavedChannels = false
            root.doOnPreDraw { view ->
                view.postOnAnimation {
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !isFinishing)
                        tvPlayer.attach(video)
                }
            }
        } else tvPlayer.attach(video)
        handler.post(tick)
        handler.post(catalogTick)
        if (backup.isShowing) backup.focusSelection()
        else if (channelManagement.isShowing) channelManagement.focusSelection()
        else if (playlists.isShowing) playlists.focusSelection()
        else if (showingOptions) focusOptions()
        else if (catalogLoaded && showingCatalog) focusFirstChannel()
    }

    override fun onPause() {
        if (::tvPlayer.isInitialized && tvPlayer.snapshot.channel?.isRakuten == true && tvPlayer.snapshot.wantsToPlay)
            tvPlayer.pauseForCatalog()
        super.onPause()
    }

    override fun onStop() {
        playbackOptions.hide()
        channelManagement.cancelPendingMove()
        updates.onStop()
        closeLiveChannels(restoreFocus = false)
        dismissBanner()
        guideView.deactivate()
        discoveryView.deactivate()
        reminderDialog?.dismiss(); reminderDialog = null
        exitDialog?.dismiss(); exitDialog = null
        guideJob?.cancel(); catalogJob?.cancel()
        livePosition.flush()
        handler.removeCallbacksAndMessages(null)
        digits = ""
        releasePlayback()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (showingOptions) renderOptions()
        root.post { updates.maybePrompt() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::updates.isInitialized) root.post { updates.maybePrompt() }
    }

    private fun releasePlayback() {
        playerReady = false
        activeSessionSeen = false
        tvPlayer.release()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        catalogPanels.saveState(outState)
        rememberCatalogContext()
        outState.putBundle("tv_sections",Bundle().apply {sectionContexts.forEach {(key,value)->putBundle(key,value)}})
        outState.putInt("personal_page_offset",personalPager.offset)
        outState.putInt("personal_catalog_focus",grid.findContainingViewHolder(currentFocus ?: grid)?.bindingAdapterPosition?.takeIf {it>=0} ?: catalogFocusPosition)
        outState.putParcelable("personal_catalog_scroll",grid.layoutManager?.onSaveInstanceState())
        outState.putString("personal_search",personalQuery)
        playlists.saveState(outState)
        channelManagement.saveState(outState)
        backup.saveState(outState)
        outState.putString("catalog_source", catalogSource)
        outState.putString("catalog_group", catalogGroup)
        if (currentFilter in channelSections) outState.putString("catalog_selected_id", catalogSelection?.id)
        outState.putString("channel", current?.id)
        outState.putString("filter", currentFilter)
        outState.putString("radio_filter", radioFilter)
        outState.putString("radio_query", radioQuery)
        outState.putString("channel_filter", lastChannelFilter)
        outState.putBoolean("catalog", showingCatalog)
        outState.putBoolean("tv_options", showingOptions)
        outState.putBoolean("explicit_consumed", explicitRequestSeen && launchQueue.pending == null)
        updates.saveState(outState)
        guideView.saveState(outState)
        discoveryView.saveState(outState)
        if (optionsView.isInitialized()) options.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        catalogOpeningFilter = null
        setIntent(intent)
        if (intent.action == Intent.ACTION_VIEW) {
            explicitRequestSeen = true
            launchQueue.replace(LaunchRequest.parse(intent.dataString))
            integrationDialog?.dismiss()
            exitDialog?.dismiss()
            tvPlayer.stop()
            current = null
            showingCatalog = true
            consumeLaunchRequest()
        }
        updates.onNewIntent(intent)
    }

    private fun consumeLaunchRequest(): Boolean {
        if(::backup.isInitialized && backup.isShowing) {
            if(backup.isBusy)return false
            if(launchQueue.pending!=null)backup.hide()
        }
        val request = launchQueue.consume(catalogLoaded && playerReady) ?: return false
        val generation=++launchGeneration
        catalogPanels.dismiss()
        catalogDialogs.toList().forEach { it.dismiss() }
        if (playlists.isShowing) playlists.hide()
        when (request) {
            is LaunchRequest.RakutenResume -> lifecycleScope.launch {
                val channel = it.lumetv.app.data.RakutenWatchNext.resolve(applicationContext, request.token)
                if (generation != launchGeneration) return@launch
                if (channel != null) selectVideo(channel, false)
                else showRequestedCatalog("Tutti", "Ripresa non disponibile per questo profilo")
            }
            is LaunchRequest.ChannelId -> lifecycleScope.launch {
                val channel = repository.find(request.id)
                if(generation!=launchGeneration)return@launch
                if (channel != null) selectChannel(channel)
                else showRequestedCatalog("Tutti", "Canale non più disponibile · Scegli un canale dal catalogo")
            }
            LaunchRequest.Last -> {
                val channel = repository.personalization.visible(channels).firstOrNull { !it.isPersonal && it.id == repository.lastIntegratedChannelId }
                if (channel != null) selectChannel(channel)
                else showRequestedCatalog("Tutti", "Nessun ultimo canale disponibile · Scegli un canale")
            }
            LaunchRequest.Catalog -> {
                showRequestedCatalog(catalogOpeningFilter ?: "Tutti")
                catalogOpeningFilter = null
            }
            LaunchRequest.Favorites -> showRequestedCatalog("Preferiti")
            LaunchRequest.Guide -> showRequestedCatalog("Guida TV")
            LaunchRequest.Discover -> showRequestedCatalog("Cosa guardare")
            LaunchRequest.Integration -> { showRequestedCatalog("Tutti"); options.select(TvOption.AURA); showOptions(); showIntegrationOptions() }
            LaunchRequest.Home -> { showRequestedCatalog("Tutti"); options.select(TvOption.HOME); showOptions(); homeSettings.show() }
            LaunchRequest.Invalid -> showRequestedCatalog("Tutti", "Collegamento non valido · Scegli un canale dal catalogo")
        }
        return true
    }

    private fun showRequestedCatalog(filter: String, message: String? = null) {
        current = null
        tvPlayer.stop()
        if (filter !in channelSections && currentFilter in channelSections) {
            rememberCatalogContext()
            restoreCatalogContext(filter)
        } else if (filter in channelSections && currentFilter !in channelSections) {
            rememberCatalogContext()
            restoreCatalogContext("Canali")
        }
        currentFilter = filter
        launchMessage = message
        buildTabs()
        showCatalog()
        if (message != null) status.text = message
    }

    private fun showIntegrationOptions() {
        val enabled = IntegrationStore.allowed(this)
        integrationDialog?.dismiss()
        integrationDialog = navigationAlert(this).setTitle("Collegamento con AURA")
            .setMessage("Condividi con AURA i canali, i preferiti, la guida e l’ultimo canale guardato su questa TV. " +
                "I dati sono comuni al dispositivo, non ai profili AURA. Puoi revocare il collegamento in qualsiasi momento da Opzioni.")
            .setPositiveButton(if (enabled) "Revoca collegamento" else "Consenti collegamento") { _, _ ->
                IntegrationStore.setAllowed(this, !enabled)
                status.text = if (enabled) "Collegamento con AURA revocato" else "Collegamento con AURA attivo"
            }.setNegativeButton("Chiudi", null).show().also { dialog ->
                dialog.setOnDismissListener {
                    integrationDialog = null
                    if (showingOptions) { renderOptions(); focusOptions() }
                    root.post { updates.maybePrompt() }
                }
            }
    }

    override fun onDestroy() {
        catalogDialogs.toList().forEach { it.dismiss() }
        integrationDialog?.dismiss()
        reminderDialog?.dismiss()
        exitDialog?.dismiss()
        super.onDestroy()
    }

    private fun buildUi() {
        val shortScreen = resources.configuration.screenHeightDp < 450
        val narrowScreen = resources.configuration.screenWidthDp < 740
        val catalogInset = dp(if (narrowScreen) 28 else 46)
        val toolbarHeight = dp(if (shortScreen) 40 else 44)
        root = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = navigationSounds.dispatch(window, event) {
                handleRemoteKey(event) || super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(TvStyle.background); isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        video = PlayerView(this).apply { useController = false; isFocusable = false; setBackgroundColor(Color.BLACK) }
        root.addView(video, FrameLayout.LayoutParams(-1, -1))
        catalog = FrameLayout(this)
        catalog.addView(CatalogBackdrop(this), FrameLayout.LayoutParams(-1, -1))
        videoBackdrop = TvVideoBackdrop(this)
        catalog.addView(videoBackdrop, FrameLayout.LayoutParams(-1, -1))
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(catalogInset, dp(if (shortScreen) 10 else 17), catalogInset, dp(if (shortScreen) 10 else 20))
            clipChildren = false; clipToPadding = false
        }
        catalogContent = content
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        val brand = ImageView(this).apply {
            setImageResource(R.drawable.lume_wordmark); scaleType = ImageView.ScaleType.FIT_START
            contentDescription = "Lume TV"
        }
        top.addView(brand, LinearLayout.LayoutParams(dp(if (narrowScreen) 79 else 103), dp(35)).apply {
            marginEnd = dp(if (narrowScreen) 9 else 18)
        })
        tabs = LinearLayout(this).apply {
            tag = "tv_navigation"
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = narrowScreen
            clipToPadding = narrowScreen
        }
        channelFilters = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        val navigation = HorizontalScrollView(this).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            clipChildren = narrowScreen
            clipToPadding = narrowScreen
            setPadding(dp(2), 0, dp(2), 0)
            addView(tabs, FrameLayout.LayoutParams(-2, -1))
        }
        top.addView(navigation, LinearLayout.LayoutParams(0, dp(if (shortScreen) 40 else 47), 1f))
        buildTabs()
        clock = TvStyle.text(this, "", 14f, TvStyle.muted).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.END
            isVisible = !narrowScreen
        }
        top.addView(clock, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(18) })
        content.addView(top)
        val titleRow=LinearLayout(this).apply {gravity=Gravity.CENTER_VERTICAL}
        catalogTitleRow = titleRow
        heading = TvStyle.text(this, getString(R.string.tv_channel_catalog), 20f, bold = true).apply {
            id = R.id.tv_channel_catalog_heading
        }
        titleRow.addView(heading,LinearLayout.LayoutParams(-2,-2))
        status = TvStyle.text(this, "Carico i tuoi canali…", 13f, TvStyle.muted)
        status.maxLines=2;status.ellipsize=android.text.TextUtils.TruncateAt.END;status.gravity=Gravity.END
        titleRow.addView(status,LinearLayout.LayoutParams(0,-2,1f).apply {leftMargin=dp(20)})
        legacyHeadingSlot = FrameLayout(this).apply {
            addView(titleRow, FrameLayout.LayoutParams(-1, -2))
        }
        content.addView(legacyHeadingSlot, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(if (shortScreen) 5 else 8)
            bottomMargin = dp(if (shortScreen) 4 else 6)
        })
        val controls=LinearLayout(this).apply {gravity=Gravity.CENTER_VERTICAL;clipChildren=false}
        controls.addView(channelFilters,LinearLayout.LayoutParams(-2,toolbarHeight))
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        personalSearch=TvStyle.button(this,"Cerca",action=::openCatalogSearch).apply {
            maxLines = 1
            maxWidth = dp(240)
            ellipsize = TextUtils.TruncateAt.END
            minimumHeight = toolbarHeight
            val icon = ContextCompat.getDrawable(this@TvActivity, R.drawable.ic_mobile_search)?.mutate()?.apply {
                setBounds(0, 0, dp(15), dp(15))
                setTintList(ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                    intArrayOf(TvStyle.background, TvStyle.muted)
                ))
            }
            compoundDrawablePadding = dp(7)
            setCompoundDrawablesRelative(icon, null, null, null)
        }
        controls.addView(personalSearch,LinearLayout.LayoutParams(-2,toolbarHeight))
        sourceRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        sourceButton = TvStyle.button(this, "Lista: Catalogo Lume") { chooseCatalogSource() }.apply { minimumHeight = toolbarHeight }
        groupButton = TvStyle.button(this, "Tutti i gruppi") { chooseCatalogGroup() }.apply { minimumHeight = toolbarHeight }
        sourceButton.maxLines = 1; sourceButton.ellipsize = android.text.TextUtils.TruncateAt.END
        groupButton.maxLines = 1; groupButton.ellipsize = android.text.TextUtils.TruncateAt.END
        sourceButton.maxWidth=dp(230);groupButton.maxWidth=dp(190)
        sourceRow.addView(sourceButton, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        sourceRow.addView(groupButton, LinearLayout.LayoutParams(-2, -2))
        controls.addView(sourceRow,LinearLayout.LayoutParams(-2,toolbarHeight))
        fun liveTool(label: String, click: () -> Unit) = TvStyle.button(this, label, action = click).apply {
            minHeight = toolbarHeight
            textSize = 13f
            visibility = View.GONE
            setPadding(dp(11), 0, dp(11), 0)
            controls.addView(this, LinearLayout.LayoutParams(-2, toolbarHeight))
        }
        sortButton = liveTool("Ordina", ::chooseLiveOrder)
        viewButton = liveTool("Vista") { chooseLivePreference(TvOption.VIEW) }.apply {
            tag = "tv_live_view"
            maxLines = 1
        }
        moreChannels = liveTool("Altro", ::moreLiveActions).apply {
            contentDescription = "Altre azioni per i canali"
        }
        resetFilters=TvStyle.button(this,"Azzera filtri",action=::clearCatalogFilters).apply { minimumHeight = toolbarHeight }
        controls.addView(resetFilters,LinearLayout.LayoutParams(-2,toolbarHeight))
        catalogControls=HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            clipChildren = narrowScreen
            addView(controls, FrameLayout.LayoutParams(-2, -1))
        }
        content.addView(catalogControls,LinearLayout.LayoutParams(-1,toolbarHeight).apply { bottomMargin = dp(if (shortScreen) 4 else 6) })
        catalogSearchRow=LinearLayout(this).apply {gravity=Gravity.CENTER_VERTICAL;visibility=View.GONE}
        catalogSearchField=it.lumetv.app.ui.CatalogPanelStyle.search(this,"Cerca per nome o numero") {
            if (currentFilter in channelSections) {
                handler.removeCallbacks(typeAhead)
                // PersonalCatalog already coalesces typed queries before touching SQLite.
                handler.postDelayed(typeAhead, if (catalogSource == "builtin" && currentFilter != "Preferiti") 90 else 0)
            }
        }.apply {
            setOnEditorActionListener {_,action,_->if(action==android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH){applyCatalogSearch();true}else false}
        }
        catalogSearchRow.addView(catalogSearchField,LinearLayout.LayoutParams(0,dp(48),1f))
        catalogSearchRow.addView(TvStyle.button(this,"Cerca",action=::applyCatalogSearch),LinearLayout.LayoutParams(-2,dp(48)))
        searchTools = TvStyle.button(this, if (narrowScreen) "Altri filtri" else "Ricerca completa", action = ::searchOptions)
        voiceButton = TvStyle.button(this, "Voce", action = ::voiceSearch)
        catalogSearchRow.addView(searchTools,LinearLayout.LayoutParams(-2,dp(48)))
        catalogSearchRow.addView(voiceButton,LinearLayout.LayoutParams(-2,dp(48)))
        catalogSearchRow.addView(TvStyle.button(this,"Annulla",action=::cancelCatalogSearch),LinearLayout.LayoutParams(-2,dp(48)))
        content.addView(catalogSearchRow,LinearLayout.LayoutParams(-1,-2).apply {bottomMargin=dp(6)})
        channelToolbarRule = View(this).apply {
            setBackgroundColor(0x2EC9DCF5)
            visibility = View.GONE
        }
        content.addView(channelToolbarRule, LinearLayout.LayoutParams(-1, dp(1)).apply {
            bottomMargin = dp(if (shortScreen) 6 else 8)
        })
        personalPager=it.lumetv.app.ui.PersonalCatalog(lifecycleScope,repository.personal,{change->grid.post {updateCatalog(false,change)}},repository)
        val gridArea = FrameLayout(this)
        adapter = ChannelAdapter(logos, repository::isFavorite, ::selectChannel) { channel->
            if(currentFilter in channelSections && !channel.isRadio && !channel.isVod)
                liveTools.edit(channel,catalogGroup.takeIf {catalogSource==channel.sourceId || !channel.isPersonal})
            else toggleCatalogFavorite(channel)
        }.apply {
            applyLivePreferences(livePreferences)
            onChannelFocus = { channel, position ->
                catalogFocusPosition = position
                setChannelSelection(channel)
                if (currentFilter in channelSections && !showingOptions && !showingVideo && showingCatalog) {
                    livePosition.remember(TvLivePosition.Anchor(
                        catalogSource, channel.id, catalogGroup, position, currentFilter
                    ))
                    if (!liveLayout.rowProgrammes) scheduleLiveGuide()
                }
            }
        }
        grid = RecyclerView(this).apply {
            tag = "tv_channel_grid"
            layoutManager = GridLayoutManager(this@TvActivity, 4)
            adapter = this@TvActivity.adapter
            clipToPadding = false; clipChildren = false
            setPadding(0, dp(5), 0, dp(8))
            itemAnimator = null
            addOnScrollListener(object:RecyclerView.OnScrollListener(){override fun onScrolled(view:RecyclerView,dx:Int,dy:Int){
                val manager=layoutManager as GridLayoutManager
                if(showingCatalog && pendingCatalogFocus==null && manager.childCount>0)catalogFocusPosition=findContainingViewHolder(currentFocus ?: this@apply)?.bindingAdapterPosition?.takeIf {it>=0}
                    ?: manager.findFirstVisibleItemPosition().coerceAtLeast(0)
                this@TvActivity.adapter.catalog?.viewport((manager.findFirstVisibleItemPosition()-this@TvActivity.adapter.items.size).coerceAtLeast(0),
                    (manager.findLastVisibleItemPosition()-this@TvActivity.adapter.items.size).coerceAtLeast(0))
                if (currentFilter in channelSections) scheduleLiveGuide() else requestVisibleProgrammes()
            }})
        }
        gridArea.addView(grid, FrameLayout.LayoutParams(-1, -1))
        empty = TvStyle.text(this, "Tieni premuto OK su un canale per aggiungerlo ai preferiti.", 18f, TvStyle.muted).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        gridArea.addView(empty, FrameLayout.LayoutParams(-1, -1))
        guideView = GuideView(this, logos, repository::isFavorite, ::selectChannel, { channel ->
            val added = repository.toggleFavorite(channel)
            updateCatalog()
            guideView.showMessage(channel.name + if (added) " aggiunto ai preferiti" else " rimosso dai preferiti")
        }, { tabs.findViewWithTag<View>("Guida TV")?.requestFocus() }).apply { visibility = View.GONE }
        guideView.onReplay={channel,p->selectTarget(channel,p.eventId)}
        guideView.onSearch={channel->if(channel.isPersonal)it.lumetv.app.ui.PersonalCatalogPanels(this,lifecycleScope).paged("Cerca nella guida di ${channel.name}",
            load={q,o->guide.personal.search(channel,q,o)},label={it.title+" · "+java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(it.start))}) {guideView.showProgramme(channel,it)}}
        guideView.onWindowChanged=::loadPersonalGuideWindow
        lifecycleScope.launch {guide.personal.state.collect {if(catalogLoaded){personalGuideWindowKey="";guideView.reloadWindow();requestVisibleProgrammes()}}}
        gridArea.addView(guideView, FrameLayout.LayoutParams(-1, -1))
        discoveryView = DiscoveryView(this, logos, repository::isFavorite, { channel ->
            repository.toggleFavorite(channel)
            updateCatalog()
        }, reminders, ::selectChannel, {
            currentFilter = lastChannelFilter; buildTabs(); updateCatalog(); focusFirstChannel()
        }, { tabs.findViewWithTag<View>("Cosa guardare")?.requestFocus() }).apply { visibility = View.GONE }
        gridArea.addView(discoveryView, FrameLayout.LayoutParams(-1, -1))
        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        previewParent = body
        channelHeadingSlot = FrameLayout(this).apply { visibility = View.GONE }
        val catalogList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(channelHeadingSlot, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(if (shortScreen) 3 else 4)
            })
            channelBody = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            channelBody.addView(gridArea, LinearLayout.LayoutParams(0, -1, 1f))
            addView(channelBody, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        body.addView(catalogList, LinearLayout.LayoutParams(0, -1, 2f))
        channelColumnRule = View(this).apply {
            setBackgroundColor(0x39C9DCF5)
            visibility = View.GONE
        }
        body.addView(channelColumnRule, LinearLayout.LayoutParams(dp(1), -1).apply {
            marginStart = dp(if (narrowScreen) 8 else 13)
            marginEnd = dp(if (narrowScreen) 9 else 15)
        })
        channelDetails = TvChannelDetails(this, logos, ::selectChannel, ::showChannelSchedule,
            ::toggleCatalogFavorite, ::openPlayback, ::showChannelPreviewActions).apply { visibility = View.GONE }
        channelDetails.applyLivePreferences(livePreferences)
        body.addView(channelDetails, LinearLayout.LayoutParams(0, -1, 1f))
        previewColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = TvStyle.rounded(TvStyle.surface, dp(12).toFloat())
            visibility = View.GONE
        }
        previewHolder = FrameLayout(this)
        previewColumn.addView(previewHolder, LinearLayout.LayoutParams(-1, dp(126)))
        previewTitle = TvStyle.text(this, "", 16f, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        previewColumn.addView(previewTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12); bottomMargin = dp(8) })
        previewOpen = TvStyle.button(this, "Apri la diretta",action=::openPlayback).apply { id = View.generateViewId() }
        previewStop = TvStyle.button(this, "Interrompi") { tvPlayer.stop(); updatePreview() }.apply { id = View.generateViewId() }
        previewColumn.addView(previewOpen, LinearLayout.LayoutParams(-1, -2))
        previewColumn.addView(previewStop, LinearLayout.LayoutParams(-1, -2))
        body.addView(previewColumn, LinearLayout.LayoutParams(dp(248), -2).apply { leftMargin = dp(16); topMargin = dp(6) })
        content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        catalogFooter = footer
        defaultHints = if (shortScreen) "OK Guarda   ·   OK prolungato Gestisci"
            else "← Filtri     /     OK Guarda     /     OK prolungato Gestisci     /     CH +/− Cambia"
        channelHints = TvStyle.text(this, defaultHints, 12f, TvStyle.muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        footer.addView(channelHints, LinearLayout.LayoutParams(0, -2, 1f))
        updateNotice = TvStyle.button(this, "Aggiorna Lume TV") { updates.show() }.apply { visibility = View.GONE }
        footer.addView(updateNotice, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(16) })
        syncStatus = TvStyle.text(this, "Catalogo automatico", 12f, TvStyle.muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(if (narrowScreen) 170 else 300)
        }
        footer.addView(syncStatus)
        content.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (shortScreen) 6 else 12) })
        liveCatalogContent=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL}
        while(content.childCount>1){val child=content.getChildAt(1);val params=child.layoutParams;content.removeViewAt(1);liveCatalogContent.addView(child,params)}
        videoContainer=FrameLayout(this).apply {addView(liveCatalogContent,FrameLayout.LayoutParams(-1,-1))}
        content.addView(videoContainer,LinearLayout.LayoutParams(-1,0,1f))
        catalog.addView(content, FrameLayout.LayoutParams(-1, -1))
        root.addView(catalog, FrameLayout.LayoutParams(-1, -1))

        audioView = AudioPlaybackView(this, logos, true, ::showCatalog, { tvPlayer.togglePause() },
            { zap(-1) }, { zap(1) }, {
                current?.let { repository.toggleFavorite(it); audioView.bind(tvPlayer.snapshot, repository.isFavorite(it)); updateCatalog() }
            }, { tvPlayer.stop(); showCatalog() }, { current?.let(::selectChannel) }).apply { visibility = View.GONE }
        root.addView(audioView, FrameLayout.LayoutParams(-1, -1))
        banner = LiveBanner(this, logos)
        root.addView(banner, FrameLayout.LayoutParams(-1, -1))
        loading = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; visibility = View.GONE }
        loading.addView(ProgressBar(this).apply { indeterminateTintList = android.content.res.ColorStateList.valueOf(TvStyle.accent) }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        loadingTitle = TvStyle.text(this, "Apro la diretta…", 18f)
        loading.addView(loadingTitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })
        root.addView(loading, FrameLayout.LayoutParams(-1, -1))
        errorBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(40), dp(30), dp(40), dp(30))
            background = TvStyle.rounded(TvStyle.surface, dp(20).toFloat())
            visibility = View.GONE
        }
        root.addView(errorBox, FrameLayout.LayoutParams(dp(580), -2, Gravity.CENTER))
        liveChannels = LiveChannelPanel(this, logos, repository::isFavorite, { channel ->
            if (channel.id == current?.id && !failed) {
                closeLiveChannels()
                if (!tvPlayer.isPlaying && !tvPlayer.snapshot.buffering) resumeLive()
                showChannelBanner()
            } else selectChannel(channel)
        }, ::closeLiveChannels, lifecycleScope, repository, ::previousChannel, ::recentChannels, guide.personal::onAir)
        root.addView(liveChannels, FrameLayout.LayoutParams(-1, -1))
        demandControls=it.lumetv.app.ui.OnDemandControls(this).apply {
            onSeek=tvPlayer::seek;onSeekBy=tvPlayer::seekBy;onRestart=tvPlayer::restart;onToggle={tvPlayer.togglePause()};onReturnLive=tvPlayer::returnToLive
            onNextEpisode=tvPlayer::playFollowingEpisode;onRetryNextEpisode=tvPlayer::reloadFollowingEpisode
            onPreviewRequest=tvPlayer::requestPreview;onScrubbingChanged=tvPlayer::setPreviewActive
            canAutoHide={(!::playbackOptions.isInitialized || !playbackOptions.isShowing) && !showingCatalog}
            onVisibilityChanged={visible->
                if(!visible && !showingCatalog && hasFocus())root.requestFocus()
                video.post(::positionPlaybackSubtitles)
            }
        }
        root.addView(demandControls,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        banner.onInfoLayout = ::positionPlaybackSubtitles
        demandControls.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionPlaybackSubtitles() }
        video.subtitleView?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionPlaybackSubtitles() }
        setContentView(root)
    }

    private fun buildTabs() {
        val focused=tabs.findFocus()?.tag as? String
        tabs.removeAllViews()
        if (currentFilter in channelSections) lastChannelFilter = currentFilter
        val destinations=buildList {add("Canali");if(videoAvailable)add("Video");addAll(listOf("Radio","Cosa guardare","Guida TV"))}
        val narrow = resources.configuration.screenWidthDp < 740
        val compact = resources.configuration.screenWidthDp < 920 || resources.configuration.fontScale > 1.15f
        val tabPadding = dp(if (narrow) 7 else if (compact) 10 else 13)
        destinations.forEach { label ->
            val selected = tabSelected(label)
            val tab = TvStyle.button(this, label, selected) {
                if(label=="Video"){openVideoLibrary();return@button}
                if(::catalogPanels.isInitialized)catalogPanels.dismiss()
                dismissOptions()
                launchMessage = null
                rememberCatalogContext()
                restoreCatalogContext(label)
                buildTabs(); updateCatalog(); focusFirstChannel()
                if (label == "Guida TV" || label == "Cosa guardare") refreshGuide()
            }.apply {
                tag = label
                if (narrow) textSize = 12f
                setPadding(tabPadding, paddingTop, tabPadding, paddingBottom)
            }
            tabs.addView(tab, LinearLayout.LayoutParams(-2, dp(39)).apply { marginEnd = dp(4) })
        }
        channelFilters.removeAllViews()
        if (currentFilter == "Radio") {
            listOf("Tutte", "Preferite", "Recenti").forEach { label ->
                channelFilters.addView(TvStyle.button(this, label, radioFilter == label) {
                    radioFilter = label; buildTabs(); updateCatalog(); focusFirstChannel()
                }, LinearLayout.LayoutParams(-2, -1).apply { rightMargin = dp(6) })
            }
        } else channelSections.filter { catalogSource == "builtin" || it !in listOf("Rai", "Mediaset") }.forEach { label ->
            channelFilters.addView(TvStyle.button(this, label, currentFilter == label) {
                closeCatalogSearch()
                // The family shortcuts are independent of the last group in Tutti.
                if (label == "Rai" || label == "Mediaset") catalogGroup = null
                else if (currentFilter == "Rai" || currentFilter == "Mediaset")
                    catalogGroup = repository.live.group(catalogSource)
                launchMessage = null; currentFilter = label
                buildTabs(); updateCatalog(); focusFirstChannel()
            }.apply {
                tag = label
                textSize = 13f
                minHeight = 0
                val padding = dp(if (compact) 12 else 16)
                setPadding(padding, dp(5), padding, dp(5))
            },
                LinearLayout.LayoutParams(-2, -1).apply { rightMargin = dp(6) })
        }
        tabs.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val refresh = ImageView(this).apply {
            tag = "tv_refresh"
            contentDescription = "Aggiorna canali, guida TV e catalogo video"
            setImageResource(R.drawable.ic_mobile_refresh)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(TvStyle.muted)
            background = TvStyle.focusBackground(this@TvActivity)
            isFocusable = true
            isClickable = true
            TvStyle.buttonSemantics(this)
            setOnClickListener { refreshCatalog(true); refreshGuide(true) }
            setOnFocusChangeListener { view, focused ->
                setColorFilter(if (focused) TvStyle.background else TvStyle.muted)
                TvStyle.focusMotion(view, focused, 1.035f)
            }
        }
        tabs.addView(refresh, LinearLayout.LayoutParams(dp(if (narrow) 35 else 41), dp(39)))
        tabs.addView(TvStyle.button(this, "Opzioni", showingOptions) { showOptions() }.apply {
            tag = "Opzioni"
            if (narrow) textSize = 12f
            setPadding(tabPadding, dp(8), tabPadding, dp(8))
        }, LinearLayout.LayoutParams(-2, dp(39)))
        tabs.addView(TvStyle.button(this, getString(R.string.exit_app)) { showExitConfirmation() }.apply {
            tag = "tv_exit"
            if (narrow) textSize = 12f
            setPadding(tabPadding, dp(8), tabPadding, dp(8))
        }, LinearLayout.LayoutParams(-2, dp(39)))
        linkOptionsNavigation()
        focused?.let {tabs.findViewWithTag<View>(it)?.requestFocus()}
    }

    private fun tabSelected(label:String)=!showingOptions && if(label=="Video")showingVideo else !showingVideo &&
        (if(label=="Canali")currentFilter in channelSections else currentFilter==label)

    private fun updateTabSelection() {
        listOf("Canali","Video","Radio","Cosa guardare","Guida TV").forEach {label->
            tabs.findViewWithTag<TextView>(label)?.let {TvStyle.setButtonSelected(it,tabSelected(label))}
        }
    }

    private fun linkOptionsNavigation() {
        val controls = (0 until tabs.childCount).map { tabs.getChildAt(it) }.filter { it.isFocusable }
        controls.forEach { if (it.id == View.NO_ID) it.id = View.generateViewId() }
        if (optionsView.isInitialized()) options.setNavigation(if (showingOptions) controls else emptyList(),
            tabs.findViewWithTag<View>("Opzioni").takeIf { showingOptions })
    }

    private fun showExitConfirmation() {
        if (isFinishing || isDestroyed || exitDialog?.isShowing == true) return
        // User navigation takes precedence over playback still queued during startup.
        initialPlaybackCancelled = true
        launchQueue.consume(true)
        // A pending numeric selection must not open a channel beneath the confirmation.
        handler.removeCallbacks(numberAction); digits = ""
        exitDialog = navigationAlert(this)
            .setTitle(R.string.exit_app_title)
            .setMessage(R.string.exit_app_message)
            .setPositiveButton(R.string.exit_app) { _, _ ->
                // A new instance can start before onStop; release the media session first.
                releasePlayback()
                finishAndRemoveTask()
            }
            .setNegativeButton(R.string.exit_app_cancel, null)
            .create().also { dialog ->
                dialog.setOnDismissListener { exitDialog = null }
                dialog.show()
                dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).requestFocus()
            }
    }

    private fun showOptions() {
        if(::catalogPanels.isInitialized)catalogPanels.dismiss()
        if (showingOptions) { focusOptions(); return }
        if (currentFilter in channelSections) closeCatalogSearch()
        initialPlaybackCancelled = true
        launchQueue.consume(true)
        handler.removeCallbacks(numberAction); digits = ""
        guideView.deactivate(); discoveryView.deactivate()
        showingOptions = true
        suspendCoveredCatalog()
        options.setPreview(previewColumn)
        buildTabs()
        renderOptions(); updatePreview()
        options.visibility = View.VISIBLE
        focusOptions()
    }

    private fun closeOptions() {
        dismissOptions()
        catalog.visibility = View.VISIBLE
        updatePreview()
        updateCatalog(restoreFocus = false)
        if (currentFilter in channelSections) focusFirstChannel()
        else tabs.findViewWithTag<View>("Opzioni")?.requestFocusFromTouch()
        root.post { updates.maybePrompt() }
    }

    private fun suspendCoveredCatalog() {
        videoContainer.isVisible = false
        if (currentFilter !in channelSections) return
        handler.removeCallbacks(deferredGuide)
        personalGuideJob?.cancel()
        personalGuideWindowKey = ""
        groupRail?.bind(null, null)
        personalPager.data.pause()
    }

    private fun dismissOptions() {
        if (!showingOptions) return
        showingOptions = false
        options.visibility = View.GONE
        videoContainer.isVisible = true
        personalPager.data.resume()
        (previewColumn.parent as? ViewGroup)?.removeView(previewColumn)
        previewParent.addView(previewColumn, LinearLayout.LayoutParams(dp(248), -2).apply { leftMargin = dp(16); topMargin = dp(6) })
        buildTabs()
    }

    private fun renderOptions() {
        if (!showingOptions) return
        options.bind(InterfacePreferences.selected(this).label, repository.zapFavoritesOnly,
            IntegrationStore.allowed(this), BuildConfig.VERSION_NAME, updates.available?.versionName,
            it.lumetv.app.home.HomeChannels.summary(this),
            repository.personal.state.value.firstOrNull { it.id == catalogSource }?.name ?: "Catalogo Lume")
    }

    private fun focusOptions() {
        if (!showingOptions) return
        options.post {
            if (showingOptions && !catalogPanels.isShowing && !channelManagement.isShowing &&
                !(::playlists.isInitialized && playlists.isShowing) && catalogDialogs.none { it.isShowing } && integrationDialog?.isShowing != true)
                options.focusSelection()
        }
    }

    private fun chooseOption(option: TvOption) {
        when (option) {
            TvOption.PLAYLISTS -> { playlists.bindPlayback(tvPlayer.snapshot.channel != null); playlists.show() }
            TvOption.SERVICES -> it.lumetv.app.ui.OnlineServices.show(this,tvPlayer::pauseForCatalog)
            TvOption.METADATA -> it.lumetv.app.ui.VideoMetadataPanel(this,repository.personal,lifecycleScope,false).show()
            TvOption.STORAGE -> it.lumetv.app.ui.VideoStoragePanel(this,repository.personal,lifecycleScope,false).show()
            TvOption.CHANNELS -> channelManagement.show()
            TvOption.BACKUP -> {launchGeneration++;launchQueue.consume(true);backup.show()}
            TvOption.COMPANION -> {launchGeneration++;launchQueue.consume(true);companion.show()}
            TvOption.INTERFACE -> trackDialog(InterfacePreferences.choose(this) {
                releasePlayback()
                val destination = when (currentFilter) {
                    "Guida TV" -> "guide"; "Cosa guardare" -> "discover"; "Preferiti" -> "favorites"; else -> "catalog"
                }
                startActivity(updates.carrySession(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
                    .setData(android.net.Uri.parse("lumetv://$destination"))))
                finish()
            })
            TvOption.NAVIGATION -> TvNavigationPanel(this, navigationSounds).show(::renderOptions)
            TvOption.MANAGE -> liveTools.show(catalogSource, repository.live.group(catalogSource))
            TvOption.VIEW, TvOption.SIZE, TvOption.PROGRAMMES, TvOption.NUMBERS,
            TvOption.OPENING, TvOption.MOTION -> chooseLivePreference(option)
            TvOption.ZAPPING -> showZappingOptions()
            TvOption.AURA -> showIntegrationOptions()
            TvOption.HOME -> homeSettings.show()
            TvOption.UPDATES -> updates.show()
            TvOption.ABOUT -> showAbout()
            TvOption.LICENSES -> showLicenses()
        }
    }

    private fun trackDialog(dialog: android.app.AlertDialog) {
        dialog.withTvNavigation(this)
        catalogDialogs += dialog
        dialog.setOnDismissListener {
            catalogDialogs -= dialog
            if (playlists.isShowing) root.post { if (catalogDialogs.none { it.isShowing }) playlists.focusSelection() }
            else if (showingOptions) { renderOptions(); focusOptions() }
            root.post { updates.maybePrompt() }
        }
    }

    private fun showZappingOptions() {
        trackDialog(android.app.AlertDialog.Builder(this).setTitle("Cambio canale con CH+/CH−")
            .setSingleChoiceItems(arrayOf("Tutti i canali", "Solo preferiti"), if (repository.zapFavoritesOnly) 1 else 0) { dialog, selected ->
                repository.zapFavoritesOnly = selected == 1
                status.text = if (selected == 1) "CH+/CH− scorre i preferiti · OK prolungato per gestire un canale"
                    else "CH+/CH− scorre tutti i canali"
                dialog.dismiss()
            }.setNegativeButton("Annulla", null).show())
    }

    private fun showAbout() {
        val updated = if (repository.lastUpdated > 0) SimpleDateFormat("d MMM, HH:mm", Locale.ITALY).format(Date(repository.lastUpdated)) else "lista iniziale inclusa"
        val guideUpdated = if (guide.lastUpdated > 0) SimpleDateFormat("d MMM, HH:mm", Locale.ITALY).format(Date(guide.lastUpdated)) else "in attesa del primo aggiornamento"
        it.lumetv.app.ui.AboutPanel(this, mobile = false).show(::showLicenses,
            "Catalogo automatico ogni 24 ore: $updated.\nGuida automatica ogni 6 ore: $guideUpdated.\n↻ aggiorna canali e guida.")
    }

    private fun showLicenses() {
        val documents = linkedMapOf(
            "Crediti, modifiche e sorgenti" to "THIRD_PARTY_NOTICES.md",
            "TMDB · Dati dei video" to "TMDB",
            "Lume TV · GNU GPL v3" to "LICENSE.txt",
            "Apache License 2.0" to "licenses/Apache-2.0.txt",
            "jsoup · MIT" to "licenses/MIT-jsoup.txt",
            "Protocol Buffers · BSD" to "licenses/BSD-3-Clause-Protobuf.txt",
            "Rhino · Licenze e avvisi" to "licenses/Rhino-LICENSE.txt",
            "R8 · BSD a tre clausole" to "licenses/BSD-3-Clause-R8.txt",
            "Desugar JDK · GPL v2 e Classpath Exception" to "licenses/GPL-2.0-with-classpath-exception.txt",
            "Public Suffix List · Mozilla Public License 2.0" to "licenses/MPL-2.0.txt",
            "XZ for Java · Pubblico dominio" to "licenses/XZ-PUBLIC-DOMAIN.txt",
            "Avvisi originali delle dipendenze" to "DEPENDENCY_NOTICES.txt",
            "OpenJDK · Informazioni aggiuntive" to "licenses/DESUGAR-ADDITIONAL_LICENSE_INFO.txt",
            "OpenJDK · Assembly Exception" to "licenses/OPENJDK-ASSEMBLY_EXCEPTION.txt",
        )
        val titles = documents.keys.toTypedArray()
        trackDialog(android.app.AlertDialog.Builder(this).setTitle("Licenze e avvisi")
            .setItems(titles) { _, index ->
                if(documents.getValue(titles[index])=="TMDB") {
                    it.lumetv.app.ui.VideoMetadataPanel(this,repository.personal,lifecycleScope,false).show(creditsOnly=true)
                    return@setItems
                }
                val text = TvStyle.text(this, assets.open(documents.getValue(titles[index])).bufferedReader().use { it.readText() }, 13f).apply {
                    setPadding(dp(24), dp(16), dp(24), dp(16))
                }
                val scroll = android.widget.ScrollView(this).apply { addView(text); isFocusable = true }
                trackDialog(android.app.AlertDialog.Builder(this).setTitle(titles[index]).setView(scroll)
                    .setPositiveButton("Chiudi", null).show())
            }.setPositiveButton("Chiudi", null).show())
    }

    private fun updateCatalog(restoreFocus: Boolean = true,catalogChange:it.lumetv.app.ui.ContinuousCatalog.Change?=null) {
        if (catalogLoaded && catalogSource != "builtin" && repository.personal.state.value.none { it.id == catalogSource && it.enabled }) {
            catalogSource = "builtin"; catalogGroup = null
            getSharedPreferences("lume", MODE_PRIVATE).edit().putString("catalog_source", catalogSource).apply()
            buildTabs()
        }
        if (showingOptions) {
            renderOptions()
            return
        }
        if (catalogSource=="builtin" && catalogGroup != null && currentFilter !in channelSections && it.lumetv.core.CatalogSelection.channels(channels, catalogSource)
                .none { it.isRadio == (currentFilter == "Radio") && catalogGroup in it.groups }) catalogGroup = null
        val favorites=currentFilter=="Preferiti" || currentFilter=="Radio" && radioFilter=="Preferite"
        val paged=catalogSource!="builtin" || favorites
        val restricted=when {favorites->repository.favorites();currentFilter=="Recenti" || currentFilter=="Radio" && radioFilter=="Recenti"->repository.recentIds.toSet();else->null}
        val channelPage = currentFilter in channelSections
        val request = PersonalCatalogQuery(source=catalogSource.takeUnless {favorites},
            kind=if(currentFilter=="Radio")it.lumetv.core.MediaKind.RADIO else it.lumetv.core.MediaKind.TV,
            content=it.lumetv.core.PlaylistContentKind.LIVE,
            text=if(currentFilter=="Radio")radioQuery else personalQuery,group=catalogGroup.takeUnless {favorites},ids=restricted,
            includeBuiltin=favorites,favoriteOrder=favorites)
        val query = if (channelPage && !favorites && currentFilter != "Recenti") repository.live.query(request) else request
        val catalogReset = if (paged) personalPager.bind(query) else {personalPager.hide();false}
        // The pager has already searched personal rows. Never filter its ranked results a second time.
        val scoped = when {
            !paged && channelPage -> repository.personalization.visible(it.lumetv.core.CatalogSelection.channels(channels,catalogSource))
            !paged -> channelsForCatalog()
            channelPage && currentFilter != "Recenti" -> emptyList() // Read individual rows from the pager directly.
            else -> personalPager.rows
        }
        val television = when {
            channelPage && paged -> scoped
            channelPage -> repository.live.rows(scoped.filter { !it.isRadio && !it.isVod }, catalogSource, personalQuery,group=catalogGroup)
            else -> scoped.filter {!it.isRadio && !it.isVod && (personalQuery.isBlank() || it.name.contains(personalQuery,true) || it.displayNumber?.toString()==personalQuery)}
        }
        val visible = when (currentFilter) {
            "Radio" -> scoped.filter { it.isRadio && (radioFilter != "Preferite" || repository.isFavorite(it)) &&
                (radioFilter != "Recenti" || it.id in repository.recentIds) &&
                (radioQuery.isBlank() || RadioCatalog.matches(it, radioQuery)) }
                .let { rows -> if (radioFilter == "Recenti") rows.sortedBy { repository.recentIds.indexOf(it.id) } else rows }
            "Rai", "Mediaset" -> television.filter { it.family == currentFilter }
            "Preferiti" -> scoped.filter {!it.isRadio && repository.isFavorite(it)}
            "Recenti" -> repository.recent(television)
            else -> television
        }
        val guideMode = currentFilter == "Guida TV"
        val discoveryMode = currentFilter == "Cosa guardare"
        val programmeMode = guideMode || discoveryMode
        val continuous=paged && !programmeMode && currentFilter!="Recenti" && !(currentFilter=="Radio" && radioFilter=="Recenti")
        adapter.guideMode = false
        bindGroupRail()
        if (adapter.channelCards != channelPage) {
            adapter.channelCards = channelPage
            grid.setPadding(0, dp(if (channelPage) 4 else 5), 0, dp(if (channelPage) 4 else 8))
        }
        adapter.sourceNames = repository.personal.state.value.associate { it.id to it.name }
        adapter.items = if(continuous)emptyList() else visible
        adapter.catalog=if(continuous)personalPager.data else null
        adapter.programmes = programmes
        adapter.currentId = if (channelPage) tvPlayer.snapshot.channel?.id else current?.id
        if(continuous && catalogChange!=null && !catalogChange.sizeChanged) {
            val scroll=grid.layoutManager?.onSaveInstanceState()
            val start=adapter.items.size+catalogChange.start
            val amount=catalogChange.count.coerceAtMost(adapter.itemCount-start)
            if(amount>0)adapter.notifyItemRangeChanged(start,amount)
            grid.layoutManager?.onRestoreInstanceState(scroll)
        } else adapter.notifyDataSetChanged()
        if(catalogReset && pendingCatalogScroll==null) {
            catalogFocusPosition=personalPager.offset
            grid.scrollToPosition(personalPager.offset)
        }
        if(adapter.itemCount>0 && adapter.catalog?.let {it.loading && it.size==0}!=true)pendingCatalogScroll?.let {scroll->
            val focus=pendingCatalogFocus ?: catalogFocusPosition
            pendingCatalogFocus=null
            pendingCatalogScroll=null;grid.layoutManager?.onRestoreInstanceState(scroll)
            if(channelPage && continuous) {
                // A page may arrive before the first layout. Requesting focus on the
                // empty RecyclerView here makes Android select the first row instead.
                catalogFocusPosition=focus.coerceIn(0,adapter.itemCount-1)
                focusResultOnLoad=false
                val selection=wantedChannelId
                grid.doOnNextLayout {
                    if(showingCatalog && !showingOptions && !showingVideo && currentFilter in channelSections &&
                        !catalogSearchRow.isShown && adapter.itemCount>0) {
                        focusCatalogPosition(adapter.positionOf(selection) ?: focus)
                    }
                }
            } else grid.post {if(showingCatalog && !showingOptions && !tabs.hasFocus() && adapter.itemCount>0)grid.findViewHolderForAdapterPosition(focus.coerceIn(0,adapter.itemCount-1))?.itemView?.requestFocus()}
        }
        if (currentFilter in channelSections) scheduleLiveGuide()
        else grid.post { requestVisibleProgrammes() }
        grid.visibility = if (programmeMode) View.GONE else View.VISIBLE
        placeCatalogHeading(channelPage, !programmeMode && !showingOptions)
        channelToolbarRule.isVisible = channelPage && !showingOptions
        channelFilters.visibility = if (programmeMode || showingOptions) View.GONE else View.VISIBLE
        catalogControls.visibility=if(showingOptions)View.GONE else View.VISIBLE
        videoContainer.visibility=if(showingOptions)View.GONE else View.VISIBLE
        val localGroups = channelPage && catalogSource == "builtin"
        sourceButton.isVisible=repository.personal.state.value.isNotEmpty()
        sourceRow.visibility = if ((!sourceButton.isVisible && !localGroups) || favorites) View.GONE else View.VISIBLE
        val sourceName = repository.personal.state.value.firstOrNull { it.id == catalogSource }?.name ?: "Catalogo Lume"
        sourceButton.text = if(channelPage) "Lista" else "Lista: $sourceName"
        sourceButton.contentDescription="Lista: $sourceName"
        sortButton.isVisible = channelPage && !favorites && currentFilter != "Recenti"
        if (sortButton.isVisible) {
            val order = repository.live.order(catalogSource,catalogGroup)
            sortButton.contentDescription = "Ordina canali · ${order.label}"
            TvStyle.setButtonSelected(sortButton, order != LiveOrder.ORIGINAL)
        }
        // Preserve the familiar order on wide TVs. Keep Vista accessible even at a large font.
        moreChannels.isVisible = channelPage
        val quality=repository.live.quality(catalogSource)
        val market=repository.live.market(catalogSource)
        val filtered=channelPage && (quality!=null || market!=null)
        viewButton.isVisible = channelPage
        if (channelPage) updateViewLabel()
        val activeQuery=if(currentFilter=="Radio")radioQuery else personalQuery
        personalSearch.text=if(channelPage || activeQuery.isBlank())"Cerca" else "Cerca: $activeQuery"
        personalSearch.contentDescription=if(activeQuery.isBlank())"Cerca nella lista" else "Ricerca attiva: $activeQuery"
        personalSearch.visibility=if(!programmeMode)View.VISIBLE else View.GONE
        resetFilters.visibility=if(!programmeMode && (filtered || activeQuery.isNotBlank() || catalogGroup!=null || currentFilter in setOf("Rai","Mediaset") || currentFilter=="Radio" && radioFilter!="Tutte"))View.VISIBLE else View.GONE
        groupButton.text = if(channelPage) "Gruppi" else catalogGroup ?: "Tutti i gruppi"
        groupButton.contentDescription="Gruppo: ${catalogGroup ?: "Tutti i gruppi"}"
        TvStyle.setButtonSelected(personalSearch,channelPage && activeQuery.isNotBlank())
        TvStyle.setButtonSelected(groupButton,channelPage && catalogGroup!=null)
        groupButton.visibility = if (catalogSource == "builtin" && !localGroups) View.GONE else View.VISIBLE
        catalogFooter.isVisible = !programmeMode && !showingOptions &&
            !(channelPage && resources.configuration.screenHeightDp < 400)
        previewParent.visibility = if (showingOptions) View.GONE else View.VISIBLE
        guideView.visibility = if (guideMode) View.VISIBLE else View.GONE
        if (guideMode) guideView.submit(television, programmes, current?.id)
        else guideView.deactivate()
        discoveryView.visibility = if (discoveryMode) View.VISIBLE else View.GONE
        if (discoveryMode) discoveryView.submit(television, programmes)
        else discoveryView.deactivate()
        heading.text = if (channelPage) getString(R.string.tv_channel_catalog) else "Radio, in diretta."
        val count=adapter.itemCount
        status.text = when {
            paged && personalPager.loading && count == 0 -> "Carico i canali…"
            channelPage -> liveStatus(count)
            else -> listOfNotNull("$count radio", repository.personal.state.value.firstOrNull { it.id == catalogSource }?.name,
                catalogGroup, activeQuery.takeIf { it.isNotBlank() }?.let { "Ricerca: $it" }).joinToString(" · ")
        }
        status.contentDescription=status.text
        updateGuideStatus()
        launchMessage?.let { status.text = it }
        syncStatus.text = if (repository.lastUpdated > 0) "●  Catalogo aggiornato" else "Catalogo automatico"
        empty.visibility = if (!programmeMode && count==0) View.VISIBLE else View.GONE
        empty.text = when {
            paged && personalPager.error.isNotBlank()->"Impossibile aprire la lista. Premi OK per riprovare."
            paged && personalPager.loading->"Carico i canali…"
            currentFilter == "Radio" && radioQuery.isNotBlank() -> "Nessuna radio trovata. Prova un altro nome o una città."
            channelPage && activeQuery.isNotBlank() && catalogGroup != null && !favorites ->
                "Nessun risultato in $catalogGroup. Premi OK per cercare in tutti i gruppi."
            channelPage && activeQuery.isNotBlank() -> "Nessun canale trovato. Premi OK per modificare la ricerca."
            channelPage && currentFilter == "Recenti" -> "Nessun canale recente. Premi OK per vedere tutti i canali."
            channelPage && favorites -> "Nessun preferito. Premi OK per vedere tutti i canali e tieni premuto OK per salvarne uno."
            channelPage && catalogGroup != null -> "Gruppo vuoto. Premi OK per vedere tutti i gruppi."
            currentFilter == "Recenti" || currentFilter == "Radio" && radioFilter == "Recenti" -> "Le emittenti riprodotte compariranno qui."
            channelPage && !favorites -> "Nessun canale nella lista."
            else -> "Tieni premuto OK su un’emittente per aggiungerla ai preferiti."
        }
        val retry = paged && personalPager.error.isNotBlank()
        val recover = count == 0 && channelPage && (!paged || !personalPager.loading) && (activeQuery.isNotBlank() || catalogGroup != null ||
            favorites || currentFilter == "Recenti")
        empty.isFocusable = retry || recover
        empty.isClickable = empty.isFocusable
        empty.background = if (recover || retry) it.lumetv.app.ui.LiveOverlayStyle.focusBackground(this) else null
        empty.setOnClickListener(if (empty.isFocusable) View.OnClickListener {
            when {
                retry -> personalPager.data.retry()
                catalogGroup != null && !favorites -> selectLiveGroup(null)
                activeQuery.isNotBlank() -> openCatalogSearch()
                else -> { currentFilter = "Tutti"; buildTabs(); updateCatalog(); focusFirstChannel() }
            }
        } else null)
        if (channelPage) {
            val previous = (wantedChannelId ?: catalogSelection?.id)?.let(adapter::positionOf)
            val active = tvPlayer.snapshot.channel?.id?.let(adapter::positionOf)
            val ready = !paged || !personalPager.loading || adapter.itemCount > 0
            if (ready) {
                val match = previous ?: active
                setChannelSelection(match?.let(adapter::channelAt) ?: adapter.channelAt(catalogFocusPosition) ?: adapter.channelAt(0))
                if (wantedChannelId != null && previous != null) {
                    catalogFocusPosition = previous
                    wantedChannelId = null
                } else if (wantedChannelId != null && !personalPager.loading &&
                    adapter.channelAt(catalogFocusPosition) != null) {
                    // The ID disappeared or is no longer visible. Do not steal focus on a later page.
                    wantedChannelId = null
                }
                if (focusResultOnLoad && showingCatalog && !showingOptions && !showingVideo) {
                    focusResultOnLoad = false
                    if (!catalogPanels.isShowing) {
                        if (adapter.itemCount > 0) focusCatalogPosition(catalogFocusPosition)
                        else if (empty.isFocusable) empty.requestFocus()
                    }
                }
            } else if (catalogSelection != null) setChannelSelection(null)
        }
        updatePreview()
        if (restoreFocus && showingCatalog && (currentFocus == null || currentFocus === root)) focusFirstChannel()
    }

    private fun placeCatalogHeading(channelPage: Boolean, visible: Boolean) {
        val slot = if (channelPage) channelHeadingSlot else legacyHeadingSlot
        if (catalogTitleRow.parent !== slot) {
            (catalogTitleRow.parent as? ViewGroup)?.removeView(catalogTitleRow)
            slot.addView(catalogTitleRow, FrameLayout.LayoutParams(-1, -2))
        }
        legacyHeadingSlot.isVisible = visible && !channelPage
        channelHeadingSlot.isVisible = visible && channelPage
        status.gravity = if (channelPage) Gravity.START else Gravity.END
        status.maxLines = if (channelPage) 1 else 2
        heading.textSize = when {
            !channelPage -> 26f
            resources.configuration.screenHeightDp < 450 -> 17f
            else -> 20f
        }
    }

    private fun setChannelSelection(channel: Channel?) {
        catalogSelection = channel
        val id = channel?.id
        if (adapter.selectedChannelId != id) {
            adapter.selectedChannelId?.let(adapter::positionOf)?.let { position ->
                grid.findViewHolderForAdapterPosition(position)?.itemView?.isSelected = false
            }
            adapter.selectedChannelId = id
            id?.let(adapter::positionOf)?.let { position ->
                grid.findViewHolderForAdapterPosition(position)?.itemView?.isSelected = true
            }
        }
        bindChannelProgramme()
    }

    private fun bindChannelProgramme() {
        if (!showingCatalog || showingOptions || showingVideo || currentFilter !in channelSections) return
        val channel = catalogSelection
        if (liveLayout.programmes == TvLiveProgrammes.HIDDEN) {
            channelDetails.bindProgramme(channel, ProgrammeWindow.at(emptyList(), 0),
                channel?.let(repository::isFavorite) == true, null)
            return
        }
        val feedback = if (channel?.isPersonal == true) {
            val status = guide.personal.state.value.firstOrNull { it.sourceId == channel.sourceId }
            when {
                status?.refreshing == true -> "Aggiorno la guida della lista…"
                !status?.error.isNullOrBlank() -> "Guida non aggiornata. Controlla Guida e archivio in Le mie liste."
                status != null && status.updated > 0 && status.matched == 0 -> "Guida senza corrispondenze. Usa Associa canali in Le mie liste."
                status != null && status.updated > 0 -> "Nessun programma indicato a quest’ora."
                else -> null
            }
        } else null
        channelDetails.bindProgramme(channel, channelProgramme(channel), channel?.let(repository::isFavorite) == true, feedback)
    }

    private fun channelProgramme(channel: Channel?): ProgrammeWindow =
        ProgrammeWindow.at(channel?.let { programmes[it.epgId] }.orEmpty(), System.currentTimeMillis())

    private fun toggleCatalogFavorite(channel: Channel) {
        val added = repository.toggleFavorite(channel)
        updateCatalog()
        status.text = channel.name + if (added) " aggiunto ai preferiti" else " rimosso dai preferiti"
    }

    private fun showChannelSchedule(channel: Channel) {
        val window = channelProgramme(channel)
        val time = SimpleDateFormat("HH:mm", Locale.ITALY)
        val message = listOfNotNull(
            window.current?.let { "In onda · ${time.format(Date(it.start))}–${time.format(Date(it.end))}\n${it.title}" },
            window.current?.description?.takeIf(String::isNotBlank),
            window.next?.let { "A seguire · ${time.format(Date(it.start))}\n${it.title}" },
            window.next?.description?.takeIf(String::isNotBlank),
        ).joinToString("\n\n").ifBlank { "Guida non disponibile" }
        val dialog = android.app.AlertDialog.Builder(this).setTitle("Palinsesto · " + channel.name)
            .setMessage(message).setPositiveButton("Chiudi", null)
        window.next?.let { upcoming ->
            val item = DiscoveryProgramme(channel, upcoming)
            val label = if (reminders.contains(item)) "Rimuovi promemoria" else "Ricordami il prossimo"
            dialog.setNeutralButton(label) { _, _ ->
                status.text = if (reminders.toggle(item, System.currentTimeMillis()))
                    "Promemoria attivo in Lume · ${time.format(Date(upcoming.start))} · ${upcoming.title}"
                else "Promemoria non attivo"
            }
        }
        trackDialog(dialog.show())
    }

    private fun showChannelPreviewActions() {
        val channel = tvPlayer.snapshot.channel ?: return
        trackDialog(android.app.AlertDialog.Builder(this).setTitle(channel.name)
            .setItems(arrayOf("Interrompi")) { _, _ -> tvPlayer.stop() }
            .setNegativeButton("Annulla", null).show())
    }

    private fun channelsForCatalog(): List<Channel> = repository.personalization.visible(if (currentFilter == "Preferiti" || currentFilter == "Radio" && radioFilter == "Preferite") channels
        else it.lumetv.core.CatalogSelection.channels(channels, catalogSource, catalogGroup))

    private fun channelsForPlayback(): List<Channel> = repository.personalization.visible((current?.let { playing -> channels.filter { it.sourceId == playing.sourceId && it.kind == playing.kind } } ?: channels).filterNot {it.isVod})

    private fun contextSection()=if(currentFilter in channelSections)"Canali" else currentFilter
    private fun rememberCatalogContext() {
        if(!::grid.isInitialized)return
        sectionContexts[contextSection()]=Bundle().apply {
            putString("source",catalogSource);putString("group",catalogGroup);putString("filter",currentFilter)
            if (currentFilter in channelSections) putString("selected_channel", catalogSelection?.id)
            putString("query",personalQuery);putString("radio_query",radioQuery);putString("radio_filter",radioFilter)
            putParcelable("scroll",grid.layoutManager?.onSaveInstanceState());putInt("focus",catalogFocusPosition)
        }
    }
    private fun restoreCatalogContext(section:String) {
        closeCatalogSearch()
        cancelLiveRestore()
        val state=sectionContexts[section]
        wantedChannelId = state?.getString("selected_channel")
        if (state == null) {
            if (section == "Canali") catalogGroup = repository.live.group(catalogSource)
            else if (currentFilter in channelSections) { catalogGroup = null; personalQuery = "" }
        }
        currentFilter=state?.getString("filter") ?: if(section=="Canali")lastChannelFilter else section
        if(state!=null) {
            catalogSource=state.getString("source") ?: "builtin";catalogGroup=state.getString("group")
            personalQuery=state.getString("query").orEmpty();radioQuery=state.getString("radio_query").orEmpty();radioFilter=state.getString("radio_filter") ?: "Tutte"
            @Suppress("DEPRECATION") val scroll:android.os.Parcelable?=state.getParcelable("scroll")
            pendingCatalogScroll=scroll;pendingCatalogFocus=state.getInt("focus");catalogFocusPosition=state.getInt("focus")
        }
    }
    private fun openCatalogSearch() {
        val live = currentFilter in channelSections
        if (live) {
            if (digits.isNotEmpty()) cancelChannelNumber()
            cancelLiveRestore()
            beforeSearch = personalQuery
        }
        catalogSearchRow.isVisible = true
        searchTools.isVisible = live
        voiceButton.isVisible = live
        catalogSearchField.hint = if (currentFilter == "Radio") "Cerca per nome o città" else "Cerca per nome o numero"
        catalogSearchField.contentDescription = catalogSearchField.hint
        catalogSearchField.setText(if (currentFilter == "Radio") radioQuery else personalQuery)
        catalogSearchField.setSelection(catalogSearchField.length())
        catalogSearchField.requestFocus()
    }

    private fun voiceSearch() {
        try {
            voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Nome o numero del canale"))
        } catch (_:android.content.ActivityNotFoundException) {
            status.text = "Ricerca vocale non disponibile. Usa la tastiera."
            catalogSearchField.requestFocus()
        } catch (_:SecurityException) {
            status.text = "Il dispositivo non permette la ricerca vocale."
            catalogSearchField.requestFocus()
        }
    }

    private fun searchOptions() = searchOptions(catalogSearchField.text.toString().trim())

    private fun searchOptions(term: String) {
        closeCatalogSearch()
        catalogPanels.liveSearch(repository, guide, reminders, catalogSource, catalogGroup.takeUnless { currentFilter == "Preferiti" }, term,
            { text, group ->
                currentFilter = "Tutti"
                catalogGroup = group
                repository.live.setGroup(catalogSource, group)
                buildTabs()
                repository.live.remember(catalogSource, text)
                setLiveQuery(text, focus = true)
            }, { channel ->
                // The search panel has selected the playback group, possibly in a different
                // list. Keep the browsing selection untouched for the return from playback.
                cancelLiveRestore()
                launchGeneration++
                selectTarget(channel,null)
            })
    }

    private fun closeCatalogSearch() {
        if (!::catalogSearchRow.isInitialized || !catalogSearchRow.isVisible) return
        handler.removeCallbacks(typeAhead)
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(catalogSearchField.windowToken,0)
        catalogSearchRow.isVisible = false
        personalSearch.requestFocus()
    }

    private fun cancelCatalogSearch() {
        closeCatalogSearch()
        if (currentFilter in channelSections) setLiveQuery(beforeSearch)
    }

    private fun setLiveQuery(text:String, focus:Boolean = false) {
        if (text == personalQuery && !focus) return
        cancelLiveRestore()
        launchMessage = null
        val changed = personalQuery != text
        personalQuery = text
        pendingCatalogFocus = null
        pendingCatalogScroll = null
        catalogFocusPosition = 0
        if (focus) focusResultOnLoad = true
        if (changed && (catalogSource != "builtin" || currentFilter == "Preferiti")) personalPager.restore(0)
        updateCatalog(false)
        if (!focus && adapter.itemCount > 0) grid.scrollToPosition(0)
    }

    private fun applyCatalogSearch() {
        val term = catalogSearchField.text.toString().trim()
        closeCatalogSearch()
        if (currentFilter == "Radio") {
            radioQuery = term
            updateCatalog(false)
        } else {
            repository.live.remember(catalogSource, term)
            setLiveQuery(term, focus = true)
        }
    }

    private fun selectLiveGroup(group:String?) {
        closeCatalogSearch()
        cancelLiveRestore()
        if (catalogGroup == group && adapter.itemCount > 0 && !catalogPanels.isShowing && groupRail?.hasFocus() == true) {
            focusFirstChannel()
            return
        }
        catalogGroup = group
        repository.live.setGroup(catalogSource, group)
        pendingCatalogFocus = null
        pendingCatalogScroll = null
        catalogFocusPosition = 0
        focusResultOnLoad = true
        updateCatalog(false)
    }

    private fun liveStatus(count:Int):String {
        val all = currentFilter == "Tutti"
        val order = repository.live.order(catalogSource,catalogGroup)
        return listOfNotNull(
            liveChannelCount(count),
            personalQuery.takeIf { it.isNotBlank() }?.let { "Ricerca «$it»" },
            catalogGroup.takeIf { all },
            order.label.takeIf { sortButton.isVisible },
            repository.live.quality(catalogSource)?.takeIf { all }?.let(it.lumetv.app.data.LiveMatching::qualityLabel),
            repository.live.market(catalogSource)?.takeIf { all }?.uppercase(),
            repository.personal.state.value.firstOrNull { it.id==catalogSource && sourceRow.isVisible }?.name
        ).joinToString(" · ")
    }

    private fun moreLiveActions() {
        val actions = buildList<Pair<String, () -> Unit>> {
            add("Gestisci canali" to { liveTools.show(catalogSource, catalogGroup) })
            add("Preferiti e nascosti" to { channelManagement.show() })
            if (currentFilter == "Tutti") add("Ordina canali" to ::chooseLiveOrder)
            if (repository.personal.state.value.isNotEmpty())
                add("Scegli lista" to ::chooseCatalogSource)
            if (currentFilter != "Preferiti") {
                add("Qualità e lingua" to { chooseChannelFilters(catalogSource) { focusFirstChannel() } })
            }
            add("Ricerca completa" to { searchOptions(personalQuery) })
            add("Opzioni di Canali" to { options.select(TvOption.VIEW); showOptions() })
        }
        trackDialog(android.app.AlertDialog.Builder(this).setTitle("Canali")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton("Annulla", null).show())
    }

    private fun chooseChannelFilters(source: String, after: () -> Unit) {
        liveTools.chooseFilters(source) { quality, market ->
            repository.live.setFilters(source, quality, market)
            if (source == catalogSource && currentFilter in channelSections) {
                cancelLiveRestore()
                if (currentFilter != "Tutti") {
                    currentFilter = "Tutti"
                    buildTabs()
                }
                catalogFocusPosition = 0
                personalPager.restore(0)
                updateCatalog(false)
            }
            after()
        }
    }

    private fun updateViewLabel() {
        val config = resources.configuration
        viewButton.text = if (config.screenWidthDp < 900 || config.fontScale > 1.15f) "Vista"
            else "Vista · ${liveLayout.view.label}"
        viewButton.contentDescription = "Vista canali: ${liveLayout.view.label}"
    }

    private fun chooseLivePreference(option: TvOption) {
        val fromSettings = showingOptions
        if (!fromSettings) closeCatalogSearch()
        val selected = catalogSelection?.id
        val fallback = catalogFocusPosition
        TvLivePreferencesPanel(this, livePreferences).show(option) {
            liveLayout = TvChannelLayout(livePreferences)
            adapter.applyLivePreferences(livePreferences)
            channelDetails.applyLivePreferences(livePreferences)
            if (fromSettings) renderOptions()
            if (option == TvOption.OPENING || option == TvOption.MOTION || currentFilter !in channelSections) {
                if (fromSettings) focusOptions()
                return@show
            }
            if (fromSettings && option != TvOption.VIEW) {
                // Commit the preference now and lay out visible rows only on the way back.
                focusOptions()
                return@show
            }
            if (fromSettings) dismissOptions()
            // The same adapter and the same three blocks are retained. The position is a
            // fallback only. A source refresh may have moved the selected channel.
            pendingCatalogScroll = null
            pendingCatalogFocus = null
            catalogFocusPosition = adapter.positionOf(selected) ?: fallback
            if (fromSettings) updateCatalog(false) else {
                // No query construction, data refresh or ranking when only the presentation changes.
                updateViewLabel()
                bindGroupRail()
                updatePreview()
                adapter.notifyDataSetChanged()
                bindChannelProgramme()
                scheduleLiveGuide()
            }
            if (adapter.itemCount > 0) focusCatalogPosition(catalogFocusPosition) else focusFirstChannel()
        }
    }

    private fun bindGroupRail() {
        val grouped = currentFilter == "Tutti" && liveLayout.view == TvLiveView.GROUPS
        val source = catalogSource.takeIf {
            grouped && !showingVideo && showingCatalog && !showingOptions && catalogLoaded
        }
        if (source != null && groupRail == null) {
            val width = (resources.configuration.screenWidthDp / 5).coerceIn(112, 175)
            groupRail = TvLiveGroupRail(this, lifecycleScope, repository, ::selectLiveGroup,
                ::chooseCatalogGroup, ::focusFirstChannel, {
                    groupButton.takeIf { it.isShown }?.requestFocus() ?: personalSearch.requestFocus()
                }, ::updateChannelHints).also {
                channelBody.addView(it, 0, LinearLayout.LayoutParams(dp(width), -1))
            }
        }
        groupRail?.bind(source, catalogGroup)
        updateChannelHints()
    }

    private fun updateChannelHints() {
        channelHints.text = when {
            currentFilter !in channelSections -> defaultHints
            currentFilter == "Tutti" && liveLayout.view == TvLiveView.GROUPS && groupRail?.isVisible != true ->
                "Nessun gruppo visibile   ·   OK Guarda   ·   ← Filtri"
            resources.configuration.screenHeightDp < 450 || resources.configuration.fontScale > 1.15f ->
                "OK Guarda   ·   OK prolungato Azioni"
            groupRail?.isVisible == true -> "← Gruppi     /     OK Guarda     /     OK prolungato Azioni     /     CH +/− Cambia"
            else -> "← Filtri     /     OK Guarda     /     OK prolungato Azioni     /     CH +/− Cambia"
        }
    }

    private fun refreshGroupRail() {
        groupRail?.invalidateGroups()
        bindGroupRail()
    }

    private fun refreshLiveEdits(){
        groupRail?.invalidateGroups()
        if(!catalogLoaded || !showingCatalog || currentFilter !in channelSections)return
        catalogGroup=repository.live.group(catalogSource)
        val anchor=catalogSelection
        personalPager.data.close()
        if(currentFilter=="Tutti")restoreLiveChannel(anchor) else updateCatalog(false)
    }

    private fun chooseLiveOrder() {
        val orders = LiveOrder.entries
        val order = repository.live.order(catalogSource,catalogGroup)
        val selected = catalogSelection
        trackDialog(android.app.AlertDialog.Builder(this).setTitle("Ordina canali")
            .setSingleChoiceItems(orders.map { it.label }.toTypedArray(), order.ordinal) { dialog, index ->
                dialog.dismiss()
                if (order != orders[index]) {
                    repository.live.setOrder(catalogSource, orders[index],catalogGroup)
                    restoreLiveChannel(selected)
                }
            }.apply {
                if (adapter.itemCount > 50) setNeutralButton("Vai alla posizione") { _, _ ->
                    trackDialog(it.lumetv.app.ui.showLivePosition(this@TvActivity, adapter.itemCount) { index ->
                        cancelLiveRestore()
                        catalogFocusPosition = index
                        personalPager.data.ensure(index)
                        focusCatalogPosition(index)
                    })
                }
            }.setNegativeButton("Annulla", null).show())
    }

    private fun cancelLiveRestore() {
        restoringChannel?.cancel()
        wantedChannelId = null
        focusResultOnLoad = false
    }

    /** Seek the selected ID after sorting. Never load preceding pages just to find it. */
    private fun restoreLiveChannel(selected: Channel?) {
        cancelLiveRestore()
        // The channel editor owns focus even if the underlying grid finishes loading after Back.
        val takeFocus = !catalogPanels.isShowing
        val source = catalogSource
        val group = catalogGroup
        val text = personalQuery
        val filter = currentFilter
        restoringChannel = lifecycleScope.launch {
            val position = if (text.isEmpty() && selected?.isPersonal == true && source == selected.sourceId &&
                filter != "Preferiti" && filter != "Recenti") {
                val query = repository.live.query(PersonalCatalogQuery(source=source,kind=MediaKind.TV,group=group,text=text))
                try {
                    repository.personal.catalogPosition(selected, null, query)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { 0 }
            } else 0
            if (source != catalogSource || group != catalogGroup || filter != currentFilter || text != personalQuery) return@launch
            wantedChannelId = selected?.id?.takeIf { text.isEmpty() || source == "builtin" }
            pendingCatalogScroll = null
            pendingCatalogFocus = null
            if (source != "builtin") personalPager.restore(position)
            catalogFocusPosition = position
            focusResultOnLoad = takeFocus
            updateCatalog(false)
        }
    }

    private fun clearCatalogFilters() {
        if (currentFilter in channelSections) {
            cancelLiveRestore()
            repository.live.setGroup(catalogSource, null)
            repository.live.setFilters(catalogSource,null,null)
        }
        personalQuery="";radioQuery="";catalogGroup=null;radioFilter="Tutte"
        if(currentFilter in setOf("Rai","Mediaset"))currentFilter="Tutti"
        personalPager.resetPosition();pendingCatalogScroll=null;pendingCatalogFocus=null;catalogFocusPosition=0
        closeCatalogSearch();buildTabs();updateCatalog(false);personalSearch.requestFocus()
    }

    private fun chooseCatalogSource() {
        playlists.chooseSource(catalogSource, false, if (currentFilter == "Radio") it.lumetv.core.MediaKind.RADIO else it.lumetv.core.MediaKind.TV) { id ->
            handler.removeCallbacks(numberAction); digits = ""
            cancelLiveRestore()
            catalogSource = id
            catalogGroup = if (currentFilter in channelSections) repository.live.group(id) else null
            if (currentFilter == "Rai" || currentFilter == "Mediaset") currentFilter = "Tutti"
            getSharedPreferences("lume", MODE_PRIVATE).edit().putString("catalog_source", id).apply()
            buildTabs(); updateCatalog()
        }
    }

    private fun toggleVideoFavorite(channel:Channel){repository.toggleFavorite(channel);updateCatalog(false)}
    private fun openVideoLibrary(){
        if(!repository.personal.hasVideoDestination(this))return
        val fromOptions=showingOptions;dismissOptions();launchMessage=null
        if(fromOptions){updateCatalog(restoreFocus=false);tabs.findViewWithTag<View>("Video")?.requestFocus()}
        initialPlaybackCancelled=true;launchGeneration++;launchQueue.consume(true)
        catalogPanels.library(repository.personal,logos,repository::isFavorite,::toggleVideoFavorite,::selectVideo)
    }
    private fun restoreVideoPanel(){catalogPanels.restorePending(repository.personal,logos,repository::isFavorite,::toggleVideoFavorite,::selectVideo)}
    private fun otherVideoVersion() {
        val failed=tvPlayer.snapshot
        val video=failed.channel?.takeIf {it.isVod && failed.error!=null} ?: return
        it.lumetv.app.ui.VideoVersions(this,lifecycleScope,repository.personal,false,
            catalogPanels.videoSourcesForRetry(video.sourceId)) {alternative->
            lifecycleScope.launch {
                val channel=repository.personal.channel(alternative.id,alternative.source)
                if(channel!=null && tvPlayer.snapshot.channel?.id==video.id && tvPlayer.snapshot.error!=null)
                    selectVideo(channel,false)
            }
        }.show(video.sourceId,video.id)
    }
    private fun selectVideo(channel:Channel,restart:Boolean) {
        launchGeneration++
        selectTarget(channel,null,initialPosition=if(restart)0L else null)
    }

    private fun chooseCatalogGroup() {
        if (currentFilter in channelSections) {
            closeCatalogSearch()
            catalogPanels.tvLiveGroups(repository, catalogSource, ::refreshGroupRail) {
                if (currentFilter != "Tutti") { currentFilter = "Tutti"; buildTabs() }
                selectLiveGroup(it.takeIf(String::isNotEmpty))
            }
            return
        }
        if(catalogSource!="builtin") {
            it.lumetv.app.ui.PersonalCatalogPanels(this,lifecycleScope).group(repository.personal,
                it.lumetv.app.data.PersonalCatalogQuery(source=catalogSource,kind=if(currentFilter=="Radio")it.lumetv.core.MediaKind.RADIO else it.lumetv.core.MediaKind.TV)) {
                catalogGroup=it.takeUnless {it=="Tutti i gruppi"};updateCatalog()
            }
            return
        }
        val groups = it.lumetv.core.CatalogSelection.channels(channels, catalogSource).filter { it.isRadio == (currentFilter == "Radio") }.flatMap { it.groups }.distinct().sorted()
        val labels = listOf("Tutti i gruppi") + groups
        trackDialog(android.app.AlertDialog.Builder(this).setTitle("Scegli il gruppo")
            .setSingleChoiceItems(labels.toTypedArray(), catalogGroup?.let { groups.indexOf(it) + 1 } ?: 0) { dialog, index ->
                catalogGroup = if (index == 0) null else groups[index - 1]
                dialog.dismiss(); updateCatalog()
            }.setNegativeButton("Annulla", null).show())
    }

    private fun focusFirstChannel() {
        if (showingOptions) return
        if (currentFilter == "Cosa guardare") {
            discoveryView.post { if (showingCatalog && !showingOptions && currentFilter == "Cosa guardare") discoveryView.focusSelection() }
            return
        }
        if (currentFilter == "Guida TV") {
            guideView.post { if (showingCatalog && !showingOptions && currentFilter == "Guida TV") guideView.focusSelection() }
            return
        }
        if (adapter.itemCount==0) {
            if (currentFilter in channelSections && personalPager.loading) focusResultOnLoad = true
            val tab = channelFilters.findViewWithTag<View>(currentFilter) ?: channelFilters.getChildAt(0)
            if (empty.isShown && empty.isFocusable) empty.requestFocus() else tab?.requestFocus()
            return
        }
        grid.post {
            if (!showingCatalog || showingOptions || showingVideo || !grid.isShown || adapter.itemCount == 0) return@post
            val selected = catalogSelection?.id?.takeIf { currentFilter in channelSections }
            val position = adapter.positionOf(selected ?: current?.id) ?: catalogFocusPosition
            focusCatalogPosition(position)
        }
    }

    private fun focusCatalogPosition(position: Int) {
        if (adapter.itemCount == 0) return
        val target = position.coerceIn(0, adapter.itemCount - 1)
        grid.findViewHolderForAdapterPosition(target)?.itemView?.let {
            if (it.requestFocusFromTouch()) return
        }
        grid.scrollToPosition(target)
        if (currentFilter in channelSections) {
            grid.doOnNextLayout {
                if (showingCatalog && !showingOptions && !showingVideo && !catalogPanels.isShowing && grid.isShown && !catalogSearchRow.isShown)
                    grid.findViewHolderForAdapterPosition(target)?.itemView?.requestFocusFromTouch()
            }
            return
        }
        grid.post {
            if (showingCatalog && !showingOptions && !showingVideo && grid.isShown) {
                val item = grid.findViewHolderForAdapterPosition(target)?.itemView ?: grid
                item.requestFocusFromTouch()
            }
        }
    }

    private fun selectChannel(channel: Channel) {
        grid.findContainingViewHolder(currentFocus ?: grid)?.bindingAdapterPosition?.takeIf {it>=0}?.let {catalogFocusPosition=it}
        if (showingCatalog && !showingOptions && !showingVideo && currentFilter in channelSections) {
            if (!channel.isRadio && !channel.isVod) {
                val group = when {
                    currentFilter == "Preferiti" -> null
                    currentFilter == "Rai" || currentFilter == "Mediaset" -> currentFilter.takeIf { it == channel.family }
                    else -> catalogGroup?.takeIf { it in channel.groups }
                }
                repository.live.selectGroupForZap(channel.sourceId, group)
                repository.live.remember(catalogSource, personalQuery)
                closeCatalogSearch()
                cancelLiveRestore()
            }
            adapter.positionOf(channel.id)?.let { position ->
                catalogFocusPosition = position
                setChannelSelection(channel)
            }
        }
        launchGeneration++
        selectTarget(channel,null)
    }
    private fun openPlayback(){val selected=tvPlayer.snapshot.channel;if(selected!=null){catalogPanels.parkVideo();selectTarget(selected,null,true)} else current?.let(::selectChannel)}
    private fun watchFromPhone(channel:Channel,position:Long) {
        if(liveTools.locked(channel))throw it.lumetv.app.companion.CompanionFailure(409,"physical_approval_required")
        if(!tvPlayer.isConnected)throw it.lumetv.app.companion.CompanionFailure(503,"tv_busy")
        if(companion.isShowing)throw it.lumetv.app.companion.CompanionFailure(409,"physical_approval_required")
        if(backup.isBusy)throw it.lumetv.app.companion.CompanionFailure(503,"tv_busy")
        if((catalogDialogs.toList()+listOfNotNull(reminderDialog,exitDialog,integrationDialog,updates.inputDialog)).any {it.isShowing})
            throw it.lumetv.app.companion.CompanionFailure(409,"close_tv_dialog")
        initialPlaybackCancelled=true;launchGeneration++;launchQueue.consume(true)
        if(playbackOptions.isShowing)playbackOptions.hide()
        if(backup.isShowing)backup.hide()
        if(playlists.isShowing)playlists.hide()
        if(channelManagement.isShowing)channelManagement.hide()
        catalogPanels.parkVideo()
        selectTarget(channel,null,initialPosition=position)
    }
    private fun selectTarget(channel:Channel,archiveEvent:String?,preserveCurrent:Boolean=false,initialPosition:Long?=null) {
        val selected=repository.live.edits.apply(channel)
        liveTools.authorize(selected){startAuthorizedChannel(selected,archiveEvent,preserveCurrent,initialPosition)}
    }
    private fun startAuthorizedChannel(channel:Channel,archiveEvent:String?,preserveCurrent:Boolean,initialPosition:Long?) {
        if (launchQueue.pending == LaunchRequest.Catalog) launchQueue.consume(true)
        repository.live.validateZap(channel)
        dismissOptions()
        guideView.dismissDetails()
        discoveryView.deactivate()
        closeLiveChannels(restoreFocus = false)
        dismissBanner()
        launchMessage = null
        handler.removeCallbacks(numberAction); digits = ""
        val same = initialPosition==null && (preserveCurrent || archiveEvent==null && tvPlayer.snapshot.mode!=it.lumetv.core.PlaybackMode.ARCHIVE && tvPlayer.snapshot.channel?.id == channel.id && tvPlayer.snapshot.error == null)
        current = channel; showingCatalog = false; failed = false
        restoreVideo()
        previewColumn.visibility = View.GONE
        catalog.visibility = View.GONE; errorBox.visibility = View.GONE
        video.visibility = if (channel.isRadio) View.GONE else View.VISIBLE
        audioView.visibility = if (channel.isRadio) View.VISIBLE else View.GONE
        root.requestFocus()
        if(initialPosition!=null)tvPlayer.selectAt(channel,false,initialPosition)
        else if(archiveEvent!=null)tvPlayer.selectArchive(channel,archiveEvent,false)
        else if (!same) tvPlayer.select(channel, mobile = false)
        else { if(channel.isVod){if(!preserveCurrent)tvPlayer.reopenVideo()} else if (!tvPlayer.snapshot.wantsToPlay) tvPlayer.resumePlayback(); renderPlayback(tvPlayer.snapshot) }
        if (channel.isRadio) audioView.focusPlayback() else if(tvPlayer.snapshot.mode==it.lumetv.core.PlaybackMode.LIVE)showChannelBanner()
        if(channel.isPersonal)loadPersonalGuideWindow(listOf(channel),System.currentTimeMillis(),System.currentTimeMillis()+GuideSchedule.WINDOW)
    }

    private fun renderPlayback(state: PlaybackSnapshot) {
        if(!state.ended)episodeEndFocus=null
        if (::playbackOptions.isInitialized) playbackOptions.render(state)
        if (::banner.isInitialized) banner.renderOptions(state.options)
        if(::demandControls.isInitialized){demandControls.setPlayerVisible(!showingCatalog);demandControls.render(state)}
        if (state.mode != it.lumetv.core.PlaybackMode.LIVE && banner.isActive) dismissBanner()
        if (::playlists.isInitialized) playlists.bindPlayback(state.channel != null)
        val channel = state.channel
        if (channel == null) {
            if (activeSessionSeen) {
                activeSessionSeen = false
                if (showingOptions) { updatePreview(); focusOptions() } else {
                    val videoWasPlaying = current?.isVod == true
                    showCatalog()
                    if (videoWasPlaying) catalogPanels.resume()
                }
            }
            else if (::previewColumn.isInitialized) updatePreview()
            return
        }
        activeSessionSeen = true
        current = channel
        failed = state.error != null
        if (showingCatalog) { updatePreview(); return }
        audioView.visibility = if (channel.isRadio) View.VISIBLE else View.GONE
        video.visibility = if (channel.isRadio) View.GONE else View.VISIBLE
        if (channel.isRadio) {
            audioView.bind(state, repository.isFavorite(channel))
            if (banner.isActive) dismissBanner()
            loading.visibility = View.GONE; errorBox.visibility = View.GONE
        } else if (state.error != null) showError(state.error,state.mode==it.lumetv.core.PlaybackMode.VOD)
        else {
            errorBox.visibility = View.GONE
            loading.visibility = if (state.buffering) View.VISIBLE else View.GONE
            loadingTitle.text = state.message.ifBlank {if(state.mode==it.lumetv.core.PlaybackMode.LIVE)"Carico la diretta…" else "Carico il video…"}
        }
        val endKey=state.nextEpisode?.let {state.channel.id+":"+it.id}
        if(state.error==null && state.ended && endKey!=null && endKey!=episodeEndFocus && !playbackOptions.isShowing && !channelManagement.isShowing && !backup.isShowing && !playlists.isShowing && !catalogPanels.isShowing) {
            episodeEndFocus=endKey
            demandControls.doOnLayout {if(!showingCatalog && tvPlayer.snapshot.ended && tvPlayer.snapshot.nextEpisode?.id==state.nextEpisode.id)demandControls.focusNextEpisode()}
        }
    }

    private fun restoreVideo() {
        if (video.parent !== root) {
            (video.parent as? ViewGroup)?.removeView(video)
            root.addView(video, 0, FrameLayout.LayoutParams(-1, -1))
        }
    }

    private fun updatePreview() {
        if (showingVideo && !showingOptions) return
        val state = tvPlayer.snapshot
        val channel = state.channel
        val visible = showingCatalog && channel != null
        val channelPage = !showingOptions && currentFilter in channelSections
        val showDetails = showingCatalog && channelPage && (adapter.itemCount > 0 || visible)
        channelDetails.isVisible = showDetails
        channelColumnRule.isVisible = showDetails
        previewColumn.isVisible = visible && !channelPage
        if (showingOptions) options.setPreviewControls(if (visible) previewOpen else null, if (visible) previewStop else null)
        val spans = when {
            showingOptions -> (grid.layoutManager as GridLayoutManager).spanCount
            channelPage -> TvChannelLayout.columns(liveLayout.view, liveLayout.size,
                resources.configuration.screenWidthDp, resources.configuration.fontScale)
            visible -> 3
            else -> 4
        }
        val manager = grid.layoutManager as GridLayoutManager
        if (manager.spanCount != spans) manager.spanCount = spans
        if (channelPage) {
            if (showingCatalog) {
                channelDetails.bindPlayback(state)
                if (channel != null && !channel.isRadio && !state.audioOnly) attachCatalogPlayer(channelDetails.playerSlot)
            }
            return
        }
        if (!visible) return
        previewTitle.text = channel.name + when {
            state.error != null -> " · Interrotta"
            !state.wantsToPlay -> " · In pausa"
            state.mode==it.lumetv.core.PlaybackMode.ARCHIVE -> " · Archivio"
            state.mode==it.lumetv.core.PlaybackMode.VOD -> " · Video"
            channel.isRadio -> " · In ascolto"
            else -> " · In diretta"
        }
        previewOpen.text=when(state.mode){it.lumetv.core.PlaybackMode.VOD->"Apri il video";it.lumetv.core.PlaybackMode.ARCHIVE->"Apri l’archivio";else->"Apri la diretta"}
        previewHolder.isVisible = !channel.isRadio
        if (!channel.isRadio) attachCatalogPlayer(previewHolder)
    }

    private fun attachCatalogPlayer(holder: FrameLayout) {
        if (video.parent !== holder) {
            (video.parent as? ViewGroup)?.removeView(video)
            holder.addView(video, FrameLayout.LayoutParams(-1, -1))
        }
        video.visibility = View.VISIBLE
    }

    private fun showCatalog() {
        dismissOptions()
        closeLiveChannels(restoreFocus = false)
        handler.removeCallbacks(numberAction); digits = ""
        showingCatalog = true
        if(::demandControls.isInitialized)demandControls.setPlayerVisible(false)
        dismissBanner()
        loading.visibility = View.GONE; errorBox.visibility = View.GONE; audioView.visibility = View.GONE
        catalog.visibility = View.VISIBLE
        updatePreview()
        if (tvPlayer.snapshot.channel == null) video.visibility = View.INVISIBLE
        updateCatalog(); focusFirstChannel()
        root.post { updates.maybePrompt() }
    }

    private fun showError(message: String,videoError:Boolean) {
        failed = true; loading.visibility = View.GONE
        if (banner.isActive) dismissBanner()
        val key=Triple(current?.id,videoError,message)
        // A later playback update must not pull focus away from the back action.
        if(errorBox.visibility==View.VISIBLE && errorBox.tag==key)return
        errorBox.tag=key
        errorBox.removeAllViews()
        errorBox.addView(TvStyle.text(this, current?.name.orEmpty(), 26f, bold = true).apply {
            maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END;gravity=Gravity.CENTER
        })
        errorBox.addView(TvStyle.text(this, message, 17f, TvStyle.muted).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(22) })
        val buttons = LinearLayout(this)
        val retry = TvStyle.button(this, "Riprova") {if(tvPlayer.snapshot.channel!=null)tvPlayer.resumePlayback() else current?.let(::selectChannel)}
        buttons.addView(retry, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(12) })
        buttons.addView(TvStyle.button(this, if(videoError)"Torna alla raccolta" else "Scegli un canale") {
            showCatalog()
            if(videoError && !catalogPanels.resume())openVideoLibrary()
        })
        if(videoError && current?.isPersonal==true)buttons.addView(TvStyle.button(this,"Altre versioni",action=::otherVideoVersion),
            LinearLayout.LayoutParams(-2,-2).apply {leftMargin=dp(10)})
        current?.takeIf { item-> !item.isRadio && !item.isVod && tvPlayer.snapshot.mode==it.lumetv.core.PlaybackMode.LIVE }?.let { live->
            buttons.addView(TvStyle.button(this,"Altre versioni"){liveTools.variants(live)},
                LinearLayout.LayoutParams(-2,-2).apply {leftMargin=dp(10)})
        }
        errorBox.addView(buttons)
        errorBox.visibility = View.VISIBLE
        if (!liveChannels.isOpen) retry.requestFocus()
    }

    private fun previousChannel() {
        val playing = current ?: return
        val fromPanel = liveChannels.isOpen
        lifecycleScope.launch {
            val previous = repository.previousChannel(playing)
            if (showingCatalog || current?.id != playing.id || (fromPanel && !liveChannels.isOpen)) return@launch
            if (previous != null) selectChannel(previous)
            else android.widget.Toast.makeText(this@TvActivity,"Nessun canale precedente",android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun recentChannels() {
        val playing = current ?: return
        lifecycleScope.launch {
            val history = repository.recentIds.filterNot { it == playing.id }
            val recent = repository.catalog(PersonalCatalogQuery(kind=MediaKind.TV, ids=history.toSet(), includeBuiltin=true))
                .rows.sortedBy { history.indexOf(it.id) }
            if (!liveChannels.isOpen || showingCatalog || current?.id != playing.id) return@launch
            if (recent.isEmpty()) {
                android.widget.Toast.makeText(this@TvActivity,"Nessun altro canale recente",android.widget.Toast.LENGTH_SHORT).show()
                return@launch
            }
            val labels = recent.map { channel ->
                listOfNotNull(channel.displayNumber?.toString(), channel.name,
                    repository.personal.state.value.find { it.id == channel.sourceId }?.name).joinToString(" · ")
            }
            trackDialog(android.app.AlertDialog.Builder(this@TvActivity).setTitle("Canali recenti")
                .setItems(labels.toTypedArray()) { _, index -> selectChannel(recent[index]) }
                .setNegativeButton("Annulla", null).show())
        }
    }

    private fun showLiveChannels() {
        val playing = current ?: return
        if (showingCatalog || (!playing.isPersonal && channels.isEmpty())) return
        handler.removeCallbacks(numberAction); digits = ""
        dismissBanner()
        liveChannelsReturnFocus = currentFocus
        if (playing.isPersonal) liveChannels.showPersonal(repository.personal, playing, repository::favorites)
        else liveChannels.show(channelsForPlayback(), programmes, playing.id)
    }

    private fun closeLiveChannels(restoreFocus: Boolean = true) {
        if (!liveChannels.isOpen) return
        liveChannels.dismiss(animated = restoreFocus)
        val previous = liveChannelsReturnFocus
        liveChannelsReturnFocus = null
        if (restoreFocus) {
            if (failed) errorBox.requestFocus()
            else if (previous?.isShown != true || !previous.requestFocus()) root.requestFocus()
        }
    }

    private fun resumeLive() {
        if (!tvPlayer.resumeToLive()) current?.let(::selectChannel)
    }

    private fun showPlaybackOptions() {
        closeLiveChannels()
        handler.removeCallbacks(numberAction); digits = ""
        dismissBanner()
        playbackOptions.show(live = !showingCatalog && current?.isRadio == false && tvPlayer.snapshot.mode == it.lumetv.core.PlaybackMode.LIVE)
    }

    private fun showChannelBanner(reading: Boolean = false) {
        if(tvPlayer.snapshot.mode!=it.lumetv.core.PlaybackMode.LIVE){demandControls.render(tvPlayer.snapshot);return}
        val channel = current?.takeUnless { it.isRadio } ?: return
        closeLiveChannels()
        banner.showChannel(channel, programmes[channel.epgId].orEmpty(), reading, paused = isPaused(channel))
        if (!banner.isDetailsOpen) {
            scheduleBannerHide(if (reading) 15_000 else 2_800)
            handler.removeCallbacks(bannerTick)
            handler.postDelayed(bannerTick, 1_000)
        }
    }

    private fun updateChannelBanner() {
        current?.let { banner.bind(it, programmes[it.epgId].orEmpty(), paused = isPaused(it)) }
    }

    private fun isPaused(channel: Channel) = tvPlayer.snapshot.let { it.channel?.id == channel.id && !it.wantsToPlay }

    private fun showBanner(title: String, subtitle: String) {
        closeLiveChannels()
        dismissBanner()
        banner.message(title, subtitle)
        scheduleBannerHide(4_000)
    }

    private fun scheduleBannerHide(delay: Long) {
        handler.removeCallbacks(hideBanner)
        handler.postDelayed(hideBanner, delay)
    }

    private fun dismissBanner(animated: Boolean = false) {
        handler.removeCallbacks(hideBanner)
        handler.removeCallbacks(bannerTick)
        val wasReading = banner.isInfoOpen
        banner.dismiss(animated)
        if (wasReading) {
            if (!showingCatalog) root.requestFocus()
            video.post(::positionPlaybackSubtitles)
        }
    }

    private fun positionPlaybackSubtitles() {
        val overlay = when {
            showingCatalog -> null
            tvPlayer.snapshot.mode == it.lumetv.core.PlaybackMode.LIVE -> banner.subtitleBoundary
            demandControls.isVisible -> demandControls.subtitleBoundary
            else -> null
        }
        it.lumetv.app.ui.keepSubtitlesAbove(video, overlay)
    }

    private var reminderQuery:Job?=null
    private fun checkProgrammeReminders() {
        if (playbackOptions.isShowing) return
        if(reminderQuery?.isActive==true || reminders.channelIds.isEmpty())return
        if (playlists.isShowing || catalogPanels.isShowing || catalogDialogs.any { it.isShowing }) return
        if (!catalogLoaded || !hasWindowFocus() || reminderDialog?.isShowing == true || exitDialog?.isShowing == true ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        reminderQuery=lifecycleScope.launch {
        val available=reminders.channelIds.mapNotNull {repository.find(it)}.associateBy {it.id}
        val due = reminders.takeDue(available.keys, System.currentTimeMillis()) ?: return@launch
        val channel = available[due.channelId] ?: return@launch
        val start = SimpleDateFormat("HH:mm", Locale.ITALY).format(Date(due.start))
        reminderDialog = navigationAlert(this@TvActivity)
            .setTitle(R.string.discovery_reminder_title)
            .setMessage(getString(R.string.discovery_reminder_message, due.title, channel.name, start))
            .setPositiveButton(R.string.discovery_watch) { _, _ -> selectChannel(channel) }
            .setNegativeButton(R.string.discovery_later, null).create().also { dialog ->
                dialog.setOnDismissListener { reminderDialog = null }
                dialog.show()
                dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).requestFocus()
            }
        }
    }

    private fun refreshCatalog(force: Boolean) {
        OnlineIndexJob.refresh(this, force)
        if (catalogJob?.isActive == true) return
        catalogJob = lifecycleScope.launch {
            if (force) syncStatus.text = "Aggiorno il catalogo…"
            try {
                repository.refresh(force)?.let { updated ->
                    channels = updated
                    current = updated.firstOrNull { it.id == current?.id } ?: current
                    if (showingCatalog) updateCatalog()
                    liveChannels.update(channelsForPlayback(), programmes, current?.id)
                }
                syncStatus.text = if (repository.lastUpdated > 0) "●  Catalogo aggiornato" else "Catalogo automatico"
            } catch (cancelled: CancellationException) { throw cancelled }
              catch (_: Exception) { syncStatus.text = "Catalogo salvato · Riproverò più tardi" }
        }
    }

    private fun updateGuideStatus() {
        val now = System.currentTimeMillis()
        val covered = channels.count { channel -> programmes[channel.epgId].orEmpty().any { it.end > now } }
        adapter.guidePlaceholder = if (guideLoading && covered == 0) "Carico la guida…" else "Guida assente per questo canale · OK per la diretta"
        if (currentFilter != "Guida TV" && currentFilter != "Cosa guardare") return
        val message = when {
            catalogSource!="builtin"->if(channels.filter {it.sourceId==catalogSource}.any {programmes[it.epgId].orEmpty().any {p->p.end>now}})"" else
                it.lumetv.app.ui.PersonalGuideFeedback.message(guide.personal.state.value.firstOrNull {it.sourceId==catalogSource},repository.personal.requestContext(catalogSource)?.settings?.guide?.enabled!=false)
            guideLoading -> "Aggiorno la guida TV…"
            covered > 0 -> ""
            guide.failure == "rate_limit" && guide.nextRetry > now -> "Il servizio richiede una pausa  ·  Nuovo tentativo alle ${SimpleDateFormat("HH:mm", Locale.ITALY).format(Date(guide.nextRetry))}"
            guide.failure.isNotEmpty() -> "Guida temporaneamente non disponibile  ·  Premi ↻ per riprovare"
            else -> "La guida verrà aggiornata automaticamente  ·  ↻ Aggiorna ora"
        }
        guideView.setStatus(message)
        discoveryView.setStatus(message)
    }

    private fun refreshGuide(force: Boolean = false) {
        if (openingLiveGuide) {
            requestedGuideRefresh = requestedGuideRefresh || force
            return
        }
        if (guideJob?.isActive == true || !catalogLoaded) return
        guideJob = lifecycleScope.launch {
            guideLoading = true
            updateGuideStatus()
            try { guide.refresh(channels, force)?.let { programmes = it } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Keep the previous programmes and let GuideSync schedule a retry. */ }
            finally {
                guideLoading = false
                personalGuideWindowKey=""
                if (showingCatalog) updateCatalog()
                else if (banner.showsProgramme) updateChannelBanner()
                liveChannels.update(channelsForPlayback(), programmes, current?.id)
                guideView.reloadWindow()
            }
        }
    }

    private fun loadPersonalGuideWindow(rows:List<it.lumetv.core.Channel>,from:Long,until:Long) {
        if(!catalogLoaded)return
        if (openingLiveGuide) {
            pendingGuideWindow = { loadPersonalGuideWindow(rows, from, until) }
            return
        }
        val key=rows.joinToString {it.id}+from+":"+until
        if(key==personalGuideWindowKey)return
        personalGuideWindowKey=key
        personalGuideJob?.cancel()
        personalGuideJob=lifecycleScope.launch {
            val now=System.currentTimeMillis()
            val visible = guide.window(rows, from, until)
            val playing = current?.takeIf { it.isPersonal && !it.isVod }
            val result = if (playing == null || (from <= now && now < until && rows.any { it.id == playing.id })) visible
                else mergeProgrammeWindows(visible,guide.personal.window(listOf(playing),now,now+GuideSchedule.WINDOW))
            programmes=result
            if (showingCatalog && (showingVideo || showingOptions)) return@launch
            if(showingCatalog) {
                if(currentFilter in setOf("Guida TV","Cosa guardare"))updateCatalog()
                else {
                    val scroll=grid.layoutManager?.onSaveInstanceState()
                    adapter.programmes=result;adapter.refreshProgrammes()
                    bindChannelProgramme()
                    grid.layoutManager?.onRestoreInstanceState(scroll)
                }
            } else if (banner.showsProgramme) updateChannelBanner()
        }
    }
    private fun scheduleLiveGuide() {
        handler.removeCallbacks(deferredGuide)
        if (liveLayout.programmes != TvLiveProgrammes.HIDDEN)
            handler.postDelayed(deferredGuide, 85)
    }

    private fun requestVisibleProgrammes() {
        if (!catalogLoaded || !showingCatalog || showingOptions || showingVideo ||
            currentFilter == "Guida TV" || currentFilter == "Cosa guardare" || !::grid.isInitialized) return
        if (currentFilter in channelSections && liveLayout.programmes == TvLiveProgrammes.HIDDEN) return
        val manager=grid.layoutManager as GridLayoutManager
        val first=manager.findFirstVisibleItemPosition().coerceAtLeast(0)
        val last=manager.findLastVisibleItemPosition().coerceAtLeast(first+11)
        val rows = if (currentFilter in channelSections && !liveLayout.rowProgrammes)
            listOfNotNull(catalogSelection)
        else adapter.visibleRows(first, last.coerceAtMost(first+79))
        if(rows.none {it.isPersonal})return
        val now=System.currentTimeMillis()/1_800_000*1_800_000
        // Long events can exceed the 150-minute guide window. Ask only for the visible
        // live rows, without enlarging the time span of Radio or the full guide.
        val horizon = if (currentFilter in channelSections && liveLayout.view == TvLiveView.NOW_NEXT)
            6 * 3_600_000L else GuideSchedule.WINDOW
        loadPersonalGuideWindow(rows, now, now + horizon)
    }

    private fun canZapWithArrows(): Boolean {
        val playback = tvPlayer.snapshot
        return !showingCatalog && !showingOptions && !failed && !liveChannels.isOpen &&
            !playbackOptions.isShowing && !banner.isInfoOpen &&
            playback.mode == PlaybackMode.LIVE && playback.channel?.kind == MediaKind.TV
    }

    private fun zap(direction: Int, requireFullscreenLive: Boolean = false) {
        if (tvPlayer.snapshot.mode != PlaybackMode.LIVE) {
            tvPlayer.seekBy(if (direction > 0) 30_000 else -10_000)
            return
        }
        lifecycleScope.launch {
            val before = current
            val revision = tvPlayer.snapshot.playbackRevision
            val next = repository.nextChannel(channels, before?.id, direction, before)
            if (current?.id != before?.id || tvPlayer.snapshot.playbackRevision != revision) return@launch
            if (requireFullscreenLive && !canZapWithArrows()) return@launch
            if (next != null) {
                if (next.id != current?.id || showingCatalog || failed) selectChannel(next)
                else showChannelBanner()
            } else {
                val message = "Nessun preferito · Tieni premuto OK su un canale per aggiungerlo"
                if (showingCatalog) status.text = message
                else showBanner("Nessun canale preferito", "Aggiungi un preferito dal catalogo o cambia la modalità in Opzioni")
            }
        }
    }

    /** Dispatch only inside Lume's own foreground window; no system input injection. */
    private fun navigateFromPhone(key:String) {
        if(companion.isShowing && key !in setOf("back","home"))
            throw it.lumetv.app.companion.CompanionFailure(409,"physical_approval_required")
        val dialogs=(catalogDialogs.toList()+listOfNotNull(reminderDialog,exitDialog,integrationDialog,updates.inputDialog)).filter {it.isShowing}
        val dialog=dialogs.lastOrNull {it.window?.decorView?.hasWindowFocus()==true} ?: dialogs.lastOrNull()
        if (((dialog?.window?.attributes?.flags ?: 0) and android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0 &&
            key != "back") throw it.lumetv.app.companion.CompanionFailure(409,"physical_approval_required")
        if(key=="home" || key=="options") {
            if(dialog!=null)throw it.lumetv.app.companion.CompanionFailure(409,"close_tv_dialog")
            if(backup.isBusy)throw it.lumetv.app.companion.CompanionFailure(503,"tv_busy")
            initialPlaybackCancelled=true;launchGeneration++;launchQueue.consume(true)
            companion.hide();backup.hide();channelManagement.hide();playlists.hide();playbackOptions.hide();catalogPanels.dismiss()
            closeCatalogSearch();showCatalog()
            if(key=="options")showOptions()
            return
        }
        if(key=="back" && dialog==null){onBackPressedDispatcher.onBackPressed();return}
        val code=when(key) {
            "up"->KeyEvent.KEYCODE_DPAD_UP;"down"->KeyEvent.KEYCODE_DPAD_DOWN
            "left"->KeyEvent.KEYCODE_DPAD_LEFT;"right"->KeyEvent.KEYCODE_DPAD_RIGHT
            "ok"->KeyEvent.KEYCODE_DPAD_CENTER;"back"->KeyEvent.KEYCODE_BACK
            else->throw it.lumetv.app.companion.CompanionFailure(400,"unknown_command")
        }
        val down=android.os.SystemClock.uptimeMillis()
        fun event(action:Int)=KeyEvent(down,android.os.SystemClock.uptimeMillis(),action,code,0,0,
            android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,0,KeyEvent.FLAG_VIRTUAL_HARD_KEY,android.view.InputDevice.SOURCE_DPAD)
        val handled=if (dialog != null) dialog.window?.callback?.dispatchKeyEvent(event(KeyEvent.ACTION_DOWN)) == true
            else window.superDispatchKeyEvent(event(KeyEvent.ACTION_DOWN))
        if (dialog != null) dialog.window?.callback?.dispatchKeyEvent(event(KeyEvent.ACTION_UP))
        else window.superDispatchKeyEvent(event(KeyEvent.ACTION_UP))
        if(!handled) {
            val direction=when(key){"up"->View.FOCUS_UP;"down"->View.FOCUS_DOWN;"left"->View.FOCUS_LEFT;"right"->View.FOCUS_RIGHT;else->null}
            // ViewRootImpl normally performs this after hardware input. Local dispatch deliberately
            // avoids that system input pipeline, so honor the focused view's own focusSearch here.
            if (direction != null) {
                val focused = dialog?.currentFocus ?: currentFocus
                val next = focused?.focusSearch(direction)
                if (next != null && next !== focused && next.requestFocusFromTouch()) {
                    navigationSounds.playMove(next.rootView, direction)
                }
            }
        }
    }

    private fun handleRemoteKey(event: KeyEvent): Boolean {
        if(::companion.isInitialized && companion.isShowing)return false
        if(::backup.isInitialized && backup.isShowing)return false
        if (::channelManagement.isInitialized && channelManagement.isShowing) return channelManagement.handleKey(event)
        if (::playbackOptions.isInitialized && playbackOptions.isShowing) return false
        if (!showingCatalog && current?.isRadio != true && event.action == KeyEvent.ACTION_DOWN && tvPlayer.snapshot.mode == it.lumetv.core.PlaybackMode.LIVE &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && !liveChannels.isOpen) {
            if (event.repeatCount == 0) showPlaybackOptions()
            return true
        }
        if (banner.actionFocused && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) return false
        if(::catalogPanels.isInitialized && catalogPanels.isShowing)return false
        if (::playlists.isInitialized && playlists.isShowing) return false
        if(event.action==KeyEvent.ACTION_DOWN && showingCatalog && !showingOptions && grid.visibility==View.VISIBLE) {
            val position=grid.findContainingViewHolder(currentFocus ?: grid)?.bindingAdapterPosition ?: -1
            val columns = (grid.layoutManager as GridLayoutManager).spanCount
            if (groupRail?.hasFocus() == true) return false
            if(event.keyCode==KeyEvent.KEYCODE_DPAD_LEFT && position>=0 && position%columns==0) {
                catalogFocusPosition=position
                if (groupRail?.enter() == true) return true
                val target = when {
                    sourceButton.isShown -> sourceButton
                    groupButton.isShown -> groupButton
                    else -> channelFilters.getChildAt(0) ?: tabs.getChildAt(0)
                }
                return target?.requestFocus()==true
            }
            if (channelDetails.isShown) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && position >= 0 &&
                    (position % columns == columns - 1 || position == adapter.itemCount - 1) && channelDetails.focusActions()) {
                    catalogFocusPosition = position
                    return true
                }
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && channelDetails.hasEntryFocus() && adapter.itemCount > 0) {
                    val positionToRestore = catalogSelection?.id?.let(adapter::positionOf) ?: catalogFocusPosition
                    focusCatalogPosition(positionToRestore)
                    return true
                }
            }
            if(event.keyCode==KeyEvent.KEYCODE_DPAD_DOWN && position<0 && catalogControls.hasFocus() && adapter.itemCount>0) {
                focusCatalogPosition(catalogFocusPosition)
                return true
            }
        }
        if (showingOptions) {
            if (event.action != KeyEvent.ACTION_DOWN) return false
            return when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { tvPlayer.togglePause(); true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { tvPlayer.resumeToLive(); true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { tvPlayer.pauseForCatalog(); true }
                KeyEvent.KEYCODE_MEDIA_STOP -> { tvPlayer.stop(); true }
                KeyEvent.KEYCODE_GUIDE -> { currentFilter = "Guida TV"; buildTabs(); showCatalog(); refreshGuide(); true }
                KeyEvent.KEYCODE_MENU -> { closeOptions(); true }
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_INFO -> true
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> true
                else -> false
            }
        }
        if (showingCatalog && currentFilter == "Guida TV" && guideView.handleKey(event)) return true
        if (showingCatalog && currentFilter == "Cosa guardare") {
            if (discoveryView.handleKey(event)) return true
            if (discoveryView.isEditing) return false
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (isLiveInput()) {
            when {
                showingCatalog && event.keyCode == KeyEvent.KEYCODE_SEARCH -> {
                    if (event.repeatCount == 0) openCatalogSearch()
                    return true
                }
                showingCatalog && catalogSearchRow.hasFocus() -> {
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        if (event.repeatCount == 0) applyCatalogSearch()
                        return true
                    }
                    // Search owns numeric keys too, including remotes whose key map sends a space on 0.
                    if (catalogSearchField.hasFocus() && event.keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
                        if (event.repeatCount == 0) {
                            val start = catalogSearchField.selectionStart.coerceAtLeast(0)
                            val end = catalogSearchField.selectionEnd.coerceAtLeast(0)
                            catalogSearchField.text.replace(minOf(start,end), maxOf(start,end),
                                (event.keyCode - KeyEvent.KEYCODE_0).toString())
                        }
                        return true
                    }
                    return false
                }
                digits.isNotEmpty() && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) -> {
                    handler.removeCallbacks(numberAction)
                    numberAction.run()
                    return true
                }
                !showingCatalog && event.keyCode == KeyEvent.KEYCODE_LAST_CHANNEL -> {
                    if (event.repeatCount == 0) previousChannel()
                    return true
                }
            }
        }
        if(!showingCatalog && tvPlayer.snapshot.mode!=it.lumetv.core.PlaybackMode.LIVE && tvPlayer.snapshot.error==null) {
            if(demandControls.hasFocus() && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER))return false
            when(event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_REWIND->{demandControls.cancelSeek();tvPlayer.seekBy(-10_000);return true}
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD->{demandControls.cancelSeek();tvPlayer.seekBy(30_000);return true}
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,KeyEvent.KEYCODE_MEDIA_PLAY,KeyEvent.KEYCODE_MEDIA_PAUSE,KeyEvent.KEYCODE_MEDIA_STOP->demandControls.cancelSeek()
                KeyEvent.KEYCODE_DPAD_LEFT->if(!demandControls.hasFocus()){demandControls.movePreview(-1,event.repeatCount);return true}
                KeyEvent.KEYCODE_DPAD_RIGHT->if(!demandControls.hasFocus()){demandControls.movePreview(1,event.repeatCount);return true}
                KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER->if(!demandControls.hasFocus()){demandControls.showControls(true);return true}
                KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_DPAD_UP->if(!demandControls.hasFocus()){demandControls.showControls(true);return true}
            }
        }
        if (!showingCatalog && tvPlayer.snapshot.mode==it.lumetv.core.PlaybackMode.LIVE && current?.isRadio != true && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && !liveChannels.isOpen) {
            if (event.repeatCount == 0) showLiveChannels()
            return true
        }
        if (liveChannels.isOpen && liveChannels.handleDirection(event.keyCode)) return true
        if (banner.isInfoOpen) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!banner.isDetailsOpen) scheduleBannerHide(15_000)
                    return banner.moveFocus(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (banner.isDetailsOpen) return true
            }
        }
        if (event.keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && event.repeatCount == 0) {
            closeLiveChannels()
            digits = (digits + (event.keyCode - KeyEvent.KEYCODE_0)).take(6)
            handler.removeCallbacks(numberAction); handler.postDelayed(numberAction, 1_000)
            if (!showingCatalog) showBanner(digits, if (isLiveInput()) "OK per guardare" else "Selezione canale…")
            else if (currentFilter == "Guida TV") guideView.showMessage("Canale $digits…")
            else if (currentFilter == "Cosa guardare") discoveryView.showMessage("Canale $digits…")
            else status.text = if (isLiveInput()) "Canale $digits · OK per guardare" else "Canale $digits…"
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (canZapWithArrows()) {
                if (event.repeatCount == 0) {
                    val direction = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) 1 else -1
                    zap(direction, requireFullscreenLive = true)
                }
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (showingCatalog && currentFilter == "Guida TV") guideView.pageChannels(1)
                else if (showingCatalog && currentFilter == "Cosa guardare") discoveryView.page(1) else zap(1)
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (showingCatalog && currentFilter == "Guida TV") guideView.pageChannels(-1)
                else if (showingCatalog && currentFilter == "Cosa guardare") discoveryView.page(-1) else zap(-1)
                return true
            }
            KeyEvent.KEYCODE_GUIDE -> { currentFilter = "Guida TV"; buildTabs(); showCatalog(); refreshGuide(); return true }
            KeyEvent.KEYCODE_MENU -> { showCatalog(); return true }
            KeyEvent.KEYCODE_INFO -> { if (!showingCatalog && !failed) showChannelBanner(reading = true); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (tvPlayer.snapshot.channel != null) tvPlayer.togglePause(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { tvPlayer.resumeToLive(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { tvPlayer.pauseForCatalog(); return true }
            KeyEvent.KEYCODE_MEDIA_STOP -> { tvPlayer.stop(); showCatalog(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (!showingCatalog && current?.isRadio != true && !failed && !liveChannels.isOpen) {
                if (!tvPlayer.isPlaying && !tvPlayer.snapshot.buffering) {
                    resumeLive()
                }
                showChannelBanner(reading = true); return true
            }
        }
        return false
    }
}
