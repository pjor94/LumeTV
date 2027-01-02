package it.lumetv.app.ui

import it.lumetv.app.data.VideoProfiles
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import it.lumetv.app.data.PersonalPlaylistRepository
import it.lumetv.app.data.VideoItem
import it.lumetv.app.data.VideoQuery
import it.lumetv.app.ui.TvStyle.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The same explicit choice is used before playback and after a failed VOD request. */
internal class VideoVersions(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val repository: PersonalPlaylistRepository,
    private val mobile: Boolean,
    private val allowed: Set<String>,
    private val select: (VideoItem) -> Unit
) {
    fun show(source: String, id: String) = open(true) {
        repository.videos(VideoQuery(source=source,id=id,collapseSeries=false,limit=1)).rows.firstOrNull()
    }

    fun show(current: VideoItem) = open(false) { current }

    private fun open(retry: Boolean, load: suspend () -> VideoItem?) {
        if (activity.isFinishing || activity.isDestroyed) return
        val profiles = VideoProfiles.get(activity)
        val visit = profiles.selection
        val dialog = ComponentDialog(activity, android.R.style.Theme_Material_Dialog_NoActionBar)
        val column = CatalogPanelStyle.column(activity, mobile, if (retry) "Altre versioni" else "Versioni disponibili") { dialog.dismiss() }
        val status = TvStyle.text(activity, "Cerco nelle tue liste…", 15f, TvStyle.muted).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = activity.dp(48)
        }
        column.tag = "video_versions_dialog"
        column.addView(status)
        dialog.setContentView(column)
        var job: Job? = null
        var picker: ContinuousPicker<VideoItem>? = null
        dialog.setOnDismissListener { job?.cancel(); picker?.close() }
        dialog.withTvNavigation(activity).show()
        val config = activity.resources.configuration
        dialog.window?.setLayout(activity.dp((config.screenWidthDp-24).coerceIn(200,640)),
            activity.dp((config.screenHeightDp-60).coerceIn(190,520)))
        job = scope.launch {
            try {
                val current = load()
                if (visit != profiles.selection) { dialog.dismiss(); return@launch }
                if (current == null || current.versionKey.isBlank()) {
                    status.text = "Non ci sono altre versioni disponibili nelle liste abilitate."
                    return@launch
                }
                val query = VideoQuery(sources=allowed,versionKey=current.versionKey,collapseSeries=false,limit=50)
                val first = repository.videos(query)
                if (first.total < 2) {
                    status.text = "Non ci sono altre versioni disponibili nelle liste abilitate."
                    return@launch
                }
                val sources = repository.state.value.filter { it.id in repository.videoSources.value && it.id in allowed }
                val names = sources.associate { source ->
                    val same = sources.filter { it.name == source.name }
                    source.id to if (same.size>1) "${source.name} · ${same.indexOf(source)+1}" else source.name
                }
                status.text = current.displayTitle
                val versions = ContinuousPicker<VideoItem>(activity,scope,mobile,{ item ->
                    versionLabel(item,names[item.source],item.key==current.key,retry)
                }) { item ->
                    dialog.dismiss()
                    if (visit == profiles.selection && item.source in allowed && (retry || item.key != current.key)) select(item)
                }
                picker = versions
                column.addView(versions.view,LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,0,1f))
                versions.bind(query) { offset ->
                    val page = if (offset==0) first else repository.videos(query.copy(offset=offset))
                    page.rows to page.total
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { status.text = "Non riesco a leggere le versioni. Riprova tra poco." }
        }
    }

    companion object {
        internal fun versionLabel(item:VideoItem, source:String?, current:Boolean, retry:Boolean) = listOfNotNull(
            if (!current) null else if (retry) "Riprova" else "Selezionata",
            source ?: "Lista non disponibile",item.quality.ifBlank { null },item.language.ifBlank { null },
            item.year?.toString(),item.duration.takeIf {it>=60_000}?.let {"${it/60_000} min"},
            if(item.completed) "Visto" else if(item.resume>0) "Riprendi da ${videoTime(item.resume)}" else null
        ).joinToString(" · ")
    }
}
