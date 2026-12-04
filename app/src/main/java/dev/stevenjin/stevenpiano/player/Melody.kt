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
import dev.stevenjin.stevenpiano.score.Hands
import kotlin.math.roundToInt

/**
 * How loud a velocity lands at the piano (M84; firmware 2.1.5, BLE_SETTINGS.md › Distinct loudness steps). With Full
 * power off and [steps] N (2–8), every Note On snaps to one of N strike forces: v = velocity × [velMult] × [volumePct] /
 * 100, within 1–127, and its band ⌊(v − 1) × N / 127⌋, within 0..N − 1 ([band]). [flurry]: a note struck under half the
 * burst gap after the strike before (any key) goes up one band, never past the top (`burstboost` and `burstgap` above
 * 0, or unsaid). [steps] 0: no steps (the smooth curve, Full power, or a piano that doesn't say).
 */
data class Loudness(val steps: Int = 0, val velMult: Double = 1.0, val volumePct: Int = 100, val flurry: Boolean = true) {
    /** The band (0..[steps] − 1) a velocity [sent] to the piano lands in, as the firmware works it out (in floats). */
    fun band(sent: Int): Int {
        var v = sent.toFloat() * velMult.toFloat()
        if (volumePct < FULL_VOLUME) v = v * volumePct.toFloat() / FULL_VOLUME.toFloat()
        v = v.coerceIn(1f, MAX_VELOCITY.toFloat())
        return ((v - 1f) * steps.toFloat() / MAX_VELOCITY.toFloat()).toInt().coerceIn(0, steps - 1)
    }

    companion object {
        val SMOOTH = Loudness()

        /** The steps' count, `velsteps`, as 2.1.5 takes it. */
        val STEPS = 2..8

        private const val FULL_VOLUME = 100
        private const val MAX_VELOCITY = 127

        /**
         * The loudness of a piano's dump: its steps only on one that says `!stepsproto=1`, with Full power off and
         * `velsteps` 2–8; `velmult` (0.10–5.00) and `volume` (0–100) as it reports them, else 1 and 100.
         */
        fun of(values: Map<String, String>, facts: Map<String, String>): Loudness {
            val stepped = facts["stepsproto"]?.trim() == "1" && values["fullpower"]?.trim() == "0"
            val steps = if (stepped) values["velsteps"]?.trim()?.toIntOrNull()?.takeIf { it in STEPS } ?: 0 else 0
            val mult = values["velmult"]?.trim()?.toDoubleOrNull()?.takeIf { it in 0.1..5.0 } ?: 1.0
            val volume = values["volume"]?.trim()?.toIntOrNull()?.takeIf { it in 0..FULL_VOLUME } ?: FULL_VOLUME
            val gap = values["burstgap"]?.trim()?.toIntOrNull()
            val boost = values["burstboost"]?.trim()?.toIntOrNull()
            return Loudness(steps, mult, volume, flurry = !(gap == 0 || boost == 0))
        }
    }
}

/**
 * The melody louder, everything else the background (M84, Piano › Playback › Melody louder), with [Dynamics] in
 * [Performance]. Steven: "the main keys, since it's the melody, should be louder".
 *
 * - **The melody**: the notes of the file's melody or right-hand tracks, by name (melody, lead, voice, vocal, solo,
 *   soprano, tune; right, RH, treble, upper, as [Hands] reads a hand), when they are some of the notes and not all; else
 *   the highest note sounding at each moment, the top of each onset cluster as [Expression]'s roles have it. The rest is
 *   the background.
 * - **Where each lands** ([Layout]): on a piano with loudness steps, the melody in the top two bands it can reach (the
 *   top one with only two or three), the background in the lower half, at least two bands under the melody when a
 *   flurry could lift it by one (one band with only two): through the router's Velocity, `velmult` and `volume` as
 *   [Loudness] says. With no steps, the same layout of the stock five over 1–127. Full power ignores velocity: no harm.
 * - **Each keeps its shape**: a group's velocities move together, squeezed only if they spread wider than their room,
 *   then shifted as little as lands them (the melody only up, the background only down, the quietest note kept where
 *   its room allows): a rank-preserving rescale, never a flat value.
 * - After [Repeats], whose kept notes gain a little for those they stand for, the background is held under its band's
 *   top again ([Landing.settle]).
 */
internal object Melody {
    /** The bands a piano without steps is laid out in: the stock `velsteps`. */
    const val SMOOTH_BANDS = 5

    /** The melody's words in a track's name, beside a right hand's ([Hands.classify]). */
    private val WORDS = setOf("melody", "melodie", "lead", "voice", "vocal", "vocals", "vox", "solo", "soprano", "tune")

    /**
     * Shapes [t]'s velocities in place: the melody into its bands, the background into its own. [hands] one per note, or
     * none; [floor] the quietest note; [velocityPct] the router's Velocity. Null when nothing was shaped (no melody, no
     * background, or a piano that plays one band at most).
     */
    fun shape(t: NoteTable, piece: MidiPiece, hands: ByteArray?, loudness: Loudness, floor: Int, velocityPct: Int): Landing? =
        shape(t, sung(t, piece, hands), loudness, floor, velocityPct)

    /**
     * The melody of [t] (true) and the background (false): the notes of the tracks named for it, else the top of each
     * onset cluster as [Expression]'s roles have it. M88: [Legato] holds the same notes on.
     */
    fun sung(t: NoteTable, piece: MidiPiece, hands: ByteArray?): BooleanArray = byTrack(t, piece) ?: Expression.melody(t, hands)

    /** [shape] with the melody [sung] already found. */
    fun shape(t: NoteTable, sung: BooleanArray, loudness: Loudness, floor: Int, velocityPct: Int): Landing? {
        var melody = 0
        var background = 0
        for (i in 0 until t.size) {
            if (!t.shapes(i)) continue
            if (sung[i]) melody++ else background++
        }
        if (melody == 0 || background == 0) return null
        val layout = Layout.of(loudness, velocityPct) ?: return null
        val quiet = maxOf(layout.background.first, minOf(floor, layout.background.last))
        land(t, sung, true, layout.melody.first, layout.melody.last)
        land(t, sung, false, quiet, layout.background.last)
        return Landing(sung, layout.background.last)
    }

    /** The background's top, held after [Repeats]. */
    class Landing(private val sung: BooleanArray, private val ceiling: Int) {
        /** Holds every background note of [t] at [ceiling] at most. */
        fun settle(t: NoteTable) {
            for (i in 0 until t.size) if (t.shapes(i) && !sung[i] && t.velocity[i] > ceiling) t.velocity[i] = ceiling
        }
    }

    /**
     * Where the melody and the background land, as velocities sent (1–127): [melody] the top bands', [background] the
     * lower half's, as [melodyBand] and [backgroundBand] are reached ([bands] the piano's, or [SMOOTH_BANDS]).
     */
    data class Layout(val melody: IntRange, val background: IntRange, val melodyBand: Int, val backgroundBand: Int, val bands: Int) {
        companion object {
            /** The layout for [loudness] through the router's [velocityPct]; null when one band at most can be reached. */
            fun of(loudness: Loudness, velocityPct: Int): Layout? {
                val stepped = loudness.steps in Loudness.STEPS
                val bands = if (stepped) loudness.steps else SMOOTH_BANDS
                val smooth = Loudness(SMOOTH_BANDS)
                val band = IntArray(MAX_VELOCITY + 1)
                for (v in 1..MAX_VELOCITY) band[v] = if (stepped) loudness.band(sent(v, velocityPct)) else smooth.band(v)
                val lowest = band[1]
                val highest = band[MAX_VELOCITY]
                val reach = highest - lowest + 1
                if (reach < 2) return null
                var top = if (reach >= 3) highest - 1 else highest
                var under = lowest + reach / 2 - 1
                val margin = if (stepped && loudness.flurry) 2 else 1
                if (top - under < margin) under = maxOf(lowest, top - margin)
                if (top - under < margin) top = minOf(highest, under + margin)
                val melodyFrom = (1..MAX_VELOCITY).first { band[it] >= top }
                val backgroundTo = (1..MAX_VELOCITY).last { band[it] <= under }
                return Layout(melodyFrom..MAX_VELOCITY, 1..backgroundTo, top, under, bands)
            }

            /** A velocity as the router sends it at [velocityPct] (`NoteRouter.strike`). */
            fun sent(velocity: Int, velocityPct: Int): Int = ((velocity * velocityPct + 50) / 100).coerceIn(1, MAX_VELOCITY)
        }
    }

    /** The notes of the tracks named for the melody, when they are some of [t]'s and not all; else null. */
    private fun byTrack(t: NoteTable, piece: MidiPiece): BooleanArray? {
        val notes = piece.notes
        if (notes.size != t.size || piece.trackNames.isEmpty()) return null
        val named = BooleanArray(piece.trackNames.size) { sings(piece.trackNames[it]) }
        if (named.none { it }) return null
        val sung = BooleanArray(t.size)
        var melody = 0
        var background = 0
        for (i in 0 until t.size) {
            if (!t.shapes(i)) continue
            val track = notes.track(i)
            sung[i] = track in named.indices && named[track]
            if (sung[i]) melody++ else background++
        }
        return if (melody > 0 && background > 0) sung else null
    }

    /** Whether a track's [name] says melody: a melody word, or the right hand, as whole words in any case; never the left. */
    fun sings(name: String): Boolean {
        val hand = Hands.classify(name)
        if (hand == Hands.LEFT.toInt()) return false
        if (hand == Hands.RIGHT.toInt()) return true
        val spaced = StringBuilder(name.length + 4)
        for (k in name.indices) {
            val c = name[k]
            if (k > 0 && c.isUpperCase() && name[k - 1].isLowerCase()) spaced.append(' ')
            spaced.append(if (c.isLetter()) c.lowercaseChar() else ' ')
        }
        return spaced.split(' ').any { it in WORDS }
    }

    /**
     * The [melody] group's velocities (or the background's) into [lo]..[hi]: squeezed about their middle only if they
     * spread wider than the room, then shifted as little as lands them.
     */
    private fun land(t: NoteTable, sung: BooleanArray, melody: Boolean, lo: Int, hi: Int) {
        var least = Int.MAX_VALUE
        var most = Int.MIN_VALUE
        for (i in 0 until t.size) {
            if (!t.shapes(i) || sung[i] != melody) continue
            least = minOf(least, t.velocity[i])
            most = maxOf(most, t.velocity[i])
        }
        if (least > most) return
        val spread = (most - least).toDouble()
        val room = (hi - lo).toDouble()
        val squeeze = if (spread > room) room / spread else 1.0
        val middle = (least + most) / 2.0
        val low = middle - (middle - least) * squeeze
        val high = middle + (most - middle) * squeeze
        val shift = when {
            low < lo -> lo - low
            high > hi -> hi - high
            else -> 0.0
        }
        for (i in 0 until t.size) {
            if (!t.shapes(i) || sung[i] != melody) continue
            t.velocity[i] = (middle + (t.velocity[i] - middle) * squeeze + shift).roundToInt().coerceIn(lo, hi)
        }
    }

    private const val MAX_VELOCITY = 127
}
