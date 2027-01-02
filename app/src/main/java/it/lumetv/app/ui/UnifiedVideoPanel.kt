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
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.ui.mobile.MobileStyle
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

/** Online discovery is deliberately separate from playlist indexing and playback. */
internal class UnifiedVideoPanel(
    private val activity: ComponentActivity,
    parent: CoroutineScope,
    private val mobile: Boolean,
    private val repository: PersonalPlaylistRepository,
    private val artwork: VideoArtworkRepository,
    saved: Bundle?,
    private val beforeOpen: () -> Unit,
    private val personalHome: () -> Unit,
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
    private var tab = Tab.entries.firstOrNull { it.name == saved?.getString("online_tab") } ?: Tab.ALL
    private var filter = saved?.getString("online_filter")
    private var genre = saved?.getString("online_genre")
    private val provider get() = settings.enabled.value.firstOrNull { it.name == filter }
    private var keyword = saved?.getString("online_search").orEmpty()
    private var target = saved?.getInt("online_position") ?: 0
    private var active = false
    private var loading = false
    private var pending = true
    private var request: Job? = null
    private var page = 0
    private var moreLocal = false
    private var moreRemote = false
    private data class Missing(val local: Boolean, val services: Set<OnlineSource>)
    private val missing = sortedMapOf<Int, Missing>()
    private var partial: UnifiedTitles? = null
    private var snapshot: List<Any?>? = null
    private val home get() = tab == Tab.ALL && keyword.isBlank() && filter == null && genre == null
    private fun inputs() = listOf(settings.enabled.value, profiles.active.value, repository.videoSources.value,
        repository.videoCatalogVersion.value, if (tab == Tab.SAVED) profiles.version.value else null,
        if (tab == Tab.SAVED) repository.videoFavoritesVersion.value else null,
        if (tab == Tab.CONTINUE) history.version.value to rakuten.version.value else null)
    private var titles = UnifiedTitles()
    private var previews = emptyMap<Tab, List<VideoEntry.Card>>()
    private var previewJob: Job? = null
    private var positionsVersion = -1L
    private var scrollToStart = true
    private var recentLoaded = false
    private var firstBatch = 0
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
    private val manager = GridLayoutManager(activity, if (mobile) 3 else 6).apply {
        spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                (adapter.currentList.getOrNull(position) as? VideoEntry.Card)?.span?.coerceIn(1, spanCount) ?: spanCount
        }
    }
    private val grid = RecyclerView(activity).apply {
        tag = "online_grid"
        layoutManager = manager
        adapter = this@UnifiedVideoPanel.adapter
        itemAnimator = null
        clipToPadding = false
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) scrollToStart = false
            }
        })
        addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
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
    private val services = action("Servizi", "online_settings") { OnlineServices.show(activity, beforeOpen) }
    private val other = action("Profili", "online_profiles") {
        if (hasPersonal) menu.choices("Video", listOf("Le mie liste", "Profili")) {
            if (it == 0) personalHome() else profilesMenu()
        } else profilesMenu()
    }
    private val source = action("Fonti", "online_filter", ::pickSource).apply {
        maxWidth = activity.dp(if (mobile) 115 else 198)
        ellipsize = TextUtils.TruncateAt.END
        maxLines = 1
    }
    private val retry = action("Riprova", "online_retry") {
        if (!loading) missing.keys.firstOrNull()?.let { fetch(it, retrying = true) }
    }.apply { visibility = View.GONE }

    init {
        adapter.restore(saved)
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
                if (choice != tab || genre != null) {
                    tab = choice
                    genre = null
                    reload()
                } else grid.scrollToPosition(0)
            }
            buttons[choice] = button
            filters.addView(button, buttonParams())
        }
        val tabs = LinearLayout(activity)
        tabs.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(filters)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        tabs.addView(source, buttonParams())
        view.addView(tabs, LinearLayout.LayoutParams(-1, -2))
        val info = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        info.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        info.addView(retry, buttonParams())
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

    private fun controls() {
        val kids = profiles.active.value.kids
        if (filter != null && provider == null && !(filter == PERSONAL && hasPersonal)) {
            // Never resend an existing search to a different service when its scope goes away.
            filter = null
            keyword = ""
            search.setText("")
        }
        other.text = if (hasPersonal) "Altro" else "Profili"
        find.text = if (search.visibility == View.VISIBLE) "Chiudi" else "Cerca"
        listOf(find, services, filters, source, status, grid).forEach { it.visibility = if (kids) View.GONE else View.VISIBLE }
        if (kids) search.visibility = View.GONE
        val selectedSource = provider?.label ?: if (filter == PERSONAL) "Le mie liste" else null
        source.text = if (mobile) "Fonti" else selectedSource ?: "Fonti"
        source.contentDescription = "Filtra per fonte, " + (selectedSource ?: "tutte")
        source.isSelected = selectedSource != null
        if (mobile) source.setTextColor(if (selectedSource != null) TvStyle.accent else TvStyle.white)
        for ((key, button) in buttons) {
            val selected = key == tab
            if (mobile) {
                button.isSelected = selected
                button.background = MobileStyle.ripple(activity, selected)
                button.setTextColor(if (selected) TvStyle.accent else TvStyle.white)
            } else TvStyle.setButtonSelected(button, selected)
        }
    }

    private fun pickSource() {
        if (profiles.active.value.kids) return
        val options = linkedMapOf<String?, String>(null to "Tutte le fonti")
        if (hasPersonal) options[PERSONAL] = "Le mie liste"
        for (item in OnlineSource.entries) if (item in settings.enabled.value) options[item.name] = item.label
        menu.choices("Esplora per servizio", options.values.toList(), options.keys.indexOf(filter)) {
            filter = options.keys.elementAt(it)
            genre = null
            reload()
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
    }

    private fun edit() {
        val text = search.text.toString().trim()
        if (text == keyword) return
        keyword = text
        reload(debounce = text.isNotEmpty())
    }

    fun openSearch(text: String) {
        if (profiles.active.value.kids) return
        target = 0
        tab = Tab.ALL
        filter = null
        genre = null
        keyword = text.trim().take(200)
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
            is VideoEntry.Card -> openTitle(entry, false)
            is VideoEntry.Featured -> openTitle(entry.card, true)
            is VideoEntry.Shelf, is VideoEntry.Shortcuts -> Unit
            is VideoEntry.Heading -> {
                tab = Tab.entries.firstOrNull { it.name == entry.destination } ?: Tab.ALL
                filter = entry.source
                genre = entry.genre
                reload()
                if (!mobile) buttons[tab]?.requestFocus()
            }
            is VideoEntry.Next -> if (!loading) fetch(page + 1)
        }
    }

    private fun reload(debounce: Boolean = false, restore: Boolean = false) {
        pending = true
        if (!active) return
        controls()
        snapshot = inputs()
        request?.cancel()
        if (!restore) target = 0
        scrollToStart = target == 0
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
        firstBatch = 0
        featuredKey = null
        localFeature = null
        docsLoaded = false
        documentaries = emptyList()
        genres = emptyList()
        metadata = emptyMap()
        previews = emptyMap()
        titles = UnifiedTitles()
        shown = emptyList()
        added = emptyList()
        recentLoaded = false
        // A tab or query starts a new list. Clear it synchronously so a pending diff
        // cannot carry the previous viewport or its focused poster into this one.
        grid.stopScroll()
        adapter.submitList(null)
        page = 0
        moreRemote = false
        moreLocal = false
        retry.visibility = View.GONE
        missing.clear()
        partial = null
        if (profiles.active.value.kids) {
            message.visibility = View.VISIBLE
            message.text = "I servizi online sono disattivati nei profili bambini. Seleziona Profili per cambiare profilo."
            return
        }
        fetch(1, debounce)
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
            val services = settings.enabled.value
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
                previews = linkedMapOf(Tab.CONTINUE to watching, Tab.RECENT to mixSources(added, localAdded),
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

    /** Only titles already encountered during this visit can have an online genre here. */
    private suspend fun cachedTitles(limit: Int = 64): Map<OnlineTitle, TmdbMetadata> = withContext(Dispatchers.IO) {
        val known = catalog.known.takeLast(limit)
        val results = linkedMapOf<OnlineTitle, TmdbMetadata>()
        if (known.isNotEmpty() && repository.videoMetadata.enabled) for (title in known) {
            ensureActive()
            optional { repository.videoMetadata.cached(title) }?.let { results[title] = it }
        }
        results
    }

    private fun discovery() {
        if (!active || !home || profiles.active.value.kids || page == 0) return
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
            val links = order.sorted(personal).map { VideoEntry.Heading(it.label, genre = it.name) } +
                cached.values.flatMap { it.genres }.map { VideoEntry.Heading(it, genre = it) }
            ensureActive()
            localFeature = detail
            metadata = cached
            genres = links.filter { !it.genre.isNullOrBlank() && !order.hidden(it.genre) }
                .distinctBy { it.genre?.lowercase() }.take(18)
            display()
        }
    }

    /** Fetch a single representative service only when its shelf becomes visible.
     * "Vedi tutti" always browses the complete set of active services. */
    private fun requestDocumentaries(heading: VideoEntry.Heading) {
        if (heading.destination != Tab.DOCS.name || !home || !active || profiles.active.value.kids ||
            docsLoaded || docsJob?.isActive == true) return
        docsJob = scope.launch {
            delay(220)
            val local = if (!hasPersonal) emptyList() else optional {
                repository.videoPreview(VideoQuery(documentaries = true, details = false))
            }?.rows.orEmpty()
            val source = OnlineSource.entries.firstOrNull { it in settings.enabled.value }
            val remote = if (source == null || local.size >= 12) emptyList() else optional {
                catalog.collection(setOf(source), VodCollection.DOCUMENTARIES, "", 1)
            }?.items.orEmpty()
            ensureActive()
            docsLoaded = true
            documentaries = mixSources(remote, local)
            display()
        }
    }

    private fun homeContent(current: UnifiedTitles): MutableList<VideoEntry> {
        val merged = UnifiedTitles()
        val all = current.values.map { merged.add(it) }.distinct()
        val rows = previews.mapValues { (_, cards) -> cards.map { merged.add(it) }.distinct() }
        val docs = documentaries.map { merged.add(it) }.distinct()
        val result = mutableListOf<VideoEntry>()
        if (merged.values.isEmpty()) return result
        val first = all.take(if (firstBatch > 0) firstBatch else all.size)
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
        val picks = unifiedVideoPicks(merged.rows(first), signals, metadata)
        if (picks.isNotEmpty()) shelf("Per te", picks.map { it.key })
        else if (candidates.map { it.type }.distinct().size > 1 ||
            candidates.any { it.online != null } && candidates.any { it.personal.isNotEmpty() }) {
            shelf("Da scoprire", first.take(8))
        }
        shelf(Tab.RECENT.label, rows[Tab.RECENT].orEmpty(), Tab.RECENT)
        shelf(Tab.SAVED.label, favorites, Tab.SAVED)
        val services = buildList {
            if (hasPersonal) add(VideoEntry.Heading("Le mie liste", source = PERSONAL))
            for (item in OnlineSource.entries) if (item in settings.enabled.value) {
                add(VideoEntry.Heading(item.label, source = item.name))
            }
        }
        // The first row always offers titles. A single-source catalogue still has a useful
        // source shortcut because that filter switches to a full, paginated grid.
        val explore = VideoEntry.Shortcuts("Esplora per servizio", services)
        val hasShelf = result.any { it is VideoEntry.Shelf }
        if (hasShelf && services.isNotEmpty()) result += explore
        for (category in listOf(Tab.MOVIE, Tab.TV)) {
            val matches = first.filter { merged[it]?.type == category.media }
            val fresh = matches.filterNot(seen::contains)
            shelf(category.label, fresh.ifEmpty { matches }, category)
        }
        if (!hasShelf && services.isNotEmpty()) result += explore
        val genreLinks = genres.ifEmpty { listOf(VideoEntry.Heading(Tab.DOCS.label, Tab.DOCS.name)) }
        result += VideoEntry.Shortcuts("Esplora per genere", genreLinks)
        if (docs.isNotEmpty() || !docsLoaded) shelf(Tab.DOCS.label, docs, Tab.DOCS)
        val remaining = all.filterNot(seen::contains)
        if (remaining.isNotEmpty()) {
            result += VideoEntry.Heading("Altri titoli")
            result.addAll(merged.rows(remaining))
        }
        return result
    }

    private fun display() {
        val current = partial ?: titles
        val content = if (home) homeContent(current) else if (tab == Tab.CONTINUE)
            current.rows(continuing = true).toMutableList<VideoEntry>() else current.values.toMutableList<VideoEntry>()
        if (!loading && (moreLocal || moreRemote)) content += VideoEntry.Next("Mostra altri")
        else if (loading && page > 0) content += VideoEntry.Next("Caricamento…")
        if (content.any { it is VideoEntry.Card || it is VideoEntry.Featured }) message.visibility = View.GONE
        val previous = shown.indexOfFirst { it is VideoEntry.Next }
        val selected = grid.findFocus()?.tag == "online_more"
        if ((!grid.isInTouchMode && grid.hasFocus()) || page > 1) scrollToStart = false
        shown = content
        adapter.submitList(content) {
            if (scrollToStart && content.isNotEmpty()) {
                // Pin before layout, unless the viewer has begun scrolling or using the D-pad.
                if (active && (grid.isInTouchMode || !grid.hasFocus())) manager.scrollToPositionWithOffset(0, 0)
            } else if (selected && !mobile && previous >= 0) {
                val next = (previous until content.size).firstOrNull { content[it] is VideoEntry.Card }
                if (next != null) {
                    grid.scrollToPosition(next)
                    grid.post { grid.findViewHolderForAdapterPosition(next)?.itemView?.requestFocus() }
                }
            } else if (target > 0 && (target < content.size || !loading && !moreRemote && !moreLocal)) {
                manager.scrollToPositionWithOffset(target.coerceAtMost((content.size - 1).coerceAtLeast(0)), 0)
                target = 0
            }
        }
    }

    private fun fetch(number: Int, debounce: Boolean = false, retrying: Boolean = false) {
        loading = true
        retry.visibility = View.GONE
        val services = when (filter) {
            null -> settings.enabled.value
            PERSONAL -> emptySet()
            else -> setOfNotNull(provider)
        }
        val text = keyword
        val selected = tab
        val selectedGenre = genre
        val localEnabled = hasPersonal && (filter == null || filter == PERSONAL)
        // A failed read does not prove that the source has run out of pages.
        val readLocal = localEnabled && (number == 1 || moreLocal || retrying || missing.values.any { it.local })
        val remoteEnabled = services.isNotEmpty() &&
            (number == 1 || moreRemote || retrying || missing.values.any { it.services.isNotEmpty() })
        request = scope.launch {
            message.visibility = View.GONE
            status.text = if (remoteEnabled && selectedGenre == null && selected !in listOf(Tab.SAVED, Tab.CONTINUE))
                "Cerco nei servizi attivi…" else "Caricamento…"
            if (debounce) delay(450)
            val words = VodTitleMatcher.fold(text).split(' ').filter(String::isNotEmpty)
            fun accepts(item: OnlineTitle) = words.all { it in VodTitleMatcher.fold(item.title) }
            val local = async {
                if (!readLocal) return@async VideoPage(emptyList(), 0)
                val kind = when (selected.media) {
                    VodMediaType.MOVIE -> VodKind.MOVIE
                    VodMediaType.TV -> VodKind.EPISODE
                    else -> null
                }
                val shelf = when (selected) {
                    Tab.CONTINUE -> VideoShelf.CONTINUE
                    Tab.RECENT -> VideoShelf.ADDED
                    Tab.SAVED -> VideoShelf.SAVED
                    else -> VideoShelf.ALL
                }
                optional {
                    repository.videos(VideoQuery(text = text, kind = kind, shelf = shelf, genre = selectedGenre,
                        documentaries = selected == Tab.DOCS, collapseSeries = shelf != VideoShelf.CONTINUE,
                        offset = (number - 1) * SIZE, limit = SIZE, details = false))
                }
            }
            var locals = emptyList<VideoItem>()
            var available = emptyList<OnlineTitle>()
            var updateJob: Job? = null
            fun showAvailable() {
                if (updateJob?.isActive == true || (locals.isEmpty() && available.isEmpty())) return
                // Coalesce fast responses. A slow service must not hold up the others.
                updateJob = launch {
                    delay(200)
                    partial = UnifiedTitles().also { snapshot ->
                        titles.values.forEach { snapshot.add(it) }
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
                    selectedGenre != null -> {
                        if (number == 1) metadata = cachedTitles(limit = 400)
                        val matches = metadata.filter { (item, info) ->
                            item.sources.all { it in services } && accepts(item) &&
                                info.genres.any { it.equals(selectedGenre, ignoreCase = true) }
                        }.keys.toList()
                        OnlinePage(matches.drop((number - 1) * SIZE).take(SIZE), number * SIZE < matches.size, emptySet())
                    }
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
            updateJob?.cancel()
            partial = null
            cards.forEach { titles.add(it) }
            if (number == 1 && page <= 1) firstBatch = titles.values.size
            if (number >= page) {
                moreLocal = number * SIZE < (personal?.total ?: 0)
                moreRemote = result.more || number * SIZE < progress.size
            }
            if (personal == null || result.failed.isNotEmpty()) missing[number] = Missing(personal == null, result.failed)
            else missing.remove(number)
            retry.visibility = if (missing.isNotEmpty()) View.VISIBLE else View.GONE
            page = maxOf(page, number)
            loading = false
            status.text = when {
                missing.values.any { it.local } -> "Dati incompleti · Le mie liste"
                missing.isNotEmpty() -> "Dati incompleti · " + missing.values.flatMap { it.services }.distinct().joinToString { it.label }
                selectedGenre != null -> if (localEnabled) "$selectedGenre · Liste e titoli già caricati"
                    else "$selectedGenre · Titoli già caricati"
                filter == PERSONAL -> "Le mie liste"
                provider != null -> provider?.label
                selected == Tab.CONTINUE -> "Posizioni salvate in questo profilo"
                selected == Tab.SAVED -> "Preferiti del profilo"
                else -> when {
                    !localEnabled -> "Tutte le fonti"
                    services.size == 1 -> "Le mie liste e " + services.first().label
                    else -> "Le mie liste e ${services.size} servizi"
                }
            }
            if (titles.values.isEmpty()) {
                message.visibility = View.VISIBLE
                message.text = when {
                    personal == null -> "Non riesco a leggere le liste personali."
                    result.failed.isNotEmpty() -> "Catalogo non disponibile. Riprova o verifica l’accesso in Servizi."
                    selected == Tab.SAVED -> "Nessun titolo salvato con questi filtri."
                    selected == Tab.CONTINUE -> "Nessun video da riprendere con questi filtri."
                    moreRemote || moreLocal -> "Nessun titolo in questa pagina. Prova con i risultati successivi."
                    else -> "Nessun titolo disponibile con questi filtri."
                }
            }
            status.visibility = if (home && missing.isEmpty()) View.GONE else View.VISIBLE
            display()
            if (number == 1 && home) discovery()
            if (target > 0 && target >= shown.size && (moreRemote || moreLocal) && number < 5) fetch(number + 1)
        }
    }

    fun save(out: Bundle) {
        adapter.save(grid, out)
        out.putString("online_tab", tab.name)
        out.putString("online_filter", filter)
        out.putString("online_genre", genre)
        out.putString("online_search", keyword)
        out.putInt("online_position", manager.findFirstVisibleItemPosition().coerceAtLeast(0))
    }

    fun back(): Boolean {
        when {
            search.visibility == View.VISIBLE -> toggleSearch()
            filter != null || genre != null -> { filter = null; genre = null; reload() }
            tab != Tab.ALL -> { tab = Tab.ALL; reload() }
            else -> return false
        }
        return true
    }

    fun refresh() {
        if (!active) return
        if (inputs() != snapshot) return reload()
        if (positionsVersion != history.version.value) {
            positionsVersion = history.version.value
            titles.updatePositions(repository::videoPositions)
            display()
        }
        refreshPreviews()
    }
    fun pause() {
        active = false
        discoveryJob?.cancel()
        docsJob?.cancel()
        previewJob?.cancel()
        previewSnapshot = null
        if (loading) {
            pending = true
            request?.cancel()
        }
    }
    fun resume() {
        if (!active) {
            active = true
            if (pending || snapshot != inputs()) reload(restore = true) else {
                refresh()
                discovery()
                if (home && !docsLoaded) {
                    for (i in 0 until grid.childCount) {
                        val index = grid.getChildAdapterPosition(grid.getChildAt(i))
                        (adapter.currentList.getOrNull(index) as? VideoEntry.Heading)?.let(::requestDocumentaries)
                    }
                }
            }
        }
    }
    fun close() {
        menu.close()
        scope.cancel()
        grid.adapter = null
    }

    companion object {
        private const val PERSONAL = "personal"
        private const val SIZE = 18
    }
}
