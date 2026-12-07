// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * A face's feature (M90): SFace's 128 floats, kept at unit length, so two features' likeness is their dot product
 * (cosine, -1 to 1). Stored as 512 little-endian bytes. Features never reach a log.
 */
object FaceMath {
    const val FEATURE = 128
    const val BYTES = FEATURE * 4

    /** [v] scaled to unit length (a zero vector stays zero). */
    fun normalised(v: FloatArray): FloatArray {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x
        val norm = sqrt(sum)
        if (norm == 0.0) return v.copyOf()
        return FloatArray(v.size) { (v[it] / norm).toFloat() }
    }

    /** The cosine of two unit-length features. */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }

    /** The unit-length mean of [features]. */
    fun mean(features: List<FloatArray>): FloatArray {
        val out = FloatArray(FEATURE)
        for (f in features) for (i in 0 until FEATURE) out[i] += f[i]
        return normalised(out)
    }

    /** The closest of [stored] to [feature] (-1 when there are none). */
    fun closest(feature: FloatArray, stored: List<FloatArray>): Float {
        var best = -1f
        for (s in stored) best = maxOf(best, cosine(feature, s))
        return best
    }

    fun toBytes(feature: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(feature.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (x in feature) buffer.putFloat(x)
        return buffer.array()
    }

    /** A stored feature, or null when the bytes aren't one. */
    fun fromBytes(bytes: ByteArray): FloatArray? {
        if (bytes.size != BYTES) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(FEATURE) { buffer.getFloat() }
    }
}
