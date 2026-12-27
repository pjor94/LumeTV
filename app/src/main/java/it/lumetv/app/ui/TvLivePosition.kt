package it.lumetv.app.ui

import android.content.Context
import android.os.Handler
import androidx.core.content.edit
import it.lumetv.app.data.ChannelRepository
import it.lumetv.app.data.PersonalCatalogQuery
import it.lumetv.core.MediaKind
import kotlinx.coroutines.CancellationException

/** One checkpoint per device. Never serialize the playlist, a provider URL or search terms. */
internal class TvLivePosition(context: Context, private val handler: Handler) {
    private val store = context.getSharedPreferences("lume", Context.MODE_PRIVATE)
    data class Anchor(val source: String, val channel: String, val group: String?, val position: Int, val section: String)
    private var pending: Anchor? = null
    private val write = Runnable { flush() }

    fun remember(anchor: Anchor) {
        if (anchor == pending) return
        pending = anchor
        handler.removeCallbacks(write)
        handler.postDelayed(write, 450)
    }

    fun flush() {
        handler.removeCallbacks(write)
        val a = pending ?: return
        pending = null
        store.edit {
            putString("tv_anchor_source", a.source)
            putString("tv_anchor_channel", a.channel)
            putString("tv_anchor_group", a.group)
            putInt("tv_anchor_position", a.position)
            putString("tv_anchor_section", a.section)
        }
    }

    /** The query, not the saved ordinal, determines visibility after a provider refresh. */
    suspend fun resolve(repository: ChannelRepository, source: String, group: String?): Anchor? {
        if (store.getString("tv_anchor_source", null) != source) return null
        val id = store.getString("tv_anchor_channel", null) ?: return null
        val ordinal = store.getInt("tv_anchor_position", 0).coerceAtLeast(0)
        val fallback = if (store.getString("tv_anchor_group", null) == group) ordinal else 0
        val section = store.getString("tv_anchor_section", null) ?: "Tutti"
        // These short lists are resolved by ID in the adapter after their first page arrives.
        if (source == "builtin" || section != "Tutti")
            return Anchor(source, id, group, fallback, section)
        return try {
            val channel = repository.find(id)?.takeIf { it.sourceId == source && !it.isRadio && !it.isVod }
            val index = if (channel == null) fallback else repository.personal.catalogPosition(
                channel, query = repository.live.query(PersonalCatalogQuery(source = source, kind = MediaKind.TV, group = group))
            )
            Anchor(source, id, group, index.coerceAtLeast(0), section)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}
