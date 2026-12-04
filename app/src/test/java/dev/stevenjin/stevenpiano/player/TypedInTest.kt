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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * A typed-in file played like a pianist (M88), piano safety and timing: typed and played files told apart, a played
 * file's timing untouched, legato's overlaps (never into its own key, never past the piano's limit, never over the
 * pedal's), and a whole piece through the pipeline, the router and the engine slowed mid-way.
 */
class TypedInTest {
    /** Eight bars at 120 BPM typed in: a melody of quarters (450 ms, a 50 ms gap), chords and a bass under it, a rest. */
    private fun tune(jitter: Random? = null, velocity: (Int) -> Int = { it }): MidiPiece = piece {
        val tops = intArrayOf(72, 74, 76, 77, 79, 79, 77, 76, 74, 72, 71, 72)
        var beat = 0
        fun at(ms: Long) = if (jitter == null) ms else (ms + jitter.nextLong(-35, 36)).coerceAtLeast(0L)
        for (bar in 0L until 8L) {
            for (b in 0L until 4L) {
                if (bar == 3L && b >= 2L) continue   // the rest between two phrases
                val on = bar * 2_000 + b * 500
                note(at(on), tops[beat++ % tops.size], 450, velocity(80))
                if (b % 2 == 0L) for (key in listOf(60, 64, 67)) note(at(on), key - (bar % 2).toInt(), 450, velocity(60))
                note(at(on), if (b % 2 == 0L) 48 else 43, 450, velocity(70))
            }
        }
    }

    private fun entry(piece: MidiPiece) = StepEntry.of(requireNotNull(NoteTable.read(piece.events)), piece)

    @Test
    fun `typed-in and played files are told apart`() {
        assertEquals("on the grid, a velocity per part", Entry.TYPED, entry(tune()))
        val triplets = piece {
            for (k in 0L until 24L) note(k * 500 / 3, 60 + (k % 5).toInt(), 150, velocity = 90)   // triplet eighths
            for (k in 0L until 16L) note(4_000 + k * 125 / 2, 72 + (k % 4).toInt(), 50, velocity = 90)   // thirty-seconds
        }
        assertEquals("triplets and thirty-seconds are on the grid too", Entry.TYPED, entry(triplets))
        val random = Random(88)
        assertEquals("a performance: its own timing and loudness", Entry.PLAYED, entry(tune(Random(88)) { 35 + random.nextInt(70) }))
        assertEquals("played in with flat velocities", Entry.PLAYED, entry(tune(Random(89))))
        assertEquals("on the grid, its loudness set note by note", Entry.PLAYED, entry(tune { 30 + random.nextInt(80) }))
        assertEquals("too few notes to say", Entry.PLAYED, entry(piece { for (k in 0L until 5L) note(k * 500, 60, 400) }))
        assertTrue(StepEntry.flat(IntArray(100) { 64 + it % 3 }))
        assertTrue("one velocity per hand", StepEntry.flat(IntArray(100) { if (it % 3 == 0) 100 else 55 }))
        assertTrue(!StepEntry.flat(IntArray(100) { 20 + it }))
    }

    @Test
    fun `a played file keeps its timing - no lead, no roll, no legato - its loudness shaped as before`() {
        val random = Random(7)
        val played = tune(Random(7)) { 35 + random.nextInt(70) }
        for (level in listOf(ExpressionLevel.LIGHT, ExpressionLevel.FULL)) {
            val performed = Performance.perform(played, null, RepeatsOnly.copy(expression = level), FreeRepeats)
            assertEquals(Entry.PLAYED, performed.entry)
            assertNull(performed.ceiling)
            val before = played.sounded()
            val after = performed.piece.sounded()
            assertEquals("$level: every strike and release where the file has it", before.map { Triple(it.key, it.on, it.off) }, after.map { Triple(it.key, it.on, it.off) })
            assertTrue("$level: the loudness still shaped", before.zip(after).any { (a, b) -> a.velocity != b.velocity })
            // On Steven Piano, with the pedal held by the keys and the melody louder: the timing as with Expression off.
            val facts = PianoFacts(pedalOn = false, holdMs = 2_000)
            val off = Performance.shape(played, null, PerformanceSettings(expression = ExpressionLevel.OFF), facts).sounded()
            val on = Performance.shape(played, null, PerformanceSettings(expression = level), facts).sounded()
            assertEquals(off.map { Triple(it.key, it.on, it.off) }, on.map { Triple(it.key, it.on, it.off) })
        }
        // The same notes typed in: onsets move (the lead, the roll) and some melody notes hold on.
        val typed = tune()
        val performed = Performance.perform(typed, null, RepeatsOnly.copy(expression = ExpressionLevel.LIGHT), FreeRepeats)
        assertEquals(Entry.TYPED, performed.entry)
        val pairs = typed.sounded().zip(performed.piece.sounded())
        assertTrue(pairs.any { (a, b) -> a.on != b.on })
        assertTrue(pairs.any { (a, b) -> b.off > a.off })
    }

    /** A melody line typed in: quarters of 450 ms (a 50 ms gap), one key repeated (64 at 3 and 3.5 s), at 120 BPM. */
    private val line = piece {
        for ((k, key) in listOf(60, 62, 64, 65, 67, 65, 64, 64, 62, 60, 62, 64).withIndex()) note(k * 500L, key, 450, velocity = 80)
    }

    @Test
    fun `legato overlaps the next melody note by 25 ms at Light and 40 at Full, never into its own key`() {
        val facts = PianoFacts(holdMs = 2_000)   // Steven Piano, its pedal unsaid: no pedal held by the keys
        for ((level, overlap) in listOf(ExpressionLevel.LIGHT to 25L, ExpressionLevel.FULL to 40L)) {
            val notes = Performance.shape(line, null, RepeatsOnly.copy(expression = level), facts).sounded()
            assertEquals(12, notes.size)
            for ((a, b) in notes.zipWithNext()) {
                if (a.key != b.key) {
                    assertEquals("$level: $a over $b", overlap * MS, a.off - b.on)
                } else {
                    assertTrue("$level: $a never held into $b, let go the release gap before", a.off <= b.on - 60 * MS)
                    assertTrue("$level: $a never longer than the file has it", a.off - a.on <= 450 * MS + 15 * MS)
                }
            }
        }
        // Off: nothing held on.
        val off = Performance.shape(line, null, RepeatsOnly, facts).sounded()
        for ((was, now) in line.sounded().zip(off)) assertTrue("$now", now.off <= was.off)
        // A gap of an eighth of a beat or more (62.5 ms at 120 BPM) is the file's own: left.
        val detached = piece { for ((k, key) in listOf(60, 62, 64, 65, 67, 65).withIndex()) note(k * 500L, key, 430, velocity = 80) }
        val kept = Performance.shape(detached, null, RepeatsOnly.copy(expression = ExpressionLevel.FULL), facts).sounded()
        for ((was, now) in detached.sounded().zip(kept).dropLast(1)) assertEquals("$now", was.off, now.off)
        // A piano that doesn't say its hold: nothing held on.
        val unsaid = Performance.shape(line, null, RepeatsOnly.copy(expression = ExpressionLevel.FULL), PianoFacts()).sounded()
        for ((was, now) in line.sounded().zip(unsaid).dropLast(1)) assertTrue("$now", now.off <= was.off)
    }

    @Test
    fun `legato never past the piano's hold less 100 ms from the strike, for any hold, nor over the pedal's hold`() {
        // Half notes of 950 ms with a 50 ms gap: held on to about 1 s, at or past some limits.
        val long = piece { for ((k, key) in listOf(60, 62, 64, 65, 67, 69, 71, 72).withIndex()) note(k * 1_000L, key, 950, velocity = 80) }
        val random = Random(88)
        val holds = listOf(50, 100, 500, 1_000, 1_049, 1_050, 1_080, 1_100, 1_125, 1_200, 2_000, 4_000) + List(20) { random.nextInt(50, 4_001) }
        var limited = 0
        for (hold in holds) {
            val performed = Performance.perform(long, null, RepeatsOnly.copy(expression = ExpressionLevel.FULL), PianoFacts(holdMs = hold))
            for ((was, now) in long.sounded().zip(performed.piece.sounded())) {
                if (now.off <= was.off) continue
                assertTrue("hold $hold: $now within ${hold - 100} ms of its strike", now.off - now.on <= (hold - 100) * MS)
                if (now.off - now.on == (hold - 100) * MS) limited++
                assertEquals("hold $hold: the engine's limit", (hold - 100) * NANOS_PER_MS, requireNotNull(performed.ceiling).nanos)
            }
        }
        assertTrue("the limit cut some", limited > 0)
        // Under the pedal (held by the keys to its up), legato adds nothing: each ends at the pedal's up.
        val pedalled = piece {
            cc(0, 64, 127)
            for ((k, key) in listOf(60, 62, 64, 65).withIndex()) note(k * 500L, key, 450, velocity = 80)
            cc(1_950, 64, 0)
            for ((k, key) in listOf(67, 65, 64, 62).withIndex()) note(2_000 + k * 500L, key, 450, velocity = 80)
        }
        val notes = Performance.shape(pedalled, null, PerformanceSettings(), PianoFacts(pedalOn = false, holdMs = 2_000)).sounded()
        assertEquals("the first to its limit, the next two to the pedal's up", listOf(1_900L, 1_950L, 1_950L), notes.take(3).map { it.off / MS })
        // The fourth ends as the pedal lifts (the pedal holds nothing of it): legato from there on.
        for ((a, b) in notes.drop(3).zipWithNext()) assertEquals("$a over $b", 25 * MS, a.off - b.on)
    }

    @Test
    fun `a whole typed piece through the pipeline, the router and the engine slowed mid-way`() {
        // Eight bars: a pedal in the odd bars; a melody of quarters with gaps, chords, a bass, a repeated note.
        val piece = piece {
            for (bar in 0L until 8L) {
                val at = bar * 2_000
                if (bar % 2 == 1L) {
                    cc(at + 10, 64, 127)
                    cc(at + 1_950, 64, 0)
                }
                for (b in 0L until 4L) note(at + b * 500, 72 + ((bar * 3 + b * 2) % 12).toInt(), 450, velocity = 80)
                for (b in 0L until 2L) for (k in listOf(60, 64, 67)) note(at + b * 1_000, k - (bar % 3).toInt(), 450, velocity = 60)
                for (b in 0L until 4L) note(at + b * 500, 36 + ((b * 5 + bar) % 12).toInt(), 450, velocity = 70)
                for (r in 1L until 6L) note(at + 1_000 + r * 125 / 2, 50, 40, velocity = 60)   // thirty-seconds, faster than T
            }
        }
        val facts = PianoFacts(repeatMs = 110, pedalOn = false, holdMs = 2_000)
        val settings = PerformanceSettings()   // Expression Light, Melody louder, Hold notes for the pedal
        val performed = Performance.perform(piece, null, settings, facts)
        assertEquals(Entry.TYPED, performed.entry)
        val ceiling = requireNotNull(performed.ceiling) { "notes held on: a limit" }
        assertEquals(1_900 * NANOS_PER_MS, ceiling.nanos)
        val plain = Performance.shape(piece, null, settings, facts.copy(pedalOn = true))
        val (heldKeys, heldStrikes, heldEnd) = routed(performed.piece)
        val (plainKeys, plainStrikes, plainEnd) = routed(plain)
        assertEquals("every strike still goes: none thinned by a key held on", plainStrikes, heldStrikes)
        assertEquals("nothing held at the end", 0, heldEnd)
        assertEquals(0, plainEnd)
        for ((at, keys) in heldKeys) {
            val music = plainKeys.floorEntry(at)?.value ?: 0
            assertTrue("$keys keys at $at µs, the music's $music", keys <= music + PedalHold.MOST_HELD)
        }
        // Legato in the bars without the pedal: melody notes over the next.
        val melody = performed.piece.sounded().filter { it.key >= 72 }
        assertTrue("some melody notes hold on", melody.zipWithNext().count { (a, b) -> a.off > b.on && a.key != b.key } >= 8)
        // Slowed to the slowest tempo mid-way: no key down longer than the limit in real time (the music's own notes are
        // 450 ms at most, 1.8 s slowed), each let go by its own Note Off before the end.
        for (heard in heardSlowed(performed.piece, ceiling)) assertTrue("$heard: ${heard.realMs} ms", heard.offNanos - heard.onNanos <= 1_900 * NANOS_PER_MS)
    }

    @Test
    fun `the phrase still swells with the melody louder - its shape kept, only lifted`() {
        // One phrase of nine melody notes over chords, every velocity 64: Expression's swell peaks at its middle.
        val phrase = piece {
            for (k in 0L until 9L) {
                note(k * 500, 76, 450)
                for (key in listOf(60, 64, 67)) note(k * 500, key, 450)
            }
        }
        for (level in listOf(ExpressionLevel.LIGHT, ExpressionLevel.FULL)) {
            for (steps in listOf(0, 5, 8)) {
                val loudness = if (steps == 0) Loudness.SMOOTH else Loudness(steps, flurry = false)
                val facts = PianoFacts(holdMs = 2_000, loudness = loudness)
                fun sung(louder: Boolean) =
                    Performance.shape(phrase, null, PerformanceSettings(expression = level, melodyLouder = louder), facts).sounded().filter { it.key == 76 }.map { it.velocity }
                val plain = sung(false)
                val louder = sung(true)
                val label = "$level, $steps steps: $plain, louder $louder"
                assertEquals("$label: the peak at the phrase's middle", 4, louder.indexOf(louder.max()))
                assertTrue("$label: the middle above both ends", louder[4] > louder[0] && louder[4] > louder[8])
                assertEquals("$label: lifted by one amount, never squeezed", 1, plain.zip(louder).map { (a, b) -> b - a }.toSet().size)
                if (steps > 0 && level == ExpressionLevel.FULL) assertEquals("$label: Full's peak strikes in the top band", steps - 1, loudness.band(louder[4]))
            }
        }
    }
}
