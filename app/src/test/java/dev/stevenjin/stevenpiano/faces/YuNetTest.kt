// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

/** YuNet's decoding and SFace's alignment (M90) on made-up outputs and points; no model, no face. */
class YuNetTest {
    private fun empty(): List<YuNet.Stride> = YuNet.STRIDES.map { s ->
        val n = (YuNet.SIZE / s) * (YuNet.SIZE / s)
        YuNet.Stride(FloatArray(n), FloatArray(n), FloatArray(n * 4), FloatArray(n * 10))
    }

    @Test
    fun `a cell's scores, box and points decode as OpenCV's FaceDetectorYN does, and overlaps are suppressed`() {
        val strides = empty()
        val s16 = strides[1]
        val cols = YuNet.SIZE / 16
        fun put(r: Int, c: Int, cls: Float, obj: Float) {
            val idx = r * cols + c
            s16.cls[idx] = cls
            s16.obj[idx] = obj
            s16.bbox[idx * 4] = 0.5f
            s16.bbox[idx * 4 + 1] = 0.25f
            s16.bbox[idx * 4 + 2] = ln(4f)
            s16.bbox[idx * 4 + 3] = ln(5f)
            for (p in 0 until 5) {
                s16.kps[idx * 10 + 2 * p] = p.toFloat()
                s16.kps[idx * 10 + 2 * p + 1] = 1f
            }
        }
        put(10, 20, 0.9f, 1.0f)
        put(10, 21, 0.85f, 0.9f)   // overlaps the first, scores lower
        put(30, 5, 0.81f, 0.81f)   // exactly 0.81: kept
        put(35, 35, 0.7f, 0.9f)    // under 0.80
        val faces = YuNet.decode(strides)
        assertEquals(2, faces.size)
        val f = faces[0]
        assertEquals(kotlin.math.sqrt(0.9f), f.score, 1e-6f)
        assertEquals((20 + 0.5f) * 16 - 32f, f.x, 1e-3f)
        assertEquals((10 + 0.25f) * 16 - 40f, f.y, 1e-3f)
        assertEquals(64f, f.w, 1e-3f)
        assertEquals(80f, f.h, 1e-3f)
        assertEquals((2 + 20) * 16f, f.landmarks[4], 1e-3f)
        assertEquals((1 + 10) * 16f, f.landmarks[5], 1e-3f)
        assertEquals(0.81f, faces[1].score, 1e-5f)
    }

    @Test
    fun `the alignment maps a face's points onto the template, and a scaled, shifted face back onto it`() {
        val template = floatArrayOf(38.2946f, 51.6963f, 73.5318f, 51.5014f, 56.0252f, 71.7366f, 41.5493f, 92.3655f, 70.7299f, 92.2041f)
        val identity = FaceAlign.transform(template)
        assertEquals(1.0, identity[0], 1e-6)
        assertEquals(0.0, identity[3], 1e-6)
        assertEquals(0.0, identity[2], 1e-4)
        val bigger = FloatArray(10) { if (it % 2 == 0) template[it] * 2 + 300 else template[it] * 2 + 100 }
        val m = FaceAlign.transform(bigger)
        assertEquals(0.5, m[0], 1e-6)
        for (p in 0 until 5) {
            val x = m[0] * bigger[2 * p] + m[1] * bigger[2 * p + 1] + m[2]
            val y = m[3] * bigger[2 * p] + m[4] * bigger[2 * p + 1] + m[5]
            assertEquals(template[2 * p].toDouble(), x, 1e-3)
            assertEquals(template[2 * p + 1].toDouble(), y, 1e-3)
        }
        // A flat grey frame warps to flat grey inside, black only where the crop leaves it.
        val frame = IntArray(640 * 480) { 0x808080 }
        val crop = FaceAlign.crop(frame, 640, 480, m)
        assertEquals(128f, crop[56 * 112 + 56], 1e-3f)
        assertTrue(crop.size == 3 * 112 * 112)
    }

    @Test
    fun `features keep unit length and round-trip through their bytes`() {
        val f = FaceMath.normalised(FloatArray(128) { it - 64f })
        assertEquals(1f, FaceMath.cosine(f, f), 1e-5f)
        val back = FaceMath.fromBytes(FaceMath.toBytes(f))!!
        assertTrue(f.contentEquals(back))
        assertEquals(null, FaceMath.fromBytes(ByteArray(10)))
    }
}
