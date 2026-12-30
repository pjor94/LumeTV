package it.lumetv.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import it.lumetv.app.BuildConfig
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.update.UpdatePolicy

internal class AboutPanel(private val activity: ComponentActivity, private val mobile: Boolean) {
    private val host = CatalogPanelHost.get(activity)

    fun show(licenses: () -> Unit, catalogStatus: String? = null) {
        val panel = CatalogPanelStyle.column(activity, mobile, "Informazioni") { host.back() }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val inset = activity.dp(if (mobile) 8 else 16)
            setPadding(inset, activity.dp(8), inset, activity.dp(12))
        }
        panel.addView(ScrollView(activity).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        fun paragraph(text: String) {
            body.addView(TvStyle.text(activity, text, 15f, TvStyle.muted),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(16) })
        }
        body.addView(TvStyle.text(activity, "Lume TV · ${BuildConfig.VERSION_NAME}", 22f, TvStyle.accent, true))
        paragraph("La TV, fatta semplice. Interfaccia e guida TV in italiano.")
        catalogStatus?.let(::paragraph)

        val share = OptionsRowView(activity, mobile, SHARE,
            if (mobile) "Invia il link al sito ufficiale" else "Mostra il QR per scaricare l’app") {
            if (mobile) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Lume TV")
                    putExtra(Intent.EXTRA_TEXT, "Guarda la TV italiana in chiaro e ascolta la radio con Lume TV, " +
                        "gratis su Android TV, Google TV e smartphone Android.\n$SITE")
                }
                open(Intent.createChooser(send, SHARE), SHARE, SITE)
            } else showQr(SHARE, DOWNLOAD)
        }.apply { tag = "about_share" }
        body.addView(share)
        body.addView(OptionsRowView.divider(activity), LinearLayout.LayoutParams(-1, activity.dp(1)))
        body.addView(OptionsRowView(activity, mobile, STAR,
            if (mobile) "Apri il progetto e scegli Star se ti è utile" else "Mostra il QR per aprire il progetto sul telefono") {
            if (mobile) open(Intent(Intent.ACTION_VIEW, Uri.parse(PROJECT)), STAR, PROJECT) else showQr(STAR, PROJECT)
        }.apply { tag = "about_star" }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(16) })

        paragraph("Integrazioni adattate da WorldLiveTV e WLTV Group. Modifiche Lume TV del 27 ottobre 2026. " +
            "Software libero, GPL-3.0-or-later. Puoi ridistribuirlo e modificarlo secondo la licenza. " +
            "Nessuna garanzia, nei limiti di legge.")
        paragraph("Le trasmissioni sono fornite dalle rispettive emittenti.\nSorgenti e segnalazioni su github.com/${UpdatePolicy.REPOSITORY}.")
        body.addView(OptionsRowView(activity, mobile, "Licenze e avvisi", action = licenses).apply { tag = "about_licenses" })
        host.push(panel)
        if (!mobile) share.post { if (share.isShown) share.requestFocus() }
    }

    private fun open(intent: Intent, title: String, url: String) {
        try {
            activity.startActivity(intent)
            return
        } catch (_: ActivityNotFoundException) {
            // Some Android installations have no browser or share handler.
        } catch (_: SecurityException) {
            // A restricted profile may forbid launching other apps.
        }
        val panel = CatalogPanelStyle.column(activity, mobile, title) { host.back() }
        panel.addView(TvStyle.text(activity, "Impossibile aprire un’altra app. Tieni premuto il link per copiarlo.", 16f))
        panel.addView(TvStyle.text(activity, url, 16f, TvStyle.accent).apply {
            setPadding(0, activity.dp(16), 0, activity.dp(16))
            setTextIsSelectable(true)
        })
        host.push(panel)
    }

    /** Public links only. Viewing this page never starts the remote pairing service. */
    private fun showQr(title: String, url: String) {
        val panel = CatalogPanelStyle.column(activity, mobile, title) { host.back() }
        val content = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val instructions = if (url == PROJECT)
            "Apri il progetto con la fotocamera del telefono. Se vuoi sostenerlo, accedi a GitHub e scegli Star."
        else "Inquadra il QR con la fotocamera del telefono per scaricare Lume TV o condividere il sito. " +
            "Questo codice non abbina il telecomando."
        val copy = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TvStyle.text(activity, instructions, 20f))
            addView(TvStyle.text(activity, url, 16f, TvStyle.accent).apply {
                setPadding(0, activity.dp(18), 0, activity.dp(16))
            })
        }
        content.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        val image = ImageView(activity).apply {
            tag = "about_qr"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            scaleType = ImageView.ScaleType.CENTER
            addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
                val size = minOf(r - l, b - t)
                if (size > 0 && size != minOf(oldR - oldL, oldB - oldT)) setImageBitmap(qrBitmap(url, size))
            }
        }
        content.addView(image, LinearLayout.LayoutParams(0, -1, 1f))
        panel.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        host.push(panel)
    }

    private companion object {
        const val SITE = "https://pjor94.github.io/LumeTV/"
        const val DOWNLOAD = "${SITE}#download"
        const val PROJECT = "https://github.com/${UpdatePolicy.REPOSITORY}"
        const val SHARE = "Condividi Lume TV"
        const val STAR = "Lascia una stella su GitHub"
    }
}
