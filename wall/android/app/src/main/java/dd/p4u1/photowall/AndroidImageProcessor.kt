package dd.p4u1.photowall

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import dd.p4u1.photowall.core.ImageMath
import dd.p4u1.photowall.core.ImageProcessor
import dd.p4u1.photowall.core.ImageSize
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Decode → downsample so the longest side is ≤ 2048 px → JPEG quality 90.
 * The framework ExifInterface is used on purpose: the project allows no AndroidX runtime libraries,
 * and it only reads the orientation tag of a file this app downloaded itself.
 */
@SuppressLint("ExifInterface")
class AndroidImageProcessor : ImageProcessor {
    override fun process(src: File, dst: File): ImageSize {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.path, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) throw IOException("not an image")
        if (w.toLong() * h.toLong() > MAX_SOURCE_PIXELS) throw IOException("image dimensions too large")

        // Subsample while decoding so a huge source never has to fit in memory at full size.
        val opts = BitmapFactory.Options().apply { inSampleSize = ImageMath.relaySample(maxOf(w, h)) }
        val decoded = BitmapFactory.decodeFile(src.path, opts) ?: throw IOException("could not decode image")
        var out = decoded
        try {
            val (tw, th) = ImageMath.relaySize(decoded.width, decoded.height)
            val rotation = exifRotation(src)
            if (tw != decoded.width || th != decoded.height || rotation != 0) {
                val m = Matrix()
                m.postScale(tw.toFloat() / decoded.width, th.toFloat() / decoded.height)
                if (rotation != 0) m.postRotate(rotation.toFloat())
                out = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            }
            FileOutputStream(dst).use {
                if (!out.compress(Bitmap.CompressFormat.JPEG, 90, it)) throw IOException("could not encode image")
            }
            return ImageSize(out.width, out.height)
        } finally {
            if (out !== decoded) out.recycle()
            decoded.recycle()
        }
    }

    private fun exifRotation(src: File): Int = try {
        when (android.media.ExifInterface(src.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    } catch (e: Exception) {
        0
    }

    companion object {
        /** Refuse absurd dimensions (decompression bombs) before decoding anything. */
        const val MAX_SOURCE_PIXELS = 200_000_000L
    }
}
