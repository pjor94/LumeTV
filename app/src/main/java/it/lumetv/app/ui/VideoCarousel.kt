package it.lumetv.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One focus stop for the whole strip. Left/right never trap the up/down path to the grid. */
@SuppressLint("ViewConstructor") // Created by the hero with a navigation callback.
internal class VideoDots(context: Context, private val mobile: Boolean, private val move: (Int) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var count = 0
    private var index = 0

    init {
        tag = "video_featured_pages"
        visibility = GONE
        isFocusable = !mobile
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setOnFocusChangeListener { _, _ -> invalidate() }
    }

    fun show(position: Int, size: Int) {
        count = size
        index = position
        visibility = if (size > 1) VISIBLE else GONE
        contentDescription = "Proposta ${position + 1} di $size"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val unit = resources.displayMetrics.density
        val y = height / 2f
        val gap = unit * 13f
        val length = (count - 1) * gap + unit * 20f
        var left = (width - length) / 2
        if (!mobile) {
            paint.color = if (hasFocus()) TvStyle.accent else 0xCCFFFFFF.toInt()
            paint.strokeWidth = 2 * unit
            paint.strokeCap = Paint.Cap.ROUND
            for (sign in listOf(-1, 1)) {
                val x = width / 2f + sign * (length / 2 + 16 * unit)
                canvas.drawLine(x, y, x - sign * 4 * unit, y - 4 * unit, paint)
                canvas.drawLine(x, y, x - sign * 4 * unit, y + 4 * unit, paint)
            }
        }
        val radius = unit * 3f
        repeat(count) { i ->
            paint.color = if (i != index) 0x99FFFFFF.toInt() else if (hasFocus()) TvStyle.accent else TvStyle.white
            val span = if (i == index) unit * 20f else 2 * radius
            canvas.drawRoundRect(left, y - radius, left + span, y + radius, radius, radius, paint)
            left += span + gap - 2 * radius
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isScrollable = count > 1
        if (count > 1) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
    }

    override fun performAccessibilityAction(action: Int, args: android.os.Bundle?): Boolean {
        if (count > 1) when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { move(1); return true }
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { move(-1); return true }
        }
        return super.performAccessibilityAction(action, args)
    }
}

/** Only the attached header owns a timer and two artwork slots. No list diff on a page turn. */
internal class VideoCarousel(
    private val view: UnifiedVideoHero,
    private val scope: CoroutineScope,
    private val load: suspend (VideoEntry.Featured) -> Bitmap?,
    private val selected: (String) -> Unit
) {
    private val visible = Rect()
    private val accessibility = view.context.getSystemService(AccessibilityManager::class.java)
    private var slides = emptyList<VideoEntry.Featured>()
    private var at = 0
    private var preview: VideoEntry.Featured? = null
    private var enabled = false
    private var active = false
    private var timed = false
    private var request: Job? = null
    private var next: Pair<VideoEntry.Featured, Bitmap?>? = null
    private var pending: List<VideoEntry.Featured>? = null
    private val placeholder = Runnable { view.clearImage() }
    private val step = Runnable {
        timed = false
        if (canRotate()) move(1)
    }

    init {
        view.move = ::move
        view.interaction = ::update
    }

    // Equal title/year keys can refer to different providers or personal editions.
    private fun VideoEntry.Card.sameTarget(other: VideoEntry.Card) =
        key == other.key && online?.nativeIds == other.online?.nativeIds &&
            personal.size == other.personal.size && personal.indices.all { i ->
                personal[i].source == other.personal[i].source && personal[i].id == other.personal[i].id
            }

    /** The transient poster preview does not advance or overwrite the daily selection. */
    fun preview(slide: VideoEntry.Featured?) {
        if (preview == slide || slides.isEmpty()) return
        preview = slide
        cancelTimer()
        view.bind(slide ?: slides[at], at, slides.size, previewing = slide != null)
        if (active) showArt()
        update()
    }

    fun bind(items: List<VideoEntry.Featured>, restore: String?) {
        val old = slides.getOrNull(at)
        // Do not change the target of an action while a finger or remote is on it.
        if (preview == null && old != null && view.engaged && items.none { it.card.sameTarget(old.card) }) {
            pending = items
            if (slides.size == 1 && items.size > 1) {
                // Initial ranking finished while a control on the first-page preview had focus.
                // Expose the arrows immediately, keeping the action on the preview until a move.
                slides = listOf(old) + items.drop(1)
                view.bind(old, 0, slides.size)
            }
            return
        }
        pending = null
        val before = following()
        val key = if (slides.size > 1 || view.engaged) old?.card?.key else restore
        slides = items
        at = items.indexOfFirst { it.card.key == key }.coerceAtLeast(0)
        val current = slides[at]
        if (items.size > 1) selected(current.card.key)
        if (preview != null) return
        view.bind(current, at, slides.size)
        if (old?.card != current.card || old.extra != current.extra) {
            cancelTimer()
            if (active) showArt()
        } else if (active && before != following()) {
            showArt()
        }
        update()
    }

    fun enable(value: Boolean) {
        enabled = value
        update()
    }

    fun onScreen() = enabled && slides.isNotEmpty() && view.isAttachedToWindow &&
        view.isShown && view.getLocalVisibleRect(visible)

    private fun canRotate() = preview == null && slides.size > 1 && view.hasWindowFocus() &&
        onScreen() && visible.height() * 2 >= view.height &&
        !view.engaged && accessibility?.isTouchExplorationEnabled != true

    fun update() {
        if (preview != null && !view.engaged && (view.parent as? View)?.hasFocus() == false) {
            preview(null)
            return
        }
        if (!view.engaged && preview == null) pending?.let { bind(it, null); return }
        val show = onScreen()
        if (show != active) {
            active = show
            if (show) showArt() else {
                request?.cancel()
                view.removeCallbacks(placeholder)
                next = null
                view.clearImage()
            }
        }
        if (!canRotate()) cancelTimer()
        else if (!timed) {
            timed = true
            view.postDelayed(step, 10_000)
        }
    }

    private fun cancelTimer() {
        if (timed) view.removeCallbacks(step)
        timed = false
    }

    private fun following() = if (preview == null && slides.size > 1) slides[(at + 1) % slides.size] else null

    private fun showArt() {
        request?.cancel()
        val current = preview ?: slides[at]
        val ready = next?.takeIf { it.first == current }
        next = null
        view.removeCallbacks(placeholder)
        // Swiping back often hits the memory cache in the next frame. Avoid a flash between images.
        if (ready == null) view.postDelayed(placeholder, 100)
        request = scope.launch {
            val bitmap = if (ready == null) load(current) else ready.second
            ensureActive()
            view.removeCallbacks(placeholder)
            if (bitmap != null) view.display(bitmap) else view.clearImage()
            val upcoming = following() ?: return@launch
            val image = load(upcoming)
            ensureActive()
            next = upcoming to image
        }
    }

    private fun move(delta: Int) {
        if (preview != null) {
            preview(null)
            return
        }
        if (slides.size < 2) return
        cancelTimer()
        val key = slides[at].card.key
        pending?.let { slides = it; pending = null }
        val index = slides.indexOfFirst { it.card.key == key }
        at = if (index < 0 && delta > 0) 0 else ((index.coerceAtLeast(0) + delta + slides.size) % slides.size)
        val current = slides[at]
        view.bind(current, at, slides.size)
        selected(current.card.key)
        if (active) showArt()
        update()
    }

    fun release() {
        pending = null
        preview = null
        enable(false)
        slides = emptyList()
        at = 0
        view.clearImage()
    }
}
