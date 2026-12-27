package it.lumetv.app.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import it.lumetv.app.R
import it.lumetv.app.ui.TvStyle.dp

/** Reuse the same action views and accessibility labels after a metadata or progress update. */
internal fun LinearLayout.groupVideoActions() {
    val context = this.context
    fun action(tag: String) = findViewWithTag<TextView>(tag)
    fun TextView.icon(resource: Int, size: Int, tint: Int = TvStyle.white) {
        val image = ContextCompat.getDrawable(context, resource)?.mutate() ?: return
        image.setBounds(0, 0, context.dp(size), context.dp(size))
        image.setTint(tint)
        compoundDrawablePadding = context.dp(if (text.isEmpty()) 0 else 6)
        setCompoundDrawablesRelative(image, null, null, null)
    }

    val play = action("video_play") ?: return
    val restart = action("video_restart")
    val watchTv = action("video_watch_tv")
    val save = action("video_saved")
    val trailer = action("video_trailer")
    val more = action("video_more_actions")
    fun row(index: Int, vararg controls: TextView?) {
        val line = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        for (control in controls.filterNotNull()) {
            removeView(control)
            val iconOnly = control === watchTv
            val inset = context.dp(if (iconOnly) 12 else 6)
            control.setPadding(inset, context.dp(9), inset, context.dp(9))
            control.maxLines = Int.MAX_VALUE
            val params = if (iconOnly) LinearLayout.LayoutParams(context.dp(48), context.dp(48))
                else LinearLayout.LayoutParams(0, -2, if (control === more) .65f else 1f)
            if (line.childCount != 0) params.marginStart = context.dp(4)
            line.addView(control, params)
        }
        if (line.childCount > 0) addView(line, index, LinearLayout.LayoutParams(-1, -2).apply {
            if (index > 0) topMargin = context.dp(5)
        })
    }

    play.apply {
        background = RippleDrawable(ColorStateList.valueOf(TvStyle.pressed),
            TvStyle.rounded(TvStyle.white, context.dp(12).toFloat()), null)
        setTextColor(TvStyle.background)
        setTypeface(typeface, Typeface.BOLD)
        textSize = 16f
        icon(R.drawable.ic_tv_video_play, 20, TvStyle.background)
    }
    watchTv?.apply {
        contentDescription = text
        ViewCompat.setTooltipText(this, text)
        text = ""
        icon(R.drawable.ic_mobile_tv_send, 24)
    }
    row(0, play, restart, watchTv)
    row(1, save, trailer, more)
}
