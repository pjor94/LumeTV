package it.lumetv.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import it.lumetv.app.R
import it.lumetv.app.ui.TvStyle.dp

enum class TvOption(val label: String, val description: String) {
    VIEW("Vista canali", "Scegli come mostrare i canali su questa TV. Il numero e l’ordine dei canali rimangono invariati."),
    OPENING("All’apertura", "Scegli se riprendere la diretta o sfogliare i canali quando avvii l’app."),
    MANAGE("Ordine e gruppi", "Sposta, rinomina e numera i canali della lista. Organizza i gruppi e le varianti."),
    SIZE("Dimensione canali", "Scegli la dimensione delle righe e delle tessere. Il testo segue anche le impostazioni della TV."),
    NUMBERS("Numerazione", "Mostra o nascondi i numeri nella lista. Puoi sempre digitarli sul telecomando."),
    PROGRAMMES("Informazioni sui programmi", "Scegli quando mostrare il palinsesto nella lista dei canali."),
    MOTION("Animazioni", "Riduci le animazioni di selezione in Canali e Opzioni."),
    PLAYLISTS("Le mie liste", "Aggiungi e gestisci liste personali M3U per TV e radio, tramite indirizzo HTTP/HTTPS o file."),
    SERVICES("Servizi video", "Scegli i cataloghi e gestisci gli account RaiPlay e Mediaset Infinity."),
    METADATA("Informazioni sui video", "Gestisci trama, cast e immagini da TMDB e le schede conservate sul dispositivo."),
    STORAGE("Spazio utilizzato", "Verifica le dimensioni delle liste e delle cache video. Riduci lo spazio occupato senza perdere preferiti e riprese."),
    CHANNELS("Preferiti e nascosti", "Riordina i preferiti di TV e radio. Nascondi i canali dal catalogo, dalla guida e dal cambio canale o ripristinali."),
    BACKUP("Backup e ripristino", "Crea un file protetto da password con liste, preferiti e riprese o scegli quali dati recuperare."),
    INTERFACE("Interfaccia", "Passa all’interfaccia per TV o smartphone oppure lascia il riconoscimento automatico."),
    NAVIGATION("Navigazione", "Scegli se sentire un clic quando ti sposti con le frecce o premi OK sul telecomando."),
    ZAPPING("CH+/CH−", "Scegli se i tasti di cambio canale scorrono tutte le emittenti o soltanto i preferiti."),
    COMPANION("Collega telefono", "Apri Telecomando sul telefono e inquadra il QR per collegarti. Gestisci qui anche i telefoni autorizzati."),
    AURA("Collegamento con AURA", "Gestisci la condivisione di canali, preferiti e guida con AURA su questa TV."),
    HOME("Canali nella Home", "Mostra fino a 24 canali del catalogo integrato nella Home di Android TV sui dispositivi compatibili."),
    UPDATES("Aggiornamenti", "Controlla se è disponibile una nuova versione di Lume TV e scegli se partecipare al programma beta."),
    ABOUT("Informazioni", "Consulta la versione e lo stato del catalogo e della guida. Condividi Lume TV o apri il progetto su GitHub tramite QR."),
    LICENSES("Licenze e avvisi", "Leggi i crediti, le licenze del software e i riferimenti ai sorgenti."),
}

internal enum class TvSettingsSection(val label: String, vararg val items: TvOption) {
    CHANNELS("Canali", TvOption.VIEW, TvOption.OPENING, TvOption.ZAPPING, TvOption.MANAGE,
        TvOption.CHANNELS, TvOption.HOME, TvOption.SIZE, TvOption.NUMBERS, TvOption.PROGRAMMES),
    PLAYLISTS("Liste e spazio", TvOption.PLAYLISTS, TvOption.STORAGE, TvOption.BACKUP),
    VIDEO("Video", TvOption.SERVICES, TvOption.METADATA),
    INTERFACE("Interfaccia e telecomando", TvOption.INTERFACE, TvOption.NAVIGATION, TvOption.MOTION),
    CONNECTIONS("Collegamenti", TvOption.COMPANION, TvOption.AURA),
    APP("App e aggiornamenti", TvOption.UPDATES, TvOption.ABOUT, TvOption.LICENSES)
}

/** The two D-pad columns remember the option by name, never by its screen position. */
@SuppressLint("ViewConstructor")
class TvOptionsView(context: Context, private val choose: (TvOption) -> Unit) : FrameLayout(context) {
    private val sections = TvSettingsSection.entries
    private var section = sections.first()
    private var inSections = true
    private val lastOption = mutableMapOf<TvSettingsSection, TvOption>()
    private val selected get() = lastOption[section] ?: section.items.first()
    private var navigation = emptyList<View>()
    private var optionsTab: View? = null
    private val preferences by lazy { TvLivePreferences(context) }
    private var values: Map<TvOption, String> = emptyMap()
    private val compact = resources.configuration.screenWidthDp < 760 || resources.configuration.fontScale > 1.15f
    private val rowHeight = context.dp(if (resources.configuration.screenHeightDp < 500) 46 else 50)
    private val sectionsList = column()
    private val settingsList = column()
    private val settingsScroll = scrolling(settingsList)
    private val sectionViews = linkedMapOf<TvSettingsSection, TextView>()
    private val rows = linkedMapOf<TvOption, SettingRow>()
    private val position = TvStyle.text(context, "", 14f, LiveOverlayStyle.secondary).apply {
        fontFeatureSettings = "tnum"
    }
    private val detail = TvStyle.text(context, "", 14f, LiveOverlayStyle.secondary).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val hints = TvStyle.text(context, "", 12f, TvStyle.muted)
    private val previewSlot = FrameLayout(context)
    private val preview = scrolling(previewSlot).apply { visibility = GONE }
    private var previewOpen: View? = null
    private var previewStop: View? = null

    init {
        id = R.id.tv_options
        ViewCompat.setAccessibilityPaneTitle(this, "Opzioni")
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val heading = TvStyle.text(context, "Opzioni", if (compact) 24f else 30f, bold = true)
        ViewCompat.setAccessibilityHeading(heading, true)
        content.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
            addView(position)
        })
        val body = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        body.addView(scrolling(sectionsList), LinearLayout.LayoutParams(0, -1, .34f))
        body.addView(View(context).apply { setBackgroundColor(0x24FFFFFF) },
            LinearLayout.LayoutParams(context.dp(1), -1).apply { marginEnd = context.dp(14) })
        body.addView(settingsScroll, LinearLayout.LayoutParams(0, -1, .66f))
        body.addView(preview, LinearLayout.LayoutParams(context.dp(if (compact) 190 else 230), -1).apply {
            marginStart = context.dp(12)
        })
        content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = context.dp(12) })
        content.addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        content.addView(hints, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
        addView(content, LayoutParams(-1, -1))

        sections.forEachIndexed { index, item ->
            val button = TvStyle.button(context, item.label) {
                showSection(item)
                focusRow()
            }.apply {
                id = generateViewId()
                textSize = if (compact) 15f else 17f
                minimumHeight = rowHeight
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(context.dp(14), context.dp(7), context.dp(10), context.dp(7))
                contentDescription = "Sezione " + item.label
                setOnFocusChangeListener { view, focused ->
                    if (focused) {
                        inSections = true
                        showSection(item)
                    }
                    setTextColor(if (focused) TvStyle.background else if (isSelected) TvStyle.accent else TvStyle.white)
                    TvStyle.focusMotion(view, focused, 1.012f)
                }
                arrows { key ->
                    when (key) {
                        KeyEvent.KEYCODE_DPAD_UP -> if (index == 0) optionsTab else sectionViews[sections[index - 1]]
                        KeyEvent.KEYCODE_DPAD_DOWN -> sections.getOrNull(index + 1)?.let(sectionViews::get)
                        KeyEvent.KEYCODE_DPAD_RIGHT -> rows[selected]
                        else -> null
                    }
                }
            }
            sectionViews[item] = button
            sectionsList.addView(button, rowParams(index))
        }
        showSection(section)
    }

    private fun column() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipToPadding = false
        setPadding(context.dp(4), context.dp(3), context.dp(4), context.dp(3))
    }

    private fun rowParams(index: Int) = LinearLayout.LayoutParams(-1, -2).apply {
        if (index > 0) topMargin = context.dp(5)
    }

    private fun scrolling(child: View) = ScrollView(context).apply {
        isSaveEnabled = false
        isSmoothScrollingEnabled = false
        isFocusable = false
        addView(child, LayoutParams(-1, -2))
    }

    // Consume arrows even at a boundary. Otherwise a ScrollView can scroll the focused
    // item off-screen, or Android can pick an unrelated control in the player.
    private fun View.arrows(target: (Int) -> View?) {
        setOnKeyListener { _, key, event ->
            if (event.action != KeyEvent.ACTION_DOWN || !event.hasNoModifiers() ||
                key !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) false
            else {
                target(key)?.requestFocus()
                true
            }
        }
    }

    private fun showSection(next: TvSettingsSection) {
        if (section != next || rows.isEmpty()) {
            section = next
            sectionViews.forEach { (item, view) ->
                TvStyle.setButtonSelected(view, item == next)
                if (!view.isFocused) view.setTextColor(if (item == next) TvStyle.accent else TvStyle.white)
            }
            settingsList.removeAllViews()
            settingsScroll.scrollTo(0, 0)
            rows.clear()
            section.items.forEachIndexed { index, item ->
                val row = SettingRow(item).apply {
                    arrows { key ->
                        when (key) {
                            KeyEvent.KEYCODE_DPAD_UP -> if (index == 0) optionsTab else rows[section.items[index - 1]]
                            KeyEvent.KEYCODE_DPAD_DOWN -> section.items.getOrNull(index + 1)?.let(rows::get)
                            KeyEvent.KEYCODE_DPAD_LEFT -> sectionViews[section]
                            else -> previewOpen
                        }
                    }
                }
                rows[item] = row
                settingsList.addView(row, rowParams(index))
            }
        }
        describe()
    }

    private inner class SettingRow(val option: TvOption) : LinearLayout(this@TvOptionsView.context) {
        private val value = TvStyle.text(context, "", if (compact) 13f else 15f, LiveOverlayStyle.secondary).apply {
            gravity = Gravity.END
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        init {
            val label = TvStyle.text(context, option.label, if (compact) 15f else 17f, bold = true)
            id = generateViewId()
            tag = "tv_option_${option.name}"
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = rowHeight
            isFocusable = true
            isClickable = true
            isSaveEnabled = false
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
            background = TvStyle.focusBackground(context)
            TvStyle.buttonSemantics(this)
            label.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            value.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(label, LinearLayout.LayoutParams(0, -2, .54f).apply { marginEnd = context.dp(8) })
            addView(value, LinearLayout.LayoutParams(0, -2, .46f))
            setOnFocusChangeListener { view, focused ->
                label.setTextColor(if (focused) TvStyle.background else TvStyle.white)
                value.setTextColor(if (focused) TvStyle.raised else LiveOverlayStyle.secondary)
                TvStyle.focusMotion(view, focused, 1.012f)
                if (focused) {
                    inSections = false
                    lastOption[section] = option
                    describe()
                }
            }
            setOnClickListener {
                if (!isFocused) requestFocusFromTouch()
                choose(option)
            }
            bind()
        }

        fun bind() {
            val summary = values[option].orEmpty()
            value.text = summary
            contentDescription = "${option.label}: $summary"
        }
    }

    fun bind(interfaceLabel: String, favoritesOnly: Boolean, auraAllowed: Boolean, version: String,
             availableVersion: String?, homeSummary: String, sourceName: String? = null) {
        val sounds = (context as? it.lumetv.app.TvActivity)?.navigationSounds
        values = mapOf(
            TvOption.VIEW to preferences.view.label,
            TvOption.OPENING to preferences.opening.label,
            TvOption.MANAGE to (sourceName ?: "Lista selezionata"),
            TvOption.SIZE to preferences.size.label,
            TvOption.NUMBERS to if (preferences.showNumbers) "Visibile" else "Nascosta",
            TvOption.PROGRAMMES to preferences.programmes.label,
            TvOption.MOTION to if (preferences.reducedMotion) "Ridotte" else "Normali",
            TvOption.PLAYLISTS to "Liste M3U",
            TvOption.CHANNELS to "TV e radio",
            TvOption.INTERFACE to interfaceLabel,
            TvOption.SERVICES to "Catalogo e accesso",
            TvOption.METADATA to "Trama, cast e immagini",
            TvOption.STORAGE to "Liste e cache video",
            TvOption.BACKUP to "Liste, preferiti e riprese",
            TvOption.NAVIGATION to when {
                sounds?.navigationEnabled == true && sounds.clickEnabled -> "Suoni attivi"
                sounds?.navigationEnabled == true -> "Solo frecce"
                sounds?.clickEnabled == true -> "Solo tasto OK"
                else -> "Suoni disattivati"
            },
            TvOption.ZAPPING to if (favoritesOnly) "Solo preferiti" else "Tutti i canali",
            TvOption.COMPANION to "Telecomando e dispositivi",
            TvOption.AURA to if (auraAllowed) "Attivo" else "Non attivo",
            TvOption.HOME to homeSummary,
            TvOption.UPDATES to (availableVersion?.let { "Disponibile $it" } ?: "Installata $version"),
            TvOption.ABOUT to "Lume TV $version",
            TvOption.LICENSES to "Crediti e sorgenti"
        )
        rows.values.forEach { it.bind() }
    }

    private fun describe() {
        val count = section.items.size
        position.text = when {
            count == 1 -> ""
            inSections -> "$count voci"
            else -> "${section.items.indexOf(selected) + 1} di $count"
        }
        detail.text = selected.description
        hints.text = if (inSections) "↑ ↓  Sezioni     →  Entra     OK  Apri     Indietro  Torna"
            else "↑ ↓  Scegli     OK  Apri     ←  Sezioni" + if (previewOpen != null) "     →  Riproduzione" else ""
        linkFocus()
    }

    fun select(option: TvOption) {
        val target = sections.first { option in it.items }
        lastOption[target] = option
        inSections = false
        showSection(target)
    }

    fun setPreview(view: View) {
        if (view.parent === previewSlot) return
        (view.parent as? ViewGroup)?.removeView(view)
        previewSlot.removeAllViews()
        previewSlot.addView(view, LayoutParams(-1, -2))
    }

    fun setPreviewControls(open: View?, stop: View?) {
        if (previewOpen === open && previewStop === stop) return
        val hadFocus = preview.hasFocus()
        previewOpen = open
        previewStop = stop
        preview.isVisible = open != null
        describe()
        if (open == null && hadFocus) focusSelection()
    }

    fun setNavigation(controls: List<View>, activeTab: View?) {
        navigation = controls
        optionsTab = activeTab
        linkFocus()
    }

    private fun linkFocus() {
        val setting = rows.getValue(selected)
        val landing = if (inSections) sectionViews.getValue(section) else setting
        navigation.forEach { it.nextFocusDownId = landing.id }
        previewOpen?.apply {
            nextFocusLeftId = setting.id
            nextFocusUpId = optionsTab?.id ?: id
            nextFocusDownId = previewStop?.id ?: id
        }
        previewStop?.apply {
            nextFocusLeftId = setting.id
            nextFocusUpId = previewOpen?.id ?: id
            nextFocusDownId = id
        }
    }

    private fun focusRow() { rows.getValue(selected).requestFocusFromTouch() }
    fun focusSelection() {
        if (inSections) sectionViews.getValue(section).requestFocusFromTouch() else focusRow()
    }

    fun back(): Boolean = when {
        preview.hasFocus() -> { focusRow(); true }
        settingsList.hasFocus() -> sectionViews.getValue(section).requestFocusFromTouch()
        else -> false
    }

    fun saveState(out: Bundle) {
        out.putString("tv_options_selection", selected.name)
        out.putBoolean("tv_options_sections", inSections)
    }

    fun restoreState(state: Bundle?) {
        val name = state?.getString("tv_options_selection") ?: return
        select(TvOption.entries.firstOrNull { it.name == name } ?: return)
        inSections = state.getBoolean("tv_options_sections")
        describe()
    }
}
