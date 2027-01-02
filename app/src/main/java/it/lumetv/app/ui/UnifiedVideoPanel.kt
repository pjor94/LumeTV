package it.lumetv.app.ui

import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.ui.VideoRules.PERSONAL
import it.lumetv.app.ui.mobile.MobileStyle
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import java.time.LocalDate
import java.time.ZoneId

/** Render the indexed services and the active profile’s playlists as one continuous catalogue. */
internal class UnifiedVideoPanel(
    private val activity: ComponentActivity,
    parent: CoroutineScope,
    private val mobile: Boolean,
    private val repository: PersonalPlaylistRepository,
    private val artwork: VideoArtworkRepository,
    saved: Bundle?,
    private val beforeOpen: () -> Unit,
    private val quickPersonal: (VideoItem) -> Unit,
    private val profilesMenu: () -> Unit,
    private val openTitle: (VideoEntry.Card, Boolean) -> Unit,
    private val catalog: OnlineCatalog,
    private val savePersonal: (VideoItem) -> Unit
) {
    private enum class Tab(val label: String, val media: VodMediaType? = null) {
        ALL("Tutti"), MOVIE("Film", VodMediaType.MOVIE), TV("Serie", VodMediaType.TV),
        DOCS("Documentari"), SAVED("Preferiti"), RECENT("Aggiunti di recente"), CONTINUE("Continua a guardare")
    }
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val settings = OnlineSettings.get(activity)
    private val rakuten = RakutenProgress.get(activity)
    private val history = PersonalPlaybackStore.get(activity)
    private val profiles = VideoProfiles.get(activity)
    private val menu = VideoMenu(activity, mobile, scope)
    private val hasPersonal get() = repository.videoSources.value.isNotEmpty()
    private var profileId = profiles.active.value.id
    private var visitId = profiles.selection
    var onSelectionChanged: (() -> Unit)? = null
    private val restored = saved?.takeIf { it.getString("online_profile", profileId) == profileId }
    private var tab = Tab.entries.firstOrNull { it.name == restored?.getString("online_tab") } ?: Tab.ALL
    private var selection = VideoRules.services(profiles.prefs)
    // A saved rule, a temporary shortcut and the profile picker have different lifetimes.
    private val trail = ArrayDeque<Bundle>().apply {
        @Suppress("DEPRECATION")
        addAll(restored?.getParcelableArrayList<Bundle>("online_trail").orEmpty().takeLast(10))
    }
    private var shortcut = restored?.getString("online_filter")
    private var rule = restored?.getString("online_rule")
    private var expanded = restored?.getBoolean("online_expanded") == true
    private var scoped = restored?.getStringArrayList("online_scope")?.toSet()
    private val filter: Set<String>? get() = when {
        profiles.active.value.kids -> setOf(PERSONAL)
        rule != null -> scoped
        shortcut == PERSONAL -> selection?.filterTo(linkedSetOf()) { it == PERSONAL || it.startsWith("$PERSONAL:") }
            ?: setOf(PERSONAL)
        shortcut != null -> setOfNotNull(shortcut).filterTo(linkedSetOf()) { selection?.contains(it) != false }
        else -> selection
    }
    private val personalOnly get() = selectedServices().isEmpty() && VideoRules.includesPersonal(filter)
    private var keyword = restored?.getString("online_search").orEmpty()
    private fun defaults() = VideoQuery(details = false, order =
        if (keyword.isBlank()) VideoRules.unifiedOrder(profiles.prefs, tab.name, personalOnly)
        else VideoOrder.PLAYLIST)
    private var options = restored?.let(::readOptions) ?: defaults()
    private fun readOptions(state: Bundle) = state.getString("online_options")?.let {
        runCatching { VideoRules.decode(org.json.JSONObject(it)) }.getOrNull()
    } ?: defaults().copy(genre = state.getString("online_genre"))
    private val custom get() = options.order != VideoOrder.PLAYLIST || options.hasUnifiedFilters ||
        options.withCriteria || options.group != null || options.kind != null && tab.media == null ||
        options.shelf == VideoShelf.NEXT || options.shelf == VideoShelf.ARRIVALS
    private val kind get() = when (tab.media) {
        VodMediaType.MOVIE -> VodKind.MOVIE
        VodMediaType.TV -> VodKind.EPISODE
        null -> options.kind
    }
    private fun scopedLists(): Set<String>? {
        val selected = VideoRules.personalSources(filter)
        val restricted = options.sources?.let { selected?.intersect(it) ?: it } ?: selected
        return options.source?.let { if (restricted?.contains(it) != false) setOf(it) else emptySet() } ?: restricted
    }
    fun allowedLists(): Set<String> {
        val permitted = scopedLists()
        val profile = profiles.active.value
        return repository.videoSources.value.filterTo(linkedSetOf()) {
            permitted?.contains(it) != false && (!profile.kids || !profile.allowedGroups[it].isNullOrEmpty())
        }
    }
    fun allowedServices() = selectedServices()
    private val includePersonal get() = allowedLists().isNotEmpty()
    fun currentQuery() = query()
    private fun query() = options.copy(
        text = keyword, kind = kind, documentaries = tab == Tab.DOCS,
        collapseSeries = options.collapseSeries && tab != Tab.CONTINUE && VideoSearch.parse(keyword)?.specificEpisode != true,
        unified = true, details = false, sources = scopedLists(), services = filter,
        shelf = when (tab) {
            Tab.CONTINUE -> VideoShelf.CONTINUE
            Tab.RECENT -> VideoShelf.ADDED
            Tab.SAVED -> VideoShelf.SAVED
            else -> options.shelf
        }
    )

    private var openJob: Job? = null
    private data class Anchor(val index: Int, val key: String?, val top: Int, val focused: Boolean,
                              val control: String? = null)
    private var parkedAnchor: Anchor? = null
    private var target = restored?.takeIf { it.containsKey("online_position") }?.let {
        Anchor(it.getInt("online_position"), it.getString("online_key"), it.getInt("online_top"), it.getBoolean("online_focus"), it.getString("online_control"))
    }
    private var active = false
    private var loading = false
    private var pending = true
    private var request: Job? = null
    private class Pages {
        val titles = UnifiedTitles()
        val unavailable = linkedSetOf<OnlineSource>()
        var localUnavailable = false
        val incomplete get() = localUnavailable || unavailable.isNotEmpty()
        var number = 0
        var firstBatch = 0
        var moreLocal = false
        var moreRemote = false
        var sparse = 0
        var ordered: OrderedVideoPages? = null
        var coverage: String? = null
        val more get() = moreLocal || moreRemote
    }
    private var pages = Pages()
    private var indexedVersion = catalog.updates.value
    private var updateJob: Job? = null
    private var checkPosted = false
    private var partial: UnifiedTitles? = null
    private var snapshot: List<Any?>? = null
    private val home get() = tab == Tab.ALL && keyword.isBlank() && !custom && rule == null
    private var factsVersion = repository.videoMetadata.catalogVersion
    private fun inputs() = listOf(availableServices(), profiles.active.value, profiles.selection, repository.videoSources.value,
        repository.videoCatalogVersion.value, if (tab == Tab.SAVED || options.savedOnly) profiles.version.value else null,
        if (tab == Tab.SAVED || options.savedOnly) repository.videoFavoritesVersion.value else null,
        if (tab == Tab.CONTINUE || options.watchState != null || options.order == VideoOrder.LAST_WATCHED) history.version.value to rakuten.version.value else null)
    private var previews = emptyMap<Tab, List<VideoEntry.Card>>()
    private var previewJob: Job? = null
    private var positionsVersion = -1L
    private var savedVersion = -1L
    private var scrollToStart = true
    private var recentLoaded = false
    private var featuredKey: String? = null
    private var discoveryJob: Job? = null
    private var docsJob: Job? = null
    private var documentaries = emptyList<VideoEntry.Card>()
    private var docsLoaded = false
    private var genres = emptyList<VideoEntry.Heading>()
    private var metadata = emptyMap<OnlineTitle, TmdbMetadata>()
    private var highlights = emptyList<VideoEntry.Card>()
    private var highlightJob: Job? = null
    private var midnightJob: Job? = null
    private var previewSnapshot: List<Any?>? = null
    private var shown = emptyList<VideoEntry>()
    private var added = emptyList<OnlineTitle>()
    private val buttons = linkedMapOf<Tab, TextView>()
    private val adapter = UnifiedVideoGrid(activity, mobile, scope, artwork, ::choose, ::saveFeatured, ::requestDocumentaries,
        quick = ::quickOptions, play = { card -> if (canEdit() && !options.hiddenOnly) openTitle(card, true) })
    private val manager = object : GridLayoutManager(activity, if (mobile) 3 else 6) {
        override fun calculateExtraLayoutSpace(state: RecyclerView.State, space: IntArray) {
            super.calculateExtraLayoutSpace(state, space)
            // A TV can focus the next row before the scrolling animation starts. Keep
            // that row attached through the next layout or Android refocuses the top bar.
            if (!mobile) {
                val row = width / spanCount * 3 / 2 + activity.dp(80)
                space[0] = maxOf(space[0], row)
                space[1] = maxOf(space[1], row)
            }
        }
    }.apply {
        spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            init {
                isSpanIndexCacheEnabled = true
                isSpanGroupIndexCacheEnabled = true
            }
            override fun getSpanSize(position: Int) =
                (adapter.currentList.getOrNull(position) as? VideoEntry.Card)?.span?.coerceIn(1, spanCount) ?: spanCount
        }
    }
    private val grid: RecyclerView = object : RecyclerView(activity) {
        override fun requestChildFocus(child: View, focused: View?) {
            super.requestChildFocus(child, focused)
            if (!isInTouchMode) scrollToStart = false
            queueViewportCheck()
        }

        override fun focusSearch(focused: View, direction: Int): View? {
            val next = super.focusSearch(focused, direction)
            if (direction == FOCUS_DOWN && !mobile && focused.parent === this &&
                focused.tag?.toString()?.startsWith("online_item_") == true &&
                (next == null || findContainingItemView(next) == null)) {
                // A slow source must not send the remote back to the tabs or the TV shell.
                queueViewportCheck()
                return focused
            }
            return next
        }
    }.apply {
        tag = "online_grid"
        layoutManager = manager
        adapter = this@UnifiedVideoPanel.adapter
        itemAnimator = null
        clipToPadding = false
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                this@UnifiedVideoPanel.adapter.updateCarousel()
                queueViewportCheck()
            }
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    scrollToStart = false
                    target = null
                }
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    queueViewportCheck()
                    checkUpdates()
                }
            }
        })
        addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            queueViewportCheck()
            val compact = mobile && r - l >= activity.dp(480) && b - t < activity.dp(210)
            val minimum = when {
                compact -> 230
                mobile -> 108
                else -> 132
            }
            val count = ((r - l) / activity.dp(minimum)).coerceIn(if (mobile) 2 else 4, 9)
            val posters = this@UnifiedVideoPanel.adapter
            if (count != manager.spanCount || compact != posters.compact) post {
                // Changes requested during layout can be lost on rotation. Apply them
                // to the current viewport once the parent has finished measuring.
                if (width != r - l || height != b - t || adapter !== posters) return@post
                val anchor = manager.findFirstVisibleItemPosition()
                manager.spanCount = count
                posters.compact = compact
                if (anchor > 0 && !scrollToStart) manager.scrollToPositionWithOffset(anchor, 0)
                if (home && active) display()
            }
        }
    }
    val view = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        tag = "online_catalog"
    }
    private val filters = LinearLayout(activity)
    private val status = TvStyle.text(activity, "", 12f, TvStyle.muted).apply {
        tag = "online_status"
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(activity.dp(5), activity.dp(5), activity.dp(5), activity.dp(4))
    }
    private val message = TvStyle.text(activity, "", 16f, TvStyle.muted).apply {
        gravity = Gravity.CENTER
        setPadding(activity.dp(12), activity.dp(12), activity.dp(12), activity.dp(12))
        visibility = View.GONE
    }
    private val search = CatalogPanelStyle.search(activity, "Cerca in Video", !mobile) { edit() }.apply {
        tag = "online_search"
        setOnKeyListener { _, key, event ->
            if (!mobile && key == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) {
                    if (text.isBlank()) searchTools.getChildAt(0)?.requestFocus() else submitSearch()
                }
                true
            } else false
        }
        visibility = View.GONE
        setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event == null || event.action == KeyEvent.ACTION_UP) {
                    submitSearch()
                }
                true
            } else false
        }
    }
    private val find = action("Cerca", "online_find") { toggleSearch() }
    private val services = action("Servizi", "online_settings", ::pickServices)
    private val other = action("Profili", "online_profiles", profilesMenu)
    private val collections = action("Raccolte", "online_collections") {
        hideKeyboard()
        if (canEdit()) library.show()
    }
    private val categories = action("Categorie", "online_categories") { chooseCategory(false) }
    private val library by lazy {
        UnifiedVideoCollections(activity, menu, ::query, ::openRule, ::homeOptions, ::invalidateCatalog,
            { chooseCategory(true) }, { includePersonal }, { canEdit() && profileId == profiles.active.value.id })
    }
    private val sort = action("Ordina", "online_sort") {
        hideKeyboard()
        if (canEdit()) menu.unifiedOrder(query(), ::applyOptions)
    }
    private val refine = action("Filtri", "online_filters", ::pickFilters)
    private val retry = action("Riprova", "online_retry") {
        if (!loading) {
            if (pages.unavailable.isNotEmpty()) catalog.requestRefresh(force = true)
            pages.sparse = 0
            fetch(replace = pages.incomplete)
        }
    }.apply { visibility = View.GONE }

    private val searchTools = LinearLayout(activity)
    private val searchRow = HorizontalScrollView(activity).apply {
        isHorizontalScrollBarEnabled = false
        visibility = View.GONE
        addView(searchTools)
    }
    private var searchJob: Job? = null
    private var binding = false
    private var focusResult = false
    private var voiceLauncher: androidx.activity.result.ActivityResultLauncher<android.content.Intent>? = null
    private var voiceVisit = -1L
    private val title = TvStyle.text(activity, "Video", if (mobile) 25f else 26f, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        ViewCompat.setAccessibilityHeading(this, true)
    }

    init {
        adapter.restore(restored)
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        listOf(find, services, other).forEach { header.addView(it, buttonParams()) }
        view.addView(header, LinearLayout.LayoutParams(-1, -2))
        view.addView(search, LinearLayout.LayoutParams(-1, -2))
        view.addView(searchRow, LinearLayout.LayoutParams(-1, -2))
        for (choice in Tab.entries) {
            val button = action(choice.label, "online_tab_" + choice.name) {
                if (choice != tab || rule != null || custom) {
                    if (rule != null) {
                        if (search.visibility != View.VISIBLE) syncSearch("", false)
                        rule = null
                        scoped = null
                        trail.clear()
                        expanded = false
                    }
                    val prior = query()
                    tab = choice
                    options = defaults()
                    if (choice.media != null && prior.group != null && prior.shelf == VideoShelf.ALL)
                        options = prior.changeType(kind).copy(kind = null, sources = null, order = options.order)
                    reload()
                } else grid.scrollToPosition(0)
            }
            buttons[choice] = button
            filters.addView(button, buttonParams())
        }
        filters.addView(collections, buttonParams())
        filters.addView(categories, buttonParams())
        view.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(filters)
        }, LinearLayout.LayoutParams(-1, -2))
        val info = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        info.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        info.addView(retry, buttonParams())
        info.addView(sort, buttonParams())
        info.addView(refine, buttonParams())
        view.addView(info, LinearLayout.LayoutParams(-1, -2))
        view.addView(message, LinearLayout.LayoutParams(-1, -2))
        view.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        if (restored?.getBoolean("online_editing", keyword.isNotBlank()) == true) {
            search.visibility = View.VISIBLE
            search.setText(keyword)
            search.setSelection(keyword.length)
        }
        scope.launch {
            repository.videoProgress.collect { if (active && !loading && pages.number > 0) showStatus() }
        }
        scope.launch {
            combine(settings.enabled, repository.videoSources, profiles.active, profiles.version) { _, _, _, _ -> Unit }
                .collect { refresh() }
        }
        scope.launch {
            combine(rakuten.version, repository.videoFavoritesVersion) { a, b -> a to b }
                .collect { refresh() }
        }
        scope.launch { catalog.updates.collect {
            if (active && snapshot != inputs()) refresh() else checkUpdates()
        } }
        scope.launch {
            catalog.indexing.collect {
                if (active && !loading && pages.number > 0) showStatus()
            }
        }
        view.post { if (!mobile && view.isShown && !view.hasFocus()) (buttons[tab]?.takeIf { it.isShown } ?: other).requestFocus() }
    }

    private fun buttonParams() = LinearLayout.LayoutParams(-2, activity.dp(if (mobile) 48 else 40)).apply {
        marginEnd = activity.dp(if (mobile) 1 else 5)
    }

    private fun action(text: String, id: String, run: () -> Unit) =
        CatalogPanelStyle.button(activity, mobile, text, run).apply {
            tag = id
            val pad = activity.dp(if (mobile) 8 else 15)
            setPadding(pad, 0, pad, 0)
        }

    private fun canEdit() = active && profileId == profiles.active.value.id && visitId == profiles.selection

    private fun applyOptions(updated: VideoQuery) {
        if (!canEdit()) return
        if (options.order != updated.order && rule == null && shortcut == null)
            VideoRules.rememberUnifiedOrder(profiles.prefs, tab.name, updated.order, keyword, personalOnly)
        // The picker receives a materialised query. The tab and source scope remain
        // live inputs so that changing services cannot pin us to the old list IDs.
        options = updated.copy(kind = updated.kind.takeIf { tab.media == null },
            sources = if (rule != null) options.sources else null, services = null,
            shelf = updated.shelf.takeIf { it == VideoShelf.ARRIVALS || it == VideoShelf.NEXT } ?: VideoShelf.ALL,
            text = "", documentaries = false, unified = false, offset = 0)
        reload()
    }

    private fun pickFilters() {
        if (!canEdit()) return
        hideKeyboard()
        menu.unifiedFilters(query(), ::filterGenres, repository, selectedServices(), catalog,
            typeLocked = tab.media != null, apply = ::applyOptions)
    }

    private fun chooseCategory(genres: Boolean) {
        if (!canEdit() || !includePersonal) return
        hideKeyboard()
        val visit = profiles.selection
        val current = query()
        val q = if (!genres && current.shelf == VideoShelf.ARRIVALS) current.inCollection(null) else current
        VideoCategoryPicker(activity, scope, CatalogPanelHost.get(activity), mobile, repository, q, genres,
            VideoCategoryOrder(activity, genres), ::invalidateCatalog) { next ->
            if (visit != profiles.selection || !canEdit()) return@VideoCategoryPicker
            val clean = if (!genres && next.group == null) next.copy(source = null) else next
            if (genres || clean.group == null) applyOptions(clean)
            else openRule(clean.copy(unified = false), clean.group, true)
        }.show()
    }

    private suspend fun filterGenres(): List<String> = coroutineScope {
        val services = selectedServices()
        val local = async {
            if (!includePersonal) emptyList() else optional {
                repository.videoCategories(query().copy(genre = null), genres = true)
            }.orEmpty().map { it.name }
        }
        val indexed = optional { catalog.genres(services, repository.videoMetadata) }.orEmpty()
        val category = VideoCategoryOrder(activity, genres = true)
        (local.await() + indexed).filterNot { category.hidden(it) }
            .distinctBy { it.lowercase() }.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    private fun controls() {
        val kids = profiles.active.value.kids
        title.text = rule ?: "Video"
        services.visibility = if (kids) View.GONE else View.VISIBLE
        categories.visibility = if (includePersonal) View.VISIBLE else View.GONE
        collections.visibility = if (hasPersonal || VideoRules.collections(profiles.prefs).isNotEmpty() ||
            !kids && selectedServices().isNotEmpty()) View.VISIBLE else View.GONE
        find.text = if (search.visibility == View.VISIBLE) "Chiudi" else "Cerca"
        val blocked = kids && !includePersonal
        listOf(find, filters, status, grid).forEach { it.visibility = if (blocked) View.GONE else View.VISIBLE }
        if (blocked) search.visibility = View.GONE
        fun tool(button: TextView, on: Boolean, label: String) {
            button.visibility = if (blocked) View.GONE else View.VISIBLE
            button.contentDescription = if (on) "${button.text}, $label" else button.text
            if (mobile) {
                button.isSelected = on
                button.background = MobileStyle.ripple(activity, on)
                button.setTextColor(if (on) TvStyle.accent else TvStyle.white)
            } else TvStyle.setButtonSelected(button, on)
        }
        adapter.showYear = options.filtersYear || options.order == VideoOrder.YEAR_ASC || options.order == VideoOrder.YEAR_DESC
        adapter.showDuration = options.order == VideoOrder.DURATION_ASC || options.order == VideoOrder.DURATION_DESC ||
            options.minMinutes != null || options.maxMinutes != null || options.unknownDuration
        tool(sort, options.order != VideoOrder.PLAYLIST, options.order.unifiedLabel())
        tool(refine, options.hasUnifiedFilters || options.group != null, options.unifiedSummary)
        val selected = selectedLabels()
        val filtered = filter != null
        adapter.filteredSource = if (filtered && !includePersonal) selected.singleOrNull() else null
        services.text = if (filtered && selected.isNotEmpty()) "Servizi (${selected.size})" else "Servizi"
        services.contentDescription = when {
            !filtered -> "Servizi, tutte le fonti"
            selected.isEmpty() -> "Servizi, nessuna fonte selezionata disponibile"
            else -> "Servizi, " + selected.joinToString()
        }
        if (mobile) {
            services.isSelected = filtered
            services.background = MobileStyle.ripple(activity, filtered)
            services.setTextColor(if (filtered) TvStyle.accent else TvStyle.white)
        } else TvStyle.setButtonSelected(services, filtered)
        for ((key, button) in buttons) {
            val selected = key == tab
            if (mobile) {
                button.isSelected = selected
                button.background = MobileStyle.ripple(activity, selected)
                button.setTextColor(if (selected) TvStyle.accent else TvStyle.white)
            } else TvStyle.setButtonSelected(button, selected)
        }
    }

    private fun pickServices() {
        if (profiles.active.value.kids || profiles.active.value.id != profileId) return
        hideKeyboard()
        val visit = profiles.selection
        val prefs = profiles.prefs
        val options = availableServices().associateTo(linkedMapOf()) { it.name to it.label }
        if (hasPersonal) options[PERSONAL] = "Le mie liste"
        fun current() = active && visit == profiles.selection && !profiles.active.value.kids
        val lists = repository.state.value.filter { it.id in repository.videoSources.value }.associate { it.id to it.name }
        menu.services(options, filter, lists = lists, manage = {
            if (current()) OnlineServices.show(activity, beforeOpen)
        }) { picked ->
            if (!current()) return@services
            val changed = picked != filter || rule != null || shortcut != null
            val fromRule = rule != null
            VideoRules.setServices(prefs, picked)
            selection = picked
            shortcut = null
            rule = null
            scoped = null
            expanded = false
            trail.clear()
            if (changed) {
                if (fromRule && search.visibility != View.VISIBLE) syncSearch("", false)
                val order = defaults().order
                this.options = if (fromRule) defaults() else this.options.copy(order = order, sources = null, source = null)
                if (selectedServices().isNotEmpty()) catalog.requestRefresh()
                onSelectionChanged?.invoke()
                reload()
            }
            if (!mobile) services.requestFocus()
        }
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
    }

    private fun toggleSearch() {
        if (search.visibility == View.VISIBLE) {
            hideKeyboard()
            search.visibility = View.GONE
            voiceVisit = -1L
            focusResult = false
            search.setText("")
            if (!mobile) find.requestFocus()
        } else {
            search.visibility = View.VISIBLE
            search.requestFocus()
            search.post {
                if (search.hasFocus()) activity.getSystemService(InputMethodManager::class.java)?.showSoftInput(search, 0)
            }
        }
        controls()
        searchActions()
        if (!loading && pages.number > 0) showStatus()
    }

    private fun syncSearch(value: String, visible: Boolean) {
        binding = true
        keyword = value.trim().take(300)
        search.setText(keyword)
        search.setSelection(search.length())
        search.visibility = if (visible) View.VISIBLE else View.GONE
        binding = false
    }

    private fun submitSearch() {
        hideKeyboard()
        if (keyword.isNotBlank()) VideoRules.remember(profiles.prefs, keyword)
        if (!mobile) {
            focusResult = loading
            if (!loading && adapter.itemCount > 0) grid.requestFocus()
            else if (!loading) searchTools.getChildAt(0)?.requestFocus()
        }
    }

    private fun speak() {
        hideKeyboard()
        try {
            val launcher = voiceLauncher ?: activity.activityResultRegistry.register("vod_voice_" + view.id + "_" + hashCode(),
                androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
                if (!canEdit() || !search.isShown || voiceVisit != profiles.selection ||
                    result.resultCode != android.app.Activity.RESULT_OK) return@register
                val value = result.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()?.trim()?.takeIf(String::isNotEmpty) ?: return@register
                search.setText(value.take(300))
                search.setSelection(search.length())
                submitSearch()
            }.also { voiceLauncher = it }
            voiceVisit = profiles.selection
            launcher.launch(android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Cerca un film, una serie o una persona"))
        } catch (_: android.content.ActivityNotFoundException) {
            menu.toast("Ricerca vocale non disponibile. Usa la tastiera.")
        } catch (_: SecurityException) {
            menu.toast("Ricerca vocale non autorizzata. Usa la tastiera.")
        }
    }

    private fun searchAction(text: String, tag: String, run: () -> Unit) {
        searchTools.addView(action(text, tag, run).apply {
            maxWidth = activity.dp(if (mobile) 245 else 380)
            if (tag == "video_recent_search") contentDescription = "Ricerca recente, $text"
        }, buttonParams())
    }

    private fun searchActions() {
        searchTools.removeAllViews()
        searchRow.scrollTo(0, 0)
        searchRow.visibility = search.visibility
        if (search.visibility != View.VISIBLE) return
        val q = query()
        if (expanded && trail.isNotEmpty()) {
            searchAction("Torna alla ricerca precedente", "video_search_return", ::restorePage)
        } else if (keyword.isNotEmpty() && (q.isScoped || rule != null || filter != null)) {
            searchAction("Cerca in tutti i video", "video_search_all") {
                rememberPage()
                expanded = true
                rule = "Tutti i video"
                scoped = null
                tab = Tab.ALL
                options = defaults()
                reload()
            }
        }
        val phrase = VideoPhrase.parse(q)
        if (phrase != null) searchAction("Usa come filtri", "video_phrase") {
            VideoRules.remember(profiles.prefs, q.text)
            openRule(phrase, q.text)
        }
        searchAction("Voce", "video_voice_search", ::speak)
        searchAction("Cast e regia", "video_cast_search") {
            hideKeyboard()
            menu.prompt("Cast e regia", "Nome della persona", keyword, "Cerca") { name ->
                if (canEdit()) openRule(q.copy(text = "", person = name, personId = null), name)
            }
        }
        if (keyword.isBlank()) {
            val recent = VideoRules.history(profiles.prefs)
            for (value in recent) searchAction(value, "video_recent_search") {
                search.setText(value)
                search.setSelection(search.length())
                submitSearch()
            }
            if (recent.isNotEmpty()) searchAction("Cancella cronologia", "video_clear_search_history") {
                VideoRules.clearHistory(profiles.prefs)
                searchActions()
                if (!mobile) search.requestFocus()
            }
        }
    }

    /** Suggestions never block the first results and use only the permitted local indexes. */
    private fun suggest() {
        if (keyword.length < 2 || !includePersonal || !search.isShown) return
        searchJob?.cancel()
        val q = query()
        val visit = profiles.selection
        fun valid() = canEdit() && visit == profiles.selection && query() == q && search.isShown
        searchJob = scope.launch {
            if (pages.titles.values.isEmpty()) for (sample in VideoPhrase.probes(q.text)) {
                val rows = optional { repository.videoSearchPreview(q.copy(text = sample, order = VideoOrder.PLAYLIST)) }
                val best = withContext(Dispatchers.Default) {
                    VideoPhrase.correction(q.text, rows?.rows.orEmpty().map { it.displayTitle })
                } ?: continue
                if (valid() && pages.titles.values.isEmpty()) searchAction("Intendevi $best?", "video_spelling_suggestion") {
                    search.setText(best)
                    submitSearch()
                }
                break
            }
            if (q.shelf == VideoShelf.ARRIVALS) return@launch
            val order = VideoCategoryOrder(activity)
            val options = optional { repository.videoCategories(q.withoutCategory().refine("")) }.orEmpty()
            val match = withContext(Dispatchers.Default) {
                val matches = VideoCategory.matching(q.text)
                options.filter { it.name != q.group && !order.hidden(it.name) }.let { groups ->
                    groups.firstOrNull { it.label.equals(q.text, true) } ?: groups.firstOrNull { matches(it) }
                }
            } ?: return@launch
            if (valid()) searchAction("Apri categoria ${match.label}", "video_category_suggestion") {
                openRule(q.copy(unified = false).refine("").inCategory(match), match.label)
            }
        }
    }

    private fun edit() {
        if (binding) return
        val text = search.text.toString().trim().take(300)
        if (text == keyword) return
        val entering = keyword.isBlank()
        keyword = text
        if (entering || text.isBlank()) options = options.copy(order = defaults().order)
        reload(debounce = text.isNotEmpty())
    }

    fun openSearch(text: String) {
        if (!canEdit()) return
        target = null
        tab = Tab.ALL
        shortcut = null
        keyword = text.trim().take(200)
        options = defaults()
        search.visibility = View.VISIBLE
        search.setText(keyword)
        search.setSelection(search.length())
        hideKeyboard()
        reload()
        if (!mobile) find.requestFocus()
    }

    private fun quickOptions(card: VideoEntry.Card) {
        if (!canEdit()) return
        if (options.hiddenOnly) return openTitle(card, false)
        if (card.online == null && card.personal.size == 1) return quickPersonal(card.personal.single())
        val choices = linkedMapOf<String, () -> Unit>("Dettagli" to { choose(card) })
        if (card.point != null) choices["Riprendi"] = { openTitle(card, true) }
        card.online?.let { item ->
            val saved = OnlineFavorites.contains(activity, item)
            choices[if (saved) "Rimuovi dai preferiti" else "Aggiungi ai preferiti"] = { saveFeatured(card) }
        }
        card.personal.forEachIndexed { index, item ->
            val name = repository.state.value.firstOrNull { it.id == item.source }?.name ?: "Le mie liste"
            choices["$name · ${item.quality.ifBlank { item.language }} · ${index + 1}".replace(" ·  · ", " · ")] =
                { quickPersonal(item) }
        }
        val visit = profiles.selection
        menu.choices(card.name, choices.keys.toList()) {
            if (canEdit() && visit == profiles.selection) choices.values.elementAt(it).invoke()
        }
    }

    private fun saveFeatured(card: VideoEntry.Card) {
        if (!canEdit() || options.hiddenOnly) return
        if (card.online != null) OnlineFavorites.toggle(activity, card.online)
        else savePersonal(card.personal.first())
    }

    private fun choose(entry: VideoEntry) {
        if (!canEdit()) return
        hideKeyboard()
        when (entry) {
            is VideoEntry.Card -> {
                val online = entry.online
                if (!custom || online == null) openTitle(entry, false)
                else {
                    val visit = profiles.selection
                    openJob?.cancel()
                    openJob = scope.launch {
                        val full = optional { catalog.hydrate(online) } ?: online
                        if (canEdit() && profiles.selection == visit)
                            openTitle(entry.copy(online = full), false)
                    }
                }
            }
            is VideoEntry.Carousel, is VideoEntry.Shelf, is VideoEntry.Shortcuts -> Unit
            is VideoEntry.Heading -> {
                entry.query?.let { return openRule(it, entry.title, true) }
                rememberPage()
                tab = Tab.entries.firstOrNull { it.name == entry.destination } ?: Tab.ALL
                shortcut = entry.source ?: shortcut
                options = defaults().copy(genre = entry.genre)
                reload()
                if (!mobile) buttons[tab]?.requestFocus()
            }
        }
    }

    private fun reload(debounce: Boolean = false, restore: Boolean = false) {
        pending = true
        if (!active) return
        if (profileId != profiles.active.value.id || visitId != profiles.selection) {
            menu.close()
            profileId = profiles.active.value.id
            visitId = profiles.selection
            voiceVisit = -1L
            trail.clear()
            scoped = null
            rule = null
            expanded = false
            selection = VideoRules.services(profiles.prefs)
            shortcut = null
            tab = Tab.ALL
            target = null
            syncSearch("", false)
            options = defaults()
            hideKeyboard()
        }
        controls()
        resetShelves()
        searchJob?.cancel()
        searchActions()
        snapshot = inputs()
        factsVersion = repository.videoMetadata.catalogVersion
        openJob?.cancel()
        request?.cancel()
        updateJob?.cancel()
        if (!restore) target = null
        scrollToStart = target == null
        positionsVersion = history.version.value
        savedVersion = profiles.version.value
        buttons[tab]?.post {
            val current = buttons[tab] ?: return@post
            current.requestRectangleOnScreen(android.graphics.Rect(0, 0, current.width, current.height), true)
        }
        pending = false
        previewJob?.cancel()
        previewSnapshot = null
        discoveryJob?.cancel()
        docsJob?.cancel()
        featuredKey = null
        highlightJob?.cancel()
        midnightJob?.cancel()
        highlights = emptyList()
        if (!restore) adapter.resetCarousel()
        docsLoaded = false
        documentaries = emptyList()
        genres = emptyList()
        metadata = emptyMap()
        previews = emptyMap()
        pages = Pages()
        shown = emptyList()
        added = emptyList()
        recentLoaded = false
        // A tab or query starts a new list. Clear it synchronously so a pending diff
        // cannot carry the previous viewport or its focused poster into this one.
        grid.stopScroll()
        adapter.submitList(null)
        loading = false
        indexedVersion = catalog.updates.value
        retry.visibility = View.GONE
        partial = null
        if (profiles.active.value.kids && !includePersonal) {
            message.visibility = View.VISIBLE
            message.text = "Nessuna categoria disponibile. Seleziona Profili per cambiare profilo."
            return
        }
        fetch(debounce = debounce)
        if (home) {
            refreshPreviews(loadRecent = true)
            scheduleNewDay()
        }
    }

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private var rowsPrepared = false
    private var homeRows = UnifiedHomeRows()
    private val shelfJobs = mutableMapOf<String, Job>()
    private val shelfItems = mutableMapOf<String, List<VideoEntry.Card>>()
    private val staleShelves = mutableSetOf<String>()
    private var initialJob: Job? = null
    private var suggestionsJob: Job? = null

    private val shelfReaders = kotlinx.coroutines.sync.Semaphore(2)
    private fun homeLists() = allowedLists()

    private fun homePlan(groups: List<VideoCategory> = emptyList(), picks: VideoShelfRow? = null): UnifiedHomeRows {
        val prefs = profiles.prefs
        val order = VideoCategoryOrder(activity)
        return unifiedHomeRows(homeLists(), selectedServices(), VideoRules.collections(prefs),
            VideoRules.layout(prefs), VideoRules.hidden(prefs), groups,
            groups.filter { order.pinned(it.name) }.mapTo(mutableSetOf()) { it.name }, picks)
    }

    fun homeOptions() = homeRows.takeIf { it.labels.isNotEmpty() }?.options() ?: homePlan().options()

    private fun pauseShelves() {
        initialJob?.cancel()
        suggestionsJob?.cancel()
        shelfJobs.values.forEach { it.cancel() }
        shelfJobs.clear()
    }

    private fun resetShelves() {
        pauseShelves()
        homeRows = UnifiedHomeRows()
        rowsPrepared = false
        shelfItems.clear()
        staleShelves.clear()
    }

    private fun previewInputs() = listOf(profiles.active.value, profiles.selection, profiles.version.value, history.version.value,
        rakuten.version.value, repository.videoFavoritesVersion.value, homeLists(), selectedServices())

    private fun currentHome(visit: Long) = active && home && canEdit() && profiles.selection == visit

    private fun featured(card: VideoEntry.Card, extra: TmdbMetadata? = metadata[card.online]): VideoEntry.Featured {
        val saved = card.online?.let { OnlineFavorites.contains(activity, it) }
            ?: card.personal.any { it.savePresentation(false).active }
        return VideoEntry.Featured(card, saved, extra)
    }

    init {
        // Never start a lookup on focus. Resolve the visible edition locally and reuse cached data.
        adapter.focusPreview = preview@ { card ->
            val visit = profiles.selection
            if (!currentHome(visit)) return@preview null
            val remote = card.online
            val local = card.personal.firstOrNull()
            val detailed = when {
                remote != null || local == null || local.detailsLoaded -> card
                else -> optional { repository.videoDetails(local) }?.let {
                    card.copy(personal = listOf(it) + card.personal.drop(1))
                } ?: card
            }
            val extra = if (!repository.videoMetadata.enabled) null else optional {
                when {
                    remote != null -> metadata[remote] ?: repository.videoMetadata.cached(remote)
                    local != null -> repository.videoLookup(local)?.let { repository.videoMetadata.cached(it) }
                    else -> null
                }
            }
            if (currentHome(visit)) featured(detailed, extra) else null
        }
    }

    /** During a long initial import only show rows already authorised by the repository. */
    private fun showInitial(visit: Long, lists: Set<String>) {
        if (lists.isEmpty() || pages.number > 0) return
        initialJob?.cancel()
        initialJob = scope.launch {
            val query = VideoQuery(sources = lists, details = false)
            repository.initialVideoVersion.collect {
                if (!currentHome(visit) || pages.number > 0) return@collect
                val initial = repository.initialVideos(query)?.rows.orEmpty().toMutableList()
                fun publish() {
                    if (initial.isEmpty() || !currentHome(visit) || pages.number > 0) return
                    shelfItems["all"] = initial.take(16).map { VideoEntry.Card(personal = listOf(it)) }
                    display()
                }
                publish()
                for (source in repository.readyVideoSources(query)) {
                    if (initial.size >= 16) break
                    initial += optional { repository.videoPreview(query.copy(source = source.id)) }?.rows.orEmpty()
                    publish()
                }
            }
        }
    }

    /** History and favourites can change while a player covers the catalogue. Refresh them locally. */
    private fun refreshPreviews(loadRecent: Boolean = false) {
        if (!home || !canEdit()) return
        val now = previewInputs()
        if (!loadRecent && now == previewSnapshot) return
        previewSnapshot = now
        val visit = profiles.selection
        val lists = homeLists()
        val services = selectedServices()
        val base = VideoQuery(sources = lists, details = false)
        val prefs = profiles.prefs
        val localOnly = services.isEmpty()
        if (homeRows.labels.isEmpty()) homeRows = homePlan()
        pauseShelves()
        showInitial(visit, lists)
        previewJob?.cancel()
        previewJob = scope.launch {
            val remote = if (services.isNotEmpty() && (loadRecent || !recentLoaded)) async {
                optional { catalog.collection(services, VodCollection.RECENT, "", 1) }?.items.orEmpty()
            } else null
            val saved = async(Dispatchers.Default) {
                if (services.isEmpty()) emptyList() else optional { OnlineFavorites.list(activity, services) }.orEmpty()
            }
            val points = async {
                if (OnlineSource.RAKUTEN in services) optional { rakuten.recent(18) }.orEmpty() else emptyList()
            }
            suspend fun local(tab: Tab?, shelf: VideoShelf): List<VideoItem> {
                if (lists.isEmpty()) return emptyList()
                val section = tab?.name
                val order = if (section == null) VideoOrder.PLAYLIST else VideoRules.unifiedOrder(prefs, section, localOnly)
                val q = base.copy(shelf = shelf, order = order, details = shelf != VideoShelf.ADDED,
                    collapseSeries = shelf != VideoShelf.CONTINUE && shelf != VideoShelf.NEXT)
                return optional { repository.cachedVideos(q, true) ?: repository.videoPreview(q) }?.rows.orEmpty()
            }
            val localContinue = local(Tab.CONTINUE, VideoShelf.CONTINUE)
            val localSaved = local(Tab.SAVED, VideoShelf.SAVED)
            val localAdded = local(Tab.RECENT, VideoShelf.ADDED)
            val next = local(null, VideoShelf.NEXT)
            val watching = resumed(points.await(), localContinue)
            val favorites = mixSources(saved.await().take(16), localSaved).take(16)
            ensureActive()
            if (!currentHome(visit)) return@launch
            if (!loadRecent) refreshPersonalCards()
            shelfItems["next"] = next.map { VideoEntry.Card(personal = listOf(it)) }
            fun publish() {
                previews = previews + mapOf(Tab.CONTINUE to watching, Tab.RECENT to mixSources(added, localAdded),
                    Tab.SAVED to favorites)
                display()
            }
            publish()
            if (remote != null) {
                val result = remote.await()
                ensureActive()
                if (!currentHome(visit)) return@launch
                recentLoaded = true
                added = result
                publish()
            }
            if (!loadRecent && pages.number > 0) prepareRows()
        }
    }

    private fun resumed(points: List<Pair<OnlineTitle, RakutenProgress.Entry>>, local: List<VideoItem>) =
        buildList {
            repeat(maxOf(points.size, local.size)) { i ->
                points.getOrNull(i)?.let { (title, point) -> add(VideoEntry.Card(online = title, point = point)) }
                local.getOrNull(i)?.let { add(VideoEntry.Card(personal = listOf(it))) }
            }
        }

    /** Use existing matches across the local index. Browsing never requests new TMDB details. */
    private suspend fun cachedTitles(services: Set<OnlineSource>): Map<OnlineTitle, TmdbMetadata> = withContext(Dispatchers.IO) {
        if (services.isEmpty() || !repository.videoMetadata.enabled) return@withContext emptyMap()
        val known = optional { catalog.matchedTitles(repository.videoMetadata, services) }.orEmpty()
        val results = linkedMapOf<OnlineTitle, TmdbMetadata>()
        for (title in known.takeLast(64)) {
            ensureActive()
            val info = optional { repository.videoMetadata.cached(title) } ?: continue
            results[title] = info
        }
        results
    }

    private fun discovery() {
        if (!home || !canEdit() || pages.number == 0) return
        initialJob?.cancel()
        val services = selectedServices()
        val lists = homeLists()
        val visit = profiles.selection
        val base = VideoQuery(sources = lists, details = false)
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            val order = VideoCategoryOrder(activity, genres = true)
            val prefs = profiles.prefs
            val samples = listOf(Tab.MOVIE, Tab.TV).associateWith { category ->
                val entries = if (services.isEmpty()) emptyList() else
                    optional { catalog.preview(services, requireNotNull(category.media)) }.orEmpty()
                val local = if (lists.isEmpty()) emptyList() else optional {
                    val q = base.copy(kind = if (category == Tab.MOVIE) VodKind.MOVIE else VodKind.EPISODE,
                        order = VideoRules.unifiedOrder(prefs, category.name, services.isEmpty()))
                    repository.cachedVideos(q, true) ?: repository.videoPreview(q)
                }?.rows.orEmpty()
                mixSources(entries, local).take(16)
            }
            if (lists.isNotEmpty()) {
                val page = optional { repository.cachedVideos(base, true) ?: repository.videoPreview(base) }
                if (!currentHome(visit)) return@launch
                shelfItems["all"] = page?.rows.orEmpty().map { VideoEntry.Card(personal = listOf(it)) }
            }
            ensureActive()
            if (!currentHome(visit)) return@launch
            previews = previews + samples
            display()
            prepareRows()
            val cached = cachedTitles(services)
            val personal = if (lists.isEmpty()) emptyList() else optional {
                repository.videoCategories(base, genres = true)
            }.orEmpty()
            val indexed = if (services.isEmpty()) emptyList() else optional { catalog.genres(services) }.orEmpty()
            val links = order.sorted(personal).map { VideoEntry.Heading(it.label, genre = it.name) } +
                indexed.map { VideoEntry.Heading(it, genre = it) } +
                cached.values.flatMap { it.genres }.map { VideoEntry.Heading(it, genre = it) }
            ensureActive()
            if (!currentHome(visit)) return@launch
            metadata = cached
            genres = links.filter { !it.genre.isNullOrBlank() && !order.hidden(it.genre) }
                .distinctBy { it.genre?.lowercase() }.take(18)
            display()
            selectHighlights()
        }
    }

    /** Load discovery signals once per visit or history change, never for a carousel turn. */
    private fun prepareRows() {
        val visit = profiles.selection
        val lists = homeLists()
        val base = VideoQuery(sources = lists, details = false)
        suggestionsJob?.cancel()
        suggestionsJob = scope.launch {
            previewJob?.join()
            if (!currentHome(visit)) return@launch
            val order = VideoCategoryOrder(activity)
            val genres = VideoCategoryOrder(activity, genres = true)
            val available = if (lists.isEmpty()) emptyList() else optional { repository.videoCategories(base) }.orEmpty()
            val groups = withContext(Dispatchers.Default) {
                order.sorted(available).filterNot { it.name == VIDEO_ARRIVALS_GROUP || order.hidden(it.name) }.take(6)
            }
            val picks = if (lists.isEmpty() || "picks" in homeRows.hidden) null else {
                fun sample(key: String, cards: List<VideoEntry.Card>) = VideoShelfRow(key, key, base,
                    VideoPage(cards.flatMap { it.personal }, 0, false))
                val pages = listOf(sample("continue", previews[Tab.CONTINUE].orEmpty()),
                    sample("saved", previews[Tab.SAVED].orEmpty()), sample("next", shelfItems["next"].orEmpty()))
                val current = videoSeeds(pages)
                val seeds = if (current.isEmpty() && withContext(Dispatchers.IO) {
                    history.cachedPositions()?.values?.any { it.completed && !it.hidden } == true
                }) videoSeeds(pages, optional {
                    repository.videoPreview(base.copy(watchState = VideoWatchState.WATCHED,
                        order = VideoOrder.LAST_WATCHED, collapseSeries = false, details = true))
                }?.rows.orEmpty()) else current
                val details = seeds.map { if (it.detailsLoaded) it else optional { repository.videoDetails(it) } ?: it }
                videoPicks(base, details, groups, order.priority(), genres.priority(), genres::hidden)
            }
            if (!currentHome(visit)) return@launch
            val next = homePlan(groups, picks)
            for ((key, query) in homeRows.queries) {
                if (key == "next" || key == "all") continue
                if (next.queries[key] != query) {
                    shelfItems.remove(key)
                    shelfJobs.remove(key)?.cancel()
                } else if (shelfItems[key]?.isEmpty() == true) shelfItems.remove(key)
                else staleShelves.add(key)
            }
            homeRows = next
            rowsPrepared = true
            display()
            // Attached headings don't necessarily detach after a history update.
            for (i in 0 until grid.childCount) {
                val pos = grid.getChildAdapterPosition(grid.getChildAt(i))
                (adapter.currentList.getOrNull(pos) as? VideoEntry.Heading)?.let(::requestDocumentaries)
            }
        }
    }

    private val zone = ZoneId.of("Europe/Rome")

    private fun scheduleNewDay() {
        midnightJob?.cancel()
        midnightJob = scope.launch {
            while (isActive && home && canEdit()) {
                val next = LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                delay((next - System.currentTimeMillis()).coerceAtLeast(1_000L))
                if (home && canEdit()) selectHighlights()
            }
        }
    }

    /** Rebind progress and all three save flags without a fresh detail query per cover. */
    private fun refreshPersonalCards() {
        fun update(cards: List<VideoEntry.Card>): List<VideoEntry.Card> {
            val items = cards.flatMap { it.personal }
            if (items.isEmpty()) return cards
            val updated = repository.videoPositions(VideoPage(items, items.size)).rows.iterator()
            return cards.map { card ->
                if (card.personal.isEmpty()) card else card.copy(personal = card.personal.map { updated.next() })
            }
        }
        highlights = update(highlights)
        documentaries = update(documentaries)
        previews = previews.mapValues { update(it.value) }
        shelfItems.entries.forEach { it.setValue(update(it.value)) }
    }

    /** Keep the first render independent from ranking, especially during the initial index build. */
    private fun selectHighlights() {
        highlightJob?.cancel()
        highlightJob = scope.launch {
            previewJob?.join()
            if (indexing()) delay(450)
            if (!home || !canEdit()) return@launch
            val day = LocalDate.now(zone).toEpochDay()
            val prefs = profiles.prefs
            val last = prefs.getLong("highlights.day", -1)
            val previous = when (last) {
                day -> prefs.getStringSet("highlights.previous", null).orEmpty()
                day - 1 -> prefs.getStringSet("highlights.today", null).orEmpty()
                else -> emptySet()
            }
            val visit = profiles.selection
            val services = selectedServices()
            val lists = homeLists()
            val signals = previews[Tab.CONTINUE].orEmpty() + previews[Tab.SAVED].orEmpty()
            val picks = optional {
                videoHighlights(catalog, repository, services, lists.isNotEmpty(), profileId, day,
                    signals, previews[Tab.RECENT].orEmpty(), metadata, previous, lists)
            } ?: return@launch
            val extras = mutableMapOf<OnlineTitle, TmdbMetadata>()
            if (repository.videoMetadata.enabled) for (card in picks) {
                val title = card.online ?: continue
                val info = metadata[title] ?: optional { repository.videoMetadata.cached(title) }
                if (info != null) extras[title] = info
            }
            ensureActive()
            if (!home || !canEdit() || visit != profiles.selection || services != selectedServices() || lists != homeLists()) return@launch
            if (picks.isNotEmpty()) {
                prefs.edit().putLong("highlights.day", day)
                    .putStringSet("highlights.previous", previous)
                    .putStringSet("highlights.today", picks.mapTo(mutableSetOf()) { it.key }).apply()
            }
            metadata = metadata + extras
            highlights = picks
            display()
        }
    }

    /** Read no more than one local preview. Only mixed rules need a merge with indexed editions. */
    private suspend fun rulePreview(q: VideoQuery): List<VideoEntry.Card> {
        val services = if (!q.unified) emptySet() else selectedServices().filterTo(linkedSetOf()) {
            q.services?.contains(it.name) != false
        }
        val local = if (q.sources?.isEmpty() == true) null else optional {
            repository.cachedVideos(q, true) ?: repository.videoPreview(q)
        }
        if (services.isEmpty()) return local?.rows.orEmpty().map { VideoEntry.Card(personal = listOf(it)) }
        val collection = when {
            q.documentaries -> VodCollection.DOCUMENTARIES
            q.shelf == VideoShelf.ADDED -> VodCollection.RECENT
            else -> null
        }
        val saved = if (q.usesFavorites) withContext(Dispatchers.IO) { OnlineFavorites.list(activity, services) } else null
        val progress = if (q.usesHistory && OnlineSource.RAKUTEN in services) rakuten.recent(200) else emptyList()
        val remote = optional { catalog.ordered(services, q, collection, repository.videoMetadata, saved, progress) }.orEmpty()
        val cursor = OrderedVideoPages(q.order, remote, if (local == null) null else { _, _ ->
            local.copy(total = local.rows.size)
        })
        val result = UnifiedTitles()
        cursor.next(16).cards.forEach { result.add(it) }
        return result.rows(continuing = q.shelf == VideoShelf.CONTINUE)
    }

    /** The grid requests a row only when its heading attaches. Recycled rows cannot leak a prior visit. */
    private fun requestDocumentaries(heading: VideoEntry.Heading) {
        if (!home || !canEdit()) return
        val visit = profiles.selection
        val key = heading.rowKey
        if (key != null && key !in homeRows.visible) return
        if (key != null && heading.query != null) {
            val query = heading.query
            if (homeRows.queries[key] != query || key == "all" || key == "next" ||
                key in shelfItems && key !in staleShelves || shelfJobs[key]?.isActive == true) return
            shelfJobs[key] = scope.launch {
                delay(120)
                // The TV viewport can attach several empty headings in one pass.
                shelfReaders.acquire()
                val cards = try {
                    if (!currentHome(visit) || homeRows.queries[key] != query) return@launch
                    optional { rulePreview(query) }.orEmpty()
                } finally {
                    shelfReaders.release()
                }
                ensureActive()
                if (!currentHome(visit) || homeRows.queries[key] != query) return@launch
                shelfItems[key] = cards
                staleShelves.remove(key)
                display()
            }
            return
        }
        if (heading.destination != Tab.DOCS.name || docsLoaded || docsJob?.isActive == true) return
        docsJob = scope.launch {
            delay(220)
            val lists = homeLists()
            val local = if (lists.isEmpty()) emptyList() else optional {
                repository.videoPreview(VideoQuery(sources = lists, documentaries = true, details = false))
            }?.rows.orEmpty()
            val services = selectedServices()
            val remote = if (services.isEmpty()) emptyList() else optional {
                catalog.collection(services, VodCollection.DOCUMENTARIES, "", 1)
            }?.items.orEmpty()
            ensureActive()
            if (!currentHome(visit)) return@launch
            docsLoaded = true
            documentaries = mixSources(remote, local)
            display()
        }
    }

    private fun homeContent(current: UnifiedTitles): MutableList<VideoEntry> {
        val result = mutableListOf<VideoEntry>()
        if (!canEdit()) return result
        val merged = UnifiedTitles()
        val first = current.values.take(pages.firstBatch.takeIf { it > 0 } ?: current.values.size)
            .map { merged.add(it) }.distinct()
        val rows = previews.mapValues { (section, cards) ->
            // Saved and Continue keep their own editions below. Don't materialize every bookmark in the home diff.
            val sample = if (section == Tab.SAVED || section == Tab.CONTINUE) cards.take(16) else cards
            sample.map { merged.addPreview(it, current) }.distinct()
        }
        val docs = documentaries.map { merged.addPreview(it, current) }.distinct()
        if (merged.values.isEmpty()) shelfItems["all"].orEmpty().forEach { merged.add(it) }
        if (merged.values.isEmpty()) return result
        val candidates = merged.rows(first).ifEmpty { merged.values.toList() }
        val proposals = highlights.ifEmpty {
            val feature = featuredKey?.let { merged[it] }
                ?: candidates.firstOrNull { !it.online?.backdropPath.isNullOrBlank() }
                ?: candidates.firstOrNull { !it.online?.posterPath.isNullOrBlank() }
                ?: candidates.first()
            if (!loading || grid.hasFocus()) featuredKey = feature.key
            listOf(feature)
        }
        result += VideoEntry.Carousel(proposals.map { featured(it) })

        val seen = hashSetOf<String>()
        val lists = homeLists()
        val providers = selectedServices()
        fun shelf(key: String, cards: List<VideoEntry.Card>, target: Tab? = null,
                  query: VideoQuery? = null, title: String = homeRows.labels.getValue(key), pending: Boolean = false) {
            val items = previewCards(key, cards, seen)
            if (items.isEmpty() && !pending && cards.isEmpty()) return
            if (items.isEmpty() && query == null && target == null) return
            result += VideoEntry.Heading(title, target?.name, query = query, rowKey = key)
            if (items.isNotEmpty()) {
                val wide = target == Tab.CONTINUE || query?.shelf in listOf(VideoShelf.NEXT, VideoShelf.CONTINUE)
                result += VideoEntry.Shelf(target?.name ?: key,
                    if (wide) items.map { it.copy(continuing = true) } else items, wide)
            }
        }
        for (key in homeRows.visible) {
            val label = homeRows.labels.getValue(key)
            val q = homeRows.queries[key]
            when {
                q != null && !(key == "picks" && shelfItems[key]?.isEmpty() == true) -> {
                    val pending = key !in shelfItems && key != "next" && key != "all"
                    shelf(key, shelfItems[key].orEmpty(), query = q, pending = pending)
                }
                // Do not merge a resume point into a different edition of the same title.
                key == "continue" -> shelf(key, previews[Tab.CONTINUE].orEmpty(), Tab.CONTINUE)
                key == "saved" -> shelf(key, previews[Tab.SAVED].orEmpty(), Tab.SAVED)
                key == "recent" -> shelf(key, merged.rows(rows[Tab.RECENT].orEmpty()), Tab.RECENT)
                key == "docs" -> shelf(key, merged.rows(docs), Tab.DOCS, pending = !docsLoaded)
                key == "picks" -> {
                    val signals = previews[Tab.CONTINUE].orEmpty().take(8) + previews[Tab.SAVED].orEmpty().take(8)
                    val suggested = first + rows[Tab.MOVIE].orEmpty() + rows[Tab.TV].orEmpty() +
                        metadata.keys.map { merged.addPreview(VideoEntry.Card(online = it), current) }
                    val picks = unifiedVideoPicks(merged.rows(suggested.distinct()), signals, metadata)
                    if (picks.isNotEmpty()) shelf(key, picks, title = "Per te")
                    else if (candidates.map { it.type }.distinct().size > 1 ||
                        candidates.any { it.online != null } && candidates.any { it.personal.isNotEmpty() }) {
                        shelf(key, candidates.take(8), title = "Da scoprire")
                    }
                }
                key == "movies" || key == "series" -> {
                    val category = if (key == "movies") Tab.MOVIE else Tab.TV
                    val matches = (rows[category].orEmpty() + first.filter { merged[it]?.type == category.media }).distinct()
                    shelf(key, merged.rows(matches), category)
                }
                key == "services" -> {
                    val choices = buildList {
                        if (lists.isNotEmpty()) add(VideoEntry.Heading("Le mie liste", source = PERSONAL))
                        providers.forEach { add(VideoEntry.Heading(it.label, source = it.name)) }
                    }
                    if (choices.isNotEmpty()) result += VideoEntry.Shortcuts(label, choices)
                }
                key == "browse" -> {
                    val links = homeRows.groups.map { group ->
                        VideoEntry.Heading(group.label, query = VideoQuery(sources = lists, details = false).inCategory(group),
                            rowKey = "group:" + group.name)
                    }
                    if (links.isNotEmpty()) result += VideoEntry.Shortcuts(label, links)
                }
                key == "genres" && genres.isNotEmpty() -> result += VideoEntry.Shortcuts(label, genres)
            }
        }
        // Deep scrolling appends existing cards directly, without rebuilding all title matches.
        var heading = false
        for (card in current.values) {
            if (card.key in seen) continue
            if (!heading) {
                result += VideoEntry.Heading("Altri titoli")
                heading = true
            }
            result += merged[card.key] ?: card
        }
        return result
    }

    private fun anchor(): Anchor? {
        val focus = grid.focusedChild?.takeIf { !mobile && !grid.isInTouchMode }
        val position = focus?.let(grid::getChildAdapterPosition) ?: manager.findFirstVisibleItemPosition()
        val entry = adapter.currentList.getOrNull(position) ?: return null
        val child = manager.findViewByPosition(position) ?: return null
        return Anchor(position, entry.key, manager.getDecoratedTop(child) - grid.paddingTop,
            focus != null, focus?.findFocus()?.tag as? String)
    }

    /** Coalesce scroll, focus and layout callbacks. A short or empty page needs no user gesture. */
    private fun queueViewportCheck() {
        if (checkPosted || !active) return
        checkPosted = true
        grid.postOnAnimation {
            checkPosted = false
            if (!active || loading || !grid.isShown || !pages.more || pages.sparse >= MAX_SPARSE) return@postOnAnimation
            val count = adapter.itemCount
            // Until the async diff commits, the old last row can trigger another page.
            // display() checks the viewport again when the new list is applied.
            if (count != shown.size) return@postOnAnimation
            val focused = grid.focusedChild?.let(grid::getChildAdapterPosition) ?: RecyclerView.NO_POSITION
            val last = maxOf(manager.findLastVisibleItemPosition(), focused)
            if (count == 0 || target != null || last >= 0 && count - 1 - last <= 2 * manager.spanCount) fetch()
        }
    }

    private fun display() {
        val current = partial ?: pages.titles
        val content = if (home) homeContent(current) else if (tab == Tab.CONTINUE || options.shelf == VideoShelf.NEXT)
            current.rows(continuing = true) else current.values.toList()
        if (content.any { it is VideoEntry.Card || it is VideoEntry.Carousel }) message.visibility = View.GONE
        if ((!grid.isInTouchMode && grid.hasFocus()) || pages.number > 1) scrollToStart = false
        shown = content
        adapter.submitList(content) {
            if (!active || shown !== content) return@submitList
            if (focusResult && !mobile && content.isNotEmpty() && !loading) {
                focusResult = false
                grid.post { if (canEdit() && search.hasFocus()) grid.requestFocus() }
            }
            val saved = target
            if (saved != null && !home && content.isEmpty() && !loading && pages.number > 0 && !pages.more && !indexing()) {
                target = null
                if (saved.focused && !mobile && !view.hasFocus()) buttons[tab]?.requestFocus()
            }
            if (saved != null && content.isNotEmpty() && !loading && pages.number > 0) {
                val match = content.indexOfFirst { it.key == saved.key }
                // A lazy row can arrive after the initial cards. Scroll its heading into the
                // viewport first so the adapter requests its children before restoring focus.
                val shelf = saved.key?.takeIf { it.startsWith("shelf/") }?.substringAfter('/')
                val heading = if (match < 0 && home && shelf != null)
                    content.indexOfFirst { it is VideoEntry.Heading && it.rowKey == shelf } else -1
                if (heading >= 0 && shelf !in shelfItems && shelf in homeRows.queries) {
                    manager.scrollToPositionWithOffset(heading, 0)
                    requestDocumentaries(content[heading] as VideoEntry.Heading)
                    return@submitList
                }
                if (match < 0 && home && !rowsPrepared && includePersonal && !pages.localUnavailable) return@submitList
                if (match >= 0 || saved.index < content.size || !pages.more && !indexing()) {
                    target = null
                    val position = if (match >= 0) match else saved.index.coerceIn(content.indices)
                    manager.scrollToPositionWithOffset(position, saved.top)
                    if (saved.focused && !mobile) grid.doOnNextLayout {
                        if (active && adapter.currentList.getOrNull(position)?.key == content[position].key &&
                            (grid.hasFocus() || !view.hasFocus() || buttons.values.any { it.hasFocus() } || find.hasFocus())) {
                            val row = manager.findViewByPosition(position) ?: return@doOnNextLayout
                            val child = saved.control?.let { row.findViewWithTag<View>(it) }
                            if (child?.isShown != true || !child.requestFocus()) row.requestFocus()
                        }
                    }
                }
            } else if (scrollToStart && content.isNotEmpty() && (grid.isInTouchMode || !grid.hasFocus())) {
                manager.scrollToPositionWithOffset(0, 0)
            }
            queueViewportCheck()
        }
    }

    private fun availableServices(): Set<OnlineSource> = if (profiles.active.value.kids) emptySet()
        else OnlineSource.entries.filterTo(linkedSetOf(), settings::active)

    private fun selectedServices(): Set<OnlineSource> {
        val keys = filter ?: return availableServices()
        return availableServices().filterTo(linkedSetOf()) { it.name in keys }
    }

    private fun selectedLabels() = buildList {
        selectedServices().forEach { add(it.label) }
        if (includePersonal) {
            val ids = scopedLists()
            if (ids == null || profiles.active.value.kids) add("Le mie liste")
            else repository.state.value.filter { it.id in ids && it.id in repository.videoSources.value }.forEach { add(it.name) }
        }
    }

    private fun indexing() = tab != Tab.SAVED && tab != Tab.CONTINUE &&
        selectedServices().any { it in catalog.indexing.value }

    /** Replace a changed index only once a coherent list is ready. Never clear a live viewport. */
    private fun checkUpdates() {
        if (!active || loading || updateJob?.isActive == true || indexedVersion == catalog.updates.value ||
            selectedServices().isEmpty() || tab == Tab.SAVED || tab == Tab.CONTINUE || profiles.active.value.kids) return
        updateJob = scope.launch {
            delay(450)
            if (active && !loading && grid.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                indexedVersion != catalog.updates.value) fetch(replace = true)
        }
    }

    private fun fetch(debounce: Boolean = false, replace: Boolean = false) {
        if (loading || !canEdit()) return
        loading = true
        val version = catalog.updates.value
        val initial = pages.number == 0
        request = scope.launch {
            if (initial) {
                message.visibility = View.GONE
                status.text = if (keyword.isNotBlank()) "Cerco in Video…" else "Caricamento…"
            }
            if (debounce) delay(if (keyword.length < 3) 280 else 160)
            val data = if (replace) Pages() else pages
            val through = if (replace) pages.number else data.number + 1
            do {
                if (data.sparse > 0) delay(80L * data.sparse)
                readPage(data)
                ensureActive()
                // Recreate the viewport without submitting a succession of incomplete layouts.
                val enough = data.sparse == 0 && data.number >= through && (target?.index ?: -1) < data.titles.values.size
                if (enough || !data.more || data.sparse >= MAX_SPARSE) break
                yield()
            } while (true)
            if (initial || replace) indexedVersion = version
            if (replace) {
                if (grid.hasFocus() || manager.findFirstVisibleItemPosition() > 0) {
                    if (!custom) data.titles.keepOrderOf(pages.titles)
                    target = target ?: anchor()
                }
                pages = data
            }
            loading = false
            showStatus()
            display()
            if (initial && keyword.isNotBlank()) suggest()
            if (home && (initial || replace)) {
                if (replace) {
                    refreshPreviews(loadRecent = true)
                    docsJob?.cancel()
                    docsLoaded = false
                    if (documentaries.isNotEmpty() || visibleDocs()) {
                        requestDocumentaries(VideoEntry.Heading(Tab.DOCS.label, Tab.DOCS.name))
                    }
                }
                discovery()
            }
            checkUpdates()
        }
    }

    private fun visibleDocs() = (0 until grid.childCount).any { i ->
        val index = grid.getChildAdapterPosition(grid.getChildAt(i))
        (adapter.currentList.getOrNull(index) as? VideoEntry.Heading)?.destination == Tab.DOCS.name
    }

    private suspend fun readPage(data: Pages) = coroutineScope {
        val number = data.number + 1
        val services = selectedServices()
        val text = keyword
        val selected = tab
        if (custom) return@coroutineScope readOrdered(data, services)
        val readLocal = includePersonal && (number == 1 || data.moreLocal)
        val remoteEnabled = services.isNotEmpty() && (number == 1 || data.moreRemote)
        val words = VodTitleMatcher.fold(text).split(' ').filter(String::isNotEmpty)
        fun accepts(item: OnlineTitle) = words.all { it in VodTitleMatcher.fold(item.title) }
        val local = async {
            if (!readLocal) return@async VideoPage(emptyList(), 0)
            optional { repository.videos(query().copy(offset = (number - 1) * SIZE, limit = SIZE)) }
        }
        var locals = emptyList<VideoItem>()
        var available = emptyList<OnlineTitle>()
        var progressJob: Job? = null
        fun showAvailable() {
            if (pages.number > 0 || number > 1 || target != null || progressJob?.isActive == true || (locals.isEmpty() && available.isEmpty())) return
            // Coalesce fast responses. A slow service must not hold up the others.
            progressJob = launch {
                delay(200)
                partial = UnifiedTitles().also { snapshot ->
                    mixSources(available, locals).forEach { snapshot.add(it) }
                }
                display()
            }
        }
        fun showResults(update: OnlinePage) {
            if (update.items.size > available.size) {
                available = update.items
                showAvailable()
            }
        }
        val remote = async {
            when {
                !remoteEnabled || selected == Tab.CONTINUE -> OnlinePage(emptyList(), false, emptySet())
                selected == Tab.SAVED -> {
                    val saved = withContext(Dispatchers.Default) { OnlineFavorites.list(activity, services) }
                    val matches = saved.mapNotNull { item ->
                        val allowed = item.sources.intersect(services)
                        if (allowed.isEmpty() || !accepts(item)) null
                        else item.copy(sources = allowed, nativeIds = item.nativeIds.filterKeys { it in allowed })
                    }
                    OnlinePage(matches.drop((number - 1) * SIZE).take(SIZE), number * SIZE < matches.size, emptySet())
                }
                selected == Tab.DOCS -> catalog.collection(services, VodCollection.DOCUMENTARIES, text, number, ::showResults)
                selected == Tab.RECENT -> catalog.collection(services, VodCollection.RECENT, text, number, ::showResults)
                else -> catalog.search(services, selected.media, text, number, ::showResults)
            }
        }
        val personal = local.await()
        locals = personal?.rows.orEmpty()
        if (locals.isNotEmpty() && !remote.isCompleted) showAvailable()
        val result = remote.await()
        val progress = if (selected == Tab.CONTINUE && OnlineSource.RAKUTEN in services)
            optional { rakuten.recent(200) }.orEmpty().filter { accepts(it.first) } else emptyList()
        val cards = if (selected == Tab.CONTINUE)
            resumed(progress.drop((number - 1) * SIZE).take(SIZE), locals)
        else groupUndated(mixSources(result.items, locals)) { item ->
            optional { repository.videoArtwork(item, false)?.url }
        }
        ensureActive()
        progressJob?.cancel()
        partial = null
        val before = data.titles.values.size
        cards.forEach { data.titles.add(it) }
        val size = data.titles.values.size
        if (data.firstBatch == 0) data.firstBatch = size
        data.moreLocal = number * SIZE < (personal?.total ?: 0)
        data.moreRemote = result.more || number * SIZE < progress.size
        if (personal == null) data.localUnavailable = true
        data.unavailable += result.failed
        data.sparse = if (size == before && data.more) data.sparse + 1 else 0
        data.number = number
    }

    /** Both selections are local. Read ranked service rows once per query, and playlist
     * windows only as we consume them. Commit the cursor after all cancellable work. */
    private suspend fun readOrdered(data: Pages, services: Set<OnlineSource>) {
        val q = query()
        val cursor = data.ordered ?: run {
            val collection = when (tab) {
                Tab.DOCS -> VodCollection.DOCUMENTARIES
                Tab.RECENT -> VodCollection.RECENT
                else -> null
            }
            val result = if (services.isEmpty()) emptyList() else optional {
                val saved = if (tab == Tab.SAVED || q.savedOnly) withContext(Dispatchers.IO) {
                    OnlineFavorites.list(activity, services)
                } else null
                val progress = if (OnlineSource.RAKUTEN in services && (tab == Tab.CONTINUE ||
                    q.watchState == VideoWatchState.IN_PROGRESS || q.maxRemainingMinutes != null || q.order == VideoOrder.LAST_WATCHED))
                    rakuten.recent(200) else emptyList()
                catalog.ordered(services, q, collection, repository.videoMetadata, saved, progress)
            }
            if (result == null) data.unavailable += services
            else {
                if (tab != Tab.SAVED) data.unavailable += catalog.incomplete(services, collection)
                // Report exact coverage only for a complete service selection. Counting a
                // mixed library would require reading and matching every personal title.
                if (!includePersonal && result.isNotEmpty()) data.coverage = when (q.order) {
                    VideoOrder.YEAR_ASC, VideoOrder.YEAR_DESC ->
                        "${result.count { it.catalogYear != null }}/${result.size} con anno"
                    VideoOrder.DURATION_ASC, VideoOrder.DURATION_DESC ->
                        "${result.count { it.catalogDuration > 0 }}/${result.size} con durata"
                    else -> null
                }
            }
            OrderedVideoPages(q.order, result.orEmpty(), if (!includePersonal) null else { offset, limit ->
                optional { repository.videos(q.copy(offset = offset, limit = limit)) }
            })
        }
        val batch = cursor.next(SIZE * 2)
        val cards = groupUndated(batch.cards) { item -> optional { repository.videoArtwork(item, false)?.url } }
        currentCoroutineContext().ensureActive()
        val before = data.titles.values.size
        cards.forEach { data.titles.add(it) }
        data.ordered = batch.cursor
        data.moreLocal = batch.cursor.moreLocal
        data.moreRemote = batch.cursor.moreRemote
        if (batch.failed) data.localUnavailable = true
        val size = data.titles.values.size
        if (data.firstBatch == 0) data.firstBatch = size
        data.sparse = if (size == before && data.more) data.sparse + 1 else 0
        data.number++
    }

    private fun showStatus() {
        val stalled = pages.sparse >= MAX_SPARSE
        val services = selectedServices()
        val progress = repository.videoProgress.value?.takeIf { includePersonal && !profiles.active.value.kids }
        retry.visibility = if (pages.incomplete || stalled) View.VISIBLE else View.GONE
        status.text = when {
            progress != null -> "Preparo i video… ${progress.processed} / ${progress.total}"
            pages.localUnavailable -> "Dati incompleti · Le mie liste"
            pages.unavailable.isNotEmpty() -> "Dati incompleti · " + pages.unavailable.joinToString { it.label }
            stalled -> "Il servizio non ha restituito altri titoli."
            rule != null -> listOfNotNull(rule, options.unifiedSummary.takeIf { it.isNotBlank() },
                options.order.takeUnless {it == VideoOrder.PLAYLIST}?.unifiedLabel(), selectedLabels().joinToString()).joinToString(" · ")
            custom -> listOfNotNull(
                options.order.takeUnless { it == VideoOrder.PLAYLIST }?.unifiedLabel(),
                options.unifiedSummary.takeIf { options.hasUnifiedFilters },
                pages.coverage?.takeUnless { indexing() },
                selectedLabels().joinToString().takeIf { filter != null }
            ).joinToString(" · ")
            filter != null -> selectedLabels().joinToString(" · ")
            tab == Tab.CONTINUE -> "Posizioni salvate in questo profilo"
            tab == Tab.SAVED -> "Preferiti del profilo"
            !hasPersonal -> "Tutte le fonti"
            services.isEmpty() -> "Le mie liste"
            services.size == 1 -> "Le mie liste e " + services.first().label
            else -> "Le mie liste e ${services.size} servizi"
        }
        status.visibility = if (status.text.isBlank()) View.INVISIBLE else View.VISIBLE
        val empty = pages.titles.values.isEmpty() && (!home || previews.values.all { it.isEmpty() } && documentaries.isEmpty())
        message.visibility = if (empty) View.VISIBLE else View.GONE
        if (empty) message.text = when {
            progress != null -> "Sto preparando la lista."
            profiles.active.value.kids -> "Nessun titolo disponibile per questo profilo con i filtri scelti."
            pages.localUnavailable -> "Non riesco a leggere le liste personali."
            filter != null && services.isEmpty() && !includePersonal ->
                "Le fonti scelte non sono disponibili. Apri Servizi per cambiare la selezione o gestire gli accessi."
            pages.unavailable.isNotEmpty() -> "Catalogo non disponibile. Riprova o verifica l’accesso in Servizi."
            tab == Tab.SAVED -> "Nessun titolo salvato con questi filtri."
            tab == Tab.CONTINUE -> "Nessun video da riprendere con questi filtri."
            stalled -> "Riprova per continuare la ricerca."
            pages.more -> "Cerco in Video…"
            indexing() -> "Aggiorno il catalogo…"
            else -> "Nessun titolo disponibile con questi filtri."
        }
    }

    private fun savePage(out: Bundle) {
        adapter.save(grid, out)
        out.putBoolean("online_editing", search.visibility == View.VISIBLE)
        out.putBoolean("online_expanded", expanded)
        out.putString("online_rule", rule)
        scoped?.let { out.putStringArrayList("online_scope", ArrayList(it)) }
        out.putString("online_tab", tab.name)
        out.putString("online_profile", profileId)
        out.putString("online_filter", shortcut)
        out.putString("online_options", VideoRules.encode(options).toString())
        out.putString("online_search", keyword)
        (target ?: parkedAnchor ?: anchor())?.let {
            out.putInt("online_position", it.index)
            out.putString("online_key", it.key)
            out.putInt("online_top", it.top)
            out.putBoolean("online_focus", it.focused)
            out.putString("online_control", it.control)
        }
    }

    fun save(out: Bundle) {
        savePage(out)
        out.putParcelableArrayList("online_trail", ArrayList(trail))
    }

    private fun rememberPage() {
        if (trail.size == 10) trail.removeFirst()
        trail.addLast(Bundle().also(::savePage))
    }

    private fun restorePage() {
        val state = trail.removeLast()
        tab = Tab.entries.firstOrNull { it.name == state.getString("online_tab") } ?: Tab.ALL
        shortcut = state.getString("online_filter")
        rule = state.getString("online_rule")
        scoped = state.getStringArrayList("online_scope")?.toSet()
        expanded = state.getBoolean("online_expanded")
        options = readOptions(state)
        syncSearch(state.getString("online_search").orEmpty(), state.getBoolean("online_editing"))
        target = if (state.containsKey("online_position")) Anchor(state.getInt("online_position"),
            state.getString("online_key"), state.getInt("online_top"), state.getBoolean("online_focus"),
            state.getString("online_control")) else null
        adapter.restore(state)
        reload(restore = true)
    }

    fun openRule(q: VideoQuery, label: String, remember: Boolean = true) {
        if (remember) rememberPage()
        hideKeyboard()
        expanded = false
        shortcut = null
        rule = label
        scoped = VideoRules.ruleServices(q)
        tab = when {
            q.documentaries -> Tab.DOCS
            q.shelf == VideoShelf.SAVED -> Tab.SAVED
            q.shelf == VideoShelf.CONTINUE -> Tab.CONTINUE
            q.shelf == VideoShelf.ADDED -> Tab.RECENT
            q.kind == VodKind.MOVIE -> Tab.MOVIE
            q.kind == VodKind.EPISODE -> Tab.TV
            else -> Tab.ALL
        }
        options = q.copy(text = "", kind = q.kind.takeIf { tab.media == null }, offset = 0, details = false)
        q.group?.let { VideoCategoryOrder(activity).visit(it) }
        syncSearch(q.text, false)
        reload()
        if (!mobile && active) buttons[tab]?.requestFocus()
    }

    fun invalidateCatalog() {
        target = target ?: parkedAnchor ?: anchor()
        pending = true
        if (active) reload(restore = true)
    }

    fun useSavedPriority() {
        VideoRules.rememberUnifiedOrder(profiles.prefs, Tab.SAVED.name, VideoOrder.CUSTOM, personalOnly = personalOnly)
        if (tab == Tab.SAVED && keyword.isBlank()) {
            options = options.copy(order = VideoOrder.CUSTOM)
            target = null
            pending = true
        } else invalidateCatalog()
    }

    fun back(): Boolean {
        when {
            expanded && trail.isNotEmpty() -> restorePage()
            search.visibility == View.VISIBLE -> toggleSearch()
            trail.isNotEmpty() -> restorePage()
            rule != null -> return false
            shortcut != null || options.hasUnifiedFilters || options.group != null -> {
                shortcut = null
                options = defaults()
                reload()
            }
            tab != Tab.ALL -> { tab = Tab.ALL; options = defaults(); reload() }
            else -> return false
        }
        return true
    }

    fun refresh() {
        if (!active) return
        if (inputs() != snapshot) {
            if (profileId == profiles.active.value.id && visitId == profiles.selection) target = target ?: anchor()
            return reload(restore = target != null)
        }
        if (custom && factsVersion != repository.videoMetadata.catalogVersion) {
            target = target ?: anchor()
            return reload(restore = true)
        }
        if (positionsVersion != history.version.value && (query().watchState != null || query().shelf == VideoShelf.NEXT ||
            options.order == VideoOrder.LAST_WATCHED || options.maxRemainingMinutes != null)) return invalidateCatalog()
        if (positionsVersion != history.version.value || savedVersion != profiles.version.value) {
            savedVersion = profiles.version.value
            positionsVersion = history.version.value
            pages.titles.updatePositions(repository::videoPositions)
            display()
        }
        refreshPreviews()
        checkUpdates()
    }
    fun pause() {
        // A direct play can reorder Continue while our host is hidden. The original
        // holder will be detached by reload, so remember its title before losing focus.
        if (active) parkedAnchor = anchor()
        active = false
        pauseShelves()
        searchJob?.cancel()
        adapter.carouselActive = false
        highlightJob?.cancel()
        midnightJob?.cancel()
        openJob?.cancel()
        discoveryJob?.cancel()
        docsJob?.cancel()
        previewJob?.cancel()
        previewSnapshot = null
        updateJob?.cancel()
        if (loading) {
            // An interrupted prefetch can restart from the last committed page on return.
            pending = pages.number == 0
            request?.cancel()
            partial = null
            loading = false
        }
    }
    fun resume() {
        if (!active) {
            val previous = parkedAnchor
            parkedAnchor = null
            active = true
            adapter.carouselActive = true
            if (selectedServices().isNotEmpty()) catalog.requestRefresh()
            if (pending || snapshot != inputs()) {
                target = target ?: previous
                reload(restore = true)
            } else {
                refresh()
                discovery()
                if (home && canEdit()) scheduleNewDay()
                if (home && !docsLoaded && visibleDocs()) {
                    requestDocumentaries(VideoEntry.Heading(Tab.DOCS.label, Tab.DOCS.name))
                }
                queueViewportCheck()
            }
        }
    }
    fun close() {
        active = false
        menu.close()
        voiceLauncher?.unregister()
        scope.cancel()
        grid.adapter = null
    }

    companion object {
        private const val SIZE = 18
        // Sparse searches may cross several empty pages. Bound auto-retries on broken feeds.
        private const val MAX_SPARSE = 8
    }
}
