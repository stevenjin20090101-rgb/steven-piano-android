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
import dev.stevenjin.stevenpiano.midi.SmfBuilder
import dev.stevenjin.stevenpiano.midi.SmfParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** A note as a piece sounds it (v1.16 — M44's tests): its key, when it starts and ends (µs), its velocity, its channel. */
data class Sounded(val key: Int, val on: Long, val off: Long, val velocity: Int, val channel: Int = 0)

/** What a test piece holds, in any order: notes and controllers, at whole milliseconds. */
class Score {
    private class Event(val atMs: Long, val rank: Int, val write: SmfBuilder.Track.() -> Unit)

    private val events = ArrayList<Event>()

    /** A note of [lengthMs] from [atMs]. */
    fun note(atMs: Long, key: Int, lengthMs: Long, velocity: Int = 64, channel: Int = 0) {
        events += Event(atMs, 2) { noteOn(atMs, key, velocity, channel) }
        events += Event(atMs + lengthMs, 1) { noteOff(atMs + lengthMs, key, channel) }
    }

    fun cc(atMs: Long, controller: Int, value: Int, channel: Int = 0) {
        events += Event(atMs, 0) { cc(atMs, controller, value, channel) }
    }

    fun writeTo(track: SmfBuilder.Track) = events.sortedWith(compareBy({ it.atMs }, { it.rank })).forEach { it.write(track) }
}

/** One track at 120 BPM in 4/4, a tick a millisecond (500 to the quarter). */
fun piece(block: Score.() -> Unit): MidiPiece {
    val score = Score().apply(block)
    return SmfParser.parse(SmfBuilder(format = 0, division = 500).track { tempo(0, 500_000); timeSignature(0, 4, 4); score.writeTo(this) }.build())
}

/** The notes [this] sounds, paired per channel and key as the router hears them, in the order they start. */
fun MidiPiece.sounded(): List<Sounded> {
    val open = HashMap<Int, Pair<Long, Int>>()
    val out = ArrayList<Sounded>()
    for (e in events) {
        val source = e.channel * 128 + e.data1
        when (e.command) {
            0x90 -> {
                open.remove(source)?.let { (on, v) -> out += Sounded(e.data1, on, e.atMicros, v, e.channel) }
                open[source] = e.atMicros to e.data2
            }
            0x80 -> open.remove(source)?.let { (on, v) -> out += Sounded(e.data1, on, e.atMicros, v, e.channel) }
        }
    }
    for ((source, held) in open) out += Sounded(source % 128, held.first, events.lastMicros, held.second, source / 128)
    return out.sortedWith(compareBy({ it.on }, { it.key }, { it.channel }))
}

/** The controller events (the pedal) of [this]: time, controller, value. */
fun MidiPiece.controllers(): List<Triple<Long, Int, Int>> = events.filter { it.command == 0xB0 }.map { Triple(it.atMicros, it.data1, it.data2) }

/** Only Repeats at work: no expression, the range natural, the floor as low as it goes, the melody as loud as the rest. */
val RepeatsOnly = PerformanceSettings(dynamicRange = DynamicRange.NATURAL, velocityFloor = 1, expression = ExpressionLevel.OFF, melodyLouder = false)

/** A MIDI piano: repeats stay as the file has them. */
val FreeRepeats = PianoFacts(freeRepeats = true)

const val MS = 1_000L

const val NANOS_PER_MS = 1_000_000L

/** A key as the piano heard it (M84): struck and let go, in the engine's real nanoseconds. */
data class Heard(val key: Int, val onNanos: Long, val offNanos: Long) {
    val realMs: Long get() = (offNanos - onNanos) / NANOS_PER_MS
}

/**
 * [piece] played by the engine with its [ceiling] on a virtual clock, at 100 % for half a second, then slowed to the
 * slowest tempo the player allows (M84): every key the piano heard, in the order struck. Each strike is let go by a Note
 * Off of its own before the piece's end silences the piano (nothing is left for the stop sequence), and it plays to its end.
 */
fun heardSlowed(piece: MidiPiece, ceiling: HeldCeiling?): List<Heard> {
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
    runUntil(3_600_000 * NANOS_PER_MS)
    assertTrue("played to its end", engine.ended)
    val down = HashMap<Int, Long>()
    val heard = ArrayList<Heard>()
    for (sent in link.sent) {
        val bytes = sent.message.split(' ').map { it.toInt(16) }
        when (bytes[0]) {
            0x90 -> {
                assertTrue("key ${bytes[1]} struck while down", bytes[1] !in down)
                down[bytes[1]] = sent.atNanos
            }
            0x80 -> heard += Heard(bytes[1], requireNotNull(down.remove(bytes[1])) { "key ${bytes[1]} let go while up" }, sent.atNanos)
        }
    }
    assertEquals("each strike let go before the end", emptyMap<Int, Long>(), down)
    return heard.sortedWith(compareBy({ it.onNanos }, { it.key }))
}

/** [piece] through Steven Piano's router at its own times: the keys held after each moment, the strikes sent, the keys held at the end. */
fun routed(piece: MidiPiece): Triple<java.util.TreeMap<Long, Int>, Int, Int> {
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
