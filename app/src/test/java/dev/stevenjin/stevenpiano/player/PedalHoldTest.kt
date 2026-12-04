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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The pedal held by the keys (M84), piano safety: never past the piano's hold watchdog less 100 ms, a re-strike let go
 * first with the repeat spacing kept, ten keys at most, nothing on a piano with a pedal of its own, and nothing held at
 * a piece's end as the router plays it.
 */
class PedalHoldTest {
    private fun noPedal(holdMs: Int = 2_000, repeatMs: Int? = null) = PianoFacts(repeatMs = repeatMs, pedalOn = false, holdMs = holdMs)

    private fun shaped(piece: MidiPiece, facts: PianoFacts, settings: PerformanceSettings = RepeatsOnly) =
        Performance.shape(piece, null, settings, facts).sounded()

    /** Each of [notes] paired with the one of [before] on its key that starts with it. */
    private fun pairs(before: List<Sounded>, notes: List<Sounded>): List<Pair<Sounded, Sounded>> =
        notes.map { n -> before.single { it.key == n.key && it.on == n.on } to n }

    @Test
    fun `no held note lasts past the piano's hold less 100 ms from its strike, for any hold`() {
        val piece = piece {
            cc(0, 64, 127)
            for (k in 0L until 40L) note(k * 150, 40 + (k % 30).toInt(), 50)   // staccato under the pedal
            for (k in 0L until 12L) note(6_500 + k * 40, 90, 30)   // faster than the re-strike time: Repeats folds them
            note(7_200, 91, 2_500)   // the music's own long note, longer than some limits: left as it is
            cc(9_000, 64, 0)
            note(9_500, 60, 100)
        }
        val before = shaped(piece, PianoFacts())
        val random = Random(84)
        val holds = listOf(50, 99, 100, 101, 130, 150, 250, 500, 1_000, 1_999, 2_000, 2_500, 3_999, 4_000) + List(20) { random.nextInt(50, 4_001) }
        for (hold in holds) {
            val notes = shaped(piece, noPedal(hold))
            assertEquals(before.size, notes.size)
            for ((was, now) in pairs(before, notes)) {
                assertTrue("hold $hold: $now never shorter than $was", now.off >= was.off)
                if (now.off > was.off) assertTrue("hold $hold: $now within ${hold - 100} ms", now.off - now.on <= (hold - 100) * MS)
            }
        }
        // At the default 2 s, the staccato notes ring on (the first let go as the eleventh comes: see below).
        val held = shaped(piece, noPedal()).first { it.key == 40 }
        assertTrue("held past its own 50 ms", held.off > 1_000 * MS)
        // And at a slower tempo the limit is timed for it: at 50 % a note is held half as long in the piece's time.
        val slow = Performance.shape(piece, null, RepeatsOnly, noPedal(1_000), tempoPct = 50).sounded()
        for ((was, now) in pairs(before, slow)) if (now.off > was.off) assertTrue("$now", (now.off - now.on) * 100 / 50 <= 900 * MS)
    }

    @Test
    fun `a held key struck again is let go first, and the repeat spacing holds`() {
        val piece = piece {
            cc(0, 64, 127)
            note(0, 60, 100)
            note(600, 60, 100)
            note(1_200, 62, 100)
            for (k in 0L until 8L) note(2_000 + k * 40, 64, 30)   // a trill under the pedal, faster than T
            cc(1_800, 64, 0)
            cc(1_900, 64, 127)
            cc(3_500, 64, 0)
        }
        for ((repeatMs, gapMs) in listOf(null to 60L, 110 to 70L)) {
            val notes = shaped(piece, noPedal(repeatMs = repeatMs))
            val sixty = notes.filter { it.key == 60 }
            assertEquals("both strikes sound", listOf(0L, 600 * MS), sixty.map { it.on })
            assertEquals("let go the release gap before the key strikes again", (600 - gapMs) * MS, sixty[0].off)
            assertEquals("then held to the pedal's up", 1_800 * MS, sixty[1].off)
            assertEquals(1_800 * MS, notes.single { it.key == 62 }.off)
            val trill = notes.filter { it.key == 64 }
            assertTrue("Repeats keeps the pulse", trill.size >= 2)
            for ((a, b) in notes.groupBy { it.key }.values.flatMap { it.zipWithNext() }) {
                assertTrue("$a lifts $gapMs ms before $b", a.off <= b.on - gapMs * MS)
            }
            assertTrue("the trill's last held to the pedal's up, within the limit", trill.last().off == 3_500 * MS || trill.last().off - trill.last().on <= 1_900 * MS)
        }
    }

    @Test
    fun `never more than ten keys held by the pedal at once, the oldest let go first, the music's own not counted`() {
        val piece = piece {
            cc(0, 64, 127)
            for (k in 0L until 14L) note(k * 100, 48 + k.toInt(), 50)
            note(0, 100, 3_000)   // held by the music to the pedal's up: never counted
            cc(3_000, 64, 0)
        }
        val notes = shaped(piece, noPedal(4_000))
        val run = (0 until 14).map { k -> notes.single { it.key == 48 + k } }
        assertEquals(
            "the four oldest let go as the eleventh to fourteenth come, the rest at the pedal's up",
            listOf(1_050L, 1_150L, 1_250L, 1_350L) + List(10) { 3_000L },
            run.map { it.off / MS },
        )
        assertEquals(3_000 * MS, notes.single { it.key == 100 }.off)
        // At no moment do more than ten ring past their own end.
        for (t in 0L..3_000L step 10L) {
            val ringing = run.count { n -> n.on + 50 * MS <= t * MS && t * MS < n.off }
            assertTrue("$ringing at $t ms", ringing <= PedalHold.MOST_HELD)
        }
    }

    @Test
    fun `nothing changes with a pedal of its own, a piano that doesn't say, the setting off, or no pedal in the file`() {
        val pedalled = piece {
            cc(0, 64, 127)
            note(0, 60, 100)
            note(500, 64, 100)
            cc(1_500, 64, 0)
        }
        assertSame(pedalled, Performance.shape(pedalled, null, RepeatsOnly, PianoFacts(pedalOn = true, holdMs = 2_000)))
        assertSame(pedalled, Performance.shape(pedalled, null, RepeatsOnly, PianoFacts(holdMs = 2_000)))
        assertSame("no hold read", pedalled, Performance.shape(pedalled, null, RepeatsOnly, PianoFacts(pedalOn = false)))
        assertSame(pedalled, Performance.shape(pedalled, null, RepeatsOnly.copy(pedalHold = false), noPedal()))
        assertSame("a MIDI piano has its own", pedalled, Performance.shape(pedalled, null, RepeatsOnly, noPedal().copy(freeRepeats = true)))
        val dry = piece {
            note(0, 60, 100)
            note(500, 64, 100)
            cc(200, 64, 30)   // half way is still up
        }
        assertSame(dry, Performance.shape(dry, null, RepeatsOnly, noPedal()))
        val drums = piece {
            cc(0, 64, 127, channel = 9)
            note(0, 60, 100)
            cc(1_500, 64, 0, channel = 9)
        }
        assertSame("the drum channel's pedal isn't the piano's", drums, Performance.shape(drums, null, RepeatsOnly, noPedal()))
        // And with it, the same piece rings on.
        assertEquals(listOf(1_500 * MS, 1_500 * MS), shaped(pedalled, noPedal()).map { it.off })
    }

    @Test
    fun `a whole piece through the pipeline and the router - never more than ten keys over the music's, nothing held at the end`() {
        // Eight bars at 120 BPM: a pedal each bar; a melody of eighths, chords on the beats, a running bass, a repeated
        // note, everything shaped as it plays (expression, dynamics, the melody louder, repeats).
        val piece = piece {
            for (bar in 0L until 8L) {
                val at = bar * 2_000
                cc(at + 10, 64, 127)
                cc(at + 1_950, 64, 0)
                for (e in 0L until 8L) note(at + e * 250, 72 + ((bar + e) % 12).toInt(), 180, velocity = 70)
                for (b in 0L until 4L) for (k in listOf(60, 64, 67, 71)) note(at + b * 500, k - (bar % 3).toInt(), 120, velocity = 55)
                for (s in 0L until 16L) note(at + s * 125, 36 + ((s * 5 + bar) % 19).toInt(), 90, velocity = 50)
                for (r in 0L until 6L) note(at + 1_000 + r * 70, 84, 40, velocity = 60)
            }
        }
        val facts = noPedal(repeatMs = 110)
        val settings = PerformanceSettings()
        val held = Performance.shape(piece, null, settings, facts)
        val plain = Performance.shape(piece, null, settings, facts.copy(pedalOn = true))
        val (heldKeys, heldStrikes, heldEnd) = routed(held)
        val (plainKeys, plainStrikes, plainEnd) = routed(plain)
        assertEquals("every strike still goes: none thinned by a key still held", plainStrikes, heldStrikes)
        assertEquals("nothing held at the end", 0, heldEnd)
        assertEquals(0, plainEnd)
        var most = 0
        for ((at, keys) in heldKeys) {
            val music = plainKeys.floorEntry(at)?.value ?: 0
            assertTrue("$keys keys at $at µs, the music's $music", keys <= music + PedalHold.MOST_HELD)
            most = maxOf(most, keys - music)
        }
        assertTrue("the pedal held some", most > 0)
        // And no held note past the limit from its strike.
        for ((was, now) in pairs(plain.sounded(), held.sounded())) if (now.off > was.off) assertTrue("$now", now.off - now.on <= 1_900 * MS)
    }

    @Test
    fun `slowed mid-piece to the slowest tempo, no held note outlasts the piano's limit in real time, and nothing is held at the end`() {
        val piece = piece {
            cc(0, 64, 127)
            for (k in 0L until 8L) note(k * 200, 60 + k.toInt(), 50)   // staccato: each held by the pedal
            note(0, 40, 3_000)   // the music's own long note, let go as the pedal lifts: never the pedal's
            cc(3_000, 64, 0)
            note(3_500, 72, 100)
        }
        val performed = Performance.perform(piece, null, RepeatsOnly, noPedal(2_000))
        val ceiling = requireNotNull(performed.ceiling) { "the pedal holds notes: a limit" }
        assertEquals(1_900 * NANOS_PER_MS, ceiling.nanos)
        assertNull("nothing held: no limit", Performance.perform(piece, null, RepeatsOnly, PianoFacts()).ceiling)
        val limited = heardSlowed(performed.piece, ceiling)
        for (k in 0 until 8) {
            val heard = limited.single { it.key == 60 + k }   // one release, the piece's own Note Off then releasing nothing
            assertTrue("$heard: ${heard.realMs} ms in real time", heard.offNanos - heard.onNanos <= 1_900 * NANOS_PER_MS)
        }
        // Without the limit, the slowed piece would have held some past it, up to the watchdog.
        val unlimited = heardSlowed(performed.piece, null)
        assertTrue(unlimited.any { it.key in 60 until 68 && it.offNanos - it.onNanos > 2_000 * NANOS_PER_MS })
        // The music's own long note is not the pedal's: it ends where the slowed piece ends it.
        assertEquals(unlimited.single { it.key == 40 }, limited.single { it.key == 40 })
    }

    @Test
    fun `Expression's phrase-end hold is under the same limit - never past it from the strike, and in real time slowed mid-way`() {
        // Two phrases on the grid: the first ends on a note of 1.8 s, which the phrase's end holds on 20 % (40 % at Full).
        val piece = piece {
            for ((k, key) in listOf(60, 62, 64).withIndex()) note(k * 500L, key, 450)
            note(1_500, 65, 1_800)
            for ((k, key) in listOf(67, 69, 71, 72).withIndex()) note(4_500 + k * 500L, key, 450)
        }
        for ((level, hold) in listOf(ExpressionLevel.LIGHT to 2_000, ExpressionLevel.FULL to 2_000, ExpressionLevel.FULL to 4_000, ExpressionLevel.LIGHT to 1_000)) {
            val settings = RepeatsOnly.copy(expression = level)
            val performed = Performance.perform(piece, null, settings, PianoFacts(holdMs = hold))
            val end = performed.piece.sounded().single { it.key == 65 }
            if (hold == 1_000) {
                assertEquals("$level: the music's own note, longer than the limit, left as it is", 3_300 * MS, end.off)
                continue
            }
            assertTrue("$level, hold $hold: $end within ${hold - 100} ms of its strike", end.off - end.on <= (hold - 100) * MS)
            if (hold == 2_000) assertEquals("$level: held on to the limit", 1_900 * MS, end.off - end.on)
            if (hold == 4_000) assertTrue("$level: held on within a wider limit", end.off > 3_300 * MS)
            val ceiling = requireNotNull(performed.ceiling) { "$level, hold $hold: the phrase's end held on: a limit" }
            assertEquals((hold - 100) * NANOS_PER_MS, ceiling.nanos)
            // Slowed to the slowest tempo mid-way: let go at the limit in real time (unmarked, 7.2 s and more).
            val heard = heardSlowed(performed.piece, ceiling).single { it.key == 65 }
            assertTrue("$level, hold $hold: $heard", heard.offNanos - heard.onNanos <= (hold - 100) * NANOS_PER_MS)
        }
        // A piano that doesn't say its hold: no phrase-end hold.
        val unsaid = Performance.shape(piece, null, RepeatsOnly.copy(expression = ExpressionLevel.FULL), PianoFacts()).sounded()
        assertEquals(3_300 * MS, unsaid.single { it.key == 65 }.off)
    }
}

