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
import dev.stevenjin.stevenpiano.midi.SmfBuilder
import dev.stevenjin.stevenpiano.midi.SmfParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The melody louder, everything else the background (M84): by track name or the highest note, onto firmware 2.1.5's bands. */
class MelodyTest {
    private val melodyOnly = RepeatsOnly.copy(melodyLouder = true)

    /** One track at 120 BPM in 4/4 for the tempo, then one per [named] track, a tick a millisecond. */
    private fun tracks(vararg named: Pair<String, Score.() -> Unit>): MidiPiece {
        val builder = SmfBuilder(format = 1, division = 500).track { tempo(0, 500_000); timeSignature(0, 4, 4) }
        for ((name, block) in named) builder.track { name(0, name); Score().apply(block).writeTo(this) }
        return SmfParser.parse(builder.build())
    }

    /** Chords of three every half second, the top an octave above the rest, at [velocity]. */
    private fun Score.chords(from: Int, count: Int, velocity: Int = 64, step: Long = 500) {
        for (c in 0 until count) {
            val at = c * step
            val top = from + (c % 5)
            note(at, top, step - 50, velocity + (c % 3) * 4)
            note(at, top - 12, step - 50, velocity - (c % 2) * 6)
            note(at, top - 17, step - 50, velocity)
        }
    }

    @Test
    fun `the melody by track name, its notes louder wherever they sit`() {
        val piece = tracks(
            "Melody" to { for (k in 0L until 8L) note(k * 500, 60 + (k % 3).toInt(), 400, velocity = 60) },
            "Accompaniment" to { for (k in 0L until 8L) for (key in listOf(64, 67, 72)) note(k * 500, key, 400, velocity = 70) },
        )
        val notes = Performance.shape(piece, null, melodyOnly, PianoFacts()).sounded()
        val sung = notes.filter { it.key < 63 }
        val rest = notes.filter { it.key >= 64 }
        assertEquals(8, sung.size)
        // With no steps, the stock five's fractions of 1–127: the melody in the top two (78 and up), the rest the lower half.
        for (n in sung) assertTrue("$n is the melody, below the accompaniment's keys", n.velocity >= 78)
        for (n in rest) assertTrue("$n", n.velocity <= 51)
        assertTrue(Melody.sings("Melody"))
        for (name in listOf("Lead 1 (square)", "Right Hand", "RH", "Piano right", "Treble", "upper:", "Voice", "Vocals", "Solo violin", "RightHand")) {
            assertTrue(name, Melody.sings(name))
        }
        for (name in listOf("Piano left", "LH", "Bass", "Accompaniment", "Piano", "Copyright", "Bassoon", "Strings", "", "Lower voice")) {
            assertFalse(name, Melody.sings(name))
        }
    }

    @Test
    fun `without a melody track, the highest note of each moment, each group keeping its shape`() {
        val piece = piece { chords(72, 12) }
        val before = Performance.shape(piece, null, RepeatsOnly, PianoFacts()).sounded()
        val after = Performance.shape(piece, null, melodyOnly, PianoFacts()).sounded()
        val tops = after.groupBy { it.on }.values.map { chord -> chord.maxBy { it.key } }.toSet()
        for (n in after) if (n in tops) assertTrue("$n", n.velocity >= 78) else assertTrue("$n", n.velocity <= 51)
        // Rank kept within each group: a note louder than another before is never softer after; and not flat.
        val was = before.associateBy { it.on to it.key }
        for (group in after.partition { it in tops }.toList()) {
            for (a in group) for (b in group) if (was.getValue(a.on to a.key).velocity < was.getValue(b.on to b.key).velocity) assertTrue("$a, $b", a.velocity <= b.velocity)
            assertTrue("a shape, not a flat value", group.map { it.velocity }.toSet().size > 1)
        }
        // A track holding every note decides nothing: the highest note again.
        val one = tracks("Melody" to { chords(72, 12) })
        assertEquals(after.map { it.velocity }, Performance.shape(one, null, melodyOnly, PianoFacts()).sounded().map { it.velocity })
    }

    @Test
    fun `the bands for 2, 5 and 8 steps, and through velmult, volume and the Velocity`() {
        val piece = piece { chords(72, 12) }
        for (steps in listOf(2, 5, 8)) {
            for ((mult, volume, pct) in listOf(Triple(1.0, 100, 100), Triple(2.0, 60, 100), Triple(0.9, 100, 140), Triple(1.5, 70, 100))) {
                val loudness = Loudness(steps, mult, volume, flurry = false)
                val notes = Performance.shape(piece, null, melodyOnly, PianoFacts(loudness = loudness), velocityPct = pct).sounded()
                val tops = notes.groupBy { it.on }.values.map { chord -> chord.maxBy { it.key } }.toSet()
                val label = "$steps steps, velmult $mult, volume $volume, Velocity $pct"
                val top = if (steps >= 3) steps - 2 else steps - 1
                for (n in notes) {
                    val band = loudness.band(Melody.Layout.sent(n.velocity, pct))
                    if (n in tops) assertTrue("$label: $n in band $band", band >= top) else assertTrue("$label: $n in band $band", band < steps / 2)
                }
            }
        }
        // The volume halved: the top bands out of reach, the melody in the highest it can reach, the background two under.
        val half = Loudness(5, 1.0, 50, flurry = true)
        val layout = Melody.Layout.of(half, 100)!!
        assertEquals(listOf(2, 0), listOf(layout.melodyBand, layout.backgroundBand))
        assertNull("one band in reach: nothing to shape", Melody.Layout.of(Loudness(5, 0.1, 10), 100))
    }

    @Test
    fun `in a fast passage the background never reaches the melody's lowest band, flurries and repeats included`() {
        // Sixteenths at 40 ms over chords, a background key repeated faster than the re-strike time (Repeats adds to it).
        val piece = piece {
            for (k in 0L until 48L) {
                val at = k * 40
                note(at, 84 + (k % 7).toInt(), 35, velocity = 70 + (k % 5).toInt() * 8)
                if (k % 4 == 0L) for (key in listOf(60, 64, 67)) note(at, key, 150, velocity = 90)
                note(at + 10, 48, 20, velocity = 100)
            }
        }
        for (steps in 3..8) {
            for ((mult, volume) in listOf(1.0 to 100, 1.3 to 90)) {
                val loudness = Loudness(steps, mult, volume, flurry = true)
                val shaped = Performance.shape(piece, null, PerformanceSettings(), PianoFacts(loudness = loudness))
                // The firmware's bands, a note under half the burst gap (110 ms) after the strike before going up one.
                var last = Long.MIN_VALUE
                var melodyLowest = steps
                var backgroundHighest = -1
                val tops = HashSet<Long>()
                for (e in shaped.events) if (e.command == 0x90 && e.data1 >= 84) tops += e.atMicros * 128 + e.data1
                for (e in shaped.events) {
                    if (e.command != 0x90) continue
                    var band = loudness.band(e.data2)
                    val plain = band
                    if (last != Long.MIN_VALUE && e.atMicros - last < 55 * MS && band < steps - 1) band++
                    last = e.atMicros
                    if (e.atMicros * 128 + e.data1 in tops) melodyLowest = minOf(melodyLowest, plain) else backgroundHighest = maxOf(backgroundHighest, band)
                }
                assertTrue("$steps steps, velmult $mult, volume $volume: the background reaches $backgroundHighest, the melody from $melodyLowest", backgroundHighest < melodyLowest)
            }
        }
    }

    @Test
    fun `a piano's dump read for the pedal and the steps`() {
        val values = mapOf(
            "pedalon" to "0", "hold" to "1500", "fullpower" to "0", "velsteps" to "5", "velmult" to "1.20", "volume" to "90",
            "burstgap" to "110", "burstboost" to "60",
        )
        val facts = mapOf("stepsproto" to "1", "repeatms" to "110")
        assertEquals(PianoFacts(110, pedalOn = false, holdMs = 1_500, loudness = Loudness(5, 1.2, 90, flurry = true)), PianoFacts.of(values, facts))
        assertEquals("no steps before 2.1.5", 0, PianoFacts.of(values, facts - "stepsproto").loudness.steps)
        assertEquals("nor with Full power on", 0, PianoFacts.of(values + ("fullpower" to "1"), facts).loudness.steps)
        assertFalse("no flurry without a boost", PianoFacts.of(values + ("burstboost" to "0"), facts).loudness.flurry)
        val unsaid = PianoFacts.of(values - "pedalon" + ("hold" to "9000"), facts)
        assertEquals(listOf(null, null), listOf(unsaid.pedalOn, unsaid.holdMs))
        assertEquals(PianoFacts(), PianoFacts.of(null, null))
    }
}
