package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.ImageMath
import dd.p4u1.photowall.core.ImageProcessor
import dd.p4u1.photowall.core.ImageSize
import java.awt.Color
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.FileImageOutputStream

/**
 * The relay step for still pictures on a desktop JVM: decode → apply EXIF orientation → downsample
 * so the longest side is ≤ 2048 px → JPEG quality 90. (Animated GIFs never get here: the shared
 * host code passes them through untouched.)
 */
class DesktopImageProcessor : ImageProcessor {
    override fun process(src: File, dst: File): ImageSize {
        checkDimensions(src)
        val decoded: BufferedImage = ImageIO.read(src) ?: throw IOException("could not decode image")
        val oriented = applyOrientation(decoded, exifOrientation(src))
        val (tw, th) = ImageMath.relaySize(oriented.width, oriented.height)
        val out = toRgb(scale(oriented, tw, th))
        writeJpeg(out, dst)
        return ImageSize(out.width, out.height)
    }

    /** Refuse absurd dimensions (decompression bombs) before decoding anything. */
    private fun checkDimensions(src: File) {
        ImageIO.createImageInputStream(src)?.use { input ->
            val readers = ImageIO.getImageReaders(input)
            if (!readers.hasNext()) throw IOException("not an image")
            val reader = readers.next()
            try {
                reader.input = input
                val w = reader.getWidth(0).toLong()
                val h = reader.getHeight(0).toLong()
                if (w <= 0 || h <= 0) throw IOException("not an image")
                if (w * h > MAX_SOURCE_PIXELS) throw IOException("image dimensions too large")
            } finally {
                reader.dispose()
            }
        } ?: throw IOException("not an image")
    }

    /** Progressive halving then one bilinear step: clean results for large reductions. */
    private fun scale(img: BufferedImage, tw: Int, th: Int): BufferedImage {
        if (img.width == tw && img.height == th) return img
        var cur = img
        while (cur.width / 2 >= tw && cur.height / 2 >= th) {
            cur = draw(cur, cur.width / 2, cur.height / 2)
        }
        return if (cur.width == tw && cur.height == th) cur else draw(cur, tw, th)
    }

    private fun draw(img: BufferedImage, w: Int, h: Int): BufferedImage {
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.color = Color.BLACK // transparency shows black, as on the Android host
            g.fillRect(0, 0, w, h)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(img, 0, 0, w, h, null)
        } finally {
            g.dispose()
        }
        return out
    }

    private fun toRgb(img: BufferedImage): BufferedImage =
        if (img.type == BufferedImage.TYPE_INT_RGB) img else draw(img, img.width, img.height)

    private fun applyOrientation(img: BufferedImage, orientation: Int): BufferedImage {
        if (orientation !in 2..8) return img
        val w = img.width
        val h = img.height
        val t = AffineTransform()
        val swap = orientation >= 5
        when (orientation) {
            2 -> { t.scale(-1.0, 1.0); t.translate(-w.toDouble(), 0.0) }
            3 -> { t.translate(w.toDouble(), h.toDouble()); t.rotate(Math.PI) }
            4 -> { t.scale(1.0, -1.0); t.translate(0.0, -h.toDouble()) }
            5 -> { t.rotate(Math.PI / 2); t.scale(1.0, -1.0) }
            6 -> { t.translate(h.toDouble(), 0.0); t.rotate(Math.PI / 2) }
            7 -> { t.scale(-1.0, 1.0); t.translate(-h.toDouble(), 0.0); t.translate(0.0, w.toDouble()); t.rotate(-Math.PI / 2) }
            8 -> { t.translate(0.0, w.toDouble()); t.rotate(-Math.PI / 2) }
        }
        val out = BufferedImage(if (swap) h else w, if (swap) w else h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.color = Color.BLACK
            g.fillRect(0, 0, out.width, out.height)
            g.drawImage(img, t, null)
        } finally {
            g.dispose()
        }
        return out
    }

    private fun writeJpeg(img: BufferedImage, dst: File) {
        val writers = ImageIO.getImageWritersByFormatName("jpeg")
        if (!writers.hasNext()) throw IOException("no JPEG encoder")
        val writer = writers.next()
        dst.delete()
        try {
            FileImageOutputStream(dst).use { out ->
                writer.output = out
                val param = writer.defaultWriteParam
                param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                param.compressionQuality = 0.9f
                writer.write(null, IIOImage(img, null, null), param)
            }
        } finally {
            writer.dispose()
        }
    }

    companion object {
        const val MAX_SOURCE_PIXELS = 200_000_000L

        /** EXIF orientation (1–8) of a JPEG, or 1 when there is none or the file is something else. */
        fun exifOrientation(file: File): Int = try {
            RandomAccessFile(file, "r").use { f ->
                if (f.readUnsignedShort() != 0xFFD8) return 1
                while (f.filePointer < f.length() - 4) {
                    val marker = f.readUnsignedShort()
                    if (marker and 0xFF00 != 0xFF00) return 1
                    if (marker == 0xFFDA || marker == 0xFFD9) return 1 // image data: no EXIF before it
                    val len = f.readUnsignedShort()
                    if (len < 2) return 1
                    val next = f.filePointer + len - 2
                    if (marker == 0xFFE1 && len >= 16 && len <= 65535) {
                        val seg = ByteArray(len - 2)
                        f.readFully(seg)
                        val o = orientationFromExif(seg)
                        if (o != 0) return o
                    }
                    f.seek(next)
                }
                1
            }
        } catch (e: Exception) {
            1
        }

        private fun orientationFromExif(seg: ByteArray): Int {
            if (seg.size < 14 || String(seg, 0, 4, Charsets.US_ASCII) != "Exif") return 0
            val base = 6
            val little = when {
                seg[base] == 'I'.code.toByte() && seg[base + 1] == 'I'.code.toByte() -> true
                seg[base] == 'M'.code.toByte() && seg[base + 1] == 'M'.code.toByte() -> false
                else -> return 0
            }
            fun u16(p: Int): Int {
                val a = seg[p].toInt() and 0xFF
                val b = seg[p + 1].toInt() and 0xFF
                return if (little) a or (b shl 8) else (a shl 8) or b
            }
            fun u32(p: Int): Long = if (little) u16(p).toLong() or (u16(p + 2).toLong() shl 16)
            else (u16(p).toLong() shl 16) or u16(p + 2).toLong()
            val ifd = base + u32(base + 4)
            if (ifd < base || ifd + 2 > seg.size) return 0
            val count = u16(ifd.toInt())
            for (i in 0 until count) {
                val e = ifd.toInt() + 2 + i * 12
                if (e + 12 > seg.size) return 0
                if (u16(e) == 0x0112) {
                    val v = u16(e + 8)
                    return if (v in 1..8) v else 0
                }
            }
            return 0
        }
    }
}
