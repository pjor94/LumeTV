package it.lumetv.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/** Bound the source before allocation and fit the longest side without enlarging small artwork. */
internal fun decodeVideoArtwork(bytes: ByteArray, targetPx: Int): Bitmap {
    require(targetPx > 0 && bytes.size in 1..LogoPolicy.MAX_BYTES)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth in 1..8192 && bounds.outHeight in 1..8192 &&
        bounds.outWidth.toLong() * bounds.outHeight <= 24_000_000)

    val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inSampleSize = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / (inSampleSize * 2) >= targetPx) inSampleSize *= 2
    }
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest <= targetPx) return bitmap
    fun fit(side: Int) = (side.toLong() * targetPx / longest).toInt().coerceAtLeast(1)
    val resized = Bitmap.createScaledBitmap(bitmap, fit(bitmap.width), fit(bitmap.height), true)
    if (resized !== bitmap) bitmap.recycle()
    return resized
}
