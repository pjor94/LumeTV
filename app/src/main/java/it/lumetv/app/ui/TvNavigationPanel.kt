package it.lumetv.app.ui

import android.content.res.ColorStateList
import android.graphics.drawable.InsetDrawable
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import it.lumetv.app.ui.TvStyle.dp

internal class TvNavigationPanel(
    private val activity: ComponentActivity,
    private val sounds: TvNavigationSounds
) {
    fun show(onClose: () -> Unit = {}) {
        val host = CatalogPanelHost.get(activity)
        val panel = CatalogPanelStyle.column(activity, false, TvOption.NAVIGATION.label) { host.back() }
        val back = panel.descendants.firstOrNull { it.isFocusable }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(16))
        }
        panel.addView(ScrollView(activity).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))

        fun color(normal: Int) = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(TvStyle.background, normal)
        )
        fun toggle(label: String, checked: Boolean, save: (Boolean) -> Unit) = CheckBox(activity).apply {
            text = label
            textSize = 18f
            setTextColor(color(TvStyle.white))
            buttonDrawable = InsetDrawable(buttonDrawable, activity.dp(14), 0, 0, 0)
            buttonTintList = color(TvStyle.accent)
            background = TvStyle.focusBackground(activity, selected = true)
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            minimumHeight = activity.dp(56)
            isFocusable = true
            isSaveEnabled = false
            isChecked = checked
            setOnFocusChangeListener { view, focused -> TvStyle.focusMotion(view, focused, 1.012f) }
            setOnCheckedChangeListener { _, enabled -> save(enabled) }
            body.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(10) })
        }

        body.addView(TvStyle.text(activity, "Scegli quando sentire un clic con il telecomando.", 17f))
        val first = toggle("Suoni di navigazione", sounds.navigationEnabled) { sounds.navigationEnabled = it }
        val second = toggle("Suono del tasto OK", sounds.clickEnabled) { sounds.clickEnabled = it }
        body.addView(TvStyle.text(activity,
            "Per sentire i clic, attiva anche i suoni di sistema della TV. L’audio di canali, video e radio resta invariato.",
            15f, TvStyle.muted), LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(20) })
        // Keep D-pad focus on this panel even when an underlying option is closer.
        val controls = listOfNotNull(back, first, second)
        controls.forEach { it.id = View.generateViewId() }
        controls.zipWithNext { upper, lower ->
            upper.nextFocusDownId = lower.id
            lower.nextFocusUpId = upper.id
        }
        host.push(panel, onClose)
        panel.post { if (host.currentView === panel) first.requestFocusFromTouch() }
    }
}
