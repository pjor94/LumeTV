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

/** Render the indexed services and the active profile’s playlists as one continuous catalogue. */
internal class UnifiedVideoPanel(
    private val activity: ComponentActivity,
    parent: CoroutineScope,
    private val mobile: Boolean,
    private val repository: PersonalPlaylistRepository,
    private val artwork: VideoArtworkRepository,
    saved: Bundle?,
    private val beforeOpen: () -> Unit,
    private val personalHome: (VodKind?) -> Unit,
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
    private val restored = saved?.takeIf { it.getString("online_profile", profileId) == profileId }
    private var tab = Tab.entries.firstOrNull { it.name == restored?.getString("online_tab") } ?: Tab.ALL
    private var selection = VideoRules.services(profiles.prefs)
    // A shortcut on the home screen is temporary. Only the picker writes to the profile.
    private var shortcut = restored?.getString("online_filter")?.takeIf { selection == null }
    private val filter get() = shortcut?.let { setOf(it) } ?: selection
    private val includePersonal get() = hasPersonal && filter?.contains(PERSONAL) != false
    private var keyword = restored?.getString("online_search").orEmpty()
    private fun defaults() = VideoQuery(details = false, order =
        if (keyword.isBlank() && tab != Tab.CONTINUE) VideoRules.unifiedOrder(profiles.prefs, tab.name)
        else VideoOrder.PLAYLIST)
    private var options = restored?.getString("online_options")?.let {
        runCatching { VideoRules.decode(org.json.JSONObject(it)) }.getOrNull()
    } ?: defaults().copy(genre = restored?.getString("online_genre"))
    private val custom get() = options.order != VideoOrder.PLAYLIST || options.hasUnifiedFilters
    private val kind get() = when (tab.media) {
        VodMediaType.MOVIE -> VodKind.MOVIE
        VodMediaType.TV -> VodKind.EPISODE
        null -> null
    }
    private fun query() = options.copy(
        text = keyword, kind = kind, documentaries = tab == Tab.DOCS,
        collapseSeries = tab != Tab.CONTINUE, unified = true, details = false,
        shelf = when (tab) {
            Tab.CONTINUE -> VideoShelf.CONTINUE
            Tab.RECENT -> VideoShelf.ADDED
            Tab.SAVED -> VideoShelf.SAVED
            else -> VideoShelf.ALL
        }
    )
    private var openJob: Job? = null
    private data class Anchor(val index: Int, val key: String?, val top: Int, val focused: Boolean)
    private var target = restored?.takeIf { it.containsKey("online_position") }?.let {
        Anchor(it.getInt("online_position"), it.getString("online_key"), it.getInt("online_top"), it.getBoolean("online_focus"))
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
    private val home get() = tab == Tab.ALL && keyword.isBlank() && filter == null && !custom
    private var factsVersion = repository.videoMetadata.catalogVersion
    private fun inputs() = listOf(availableServices(), profiles.active.value, repository.videoSources.value,
        repository.videoCatalogVersion.value, if (tab == Tab.SAVED) profiles.version.value else null,
        if (tab == Tab.SAVED) repository.videoFavoritesVersion.value else null,
        if (tab == Tab.CONTINUE) history.version.value to rakuten.version.value else null)
    private var previews = emptyMap<Tab, List<VideoEntry.Card>>()
    private var previewJob: Job? = null
    private var positionsVersion = -1L
    private var scrollToStart = true
    private var recentLoaded = false
    private var featuredKey: String? = null
    private var discoveryJob: Job? = null
    private var docsJob: Job? = null
    private var documentaries = emptyList<VideoEntry.Card>()
    private var docsLoaded = false
    private var genres = emptyList<VideoEntry.Heading>()
    private var metadata = emptyMap<OnlineTitle, TmdbMetadata>()
    private var localFeature: VideoItem? = null
    private var previewSnapshot: List<Any?>? = null
    private var shown = emptyList<VideoEntry>()
    private var added = emptyList<OnlineTitle>()
    private val buttons = linkedMapOf<Tab, TextView>()
    private val adapter = UnifiedVideoGrid(activity, mobile, scope, artwork, ::choose, ::saveFeatured, ::requestDocumentaries)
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
        visibility = View.GONE
        setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event == null || event.action == KeyEvent.ACTION_UP) {
                    hideKeyboard()
                    if (!mobile) grid.requestFocus()
                }
                true
            } else false
        }
    }
    private val find = action("Cerca", "online_find") { toggleSearch() }
    private val services = action("Servizi", "online_settings", ::pickServices)
    private val other = action("Profili", "online_profiles") {
        if (hasPersonal) menu.choices("Video", listOf("Le mie liste", "Profili")) {
            if (it == 0) personalHome(kind) else profilesMenu()
        } else profilesMenu()
    }
    private val sort = action("Ordina", "online_sort") {
        hideKeyboard()
        if (canEdit()) menu.unifiedOrder(options, ::applyOptions)
    }
    private val refine = action("Filtri", "online_filters", ::pickFilters)
    private val retry = action("Riprova", "online_retry") {
        if (!loading) {
            if (pages.unavailable.isNotEmpty()) catalog.requestRefresh(force = true)
            pages.sparse = 0
            fetch(replace = pages.incomplete)
        }
    }.apply { visibility = View.GONE }

    init {
        adapter.restore(restored)
        val heading = TvStyle.text(activity, "Video", if (mobile) 25f else 26f, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        listOf(find, services, other).forEach { header.addView(it, buttonParams()) }
        view.addView(header, LinearLayout.LayoutParams(-1, -2))
        view.addView(search, LinearLayout.LayoutParams(-1, -2))
        for (choice in Tab.entries) {
            val button = action(choice.label, "online_tab_" + choice.name) {
                if (choice != tab || options.hasUnifiedFilters) {
                    tab = choice
                    options = defaults()
                    reload()
                } else grid.scrollToPosition(0)
            }
            buttons[choice] = button
            filters.addView(button, buttonParams())
        }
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
        if (keyword.isNotBlank()) {
            search.visibility = View.VISIBLE
            search.setText(keyword)
            search.setSelection(keyword.length)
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
                if (active && !loading && pages.number > 0 && !profiles.active.value.kids) showStatus()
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

    private fun canEdit() = active && !profiles.active.value.kids && profileId == profiles.active.value.id

    private fun applyOptions(updated: VideoQuery) {
        if (!canEdit() || updated == options) return
        if (options.order != updated.order)
            VideoRules.rememberUnifiedOrder(profiles.prefs, tab.name, updated.order, keyword)
        options = updated
        reload()
    }

    private fun pickFilters() {
        if (!canEdit()) return
        hideKeyboard()
        menu.unifiedFilters(options, ::filterGenres, ::applyOptions)
    }

    private suspend fun filterGenres(): List<String> = coroutineScope {
        val services = selectedServices()
        val local = async {
            if (!includePersonal) emptyList() else optional {
                repository.videoCategories(VideoQuery(details = false, kind = kind), genres = true)
            }.orEmpty().map { it.name }
        }
        val indexed = optional { catalog.genres(services, repository.videoMetadata) }.orEmpty()
        val category = VideoCategoryOrder(activity, genres = true)
        (local.await() + indexed).filterNot { category.hidden(it) }
            .distinctBy { it.lowercase() }.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    private fun controls() {
        val kids = profiles.active.value.kids
        other.text = if (hasPersonal) "Altro" else "Profili"
        find.text = if (search.visibility == View.VISIBLE) "Chiudi" else "Cerca"
        listOf(find, services, filters, status, grid).forEach { it.visibility = if (kids) View.GONE else View.VISIBLE }
        if (kids) search.visibility = View.GONE
        fun tool(button: TextView, on: Boolean, label: String) {
            button.visibility = if (kids || tab == Tab.CONTINUE) View.GONE else View.VISIBLE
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
        tool(refine, options.hasUnifiedFilters, options.unifiedSummary)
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
        menu.services(options, filter?.intersect(options.keys), manage = {
            if (current()) OnlineServices.show(activity, beforeOpen)
        }) { picked ->
            if (!current()) return@services
            val changed = picked != filter
            VideoRules.setServices(prefs, picked)
            selection = picked
            shortcut = null
            if (picked == setOf(PERSONAL) && hasPersonal) {
                pending = true
                personalHome(kind)
                return@services
            }
            if (changed) reload()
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
        if (!loading && pages.number > 0) showStatus()
    }

    private fun edit() {
        val text = search.text.toString().trim()
        if (text == keyword) return
        val entering = keyword.isBlank()
        keyword = text
        if (entering || text.isBlank()) options = options.copy(order = defaults().order)
        reload(debounce = text.isNotEmpty())
    }

    fun openSearch(text: String) {
        if (profiles.active.value.kids) return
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

    private fun saveFeatured(card: VideoEntry.Card) {
        if (!active || profiles.active.value.kids) return
        if (card.online != null) OnlineFavorites.toggle(activity, card.online)
        else savePersonal(card.personal.first())
    }

    private fun choose(entry: VideoEntry) {
        if (profiles.active.value.kids || !active) return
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
                        if (canEdit() && profiles.selection == visit && full.sources.all(settings::active))
                            openTitle(entry.copy(online = full), false)
                    }
                }
            }
            is VideoEntry.Featured -> openTitle(entry.card, true)
            is VideoEntry.Shelf, is VideoEntry.Shortcuts -> Unit
            is VideoEntry.Heading -> {
                if (entry.source == PERSONAL && hasPersonal) return personalHome(kind)
                tab = Tab.entries.firstOrNull { it.name == entry.destination } ?: Tab.ALL
                shortcut = entry.source
                options = defaults().copy(genre = entry.genre)
                reload()
                if (!mobile) buttons[tab]?.requestFocus()
            }
        }
    }

    private fun reload(debounce: Boolean = false, restore: Boolean = false) {
        pending = true
        if (!active) return
        if (profileId != profiles.active.value.id) {
            menu.close()
            profileId = profiles.active.value.id
            selection = VideoRules.services(profiles.prefs)
            shortcut = null
            tab = Tab.ALL
            target = null
            keyword = ""
            options = defaults()
            search.setText("")
            search.visibility = View.GONE
            hideKeyboard()
        }
        controls()
        snapshot = inputs()
        factsVersion = repository.videoMetadata.catalogVersion
        openJob?.cancel()
        request?.cancel()
        updateJob?.cancel()
        if (!restore) target = null
        scrollToStart = target == null
        positionsVersion = history.version.value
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
        localFeature = null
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
        if (profiles.active.value.kids) {
            message.visibility = View.VISIBLE
            message.text = "I servizi online sono disattivati nei profili bambini. Seleziona Profili per cambiare profilo."
            return
        }
        fetch(debounce = debounce)
        if (home) refreshPreviews(loadRecent = true)
    }

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun previewInputs() = listOf(profiles.active.value, profiles.version.value, history.version.value,
        rakuten.version.value, repository.videoFavoritesVersion.value)

    /** History and favourites can change while a player covers the catalogue. Refresh them locally. */
    private fun refreshPreviews(loadRecent: Boolean = false) {
        if (!active || !home || profiles.active.value.kids) return
        val now = previewInputs()
        if (!loadRecent && now == previewSnapshot) return
        previewSnapshot = now
        previewJob?.cancel()
        previewJob = scope.launch {
            val services = selectedServices()
            val remote = if (loadRecent || !recentLoaded) async {
                optional { catalog.collection(services, VodCollection.RECENT, "", 1) }?.items.orEmpty()
            } else null
            suspend fun local(shelf: VideoShelf): List<VideoItem> {
                if (!hasPersonal) return emptyList()
                return optional {
                    repository.videoPreview(VideoQuery(shelf = shelf, details = shelf != VideoShelf.ADDED,
                        collapseSeries = shelf != VideoShelf.CONTINUE))
                }?.rows.orEmpty()
            }
            val saved = async(Dispatchers.Default) { optional { OnlineFavorites.list(activity) }.orEmpty() }
            val points = async { optional { rakuten.recent(18) }.orEmpty() }
            val localContinue = local(VideoShelf.CONTINUE)
            val localSaved = local(VideoShelf.SAVED)
            val localAdded = local(VideoShelf.ADDED)
            val watching = resumed(points.await(), localContinue)
            val favorites = mixSources(saved.await(), localSaved)
            if (!loadRecent) {
                val feature = (shown.firstOrNull() as? VideoEntry.Featured)?.card?.personal?.firstOrNull()
                if (feature != null) localFeature = optional { repository.videoDetails(feature) }
            }
            fun publish() {
                previews = previews + mapOf(Tab.CONTINUE to watching, Tab.RECENT to mixSources(added, localAdded),
                    Tab.SAVED to favorites)
                display()
            }
            ensureActive()
            publish()
            if (remote != null) {
                val result = remote.await()
                ensureActive()
                recentLoaded = true
                added = result
                publish()
            }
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
    private suspend fun cachedTitles(): Map<OnlineTitle, TmdbMetadata> = withContext(Dispatchers.IO) {
        if (!repository.videoMetadata.enabled) return@withContext emptyMap()
        val known = optional { catalog.matchedTitles(repository.videoMetadata) }.orEmpty()
        val results = linkedMapOf<OnlineTitle, TmdbMetadata>()
        for (title in known.takeLast(64)) {
            ensureActive()
            val info = optional { repository.videoMetadata.cached(title) } ?: continue
            results[title] = info
        }
        results
    }

    private fun discovery() {
        if (!active || !home || profiles.active.value.kids || pages.number == 0) return
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            val hero = (shown.firstOrNull() as? VideoEntry.Featured)?.card
            val local = hero?.personal?.firstOrNull()
            val detail = local?.let { optional { repository.videoDetails(it) } }
            val cached = cachedTitles().toMutableMap()
            val remote = hero?.online
            if (remote != null && remote !in cached) {
                optional { repository.videoMetadata.cached(remote) }?.let { cached[remote] = it }
            }
            val order = VideoCategoryOrder(activity, genres = true)
            val personal = if (!hasPersonal) emptyList() else optional {
                repository.videoCategories(VideoQuery(details = false), genres = true)
            }.orEmpty()
            val services = selectedServices()
            val indexed = optional { catalog.genres(services) }.orEmpty()
            val samples = listOf(Tab.MOVIE, Tab.TV).associateWith { category ->
                val entries = optional { catalog.preview(services, requireNotNull(category.media)) }.orEmpty()
                mixSources(entries, emptyList()).take(12)
            }
            val links = order.sorted(personal).map { VideoEntry.Heading(it.label, genre = it.name) } +
                indexed.map { VideoEntry.Heading(it, genre = it) } +
                cached.values.flatMap { it.genres }.map { VideoEntry.Heading(it, genre = it) }
            ensureActive()
            localFeature = detail
            metadata = cached
            previews = previews + samples
            genres = links.filter { !it.genre.isNullOrBlank() && !order.hidden(it.genre) }
                .distinctBy { it.genre?.lowercase() }.take(18)
            display()
        }
    }

    /** Load each visible shelf from the same sources as its full grid. */
    private fun requestDocumentaries(heading: VideoEntry.Heading) {
        if (heading.destination != Tab.DOCS.name || !home || !active || profiles.active.value.kids ||
            docsLoaded || docsJob?.isActive == true) return
        docsJob = scope.launch {
            delay(220)
            val local = if (!hasPersonal) emptyList() else optional {
                repository.videoPreview(VideoQuery(documentaries = true, details = false))
            }?.rows.orEmpty()
            val services = selectedServices()
            val remote = if (services.isEmpty()) emptyList() else optional {
                catalog.collection(services, VodCollection.DOCUMENTARIES, "", 1)
            }?.items.orEmpty()
            ensureActive()
            docsLoaded = true
            documentaries = mixSources(remote, local)
            display()
        }
    }

    private fun homeContent(current: UnifiedTitles): MutableList<VideoEntry> {
        val merged = UnifiedTitles()
        val first = current.values.take(pages.firstBatch.takeIf { it > 0 } ?: current.values.size)
            .map { merged.add(it) }.distinct()
        val rows = previews.mapValues { (_, cards) -> cards.map { merged.addPreview(it, current) }.distinct() }
        val docs = documentaries.map { merged.addPreview(it, current) }.distinct()
        val result = mutableListOf<VideoEntry>()
        if (merged.values.isEmpty()) return result
        val candidates = merged.rows(first).ifEmpty { merged.values.toList() }
        val focused = if (grid.hasFocus()) (shown.firstOrNull() as? VideoEntry.Featured)?.card?.key else null
        val feature = (featuredKey ?: focused)?.let { merged[it] }
            ?: candidates.firstOrNull { !it.online?.backdropPath.isNullOrBlank() }
            ?: candidates.firstOrNull { !it.online?.posterPath.isNullOrBlank() }
            ?: candidates.first()
        if (!loading || grid.hasFocus()) featuredKey = feature.key
        val detail = localFeature?.takeIf { it.key == feature.personal.firstOrNull()?.key }
        val hero = if (detail == null) feature else feature.copy(personal = listOf(detail) + feature.personal.drop(1))
        val saved = feature.online?.let { OnlineFavorites.contains(activity, it) }
            ?: feature.personal.any { it.saved || it.seriesSaved }
        result += VideoEntry.Featured(hero, saved, metadata[feature.online])

        val seen = hashSetOf<String>()
        fun shelf(label: String, keys: List<String>, target: Tab? = null, wide: Boolean = false) {
            val items = keys.distinct().take(12)
            if (items.isEmpty() && target != Tab.DOCS) return
            result += VideoEntry.Heading(label, target?.name)
            if (items.isNotEmpty()) {
                result += VideoEntry.Shelf(target?.name ?: label, merged.rows(items, continuing = target == Tab.CONTINUE), wide)
                seen.addAll(items)
            }
        }
        val watching = rows[Tab.CONTINUE].orEmpty()
        val favorites = rows[Tab.SAVED].orEmpty()
        shelf(Tab.CONTINUE.label, watching, Tab.CONTINUE, wide = true)
        val signals = merged.rows(watching.take(8) + favorites.take(8))
        val suggested = first + rows[Tab.MOVIE].orEmpty() + rows[Tab.TV].orEmpty() +
            metadata.keys.map { merged.addPreview(VideoEntry.Card(online = it), current) }
        val picks = unifiedVideoPicks(merged.rows(suggested.distinct()), signals, metadata)
        if (picks.isNotEmpty()) shelf("Per te", picks.map { it.key })
        else if (candidates.map { it.type }.distinct().size > 1 ||
            candidates.any { it.online != null } && candidates.any { it.personal.isNotEmpty() }) {
            shelf("Da scoprire", first.take(8))
        }
        shelf(Tab.RECENT.label, rows[Tab.RECENT].orEmpty(), Tab.RECENT)
        shelf(Tab.SAVED.label, favorites, Tab.SAVED)
        val services = buildList {
            if (hasPersonal) add(VideoEntry.Heading("Le mie liste", source = PERSONAL))
            for (item in availableServices()) {
                add(VideoEntry.Heading(item.label, source = item.name))
            }
        }
        // The first row always offers titles. A single-source catalogue still has a useful
        // source shortcut because that filter switches to a continuous grid.
        val explore = VideoEntry.Shortcuts("Esplora per servizio", services)
        val hasShelf = result.any { it is VideoEntry.Shelf }
        if (hasShelf && services.isNotEmpty()) result += explore
        for (category in listOf(Tab.MOVIE, Tab.TV)) {
            val matches = (first.filter { merged[it]?.type == category.media } + rows[category].orEmpty()).distinct()
            val fresh = matches.filterNot(seen::contains)
            shelf(category.label, fresh.ifEmpty { matches }, category)
        }
        if (!hasShelf && services.isNotEmpty()) result += explore
        val genreLinks = genres.ifEmpty { listOf(VideoEntry.Heading(Tab.DOCS.label, Tab.DOCS.name)) }
        result += VideoEntry.Shortcuts("Esplora per genere", genreLinks)
        if (docs.isNotEmpty() || !docsLoaded) shelf(Tab.DOCS.label, docs, Tab.DOCS)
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
            focus != null && entry is VideoEntry.Card)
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
        val content = if (home) homeContent(current) else if (tab == Tab.CONTINUE)
            current.rows(continuing = true) else current.values.toList()
        if (content.any { it is VideoEntry.Card || it is VideoEntry.Featured }) message.visibility = View.GONE
        if ((!grid.isInTouchMode && grid.hasFocus()) || pages.number > 1) scrollToStart = false
        shown = content
        adapter.submitList(content) {
            if (!active || shown !== content) return@submitList
            val saved = target
            if (saved != null && content.isNotEmpty() && !loading && pages.number > 0) {
                val match = content.indexOfFirst { it.key == saved.key }
                if (match >= 0 || saved.index < content.size || !pages.more && !indexing()) {
                    target = null
                    val position = if (match >= 0) match else saved.index.coerceIn(content.indices)
                    manager.scrollToPositionWithOffset(position, saved.top)
                    if (saved.focused && !mobile) grid.doOnNextLayout {
                        if (active && adapter.currentList.getOrNull(position)?.key == content[position].key &&
                            (grid.hasFocus() || !view.hasFocus() || buttons[tab]?.hasFocus() == true)) {
                            manager.findViewByPosition(position)?.requestFocus()
                        }
                    }
                }
            } else if (scrollToStart && content.isNotEmpty() && (grid.isInTouchMode || !grid.hasFocus())) {
                manager.scrollToPositionWithOffset(0, 0)
            }
            queueViewportCheck()
        }
    }

    private fun availableServices() = OnlineSource.entries.filterTo(linkedSetOf(), settings::active)

    private fun selectedServices(): Set<OnlineSource> {
        val keys = filter ?: return availableServices()
        return availableServices().filterTo(linkedSetOf()) { it.name in keys }
    }

    private fun selectedLabels() = buildList {
        selectedServices().forEach { add(it.label) }
        if (includePersonal) add("Le mie liste")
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
        if (loading || !active || profiles.active.value.kids) return
        loading = true
        val version = catalog.updates.value
        val initial = pages.number == 0
        request = scope.launch {
            if (initial) {
                message.visibility = View.GONE
                status.text = if (keyword.isNotBlank()) "Cerco in Video…" else "Caricamento…"
            }
            if (debounce) delay(450)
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
                    val saved = withContext(Dispatchers.Default) { OnlineFavorites.list(activity) }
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
                val saved = if (tab == Tab.SAVED) withContext(Dispatchers.IO) { OnlineFavorites.list(activity) } else null
                catalog.ordered(services, q, collection, repository.videoMetadata, saved)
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
        retry.visibility = if (pages.incomplete || stalled) View.VISIBLE else View.GONE
        status.text = when {
            pages.localUnavailable -> "Dati incompleti · Le mie liste"
            pages.unavailable.isNotEmpty() -> "Dati incompleti · " + pages.unavailable.joinToString { it.label }
            stalled -> "Il servizio non ha restituito altri titoli."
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
            services.size == 1 -> "Le mie liste e " + services.first().label
            else -> "Le mie liste e ${services.size} servizi"
        }
        status.visibility = if (status.text.isBlank()) View.INVISIBLE else View.VISIBLE
        val empty = pages.titles.values.isEmpty() && (!home || previews.values.all { it.isEmpty() } && documentaries.isEmpty())
        message.visibility = if (empty) View.VISIBLE else View.GONE
        if (empty) message.text = when {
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

    fun save(out: Bundle) {
        adapter.save(grid, out)
        out.putString("online_tab", tab.name)
        out.putString("online_profile", profileId)
        out.putString("online_filter", shortcut)
        out.putString("online_options", VideoRules.encode(options).toString())
        out.putString("online_search", keyword)
        (target ?: anchor())?.let {
            out.putInt("online_position", it.index)
            out.putString("online_key", it.key)
            out.putInt("online_top", it.top)
            out.putBoolean("online_focus", it.focused)
        }
    }

    fun back(): Boolean {
        when {
            search.visibility == View.VISIBLE -> toggleSearch()
            shortcut != null || options.hasUnifiedFilters -> {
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
        if (inputs() != snapshot) return reload()
        if (custom && factsVersion != repository.videoMetadata.catalogVersion) {
            target = target ?: anchor()
            return reload(restore = true)
        }
        if (positionsVersion != history.version.value) {
            positionsVersion = history.version.value
            pages.titles.updatePositions(repository::videoPositions)
            display()
        }
        refreshPreviews()
        checkUpdates()
    }
    fun pause() {
        active = false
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
            active = true
            if (!profiles.active.value.kids) catalog.requestRefresh()
            if (pending || snapshot != inputs()) reload(restore = true) else {
                refresh()
                discovery()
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
        scope.cancel()
        grid.adapter = null
    }

    companion object {
        private const val SIZE = 18
        // Sparse searches may cross several empty pages. Bound auto-retries on broken feeds.
        private const val MAX_SPARSE = 8
    }
}
