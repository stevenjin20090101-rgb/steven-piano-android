// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import kotlin.math.floor

/**
 * SFace's alignment (M90), as OpenCV's `FaceRecognizerSF::alignCrop`: the similarity transform (rotation, one scale,
 * a shift; least squares, Umeyama's) that takes a face's five points onto ArcFace's 112 x 112 template, then the frame
 * warped through it (bilinear, black outside). The model reads RGB, 0-255, channel by channel.
 */
object FaceAlign {
    const val SIZE = 112

    /** ArcFace's five points in the 112 x 112 crop: right eye, left eye, nose tip, right and left corners of the mouth. */
    private val TEMPLATE = floatArrayOf(
        38.2946f, 51.6963f,
        73.5318f, 51.5014f,
        56.0252f, 71.7366f,
        41.5493f, 92.3655f,
        70.7299f, 92.2041f,
    )

    /**
     * The transform from the frame to the crop, as `[a, -b, tx, b, a, ty]` (x' = a x - b y + tx, y' = b x + a y + ty), for
     * five [points] (x, y pairs). In complex numbers, with both sets of points centred, `s = Σ conj(z) w / Σ |z|²`.
     */
    fun transform(points: FloatArray): DoubleArray {
        var sx = 0.0
        var sy = 0.0
        var dx = 0.0
        var dy = 0.0
        for (i in 0 until 5) {
            sx += points[2 * i]
            sy += points[2 * i + 1]
            dx += TEMPLATE[2 * i]
            dy += TEMPLATE[2 * i + 1]
        }
        sx /= 5
        sy /= 5
        dx /= 5
        dy /= 5
        var re = 0.0
        var im = 0.0
        var norm = 0.0
        for (i in 0 until 5) {
            val zx = points[2 * i] - sx
            val zy = points[2 * i + 1] - sy
            val wx = TEMPLATE[2 * i] - dx
            val wy = TEMPLATE[2 * i + 1] - dy
            re += zx * wx + zy * wy
            im += zx * wy - zy * wx
            norm += zx * zx + zy * zy
        }
        val a = if (norm == 0.0) 1.0 else re / norm
        val b = if (norm == 0.0) 0.0 else im / norm
        val tx = dx - (a * sx - b * sy)
        val ty = dy - (b * sx + a * sy)
        return doubleArrayOf(a, -b, tx, b, a, ty)
    }

    /**
     * The 112 x 112 crop of [rgb] (packed 0xRRGGBB, [width] x [height]) through [m] ([transform]), as SFace's input: R, G
     * then B planes, 0-255.
     */
    fun crop(rgb: IntArray, width: Int, height: Int, m: DoubleArray): FloatArray {
        val out = FloatArray(3 * SIZE * SIZE)
        forEachPixel(rgb, width, height, m) { i, r, g, b ->
            out[i] = r
            out[SIZE * SIZE + i] = g
            out[2 * SIZE * SIZE + i] = b
        }
        return out
    }

    /** The same crop packed 0xFFRRGGBB, for a picture of the face. */
    fun cropArgb(rgb: IntArray, width: Int, height: Int, m: DoubleArray): IntArray {
        val out = IntArray(SIZE * SIZE)
        forEachPixel(rgb, width, height, m) { i, r, g, b ->
            out[i] = (0xFF shl 24) or (r.toInt() shl 16) or (g.toInt() shl 8) or b.toInt()
        }
        return out
    }

    private inline fun forEachPixel(rgb: IntArray, width: Int, height: Int, m: DoubleArray, put: (Int, Float, Float, Float) -> Unit) {
        val a = m[0]
        val b = m[3]
        val tx = m[2]
        val ty = m[5]
        val det = a * a + b * b
        if (det == 0.0) return
        for (v in 0 until SIZE) {
            for (u in 0 until SIZE) {
                // The inverse of [[a, -b], [b, a]] is [[a, b], [-b, a]] / (a² + b²).
                val px = u - tx
                val py = v - ty
                val x = (a * px + b * py) / det
                val y = (-b * px + a * py) / det
                val x0 = floor(x).toInt()
                val y0 = floor(y).toInt()
                val fx = (x - x0).toFloat()
                val fy = (y - y0).toFloat()
                var r = 0f
                var g = 0f
                var bl = 0f
                for (k in 0 until 4) {
                    val xi = x0 + (k and 1)
                    val yi = y0 + (k shr 1)
                    if (xi < 0 || yi < 0 || xi >= width || yi >= height) continue
                    val weight = (if (k and 1 == 0) 1 - fx else fx) * (if (k shr 1 == 0) 1 - fy else fy)
                    val p = rgb[yi * width + xi]
                    r += weight * ((p shr 16) and 0xFF)
                    g += weight * ((p shr 8) and 0xFF)
                    bl += weight * (p and 0xFF)
                }
                put(v * SIZE + u, r, g, bl)
            }
        }
    }
}

/**
 * How sharp a face is (M90): the variance of the 3 x 3 Laplacian (OpenCV's default kernel, 0 1 0 / 1 -4 1 / 0 1 0) over the
 * face's box in the frame's brightness, at the frame's own resolution, as Palm measured it (35 or more to start someone).
 */
object Sharpness {
    fun of(luma: ByteArray, width: Int, height: Int, rowStride: Int, box: FaceBox): Double {
        val x0 = box.x.toInt().coerceIn(1, width - 2)
        val y0 = box.y.toInt().coerceIn(1, height - 2)
        val x1 = (box.x + box.w).toInt().coerceIn(1, width - 2)
        val y1 = (box.y + box.h).toInt().coerceIn(1, height - 2)
        if (x1 <= x0 || y1 <= y0) return 0.0
        var sum = 0.0
        var squares = 0.0
        var n = 0
        for (y in y0..y1) {
            for (x in x0..x1) {
                fun at(xx: Int, yy: Int) = luma[yy * rowStride + xx].toInt() and 0xFF
                val l = (at(x, y - 1) + at(x - 1, y) + at(x + 1, y) + at(x, y + 1) - 4 * at(x, y)).toDouble()
                sum += l
                squares += l * l
                n++
            }
        }
        val mean = sum / n
        return squares / n - mean * mean
    }
}
