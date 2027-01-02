package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.VodMediaType
import org.json.JSONArray
import org.json.JSONObject

internal fun OnlineTitle.validEntry(): Boolean {
    if (title.isBlank() || sources.isEmpty()) return false
    if (nativeIds.isNotEmpty()) return officialUrl == null && id == 0 && nativeIds.keys == sources && sources.all { validVodId(nativeIds[it].orEmpty()) }
    return if (officialUrl == null) id > 0 else sources == setOf(OnlineSource.LA7) &&
        Regex("https://www[.]la7play[.]it/[a-z0-9-]+").matches(officialUrl)
}

/** Separate from playlist IDs and any device's service logins. Profile deletion clears these too. */
internal object OnlineFavorites {
    private const val PREFIX = "online.saved."
    private const val SEQUENCE = "online.saveSequence"

    // Keep the original preference key and single-object format unless two editions
    // share the title, year and type. Each edition retains its own order and sources.
    private fun editions(value: String?): List<JSONObject> {
        if (value == null) return emptyList()
        return runCatching {
            if (value.startsWith('[')) JSONArray(value).objects() else listOf(JSONObject(value))
        }.getOrDefault(emptyList())
    }

    private fun List<JSONObject>.matching(item: OnlineTitle): List<JSONObject> {
        if (item.nativeIds.isEmpty()) return this // Legacy TMDB or LA7 key.
        val compatible = filter { saved ->
            val refs = saved.optJSONObject("refs") ?: return@filter false
            item.sources.any { refs.has(it.name) } &&
                item.nativeIds.all { (source, id) -> !refs.has(source.name) || refs.optString(source.name) == id }
        }
        // A filtered source can identify a merged card. If there are multiple matches,
        // remove only the bookmarks fully represented by the displayed card.
        if (compatible.size < 2) return compatible
        return compatible.filter { saved ->
            saved.getJSONObject("refs").keys().asSequence().all { name -> item.sources.any { it.name == name } }
        }
    }

    fun list(context: Context, services: Set<OnlineSource>? = null): List<OnlineTitle> {
        val profiles = VideoProfiles.get(context)
        val settings = OnlineSettings.get(context)
        val enabled = settings.enabled.value.filter { (services == null || it in services) && settings.active(it) }
        val visit = profiles.selection
        val stored = synchronized(profiles) {
            if (profiles.active.value.kids) return emptyList()
            profiles.prefs.all
        }
        return stored.entries.flatMap { (key, value) ->
            if (!key.startsWith(PREFIX) || value !is String) return@flatMap emptyList()
            editions(value).mapNotNull { json ->
                runCatching {
                    val names = json.getJSONArray("sources")
                    val sources = (0 until names.length()).mapNotNull { index ->
                        enabled.firstOrNull { it.name == names.optString(index) }
                    }.toSet()
                    val item = OnlineTitle(
                        id = json.getInt("id"), type = VodMediaType.valueOf(json.getString("type")),
                        title = json.getString("title"), year = json.optInt("year").takeIf { it > 0 },
                        description = json.optString("description"), posterPath = json.optString("poster"),
                        backdropPath = json.optString("backdrop"), sources = sources,
                        nativeIds = sources.mapNotNull { source ->
                            json.optJSONObject("refs")?.optString(source.name)?.takeIf(::validVodId)?.let { source to it }
                        }.toMap(),
                        officialUrl = json.optString("page").takeIf { it.isNotBlank() },
                        catalogSavedAt = if (services == null) null else json.optLong("savedAt").takeIf { it > 0 }
                    )
                    require(item.validEntry() && key == PREFIX + item.key)
                    json.getLong("order") to item
                }.getOrNull()
            }
        }.sortedByDescending { it.first }.map { it.second }
            .takeIf { visit == profiles.selection && enabled.all(settings::active) }.orEmpty()
    }

    fun contains(context: Context, item: OnlineTitle): Boolean {
        val profiles = VideoProfiles.get(context)
        return synchronized(profiles) {
            !profiles.active.value.kids && item.validEntry() &&
                item.sources.any { it in OnlineSettings.get(context).enabled.value } &&
                editions(profiles.prefs.getString(PREFIX + item.key, null)).matching(item).isNotEmpty()
        }
    }

    fun toggle(context: Context, item: OnlineTitle): Boolean {
        val profiles = VideoProfiles.get(context)
        return synchronized(profiles) {
            val enabled = OnlineSettings.get(context).enabled.value
            if (profiles.active.value.kids || !item.validEntry() || item.sources.none { it in enabled }) return false
            val prefs = profiles.prefs
            val key = PREFIX + item.key
            val entries = editions(prefs.getString(key, null))
            val existing = entries.matching(item)
            val editor = prefs.edit()
            val updated = if (existing.isEmpty()) {
                val order = prefs.getLong(SEQUENCE, 0) + 1
                val value = JSONObject().put("order", order).put("savedAt", System.currentTimeMillis()).put("id", item.id).put("type", item.type.name)
                    .put("title", item.title).put("year", item.year).put("page", item.officialUrl)
                    .put("refs", JSONObject(item.nativeIds.mapKeys { it.key.name }))
                    .put("poster", item.posterPath.substringBefore('?')).put("backdrop", item.backdropPath.substringBefore('?'))
                    .put("description", item.description.takeIf { it.length <= 800 })
                    .put("sources", JSONArray(item.sources.map { it.name }))
                editor.putLong(SEQUENCE, order)
                entries + value
            } else entries - existing
            when (updated.size) {
                0 -> editor.remove(key)
                1 -> editor.putString(key, updated.single().toString())
                else -> editor.putString(key, JSONArray(updated).toString())
            }.apply()
            profiles.changed()
            existing.isEmpty()
        }
    }
}
