// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.playlists

import android.graphics.Rect
import android.view.View
import android.view.inspector.WindowInspector
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.VideoItem
import it.lumetv.app.ui.UnifiedVideoGrid
import it.lumetv.app.ui.VideoEntry
import it.lumetv.app.ui.VideoPosterAdapter

/** Main-thread probes of the actual adapter, including rows not currently attached. The common
 * list is reused between queries, so the view's identity cannot attest that a query completed. */
internal fun View.catalogGrid(): RecyclerView? =
    findViewWithTag<RecyclerView>("online_grid")?.takeIf { it.isShown }

internal fun RecyclerView.videoEntries(): List<VideoEntry> =
    (adapter as? UnifiedVideoGrid)?.currentList.orEmpty()

internal fun View.videoHome() = catalogGrid()?.videoEntries()?.firstOrNull() is VideoEntry.Carousel

internal fun RecyclerView.videoRows() = videoEntries().filterIsInstance<VideoEntry.Heading>()

internal fun RecyclerView.personalVideoAt(position: Int): VideoItem? = when (val rows = adapter) {
    // Inside a series, seasons and episode details still use the episode adapter.
    is VideoPosterAdapter -> rows.catalog?.peek(position) ?: rows.items.getOrNull(position)
    else -> (videoEntries().getOrNull(position) as? VideoEntry.Card)?.personal?.firstOrNull()
}

/** One poll step. The unified grid appends real cards instead of placeholders. */
internal fun RecyclerView.showVideoAt(target: Int): Boolean {
    if (target < 0 || !isShown || hasPendingAdapterUpdates()) return false
    val entries = videoEntries()
    val position = minOf(target, entries.lastIndex)
    if (position < 0 || entries[position] !is VideoEntry.Card) return false
    val holder = findViewHolderForAdapterPosition(position)
    if (holder == null || !holder.itemView.getGlobalVisibleRect(Rect())) {
        (layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position, 0)
        return false
    }
    return position == target
}

/** Re-evaluate the position on each pass because loading a shelf can insert or remove a row. */
internal fun View.openVideoRow(title: String): Boolean {
    val grid = catalogGrid() ?: return false
    val position = grid.videoEntries().indexOfFirst { it is VideoEntry.Heading && it.title == title }
    if (position < 0 || grid.hasPendingAdapterUpdates()) return false
    val heading = grid.videoEntries()[position] as VideoEntry.Heading
    val row = grid.findViewHolderForAdapterPosition(position)?.itemView
    val button = row?.findViewWithTag<View>("video_more_" + (heading.destination ?: heading.rowKey))
    if (button == null || !button.isShown || !button.getGlobalVisibleRect(Rect())) {
        (grid.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position, 0)
        return false
    }
    return button.isEnabled && button.contentDescription == "Vedi tutti · $title" && button.performClick()
}

internal fun View.pressVideoButton(tag: String): Boolean {
    val button = findViewWithTag<View>(tag) ?: return false
    if (!button.isShown || !button.isEnabled || !button.isClickable || button.width == 0) return false
    button.requestRectangleOnScreen(Rect(0, 0, button.width, button.height), true)
    if (!button.isInTouchMode) button.requestFocus()
    return button.performClick()
}

/** Dialog actions must come from the frontmost window, never from controls behind a sheet. */
internal fun pressVideoDialog(tag: String): Boolean =
    WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.hasWindowFocus() }
        ?.pressVideoButton(tag) == true
