package it.lumetv.app.ui

import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.doOnNextLayout
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.R
import it.lumetv.app.data.PersonalPlaylistRepository
import it.lumetv.app.data.VideoCategory
import it.lumetv.app.data.VideoCategoryOrigin
import it.lumetv.app.data.VideoQuery
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.ui.mobile.MobileStyle
import kotlinx.coroutines.*

/** Only category aggregates reach this panel. The reset action is never a synthetic category. */
internal class VideoCategoryPicker(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val host: CatalogPanelHost,
    private val mobile: Boolean,
    private val repository: PersonalPlaylistRepository,
    private val query: VideoQuery,
    private val genres: Boolean,
    private val order: VideoCategoryOrder,
    private val orderingChanged: () -> Unit,
    private val choose: (VideoQuery) -> Unit
) {
    private val title = if (genres) "Generi" else "Categorie"
    private val current = if (genres) query.genre else query.group
    private val sources = repository.state.value.filter { it.id in repository.videoSources.value }
    private val panel = CatalogPanelStyle.column(activity, mobile, title) { host.back() }
    private val results = TvStyle.text(activity, "Carico…", 14f, TvStyle.muted).apply {
        minimumHeight = activity.dp(32)
        gravity = Gravity.CENTER_VERTICAL
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val adapter = Categories()
    private val list = RecyclerView(activity).apply {
        tag = "video_categories"
        layoutManager = LinearLayoutManager(activity)
        adapter = this@VideoCategoryPicker.adapter
        itemAnimator = null
    }
    private var selected: VideoCategory? = null
    private var selectedOrigin: VideoCategoryOrigin? = null
    private var focusRequested = false
    private var loading: Job? = null
    private var filtering: Job? = null
    private var all: List<VideoCategory> = emptyList()
    private var entries: List<VideoCategory> = emptyList()
    private var showHidden=false
    private val hiddenToggle=CatalogPanelStyle.button(activity,mobile,"Nascoste") {
        showHidden=!showHidden
        filter()
    }.apply {visibility=View.GONE}
    private val search = CatalogPanelStyle.search(activity, "Cerca in $title") { filter() }.apply {
        setOnEditorActionListener { _, action, event ->
            when {
                action == EditorInfo.IME_ACTION_SEARCH -> { submitSearch(); true }
                event?.keyCode == KeyEvent.KEYCODE_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP) submitSearch()
                    true
                }
                else -> false
            }
        }
        setOnKeyListener { _, key, event ->
            if (!mobile && key == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) submitSearch()
                true
            } else false
        }
    }
    private val confirm = MobileStyle.button(activity, "", true) { selected?.let { apply(it, selectedOrigin) } }.apply {
        tag = "video_apply_category"
        visibility = View.GONE
    }
    private fun sourceName(id: String): String {
        val source = sources.firstOrNull { it.id == id } ?: return "Lista non disponibile"
        val same = sources.filter { it.name == source.name }
        return if (same.size == 1) source.name else "${source.name} · ${same.indexOf(source) + 1}"
    }
    fun show() {
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val reset = CatalogPanelStyle.button(activity, mobile, if (genres) "Rimuovi genere" else "Rimuovi categoria") {
            host.back()
            choose(if (genres) query.copy(genre = null) else query.withoutCategory())
        }.apply {
            tag = "video_category_reset"
            contentDescription = if (genres) "Rimuovi filtro genere" else "Rimuovi filtro categoria"
            visibility = if (current == null) View.GONE else View.VISIBLE
        }
        header.addView(results, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(hiddenToggle,LinearLayout.LayoutParams(-2,activity.dp(48)))
        header.addView(reset, LinearLayout.LayoutParams(-2, activity.dp(48)))
        panel.addView(search, LinearLayout.LayoutParams(-1, activity.dp(48)))
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        panel.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        if (mobile) panel.addView(confirm, LinearLayout.LayoutParams(-1, -2))
        val root = if (!mobile) panel else FrameLayout(activity).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setOnClickListener { host.back() }
            panel.isClickable = true
            val top = if (resources.configuration.screenHeightDp < 480) 0 else activity.dp(32)
            addView(panel, FrameLayout.LayoutParams(-1, -1, Gravity.BOTTOM).apply { topMargin = top })
        }
        host.push(root) { loading?.cancel(); filtering?.cancel(); list.adapter = null }
        load()
    }

    private fun load() {
        results.text = "Carico…"
        results.isFocusable = false
        results.isClickable = false
        loading = scope.launch {
            try {
                all = repository.videoCategories(query, genres)
                selected = all.firstOrNull {
                    it.name == current || current in it.aliases || !genres && it.name in query.groupAliases
                }
                // A previously selected source/group is narrower than its merged row.
                selectedOrigin = selected?.takeIf { !genres && query.groupAliases.isEmpty() && it.aliases.isNotEmpty() }
                    ?.origins?.firstOrNull { it.source == query.source && it.name == current }
                filter(restore = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                results.text = "Riprova"
                results.isFocusable = true
                results.setOnClickListener { load() }
            }
        }
    }

    private fun submitSearch() {
        (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(search.windowToken, 0)
        if (mobile) return
        focusRequested = true
        if (filtering?.isActive != true && loading?.isActive != true) focusResult(0)
    }

    private fun focusResult(index: Int) {
        focusRequested = false
        fun focus() {
            if (list.isShown) list.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
        }
        if (entries.isEmpty()) return
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(index, 0)
        if (list.isLayoutRequested) list.doOnNextLayout { focus() } else focus()
    }

    private fun filter(restore: Boolean = false) {
        filtering?.cancel()
        val text = search.text.toString().trim()
        filtering = scope.launch {
            entries = withContext(Dispatchers.Default) {
                val values = if (text.isEmpty()) all else all.filter(VideoCategory.matching(text))
                order.sorted(values.filter {order.hidden(it.name)==showHidden})
            }
            hiddenToggle.visibility=if(order.hasHidden())View.VISIBLE else View.GONE
            hiddenToggle.text=if(showHidden)"Visibili" else "Nascoste"
            results.text = when {
                text.isBlank() && selected == null && current != null -> "$current · 0 titoli"
                entries.isEmpty() -> "Nessun risultato"
                genres -> if (entries.size == 1) "1 genere" else "${entries.size} generi"
                else -> if (entries.size == 1) "1 categoria" else "${entries.size} categorie"
            }
            adapter.notifyDataSetChanged()
            val index = if (restore && !focusRequested) entries.indexOf(selected).coerceAtLeast(0) else 0
            if (focusRequested || restore && !mobile && !search.hasFocus() && selected != null) focusResult(index)
            else (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(index, 0)
            updateConfirm()
        }
    }

    private fun updateConfirm() {
        val value = selected
        confirm.visibility = if (value != null && value in entries) View.VISIBLE else View.GONE
        if (value != null) confirm.text = "Mostra ${videoCount(selectedOrigin?.count ?: value.count)}"
    }

    private fun apply(category: VideoCategory, origin: VideoCategoryOrigin? = null) {
        order.visit(category.name)
        host.back()
        val next = when {
            genres -> query.copy(genre = category.name)
            origin != null -> query.copy(source = origin.source, group = origin.name, groupAliases = emptyList())
            else -> query.inCategory(category)
        }
        choose(next)
    }

    private fun options(value: VideoCategory) {
        val choices = CatalogPanelStyle.column(activity, mobile, value.label) { host.back() }
        val commands=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
        val unpin = order.pinned(value.name)
        commands.addView(CatalogPanelStyle.button(activity, mobile, if (unpin) "Non tenere in alto" else "Fissa in alto") {
            order.toggle(value.name);orderingChanged()
            host.back()
            filter(restore = true)
        })
        if(unpin)for(delta in listOf(-1,1)) {
            commands.addView(CatalogPanelStyle.button(activity,mobile,if(delta<0)"Sposta su" else "Sposta giù") {
                order.move(value.name,delta);orderingChanged();host.back();filter(restore=true)
            })
        }
        commands.addView(CatalogPanelStyle.button(activity,mobile,if(order.hidden(value.name))"Rendi visibile" else "Nascondi dal menu") {
            order.hide(value.name);orderingChanged()
            if(!order.hasHidden())showHidden=false
            host.back();filter(restore=true)
        })
        val picker = ContinuousPicker<VideoCategoryOrigin>(activity, scope, mobile, { origin ->
            "${sourceName(origin.source)} · ${origin.name} · ${videoCount(origin.count)}"
        }) { origin ->
            host.back()
            apply(value, origin)
        }
        val origins=!genres && value.origins.isNotEmpty()
        val scrolling=android.widget.ScrollView(activity).apply {addView(commands)}
        choices.addView(scrolling,LinearLayout.LayoutParams(-1,if(origins)
            activity.dp(minOf(48*commands.childCount, (activity.resources.configuration.screenHeightDp-110).coerceAtLeast(100)/2))
            else -2))
        if (origins) {
            choices.addView(TvStyle.text(activity, "Scegli un gruppo dalla lista", 16f, TvStyle.muted))
            choices.addView(picker.view, LinearLayout.LayoutParams(-1, 0, 1f))
            picker.bind(value.name) { offset -> value.origins.drop(offset).take(50) to value.origins.size }
        }
        host.push(choices, picker::close)
    }

    private class Holder(val row: LinearLayout, val label: OptionsRowView, val more: View) : RecyclerView.ViewHolder(row)
    private inner class Categories : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = entries.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int): Holder {
            val row = LinearLayout(activity).apply {
                layoutParams = RecyclerView.LayoutParams(-1, -2)
                gravity = Gravity.CENTER_VERTICAL
            }
            val label = OptionsRowView(activity, mobile, "") {}.apply {
                nextFocusRightId = View.NO_ID
                if (mobile) getChildAt(1)?.visibility = View.GONE
            }
            val more = if (mobile) MobileStyle.icon(activity, R.drawable.ic_mobile_more, "Opzioni") {}
                else TvVideoStyle.action(activity, "", R.drawable.ic_mobile_more, quiet = true) {}
            row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(more, LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)))
            return Holder(row, label, more)
        }
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val value = entries[position]
            val active = selected == value
            val notes = buildList {
                if (active) add(selectedOrigin?.let { "Selezionato · ${it.name}" } ?: "Selezionato")
                add(videoCount(value.count))
                if (order.pinned(value.name)) add("In alto") else if (order.used(value.name)) add("Recente")
                if (!genres && value.origins.size > 1) add("${value.origins.size} gruppi")
                if (!genres && value.origins.size == 1 && sources.size > 1) add(sourceName(value.origins.first().source))
                if (!genres && value.origins.size == 1 && value.name != value.label) add(value.name)
            }
            holder.label.bind(value.label, notes.joinToString(" · "))
            holder.label.isSelected = active
            if (mobile) holder.label.background = MobileStyle.ripple(activity, active)
            holder.label.setOnClickListener {
                if (!mobile) apply(value) else {
                    val previous = entries.indexOf(selected)
                    selected = value
                    selectedOrigin = null
                    if (previous >= 0) notifyItemChanged(previous)
                    notifyItemChanged(position)
                    updateConfirm()
                }
            }
            holder.more.contentDescription = "Opzioni per ${value.label}"
            holder.more.setOnClickListener { options(value) }
        }
    }
}
