// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.player

import dev.stevenjin.stevenpiano.ble.FakePianoLink
import dev.stevenjin.stevenpiano.midi.MidiBatch
import dev.stevenjin.stevenpiano.midi.MidiPiece
import dev.stevenjin.stevenpiano.midi.NoteRouter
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
        val (heldKeys, heldStrikes, heldEnd) = route(held)
        val (plainKeys, plainStrikes, plainEnd) = route(plain)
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
        val limited = played(performed.piece, ceiling)
        for (k in 0 until 8) {
            val (on, offs) = limited.getValue(60 + k)
            assertEquals("one release, the piece's own Note Off then releasing nothing", 1, offs.size)
            assertTrue("key ${60 + k}: ${(offs[0] - on) / NANOS_PER_MS} ms in real time", offs[0] - on <= 1_900 * NANOS_PER_MS)
        }
        // Without the limit, the slowed piece would have held some past it, up to the watchdog.
        val unlimited = played(performed.piece, null)
        assertTrue((60 until 68).any { key -> unlimited.getValue(key).let { (on, offs) -> offs[0] - on > 2_000 * NANOS_PER_MS } })
        // The music's own long note is not the pedal's: it ends where the slowed piece ends it.
        assertEquals(unlimited.getValue(40), limited.getValue(40))
    }

    /**
     * [piece] played by the engine on a virtual clock, at 100 % for half a second, then at the slowest tempo: each key's
     * (last) real strike and its releases. Every strike is let go by a Note Off of its own before the piece's end
     * silences the piano: nothing is left for the stop sequence, and the piece plays to its end.
     */
    internal fun played(piece: MidiPiece, ceiling: HeldCeiling?): Map<Int, Pair<Long, List<Long>>> {
        var now = 0L
        val link = FakePianoLink { now }
        val engine = PlaybackEngine(link)
        engine.load(piece, now, ceiling)
        engine.play(now)
        fun runUntil(nanos: Long) {
            while (true) {
                val wake = engine.advance(now)
                if (wake > nanos) break
                assertTrue("the engine looks ahead: ${wake - now} ns", wake > now)
                now = wake
            }
            now = nanos
        }
        runUntil(500 * NANOS_PER_MS)
        engine.setTempo(PlaybackLimits.TempoPct.first, now)
        runUntil(600_000 * NANOS_PER_MS)
        assertTrue("played to its end", engine.ended)
        val strikes = HashMap<Int, Long>()
        val struck = HashMap<Int, Int>()
        val releases = HashMap<Int, MutableList<Long>>()
        for (sent in link.sent) {
            val bytes = sent.message.split(' ').map { it.toInt(16) }
            if (bytes[0] == 0x90) {
                strikes[bytes[1]] = sent.atNanos
                struck.merge(bytes[1], 1, Int::plus)
            }
            if (bytes[0] == 0x80) releases.getOrPut(bytes[1]) { ArrayList() } += sent.atNanos
        }
        for ((key, count) in struck) assertEquals("key $key: each strike let go before the end", count, releases[key].orEmpty().size)
        return strikes.mapValues { (key, on) -> on to releases[key].orEmpty() }
    }

    /** [piece] through Steven Piano's router at its own times: the keys held after each moment, the strikes sent, the keys held at the end. */
    private fun route(piece: MidiPiece): Triple<java.util.TreeMap<Long, Int>, Int, Int> {
        val router = NoteRouter().apply { restrikeMicros = 110 * MS }
        val out = MidiBatch()
        val keys = java.util.TreeMap<Long, Int>()
        var strikes = 0
        val events = piece.events
        for (e in 0 until events.size) {
            out.clear()
            router.route(events.status(e), events.data1(e), events.data2(e), events.atMicros(e), out)
            for (k in 0 until out.size) if (out.status(k) and 0xF0 == 0x90) strikes++
            keys[events.atMicros(e)] = java.lang.Long.bitCount(router.activeLow) + java.lang.Long.bitCount(router.activeHigh)
        }
        return Triple(keys, strikes, java.lang.Long.bitCount(router.activeLow) + java.lang.Long.bitCount(router.activeHigh))
    }
}

private const val NANOS_PER_MS = 1_000_000L
