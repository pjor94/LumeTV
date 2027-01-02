package it.lumetv.app.ui

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.ImageView
import android.widget.Toast
import android.text.InputType
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import it.lumetv.app.MobileActivity
import it.lumetv.app.data.OnlineSettings
import it.lumetv.app.data.OnlineSource
import it.lumetv.app.data.RakutenProgress
import it.lumetv.app.data.RakutenWatchNext
import it.lumetv.app.data.VideoProfiles
import it.lumetv.app.home.HomeChannels
import it.lumetv.app.ui.TvStyle.dp
import androidx.lifecycle.lifecycleScope
import it.lumetv.app.data.SourceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object OnlineServices {
    private fun canUse(activity: ComponentActivity) =
        !activity.isFinishing && !activity.isDestroyed && !VideoProfiles.get(activity).active.value.kids

    fun show(activity: ComponentActivity, beforeOpen: () -> Unit) {
        if (!canUse(activity)) return
        val settings = OnlineSettings.get(activity)
        val menu = Sheet(activity, "Servizi video", "online_services")
        menu.note("Scegli i cataloghi da mostrare in Video. Lume è un lettore indipendente. La disponibilità dipende dal servizio e dal dispositivo.")
        for (source in OnlineSource.entries) {
            val account = OnlineSettings.needsAccount(source)
            fun state(): String {
                val status = when {
                    settings.active(source) -> "Attivo"
                    source in settings.enabled.value -> "Accesso scaduto"
                    else -> "Disattivato"
                }
                val info = when (source) {
                    OnlineSource.MEDIASET -> settings.mediaset.profileName ?: "Account gratuito · Infinity+ escluso"
                    OnlineSource.RAI -> "Account gratuito"
                    OnlineSource.RAKUTEN -> "Catalogo gratuito · Modalità ospite"
                    OnlineSource.WEDOTV -> "Film e serie in italiano · Senza account"
                    OnlineSource.JUSTWATCH -> "Beta · Audio italiano · Senza account"
                    else -> "Senza account"
                }
                return "$status · $info"
            }
            lateinit var row: OptionsRowView
            row = menu.row(source.label, state(), "online_source_${source.name}") {
                val sheet = Sheet(activity, source.label, "online_manage_${source.name}")
                val active = settings.active(source)
                fun finish(value: Boolean) {
                    if (!sheet.valid()) return
                    settings.setEnabled(source, value)
                    row.bind(source.label, state())
                    sheet.dismiss()
                }
                if (account) {
                    sheet.note("La sessione termina al cambio di profilo, alla chiusura del processo di Lume o alla scadenza dell’accesso. Lume non salva la password.")
                } else if (source == OnlineSource.RAKUTEN) {
                    sheet.note("I video gratuiti includono pubblicità. Anche per un titolo gratuito Rakuten TV può rifiutare la licenza di visione agli ospiti.")
                } else if (source == OnlineSource.WEDOTV) {
                    sheet.note("Lume mostra i film e gli episodi per cui wedotv indica l’audio italiano. Alcuni titoli sono disponibili solo in fascia notturna.")
                } else if (source == OnlineSource.JUSTWATCH) {
                    sheet.note("I film e gli episodi gratuiti di JustWatch TV Free possono includere pubblicità.")
                }
                if (!account || active) {
                    val label = when {
                        account -> "Esci e disattiva"
                        active -> "Disattiva in Video"
                        else -> "Attiva in Video"
                    }
                    sheet.row(label, if (active) "Nascondi i titoli del servizio" else "Mostra i titoli gratuiti",
                        "online_service_toggle") { finish(!active) }
                    if (source == OnlineSource.RAKUTEN) {
                        rakutenOptions(activity, sheet)
                        sheet.show()
                    } else sheet.show(maxHeight = 340)
                } else {
                    if (source in settings.enabled.value) {
                        settings.setEnabled(source, false)
                        row.bind(source.label, state())
                    }
                    beforeOpen()
                    authenticate(activity, sheet, source, settings) { finish(true) }
                }
            }
        }
        menu.show()
    }

    private fun rakutenOptions(activity: ComponentActivity, sheet: Sheet) {
        if (Build.VERSION.SDK_INT >= 26 && HomeChannels.television(activity)) {
            val label = "Guarda successivo su Android TV"
            fun status(): String {
                val value = if (RakutenWatchNext.enabled(activity)) "Attivo" else "Disattivato"
                return "$value · Se attivo, i titoli sono visibili a tutti nella Home della TV."
            }
            lateinit var toggle: OptionsRowView
            toggle = sheet.row(label, status(), "rakuten_watch_next") {
                RakutenWatchNext.setEnabled(activity, !RakutenWatchNext.enabled(activity))
                toggle.bind(label, status())
            }
        }
        sheet.row("Cancella le posizioni di visione", "Solo i film e gli episodi di Rakuten TV di questo profilo",
            "rakuten_clear_progress") {
            val confirm = Sheet(activity, "Cancellare le posizioni di visione?", "rakuten_clear_confirmation")
            confirm.note("I film e gli episodi di Rakuten TV ripartiranno dall’inizio. I preferiti resteranno salvati.")
            confirm.row("Annulla", "", "rakuten_cancel_clear") { confirm.dismiss() }
            var clearing = false
            confirm.row("Cancella", "", "rakuten_confirm_clear") {
                if (!clearing && sheet.valid() && confirm.valid()) {
                    clearing = true
                    confirm.dialog.lifecycleScope.launch {
                        val result = try {
                            RakutenProgress.get(activity).clear()
                            "Posizioni di visione cancellate"
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { "Impossibile cancellare le posizioni di visione. Riprova." }
                        if (confirm.valid()) {
                            Toast.makeText(activity, result, Toast.LENGTH_SHORT).show()
                            confirm.dismiss()
                        }
                    }
                }
            }
            confirm.show(maxHeight = 350)
        }
    }

    private fun authenticate(activity: ComponentActivity, sheet: Sheet, source: OnlineSource,
                             settings: OnlineSettings, complete: () -> Unit) {
        val dialog = sheet.dialog
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        var success = false
        var pending: Job? = null
        sheet.onClosed = {
            pending?.cancel()
            if (!success) settings.setEnabled(source, false)
        }
        val state = TvStyle.text(activity, "", 15f, TvStyle.accent).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(8))
        }
        fun done() {
            if (sheet.valid()) {
                success = true
                complete()
            }
        }
        fun runLogin(block: suspend () -> Unit) {
            if (!sheet.valid() || pending?.isActive == true) return
            state.text = "Connessione in corso…"
            pending = dialog.lifecycleScope.launch {
                try { block() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    state.text = (failure as? SourceException)?.message ?: "Accesso non riuscito. Riprova."
                }
            }
        }
        if (source == OnlineSource.RAI) {
            sheet.note("Lume invierà le credenziali direttamente a RaiPlay per accedere al tuo account.")
            fun field(label: String, kind: Int) = CatalogPanelStyle.search(activity, label, activity !is MobileActivity) {}.apply {
                inputType = InputType.TYPE_CLASS_TEXT or kind
                setSingleLine()
                imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                    if (kind == InputType.TYPE_TEXT_VARIATION_PASSWORD) android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                    else android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
                sheet.rows.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(8) })
            }
            val email = field("Email RaiPlay", InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
            val password = field("Password", InputType.TYPE_TEXT_VARIATION_PASSWORD)
            sheet.rows.addView(state)
            val login = sheet.row("Accedi", "Attiva RaiPlay in Video", "online_login") {
                runLogin {
                    val user = email.text.toString().trim()
                    val secret = password.text.toString()
                    password.text.clear()
                    withContext(Dispatchers.IO) { settings.rai.login(user, secret) }
                    done()
                }
            }
            password.setOnEditorActionListener { _, action, _ ->
                if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) login.performEditorClick() else false
            }
            sheet.show(focusFirst = false)
            email.requestFocus()
        } else {
            sheet.note("Su un altro dispositivo apri account.mediasetinfinity.mediaset.it/tv e inserisci il codice, oppure inquadra il QR e conferma.")
            sheet.rows.addView(state)
            val image = ImageView(activity)
            sheet.rows.addView(image, LinearLayout.LayoutParams(-1, activity.dp(144)))
            sheet.row("Genera codice", "Collega Mediaset Infinity", "online_login") {
                runLogin {
                    image.setImageDrawable(null)
                    val service = settings.mediaset
                    val code = withContext(Dispatchers.IO) { service.beginLogin() }
                    if (!sheet.valid()) return@runLogin
                    state.text = "Codice  ${code.pin}   ·   In attesa di conferma…"
                    image.setImageBitmap(qrBitmap(code.url, activity.dp(144)))
                    val names = withContext(Dispatchers.IO) { service.awaitProfiles(code) }
                    if (!sheet.valid()) return@runLogin
                    image.visibility = View.GONE
                    if (names.size == 1) {
                        withContext(Dispatchers.IO) { service.selectProfile(code, 0) }
                        done()
                    } else {
                        check(names.isNotEmpty())
                        sheet.rows.removeAllViews()
                        sheet.rows.addView(state)
                        state.text = "Scegli il profilo Mediaset Infinity"
                        names.forEachIndexed { index, name ->
                            val option = sheet.row(name, "", "online_account_$index") {
                                runLogin {
                                    withContext(Dispatchers.IO) { service.selectProfile(code, index) }
                                    done()
                                }
                            }
                            if (index == 0) option.requestFocus()
                        }
                    }
                }
            }
            sheet.show()
        }
    }

    private class Sheet(private val activity: ComponentActivity, title: String, tag: String) : DefaultLifecycleObserver {
        private val mobile = activity is MobileActivity
        private val profile = VideoProfiles.get(activity)
        private val selection = profile.selection
        var onClosed: () -> Unit = {}
        fun valid() = dialog.isShowing && canUse(activity) && profile.selection == selection
        val dialog = ComponentDialog(activity, android.R.style.Theme_Material_Dialog_NoActionBar)
        private val column = CatalogPanelStyle.column(activity, mobile, title, ::dismiss)
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        private var first: View? = null

        init {
            column.tag = tag
            column.addView(ScrollView(activity).apply {
                isFillViewport = true
                addView(rows)
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            dialog.setContentView(column)
            dialog.setOnDismissListener { activity.lifecycle.removeObserver(this); onClosed() }
        }

        fun note(text: String) {
            rows.addView(TvStyle.text(activity, text, 14f, TvStyle.muted).apply {
                setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(12))
            })
        }

        fun row(label: String, info: String, tag: String, action: () -> Unit): OptionsRowView {
            val row = OptionsRowView(activity, mobile, label, info) {
                if (canUse(activity) && profile.selection == selection) action() else dismiss()
            }
            row.tag = tag
            if (first == null) first = row
            rows.addView(row, LinearLayout.LayoutParams(-1, -2))
            return row
        }

        fun show(maxHeight: Int = 580, focusFirst: Boolean = true) {
            if (!canUse(activity)) return
            activity.lifecycle.addObserver(this)
            dialog.withTvNavigation(activity).show()
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val config = activity.resources.configuration
                setLayout(activity.dp((config.screenWidthDp - if (mobile) 0 else 56).coerceIn(200, 580)),
                    activity.dp((config.screenHeightDp - if (mobile) 64 else 40).coerceIn(168, maxHeight)))
                if (mobile) setGravity(Gravity.BOTTOM)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            if (!mobile && focusFirst) first?.let { row -> row.post { if (row.isShown) row.requestFocus() } }
        }

        fun dismiss() = dialog.dismiss()
        override fun onResume(owner: LifecycleOwner) {
            if (!canUse(activity) || profile.selection != selection) dismiss()
        }
        override fun onDestroy(owner: LifecycleOwner) = dismiss()
    }
}
