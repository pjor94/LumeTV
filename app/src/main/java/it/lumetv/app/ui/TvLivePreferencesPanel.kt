package it.lumetv.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import it.lumetv.app.ui.TvStyle.dp

/** Both the catalog shortcut and Options use this panel. Moving focus only changes the sample. */
internal class TvLivePreferencesPanel(
    private val activity: ComponentActivity,
    private val prefs: TvLivePreferences
) {
    private data class Choice<T>(val value: T, val label: String, val hint: String)

    fun show(option: TvOption, onConfirmed: () -> Unit) {
        when (option) {
            TvOption.VIEW -> display(option, prefs.view, TvLiveView.entries.map { view ->
                Choice(view, view.label, when (view) {
                    TvLiveView.GRID -> "Sfoglia più canali per riga. I dettagli seguono il canale evidenziato."
                    TvLiveView.NOW_NEXT -> "Confronta il programma in onda e quello successivo per ogni canale con la guida."
                    TvLiveView.GROUPS -> "Scegli un gruppo a sinistra e scorri i relativi canali a destra."
                })
            }, onConfirmed) { prefs.view = it }

            TvOption.OPENING -> display(option, prefs.opening, TvLiveOpening.entries.map { opening ->
                Choice(opening, opening.label, when (opening) {
                    TvLiveOpening.FIRST -> "Apri Canali dall’inizio della lista."
                    TvLiveOpening.LAST -> "Ritrova il canale che avevi evidenziato. Premi OK per guardarlo."
                    TvLiveOpening.FAVORITES -> "Apri Canali direttamente sui tuoi preferiti."
                    TvLiveOpening.RESUME -> "All’avvio normale dell’app riprendi l’ultima diretta guardata. Se non c’è una diretta precedente, si apre la lista dei canali."
                })
            }, onConfirmed) { prefs.opening = it }

            TvOption.SIZE -> display(option, prefs.size, TvLiveSize.entries.map { size ->
                Choice(size, size.label, when (size) {
                    TvLiveSize.COMPACT -> "Mostra più canali sullo schermo."
                    TvLiveSize.NORMAL -> "Usa la dimensione predefinita della lista."
                    TvLiveSize.LARGE -> "Ingrandisci le voci per leggerle più facilmente da lontano."
                })
            }, onConfirmed) { prefs.size = it }

            TvOption.NUMBERS -> display(option, prefs.showNumbers, listOf(
                Choice(true, "Visibile", "Mostra il numero del telecomando accanto al canale."),
                Choice(false, "Nascosta", "Nascondi i numeri nella lista. Puoi sempre digitarli sul telecomando.")
            ), onConfirmed) { prefs.showNumbers = it }

            TvOption.PROGRAMMES -> display(option, prefs.programmes, TvLiveProgrammes.entries.map { mode ->
                Choice(mode, mode.label, when (mode) {
                    TvLiveProgrammes.AUTO -> "Mostra i programmi disponibili. Nella vista Per gruppi li vedi solo sul canale selezionato."
                    TvLiveProgrammes.ALWAYS -> "Mostra i programmi anche nelle righe di Per gruppi. Se manca il palinsesto viene indicato."
                    TvLiveProgrammes.HIDDEN -> "Mostra i canali senza i programmi. Puoi sempre consultare la Guida TV."
                })
            }, onConfirmed) { prefs.programmes = it }

            TvOption.MOTION -> display(option, prefs.reducedMotion, listOf(
                Choice(false, "Normali", "Segui le impostazioni di animazione della TV."),
                Choice(true, "Ridotte", "Evidenzia subito la selezione in Canali e Opzioni, senza transizioni.")
            ), onConfirmed) { prefs.reducedMotion = it }

            else -> error("Not a channel display option: $option")
        }
    }

    private fun <T> display(option: TvOption, initial: T, choices: List<Choice<T>>,
                            onConfirmed: () -> Unit, save: (T) -> Unit) {
        val host = CatalogPanelHost.get(activity)
        val panel = CatalogPanelStyle.column(activity, false, option.label) { host.back() }
        val back = panel.descendants.first { it.isFocusable }.apply { id = View.generateViewId() }
        val body = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(4), activity.dp(8), activity.dp(4), activity.dp(8))
        }
        val example = if (option == TvOption.VIEW) LayoutPreview(activity) else null
        val title = TvStyle.text(activity, "", 22f, bold = true)
        val detail = TvStyle.text(activity, "", 17f, LiveOverlayStyle.secondary)
        val explanation = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(title)
            addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(10) })
            if (example != null) {
                val height = if (resources.configuration.screenHeightDp < 490 ||
                    resources.configuration.fontScale > 1.15f) 115 else 170
                addView(example, LinearLayout.LayoutParams(-1, activity.dp(height)).apply { topMargin = activity.dp(16) })
            }
        }
        body.addView(ScrollView(activity).apply {
            isFocusable = false
            isSmoothScrollingEnabled = false
            addView(controls)
        }, LinearLayout.LayoutParams(0, -2, .43f))
        body.addView(ScrollView(activity).apply {
            isFocusable = false
            addView(explanation)
        }, LinearLayout.LayoutParams(0, -2, .57f).apply { marginStart = activity.dp(32) })
        panel.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        panel.addView(TvStyle.text(activity, "↑ ↓  Scegli     OK  Conferma     Indietro  Annulla", 14f, TvStyle.muted))

        fun color(normal: Int) = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(TvStyle.background, normal)
        )
        fun preview(choice: Choice<T>) {
            title.text = choice.label
            detail.text = choice.hint
            (choice.value as? TvLiveView)?.let { example?.layoutChoice = it }
        }

        val buttons = choices.map { choice ->
            RadioButton(activity).apply {
                id = View.generateViewId()
                if (choice.value is TvLiveView) tag = "tv_live_view_${choice.value.name}"
                text = choice.label
                textSize = 18f
                setTextColor(color(TvStyle.white))
                isFocusable = true
                isSaveEnabled = false
                isChecked = choice.value == initial
                background = TvStyle.focusBackground(activity, selected = isChecked)
                minimumHeight = activity.dp(56)
                buttonDrawable = InsetDrawable(buttonDrawable, activity.dp(12), 0, 0, 0)
                buttonTintList = color(TvStyle.accent)
                setPadding(activity.dp(10), activity.dp(9), activity.dp(12), activity.dp(9))
                setOnFocusChangeListener { view, focused ->
                    TvStyle.focusMotion(view, focused, 1.012f)
                    if (focused) preview(choice)
                }
                setOnClickListener {
                    if (host.currentView !== panel) return@setOnClickListener
                    // Confirming Prima riga explicitly also opts out of automatic TV playback.
                    save(choice.value)
                    host.back()
                    onConfirmed()
                }
                controls.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(6) })
            }
        }
        val current = buttons.single { it.isChecked }
        back.nextFocusDownId = buttons.first().id
        buttons.forEachIndexed { index, button ->
            button.setOnKeyListener { _, key, event ->
                if (event.action != KeyEvent.ACTION_DOWN || !event.hasNoModifiers()) false
                else when (key) {
                    KeyEvent.KEYCODE_DPAD_UP -> (buttons.getOrNull(index - 1) ?: back).requestFocus()
                    KeyEvent.KEYCODE_DPAD_DOWN -> { buttons.getOrNull(index + 1)?.requestFocus(); true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> host.back()
                    KeyEvent.KEYCODE_DPAD_RIGHT -> true
                    else -> false
                }
            }
        }
        preview(choices.first { it.value == initial })
        host.push(panel)
        panel.post { if (host.currentView === panel) current.requestFocusFromTouch() }
    }

    /** Static diagram. Does not bind a second adapter, load logos or ask the guide for data. */
    @SuppressLint("ViewConstructor")
    private class LayoutPreview(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        var layoutChoice = TvLiveView.GRID
            set(value) { field = value; invalidate() }

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val scale = minOf(width / 324f, height / 148f)
            if (scale <= 0f) return
            canvas.save()
            canvas.scale(scale, scale)
            fun box(x: Float, y: Float, w: Float, h: Float, color: Int) {
                paint.color = color
                canvas.drawRoundRect(x, y, x + w, y + h, 3f, 3f, paint)
            }
            box(0f, 0f, 324f, 148f, TvStyle.surface)
            val grouped = layoutChoice == TvLiveView.GROUPS
            val columns = if (layoutChoice == TvLiveView.GRID) 3 else 1
            val lines = if (columns == 3) 4 else 6
            val left = if (grouped) 69f else 10f
            val w = (219f - left) / columns
            val h = 132f / lines
            if (grouped) repeat(5) { row ->
                box(10f, 12f + 22f * row, 52f, 14f, if (row == 1) TvStyle.accent else TvStyle.raised)
            }
            repeat(lines) { row ->
                repeat(columns) { col ->
                    val highlight = row == 1 && col == 0
                    val x = left + col * w
                    val y = 10f + row * h
                    box(x, y, w - 4f, h - 4f, if (highlight) TvStyle.white else TvStyle.raised)
                    box(x + 5, y + 4, h - 12, h - 12, if (highlight) TvStyle.background else TvStyle.muted)
                    if (layoutChoice == TvLiveView.NOW_NEXT) {
                        box(x + 65, y + 4, 102f, 4f, if (highlight) TvStyle.raised else TvStyle.white)
                        box(x + 65, y + 11, 64f, 3f, if (highlight) TvStyle.raised else TvStyle.muted)
                    }
                }
            }
            box(228f, 14f, 74f, 9f, TvStyle.white)
            box(228f, 34f, 84f, 3f, TvStyle.raised)
            box(228f, 34f, 39f, 3f, TvStyle.accent)
            repeat(3) { row -> box(228f, 48f + 10f * row, if (row == 2) 53f else 80f, 4f, TvStyle.muted) }
            canvas.restore()
        }
    }
}
