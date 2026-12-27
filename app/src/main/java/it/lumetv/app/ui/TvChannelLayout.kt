package it.lumetv.app.ui

/** Snapshot for the TV catalog. The hot binding path never reads device preferences. */
internal class TvChannelLayout(
    val view: TvLiveView = TvLiveView.GRID,
    val size: TvLiveSize = TvLiveSize.NORMAL,
    val numbers: Boolean = true,
    val programmes: TvLiveProgrammes = TvLiveProgrammes.AUTO,
) {
    constructor(prefs: TvLivePreferences) : this(prefs.view, prefs.size, prefs.showNumbers, prefs.programmes)

    val grid = view == TvLiveView.GRID
    val nowNext = view == TvLiveView.NOW_NEXT
    val rowProgrammes = Companion.rowProgrammes(view, programmes)

    // RecyclerView can retain old holders when the density or the layout changes.
    val rowType = Companion.rowType(view, size)

    fun number(value: Int?): String = when {
        !numbers || value == null -> ""
        value in 0..9 -> "0$value"
        else -> value.toString()
    }

    companion object {
        const val FIRST_CHANNEL_TYPE = 2 // 0 and 1 belong to Radio and the guide.

        fun rowType(view: TvLiveView, size: TvLiveSize): Int =
            FIRST_CHANNEL_TYPE + view.ordinal * TvLiveSize.entries.size + size.ordinal

        fun columns(prefs: TvLivePreferences, screenWidthDp: Int, fontScale: Float): Int =
            columns(prefs.view, prefs.size, screenWidthDp, fontScale)

        fun columns(view: TvLiveView, size: TvLiveSize, screenWidthDp: Int, fontScale: Float): Int {
            if (view != TvLiveView.GRID) return 1
            val generous = size == TvLiveSize.LARGE || fontScale > 1.15f
            return when {
                screenWidthDp < 560 || generous && screenWidthDp < 720 -> 1
                generous || screenWidthDp < 840 -> 2
                else -> 3
            }
        }

        fun rowProgrammes(view: TvLiveView, programmes: TvLiveProgrammes): Boolean = when (programmes) {
            TvLiveProgrammes.HIDDEN -> false
            TvLiveProgrammes.ALWAYS -> true
            TvLiveProgrammes.AUTO -> view != TvLiveView.GROUPS
        }
    }
}
