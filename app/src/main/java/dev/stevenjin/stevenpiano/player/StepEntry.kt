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

/** How a piece's notes are timed (M88): [GRID], entered on a grid (typed in or sequenced), or [PLAYED] (anything else). */
enum class Entry(val words: String) {
    GRID("on the grid"),
    PLAYED("played"),
}

/**
 * Whether a piece's notes sit on a grid (M88): typed in step by step or sequenced, every onset exactly where the grid
 * puts it, which is what sounds mechanical, so [Performance] gives it a pianist's timing (Expression's lead, roll,
 * breath and phrase-end hold, and [Legato]); or played, a recorded performance (MAESTRO, a person at a keyboard) whose
 * timing is already a person's and is left as it is. Only the timing decides: Expression's loudness already scales
 * itself by the file's own dynamics. Pure, on the file's own onsets (off the drum channel).
 *
 * - **On the grid**: at least [GRID_SHARE] of the onsets within [Quantize.TOLERANCE] of a step, in ticks, as
 *   [Quantize.onGrid] counts them, on a finer grid than its sixteenths: a thirty-second or a sixteenth triplet, so
 *   Bach's thirty-seconds and a swing or triplet feel typed in count as on the grid.
 * - Fewer than [MIN_NOTES] notes say too little: played.
 *
 * Measured on 729 files of Steven's library (2026-12-04, up to 150 a collection): MAESTRO 0 of 150 on the grid (none
 * above 45 %); Mutopia 111 of 111; piano-midi.de 137 of 150; the fan-made modern songs 94 of 150.
 */
internal object StepEntry {
    const val GRID_SHARE = 0.95
    const val MIN_NOTES = 8

    /** [t]'s class, on its file's onsets and [piece]'s tempo. */
    fun of(t: NoteTable, piece: MidiPiece): Entry {
        var count = 0
        for (i in 0 until t.size) if (t.shapes(i)) count++
        val onsets = LongArray(count)
        count = 0
        for (i in 0 until t.size) if (t.shapes(i)) onsets[count++] = t.fileOnset[i]
        return of(onsets, piece.tempoMap)
    }

    /** The class of notes struck at [onsets] (µs) in a piece of [tempo]. */
    fun of(onsets: LongArray, tempo: TempoMap): Entry =
        if (onsets.size >= MIN_NOTES && onGrid(onsets, tempo)) Entry.GRID else Entry.PLAYED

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

    private const val THIRTY_SECONDS_PER_BEAT = 8.0
    private const val TRIPLETS_PER_BEAT = 6.0
}
