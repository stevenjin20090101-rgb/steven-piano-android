// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.Image
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream

/**
 * One camera frame copied out of the camera's buffers (M90), YUV 4:2:0 as planes ([y] full size, [u] and [v] at half), so
 * the camera's own buffer goes back at once. One per consumer, reused: the latest frame only, never a queue.
 */
class Frame(val width: Int, val height: Int) {
    val y = ByteArray(width * height)
    val u = ByteArray((width / 2) * (height / 2))
    val v = ByteArray((width / 2) * (height / 2))
    var at = 0L
    private val row = ByteArray(maxOf(width, 1) * 2)

    fun copy(image: Image, now: Long) {
        at = now
        val planes = image.planes
        val yPlane = planes[0]
        val yBuffer = yPlane.buffer
        for (r in 0 until height) {
            yBuffer.position(r * yPlane.rowStride)
            if (yPlane.pixelStride == 1) {
                yBuffer.get(y, r * width, width)
            } else {
                for (c in 0 until width) y[r * width + c] = yBuffer.get(r * yPlane.rowStride + c * yPlane.pixelStride)
            }
        }
        chroma(planes[1], u)
        chroma(planes[2], v)
    }

    private fun chroma(plane: Image.Plane, out: ByteArray) {
        val buffer = plane.buffer
        val w = width / 2
        val step = plane.pixelStride
        val limit = buffer.limit()
        for (r in 0 until height / 2) {
            val start = r * plane.rowStride
            val length = minOf((w - 1) * step + 1, limit - start)
            if (length <= 0) break
            buffer.position(start)
            buffer.get(row, 0, length)
            for (c in 0 until w) {
                val i = c * step
                out[r * w + c] = if (i < length) row[i] else 0
            }
        }
    }

    /**
     * The frame as packed 0xFFRRGGBB, turned [rotation] degrees clockwise (so faces stand upright for the detector),
     * written into [rgb] (and its brightness into [luma]); returns the turned width and height.
     */
    fun toRgb(rotation: Int, rgb: IntArray, luma: ByteArray): Pair<Int, Int> {
        val w = width
        val h = height
        val turned = rotation == 90 || rotation == 270
        val ow = if (turned) h else w
        val oh = if (turned) w else h
        val cw = w / 2
        for (yy in 0 until h) {
            for (xx in 0 until w) {
                val lum = y[yy * w + xx].toInt() and 0xFF
                val ci = (yy / 2) * cw + (xx / 2)
                val cb = (u[ci].toInt() and 0xFF) - 128
                val cr = (v[ci].toInt() and 0xFF) - 128
                // BT.601 full range, as camera frames are: integer weights over 1024.
                val r = (lum + ((1436 * cr) shr 10)).coerceIn(0, 255)
                val g = (lum - ((352 * cb + 731 * cr) shr 10)).coerceIn(0, 255)
                val b = (lum + ((1815 * cb) shr 10)).coerceIn(0, 255)
                val i = when (rotation) {
                    90 -> xx * ow + (h - 1 - yy)
                    180 -> (h - 1 - yy) * ow + (w - 1 - xx)
                    270 -> (w - 1 - xx) * ow + yy
                    else -> yy * ow + xx
                }
                rgb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                luma[i] = lum.toByte()
            }
        }
        return ow to oh
    }
}

/** A face as the live view draws it: its box, and its label (a name, or "Unknown #N"), [named] for a named person. */
class LiveBox(val box: FaceBox, val label: String?, val named: Boolean)

/**
 * Pictures from the camera (M90): the live view's frame with its boxes, a snapshot, a thumbnail, a crop. Monochrome as
 * DESIGN.md asks: an unknown face is a thin white box (as on Palm); a named one a heavier white box with its name on an
 * ink-on-paper label. No other colour.
 */
object Pictures {
    private const val INK = 0xFF0E0E0E.toInt()
    private const val PAPER = 0xFFF2F2F2.toInt()
    private const val GREY = 0xFFA3A3A3.toInt()

    private val thin = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = PAPER
        isAntiAlias = true
    }
    private val heavy = Paint(thin).apply { strokeWidth = 4f }
    private val text = Paint().apply {
        textSize = 18f
        typeface = Typeface.DEFAULT_BOLD
        isAntiAlias = true
    }
    private val fill = Paint().apply { style = Paint.Style.FILL }

    fun bitmap(rgb: IntArray, width: Int, height: Int): Bitmap = Bitmap.createBitmap(rgb, width, height, Bitmap.Config.ARGB_8888)

    /** The live view's JPEG: the frame with every face's box and label. */
    fun live(rgb: IntArray, width: Int, height: Int, boxes: List<LiveBox>, quality: Int = 70): ByteArray {
        val bitmap = bitmap(rgb, width, height).copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(bitmap)
        for (b in boxes) {
            val r = RectF(b.box.x, b.box.y, b.box.x + b.box.w, b.box.y + b.box.h)
            canvas.drawRect(r, if (b.named) heavy else thin)
            val label = b.label ?: continue
            val tw = text.measureText(label)
            val top = (r.top - 26f).coerceAtLeast(0f)
            fill.color = if (b.named) PAPER else Color.argb(170, 14, 14, 14)
            canvas.drawRoundRect(RectF(r.left, top, r.left + tw + 12f, top + 24f), 6f, 6f, fill)
            text.color = if (b.named) INK else GREY
            canvas.drawText(label, r.left + 6f, top + 18f, text)
        }
        return jpeg(bitmap, quality).also { bitmap.recycle() }
    }

    /** The frame scaled to fit [longest] px on its longer side. */
    fun scaled(rgb: IntArray, width: Int, height: Int, longest: Int, quality: Int = 80): ByteArray {
        val source = bitmap(rgb, width, height)
        val scale = minOf(1f, longest.toFloat() / maxOf(width, height))
        val out = if (scale < 1f) source.scale((width * scale).toInt(), (height * scale).toInt()) else source
        return jpeg(out, quality).also {
            if (out !== source) out.recycle()
            source.recycle()
        }
    }

    /** A face's picture for the People page: its box with a margin, square, [size] px. */
    fun crop(rgb: IntArray, width: Int, height: Int, box: FaceBox, size: Int = 160): ByteArray {
        val side = (maxOf(box.w, box.h) * 1.4f).toInt().coerceAtMost(minOf(width, height)).coerceAtLeast(1)
        val x = (box.centreX - side / 2).toInt().coerceIn(0, width - side)
        val y = (box.centreY - side / 2).toInt().coerceIn(0, height - side)
        val source = bitmap(rgb, width, height)
        val square = Bitmap.createBitmap(source, x, y, side, side)
        val out = square.scale(size, size)
        return jpeg(out, 85).also {
            out.recycle()
            if (square !== source) square.recycle()
            source.recycle()
        }
    }

    fun jpeg(bitmap: Bitmap, quality: Int): ByteArray =
        ByteArrayOutputStream(64 * 1024).also { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
}
