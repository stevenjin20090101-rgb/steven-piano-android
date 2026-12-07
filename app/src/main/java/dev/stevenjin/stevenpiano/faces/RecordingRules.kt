// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import kotlin.math.abs

/** A recorded minute on disk: its number (epoch minutes) and its file's size. */
data class RecordedMinute(val minute: Long, val bytes: Long)

/**
 * What recordings are kept (M90, Palm's way): only minutes with motion or a face, with the minute before and the minute
 * after (60 s each side); none older than [KEEP_DAYS] days; and never more than the smaller of [MAX_BYTES] and
 * [FREE_SHARE] of the free space now, the oldest going first.
 */
object RecordingRetention {
    const val KEEP_DAYS = 7
    const val MAX_BYTES = 20_000_000_000L
    const val FREE_SHARE = 0.25
    private const val MINUTE_MS = 60_000L

    /** Whether a finished minute is kept, from activity in the minute [before], [during] it and [after]. */
    fun keep(before: Boolean, during: Boolean, after: Boolean): Boolean = before || during || after

    /** The most the recordings may take with [freeBytes] free. */
    fun cap(freeBytes: Long): Long = minOf(MAX_BYTES, (freeBytes.coerceAtLeast(0) * FREE_SHARE).toLong())

    /** The minutes to delete now: every one older than [KEEP_DAYS], then the oldest until the rest fit [cap]. */
    fun toDelete(minutes: List<RecordedMinute>, nowMs: Long, freeBytes: Long): List<RecordedMinute> {
        val oldest = nowMs / MINUTE_MS - KEEP_DAYS * 24L * 60
        val sorted = minutes.sortedBy { it.minute }
        val (expired, kept) = sorted.partition { it.minute < oldest }
        val out = expired.toMutableList()
        var total = kept.sumOf { it.bytes }
        val cap = cap(freeBytes)
        for (m in kept) {
            if (total <= cap) break
            out += m
            total -= m.bytes
        }
        return out
    }
}

/**
 * Motion between looks (M90): the frame's brightness averaged over a [COLS] x [ROWS] grid, compared with the last look's;
 * motion when at least [CELLS] cells changed by more than [LEVELS] (of 255). Cheap, and blind to the camera's own noise.
 */
class Motion {
    private var last: IntArray? = null

    /** Whether the frame ([luma], [width] x [height], rows [rowStride] apart) moved since the last one. */
    fun moved(luma: ByteArray, width: Int, height: Int, rowStride: Int): Boolean {
        val grid = grid(luma, width, height, rowStride)
        val before = last
        last = grid
        if (before == null) return false
        var changed = 0
        for (i in grid.indices) if (abs(grid[i] - before[i]) > LEVELS) changed++
        return changed >= CELLS
    }

    fun reset() {
        last = null
    }

    companion object {
        const val COLS = 32
        const val ROWS = 24
        const val LEVELS = 12
        const val CELLS = 3

        /** The grid's cells' mean brightness, sampling every other pixel. */
        fun grid(luma: ByteArray, width: Int, height: Int, rowStride: Int): IntArray {
            val sums = LongArray(COLS * ROWS)
            val counts = IntArray(COLS * ROWS)
            var y = 0
            while (y < height) {
                val row = (y * ROWS / height) * COLS
                var x = 0
                while (x < width) {
                    val cell = row + x * COLS / width
                    sums[cell] += (luma[y * rowStride + x].toInt() and 0xFF).toLong()
                    counts[cell]++
                    x += 2
                }
                y += 2
            }
            return IntArray(COLS * ROWS) { if (counts[it] == 0) 0 else (sums[it] / counts[it]).toInt() }
        }
    }
}
