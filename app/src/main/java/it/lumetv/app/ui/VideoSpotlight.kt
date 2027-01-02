package it.lumetv.app.ui

import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import it.lumetv.app.data.VideoItem

internal fun TextView.bindVideoSave(item: VideoItem) {
    val action = item.savePresentation(false)
    tag = "video_featured_save"
    val prefix = if (action.active) "✓ " else "＋ "
    val label = when {
        item.isSeries -> if (action.active) "Seguita" else "Segui"
        else -> "La mia lista"
    }
    text = listOf(prefix, label).joinToString("")
    contentDescription = action.description + ", " + item.displayTitle
}

/** Stable color per title, with enough contrast for text if artwork is missing or still loading. */
internal fun videoTint(key: String) = when (key.hashCode() and 3) {
    0 -> 0xFF25485C.toInt()
    1 -> 0xFF553A50.toInt()
    2 -> 0xFF22504D.toInt()
    else -> 0xFF594739.toInt()
}

internal fun videoPlaceholder(key: String) = GradientDrawable(
    GradientDrawable.Orientation.TL_BR, intArrayOf(videoTint(key), 0xFF111924.toInt())
)

/** Keep the spotlight independent from late shelf arrivals. Inspect only the bounded previews. */
internal fun videoSpotlight(rows: List<VideoShelfRow>): VideoItem? {
    val candidates = rows.asSequence().filterNot { it.loading || it.wide }.flatMap { it.page.rows.asSequence() }
    // Leave the first visible covers in the carousels. Never remove titles from a user's list.
    return candidates.drop(6).firstOrNull { !it.completed && it.resume == 0L }
        ?: candidates.firstOrNull { !it.completed && it.resume == 0L }
        ?: candidates.firstOrNull()
        ?: rows.firstNotNullOfOrNull { it.page.rows.firstOrNull() }
}
