package it.lumetv.app.ui

import android.content.Context
import androidx.core.content.edit

enum class TvLiveView(val label: String) {
    GRID("Griglia"), NOW_NEXT("Ora e Dopo"), GROUPS("Per gruppi")
}

enum class TvLiveSize(val label: String) {
    COMPACT("Compatta"), NORMAL("Normale"), LARGE("Grande")
}

enum class TvLiveOpening(val label: String) {
    FIRST("Prima riga"), LAST("Ultimo canale selezionato"), FAVORITES("Preferiti"),
    RESUME("Riprendi la diretta")
}

enum class TvLiveProgrammes(val label: String) {
    AUTO("Automatiche"), ALWAYS("Sempre visibili"), HIDDEN("Nascoste")
}

/** Local to the TV interface. A layout change never changes a source, filter or catalog query. */
internal class TvLivePreferences(context: Context) {
    private val store = context.getSharedPreferences("lume", Context.MODE_PRIVATE)

    private fun <T : Enum<T>> read(key: String, choices: List<T>, default: T): T {
        val saved = store.getString(key, null) ?: return default
        return choices.firstOrNull { it.name == saved } ?: default
    }

    var view: TvLiveView
        get() = read("tv_live_view", TvLiveView.entries,
            if (store.getBoolean("tv_live_list", false)) TvLiveView.NOW_NEXT else TvLiveView.GRID)
        set(value) = store.edit {
            putString("tv_live_view", value.name)
            // Preserve a usable layout when switching back to a build with two layouts.
            putBoolean("tv_live_list", value != TvLiveView.GRID)
        }

    var size: TvLiveSize
        get() = read("tv_live_size", TvLiveSize.entries, TvLiveSize.NORMAL)
        set(value) = store.edit { putString("tv_live_size", value.name) }

    var opening: TvLiveOpening
        get() = read("tv_live_opening", TvLiveOpening.entries, TvLiveOpening.RESUME)
        set(value) = store.edit { putString("tv_live_opening", value.name) }

    var programmes: TvLiveProgrammes
        get() = read("tv_live_programmes", TvLiveProgrammes.entries, TvLiveProgrammes.AUTO)
        set(value) = store.edit { putString("tv_live_programmes", value.name) }

    var showNumbers: Boolean
        get() = store.getBoolean("tv_live_numbers", true)
        set(value) = store.edit { putBoolean("tv_live_numbers", value) }

    var reducedMotion: Boolean
        get() = store.getBoolean("tv_live_reduced_motion", false)
        set(value) = store.edit { putBoolean("tv_live_reduced_motion", value) }
}
