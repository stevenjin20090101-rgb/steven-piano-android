// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.player

import dev.stevenjin.stevenpiano.midi.MidiPiece
import dev.stevenjin.stevenpiano.midi.TempoMap
import dev.stevenjin.stevenpiano.score.Quantize
import kotlin.math.abs
import kotlin.math.sqrt

/** How a piece's notes were made (M88): [TYPED] in on a grid with flat velocities, or [PLAYED] (anything else). */
enum class Entry(val words: String) {
    TYPED("typed in"),
    PLAYED("played"),
}

/**
 * Whether a piece was typed in (M88): its notes entered on a grid, step by step, their velocities flat, so it plays like
 * a machine until [Performance] shapes it; or played, a recorded performance (MAESTRO, a person at a keyboard) whose
 * timing is already a person's and is left as it is. Pure, on the file's own onsets and velocities (off the drum channel).
 *
 * - **On the grid**: at least [GRID_SHARE] of the onsets within [Quantize.TOLERANCE] of a step, in ticks, as
 *   [Quantize.onGrid] counts them, on a finer grid than its sixteenths: a thirty-second or a sixteenth triplet, so
 *   Bach's thirty-seconds and a swing or triplet feel typed in count as typed.
 * - **Flat or nearly**: the velocities' standard deviation under [FLAT_DEVIATION], or at least [FLAT_SHARE] of the
 *   notes on their [FLAT_VALUES] commonest velocities (a typed file sets one velocity per track, hand or marking).
 * - Fewer than [MIN_NOTES] notes say too little: played.
 *
 * Measured on 729 files of Steven's library (2026-12-04, up to 150 a collection): MAESTRO 0 of 150 typed (none above
 * 45 % on the grid); Mutopia 111 of 111; piano-midi.de 1 of 150 (137 on the grid, but their velocities are set note by
 * note: the commonest eight cover 69 % at most); the fan-made modern songs 82 of 150.
 */
internal object StepEntry {
    const val GRID_SHARE = 0.95
    const val FLAT_DEVIATION = 6.0
    const val FLAT_VALUES = 8
    const val FLAT_SHARE = 0.9
    const val MIN_NOTES = 8

    /** [t]'s class, on its file's onsets and velocities and [piece]'s tempo. */
    fun of(t: NoteTable, piece: MidiPiece): Entry {
        var count = 0
        for (i in 0 until t.size) if (t.shapes(i)) count++
        val onsets = LongArray(count)
        val velocities = IntArray(count)
        count = 0
        for (i in 0 until t.size) {
            if (!t.shapes(i)) continue
            onsets[count] = t.fileOnset[i]
            velocities[count++] = t.fileVelocity[i]
        }
        return of(onsets, velocities, piece.tempoMap)
    }

    /** The class of notes struck at [onsets] (µs) with [velocities], one each, in a piece of [tempo]. */
    fun of(onsets: LongArray, velocities: IntArray, tempo: TempoMap): Entry {
        if (onsets.size < MIN_NOTES || velocities.size != onsets.size) return Entry.PLAYED
        if (!onGrid(onsets, tempo)) return Entry.PLAYED
        return if (flat(velocities)) Entry.TYPED else Entry.PLAYED
    }

    /** Whether at least [GRID_SHARE] of [onsets] (µs) fall within [Quantize.TOLERANCE] of a thirty-second or a sixteenth triplet, in ticks. */
    fun onGrid(onsets: LongArray, tempo: TempoMap): Boolean {
        if (onsets.isEmpty() || tempo.ppq <= 0) return false
        val thirtySecond = tempo.ppq / THIRTY_SECONDS_PER_BEAT
        val triplet = tempo.ppq / TRIPLETS_PER_BEAT
        var on = 0
        for (at in onsets) {
            val ticks = tempo.ticksAt(at)
            if (near(ticks / thirtySecond) || near(ticks / triplet)) on++
        }
        return on >= GRID_SHARE * onsets.size
    }

    private fun near(steps: Double): Boolean = abs(steps - Math.rint(steps)) <= Quantize.TOLERANCE

    /** Whether [velocities] are flat or nearly so. */
    fun flat(velocities: IntArray): Boolean {
        if (velocities.isEmpty()) return false
        var sum = 0.0
        for (v in velocities) sum += v
        val mean = sum / velocities.size
        var squares = 0.0
        for (v in velocities) squares += (v - mean) * (v - mean)
        if (sqrt(squares / velocities.size) < FLAT_DEVIATION) return true
        val counts = IntArray(MAX_VELOCITY + 1)
        for (v in velocities) counts[v.coerceIn(0, MAX_VELOCITY)]++
        counts.sort()
        var most = 0
        for (k in 0 until FLAT_VALUES) most += counts[MAX_VELOCITY - k]
        return most >= FLAT_SHARE * velocities.size
    }

    private const val MAX_VELOCITY = 127
    private const val THIRTY_SECONDS_PER_BEAT = 8.0
    private const val TRIPLETS_PER_BEAT = 6.0
}
