package it.lumetv.app.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import kotlin.math.max
import kotlin.math.min

/** Artwork is borrowed from the video cache. Only the small, soft poster surrounds are ours. */
@SuppressLint("ViewConstructor") // The parent supplies the phone or TV layout at runtime.
internal class VideoHighlightArt(context: Context, private val mobile: Boolean) : View(context) {
    private class Frame(val image: Bitmap) {
        val poster = image.width < image.height * 1.3f
        val surround = if (poster) blurredSurround(image) else null
    }

    private val bounds = RectF()
    private val art = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dimmed = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = LightingColorFilter(0xFF787878.toInt(), 0)
    }
    private val side = Paint()
    private val bottom = Paint()
    private var current: Frame? = null
    private var previous: Frame? = null
    private var blend = 255
    private val fade = ValueAnimator.ofInt(0, 255).apply {
        duration = 220
        addUpdateListener {
            blend = it.animatedValue as Int
            if (blend == 255) previous = null
            invalidate()
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(bitmap: Bitmap?, animated: Boolean) {
        val next = bitmap?.takeUnless { it.isRecycled }
        if (next === current?.image) {
            if (!animated && fade.isStarted) fade.end()
            return
        }
        fade.cancel()
        previous = current?.takeIf {
            animated && next != null && isAttachedToWindow && TvStyle.animationsEnabled(context)
        }
        current = next?.let(::Frame)
        blend = if (previous != null) 0 else 255
        if (previous != null) fade.start()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        show(null, animated = false)
        super.onDetachedFromWindow()
    }

    // Let the copy measure first, then fill the exact space allocated by the parent.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        } else setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), 0)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w == 0 || h == 0) return
        val background = TvStyle.background
        if (!mobile) {
            side.shader = LinearGradient(0f, 0f, w.toFloat(), 0f,
                intArrayOf(background, background, 0xE60A0B0E.toInt(), 0x7C0A0B0E, Color.TRANSPARENT),
                floatArrayOf(0f, .27f, .45f, .60f, .76f), Shader.TileMode.CLAMP)
        }
        bottom.shader = if (mobile) {
            LinearGradient(0f, 0f, 0f, h.toFloat(),
                intArrayOf(0x00080D15, 0x6B080D15, 0xEB080D15.toInt(), background),
                floatArrayOf(0f, .33f, .67f, 1f), Shader.TileMode.CLAMP)
        } else {
            LinearGradient(0f, h * .73f, 0f, h.toFloat(), Color.TRANSPARENT, background, Shader.TileMode.CLAMP)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val frame = current ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        previous?.let { drawFrame(canvas, it, w, h, 255) }
        drawFrame(canvas, frame, w, h, blend)
        if (!mobile) canvas.drawRect(0f, 0f, w, h, side)
        canvas.drawRect(0f, 0f, w, h, bottom)
    }

    private fun drawFrame(canvas: Canvas, frame: Frame, w: Float, h: Float, opacity: Int) {
        val image = frame.image
        if (opacity == 0 || image.isRecycled) return
        if (frame.poster) {
            bounds.set(0f, 0f, w, h)
            dimmed.alpha = opacity
            frame.surround?.let { canvas.drawBitmap(it, null, bounds, dimmed) }
            val scale = if (mobile) min(w / image.width, h / image.height)
                else min(.36f * w / image.width, .90f * h / image.height)
            val center = w * if (mobile) .5f else .77f
            val halfWidth = image.width * scale / 2f
            val y = (h - image.height * scale) / 2f
            bounds.set(center - halfWidth, y, center + halfWidth, h - y)
        } else {
            val span = if (mobile) w else w * .76f
            val scale = max(span / image.width, h / image.height)
            val width = image.width * scale
            val height = image.height * scale
            val x = if (mobile) (w - width) / 2f else w - width
            val y = (h - height) * .32f
            bounds.set(x, y, x + width, y + height)
        }
        art.alpha = opacity
        canvas.drawBitmap(image, null, bounds, art)
    }

    private companion object {
        /** Successive 2x reductions average neighbouring samples, then the GPU interpolates the result. */
        fun blurredSurround(image: Bitmap): Bitmap? {
            if (Build.VERSION.SDK_INT >= 26 && image.config == Bitmap.Config.HARDWARE) return null
            var sample = createBitmap(32, 32)
            Canvas(sample).drawBitmap(image, null, RectF(0f, 0f, 32f, 32f), Paint(Paint.FILTER_BITMAP_FLAG))
            repeat(3) {
                sample = sample.scale(sample.width / 2, sample.height / 2)
            }
            return sample
        }
    }
}
