package it.lumetv.app.ui

import android.app.AlertDialog
import android.database.sqlite.SQLiteFullException
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import it.lumetv.app.data.OnlineIndexStore
import it.lumetv.app.data.OnlineSettings
import it.lumetv.app.data.PersonalPlaylistRepository
import it.lumetv.app.data.VideoArtworkRepository
import it.lumetv.app.data.VideoProfiles
import it.lumetv.app.data.VideoStorageProfile
import it.lumetv.app.data.VideoStorageUsage
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.ui.mobile.MobileStyle
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.Locale

/** Opening the panel only measures files. Changing quotas and cleaning are explicit operations. */
internal class VideoStoragePanel(
    private val activity: ComponentActivity,
    private val repository: PersonalPlaylistRepository,
    scope: CoroutineScope,
    private val mobile: Boolean
) {
    private val app = activity.applicationContext
    private val work = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val host = CatalogPanelHost.get(activity)
    private val panel = CatalogPanelStyle.column(activity, mobile, "Spazio utilizzato") { host.back() }
    private val actions = column()
    private val breakdown = column()
    private val total = text("", 25f, TvStyle.white, true)
    private val free = text("", 15f)
    private val status = text("Calcolo dello spazio…", 15f, TvStyle.accent).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val allowance = text("", 14f)
    private lateinit var profileButton: TextView
    private var dialog: AlertDialog? = null
    private var busy = false
    private var selected = VideoStorageProfile.AUTO
    private var last: VideoStorageUsage? = null
    private val kids get() = VideoProfiles.get(app).active.value.kids

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun text(label: String, size: Float, color: Int = TvStyle.muted, bold: Boolean = false) =
        TvStyle.text(activity, label, size, color, bold)
    private fun LinearLayout.line(view: View, after: Int = 8) = addView(view, LinearLayout.LayoutParams(-1, -2).apply {
        bottomMargin = activity.dp(after)
    })
    private fun button(label: String, primary: Boolean = false, click: () -> Unit): TextView =
        CatalogPanelStyle.button(activity, mobile, label) { if (!busy) click() }.apply {
            maxLines = 2
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setTextSize(if (mobile) 16f else 15f)
            val foreground = if (primary) TvStyle.accent else TvStyle.white
            setTextColor(foreground)
            if (mobile) {
                background = MobileStyle.ripple(activity, selected = true)
            } else {
                background = TvStyle.focusBackground(activity, selected = true)
                setOnFocusChangeListener { view, focused ->
                    setTextColor(if (focused) TvStyle.background else foreground)
                    TvStyle.focusMotion(view, focused, 1.025f)
                }
            }
            actions.line(this, 7)
        }

    fun show() {
        val primary = ScrollView(activity).apply {
            addView(actions)
            isFillViewport = true
        }
        actions.setPadding(activity.dp(6), activity.dp(4), activity.dp(6), activity.dp(12))
        actions.line(total, 4)
        actions.line(free, 14)
        actions.line(status, 12)
        if (!kids) {
            button("Ottimizza spazio", primary = true) { optimize() }
            profileButton = button("Profilo di spazio") { choose() }
            actions.line(allowance, 12)
            button("Svuota cache video") { confirmClear() }
        }
        button("Aggiorna misure") { refresh() }
        if (mobile) {
            actions.line(breakdown)
            panel.addView(primary, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            val row = LinearLayout(activity)
            row.addView(primary, LinearLayout.LayoutParams(0, -1, 0.46f))
            val details = ScrollView(activity).apply {
                addView(breakdown)
                isFocusable = true
                background = TvStyle.rounded(TvStyle.surface, activity.dp(16).toFloat())
                setOnFocusChangeListener { _, focused ->
                    background = TvStyle.rounded(TvStyle.surface, activity.dp(16).toFloat(), TvStyle.accent,
                        if (focused) activity.dp(2) else 0)
                }
            }
            val inset = activity.dp(20)
            breakdown.setPadding(inset, inset, inset, inset)
            row.addView(details, LinearLayout.LayoutParams(0, -1, 0.54f).apply {leftMargin = inset})
            panel.addView(row, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        host.push(panel) {
            dialog?.dismiss()
            work.cancel()
        }
        refresh()
    }

    private fun choose() {
        val choices = VideoStorageProfile.entries
        val rows = choices.map {
            if (it == VideoStorageProfile.AUTO) "Automatico · in base al dispositivo"
            else "${it.label} · ${it.limitMiB} MiB per cache"
        }
        dialog = navigationAlert(activity).setTitle("Profilo di spazio")
            .setSingleChoiceItems(rows.toTypedArray(), choices.indexOf(selected)) { window, i ->
                window.dismiss()
                val choice = choices[i]
                if (choice != selected) runAction("Applico i limiti…") {
                    VideoStorageProfile.set(app, choice)
                    if (!trim()) pending
                    else if (VideoStorageProfile.effective(app) == VideoStorageProfile.SAVER)
                        "Profilo salvato. Usa Ottimizza spazio per ricomprimere le liste già presenti."
                    else "Profilo salvato."
                }
            }.setNegativeButton("Annulla", null).show()
    }

    private fun confirmClear() {
        dialog = navigationAlert(activity).setTitle("Svuotare la cache video?")
            .setMessage("Rimuove immagini, schede e cataloghi dei servizi per tutti i profili. Lume li scaricherà di nuovo. Liste, preferiti, riprese e associazioni manuali restano salvati.")
            .setNegativeButton("Annulla", null)
            .setPositiveButton("Svuota") { _, _ ->
                runAction("Pulizia in corso…") {
                    VideoArtworkRepository.maintain(app, clear = true)
                    val reclaimed = !app.getDatabasePath("video-metadata.sqlite").exists() ||
                        repository.videoMetadata.clearCache()
                    val cleared = !File(app.noBackupFilesDir, OnlineIndexStore.FILE_NAME).exists() ||
                        OnlineSettings.get(app).index.clearCache()
                    if (reclaimed && cleared) "Cache video svuotata."
                    else "Cache svuotata. Serve più spazio libero per ricompattare il database."
                }
            }.show()
    }

    private val pending = "Limiti applicati. Per ricompattare le schede serve più spazio libero."
    private suspend fun trim(): Boolean {
        VideoArtworkRepository.maintain(app)
        return !app.getDatabasePath("video-metadata.sqlite").exists() || repository.videoMetadata.applyStorageLimit()
    }

    private fun optimize() = runAction("Controllo liste e cache…") {
        val trimmed = trim()
        val count = repository.optimizeStorage { progress ->
            work.launch { if (busy) status.text = "$progress\nIndietro per interrompere." }
        }
        when {
            !trimmed -> pending
            count == 0 -> "Liste già ottimizzate. Cache controllate."
            count == 1 -> "Una lista ottimizzata."
            else -> "$count liste ottimizzate."
        }
    }

    private fun refresh() = runAction("Calcolo dello spazio…", readOnly = true) {
        if (kids) "Per gestire lo spazio passa a un profilo adulto."
        else "Ottimizza le liste e applica i limiti delle cache senza perdere preferiti o riprese."
    }

    private fun runAction(message: String, readOnly: Boolean = false, action: suspend () -> String) {
        if (busy || (!readOnly && kids)) return
        busy = true
        status.text = message
        (actions.parent as ScrollView).smoothScrollTo(0, 0)
        work.launch {
            try {
                val result = try {
                    withContext(Dispatchers.IO) { action() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SQLiteFullException) {
                    "Spazio insufficiente. Libera spazio e riprova."
                } catch (io: IOException) {
                    if (io.message?.contains("spazio", true) == true)
                        "Spazio insufficiente. La lista è al sicuro. Libera spazio e riprova."
                    else "Impossibile completare l’operazione. Le liste salvate restano disponibili."
                } catch (_: Exception) {
                    "Operazione non completata. Riprova."
                }
                val mode = withContext(Dispatchers.IO) {
                    Triple(VideoStorageUsage.measure(app, repository.state.value), VideoStorageProfile.selected(app),
                        VideoStorageProfile.effective(app))
                }
                val saved = (last?.total ?: 0L) - mode.first.total
                last = mode.first
                selected = mode.second
                showUsage(mode.first, mode.third)
                status.text = if (!readOnly && saved >= 1024 * 1024) "$result Hai liberato ${size(saved)}." else result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status.text = "Misure non disponibili. Riprova."
            } finally { busy = false }
        }
    }

    private fun size(bytes: Long): String = when {
        bytes <= 0L -> "0 MiB"
        bytes < 1024 * 1024L -> "< 1 MiB"
        bytes < 1024 * 1024 * 1024L -> String.format(Locale.ITALY, "%.1f MiB", bytes / 1048576.0)
        else -> String.format(Locale.ITALY, "%.2f GiB", bytes / 1073741824.0)
    }

    private fun showUsage(usage: VideoStorageUsage, resolved: VideoStorageProfile) {
        total.text = "${size(usage.total)} di dati"
        free.text = "${size(usage.available)} liberi sul dispositivo"
        if (::profileButton.isInitialized) {
            profileButton.text = "Profilo · ${selected.label}"
            val prefix = if (selected == VideoStorageProfile.AUTO) "${resolved.label} attivo. " else ""
            allowance.text = "${prefix}${resolved.limitMiB} MiB per le immagini e ${resolved.limitMiB} MiB per le schede. I file meno recenti oltre il limite vengono rimossi."
        }
        fun heading(title: String) {
            breakdown.line(text(title, 17f, TvStyle.white, true).apply {
                ViewCompat.setAccessibilityHeading(this, true)
            }, 12)
        }
        fun row(label: String, bytes: Long) {
            breakdown.line(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(text(label, 15f), LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = activity.dp(10) })
                addView(text(size(bytes), 15f, TvStyle.white), LinearLayout.LayoutParams(-2, -2))
            }, 12)
        }
        breakdown.removeAllViews()
        heading("Spazio per categoria")
        row("Liste e indici", usage.lists.sumOf { it.second })
        row("Immagini video", usage.artwork)
        row("Schede e cataloghi online", usage.metadata)
        row("Guide TV", usage.guides)
        row("File temporanei", usage.temporary)
        row("Loghi e riprese", usage.other)
        if (usage.lists.isNotEmpty() && !kids) {
            heading("Le mie liste")
            usage.lists.forEach { (name, bytes) -> row(name, bytes) }
        }
        breakdown.line(text("Stima delle categorie mostrate. I file temporanei possono includere un download o una riproduzione in corso.", 13f))
    }
}
