package it.lumetv.app.ui

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.ChannelRepository
import it.lumetv.app.ui.TvStyle.dp
import kotlinx.coroutines.CoroutineScope

/** A separate, bounded list of groups. Browsing it never changes the channel query until OK. */
internal class TvLiveGroupRail(
    context: Context,
    scope: CoroutineScope,
    private val repository: ChannelRepository,
    private val choose: (String?) -> Unit,
    private val search: () -> Unit,
    private val leave: () -> Unit,
    private val toolbar: () -> Unit,
    private val visibilityChanged: () -> Unit
) : LinearLayout(context) {
    private val manager = LinearLayoutManager(context)
    private val list = RecyclerView(context)
    private var selected: String? = null
    private var lastPosition = 0
    private var enabledForCatalog = false
    private var sourceKey: String? = null
    private val all = row("Tutti i gruppi") { choose(null) }
    private val find = row("Cerca gruppi", search)
    private val rows = Rows()
    private val data: ContinuousCatalog<Pair<String, Int>> = ContinuousCatalog(scope, blockSize = 64, initialDelay = 0) { change ->
        list.post {
            if (sourceKey == null || !enabledForCatalog) return@post
            if (change.sizeChanged) rows.notifyDataSetChanged()
            else if (change.start < dataSize()) rows.notifyItemRangeChanged(
                change.start, minOf(change.count, dataSize() - change.start)
            )
            val display = if (dataSize() > 0 || selected != null || failed()) VISIBLE else GONE
            if (display != visibility) {
                val restore = hasFocus()
                visibility = display
                visibilityChanged()
                if (restore && display == GONE) leave()
            }
            find.text = if (failed()) "Riprova" else "Cerca gruppi"
        }
    }

    private fun dataSize() = data.size
    private fun failed() = data.hasError

    init {
        tag = "tv_live_groups"
        orientation = VERTICAL
        visibility = GONE
        setPadding(context.dp(3), context.dp(4), context.dp(8), context.dp(3))
        addView(find, LayoutParams(-1, -2))
        find.setOnClickListener { if (data.hasError) data.retry() else search() }
        addView(all, LayoutParams(-1, -2))
        addView(list, LayoutParams(-1, 0, 1f))
        list.layoutManager = manager
        list.itemAnimator = null
        list.adapter = rows
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val first = manager.findFirstVisibleItemPosition()
                if (first >= 0) data.viewport(first, manager.findLastVisibleItemPosition())
            }
        })
    }

    private fun row(name: String, action: () -> Unit) = TvStyle.button(context, name, action = action).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        textSize = 14f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(context.dp(10), context.dp(7), context.dp(6), context.dp(7))
    }

    private class Holder(val title: TextView) : RecyclerView.ViewHolder(title)

    private inner class Rows : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = data.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val text = row("") {}
            text.layoutParams = RecyclerView.LayoutParams(-1, -2)
            val h = Holder(text)
            val focus = text.onFocusChangeListener
            text.setOnFocusChangeListener { v, active ->
                focus?.onFocusChange(v, active)
                if (active && h.bindingAdapterPosition >= 0) lastPosition = h.bindingAdapterPosition
            }
            text.setOnClickListener {
                val pos = h.bindingAdapterPosition
                if (pos >= 0) data.peek(pos)?.let { choose(it.first) } ?: data.retry(pos)
            }
            return h
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = data.peek(position)
            holder.title.apply {
                text = item?.first ?: if (data.failedAt(position)) "Riprova" else "…"
                contentDescription = item?.let { (name, n) -> "$name, ${context.liveChannelCount(n)}" }
                TvStyle.setButtonSelected(this, item != null && item.first == selected)
            }
        }
    }

    fun bind(source: String?, group: String?) {
        if (source == null) {
            if (enabledForCatalog) {
                enabledForCatalog = false
                visibility = GONE
                data.pause()
            }
            return
        }
        val changed = sourceKey != source
        if (changed) {
            sourceKey = source
            val pages = TvGroupPages(repository, source)
            data.bind(Triple(source, repository.personal.version.value, repository.personalization.revision.value)) { offset ->
                pages.page(offset, data.blockSize)
            }
            lastPosition = 0
            manager.scrollToPositionWithOffset(0, 0)
        } else if (!enabledForCatalog) data.resume()
        enabledForCatalog = true
        if (changed || selected != group) {
            val old = selected
            selected = group
            TvStyle.setButtonSelected(all, group == null)
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i) as TextView
                if (child.text == old || child.text == group) TvStyle.setButtonSelected(child, child.text == group)
            }
            if (group == null) manager.scrollToPositionWithOffset(0, 0)
        }
        visibility = if (data.size > 0 || data.loading || group != null || data.hasError) VISIBLE else GONE
    }

    fun invalidateGroups() {
        sourceKey = null
        data.close()
        rows.notifyDataSetChanged()
    }

    fun enter(): Boolean {
        if (!isShown) return false
        if (selected == null) return all.requestFocus()
        val target = data.indexOf { it.first == selected } ?: lastPosition
        if (manager.findViewByPosition(target)?.requestFocus() == true) return true
        if (target in 0 until data.size) {
            manager.scrollToPositionWithOffset(target, 0)
            list.post { if (isShown && hasFocus()) manager.findViewByPosition(target)?.requestFocus() }
        }
        return all.requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.hasNoModifiers()) {
            when {
                event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> { leave(); return true }
                event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                    event.keyCode == KeyEvent.KEYCODE_DPAD_UP && find.hasFocus() -> { toolbar(); return true }
                event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && all.hasFocus() && list.childCount == 0 -> return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
