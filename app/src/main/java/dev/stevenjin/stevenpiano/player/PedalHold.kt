// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.player

import dev.stevenjin.stevenpiano.midi.EventList
import dev.stevenjin.stevenpiano.midi.NoteRouter

/**
 * The pedal held by the keys (M84, Piano › Playback › Hold notes for the pedal), part (c) of [Performance]. Steven: "we
 * don't have a pedal … mimic a pedal and hold things down". Only on a piano whose dump says `pedalon=0` (a real pedal
 * would double it), never on a MIDI piano, which has a pedal of its own. A note whose release falls inside a stretch of
 * the piece's sustain pedal down (CC64 at 64 or more, off the drum channel, as the router reads it) is let go at the
 * pedal's up instead, but never later than:
 *
 * - **the piano's limit**: [MARGIN_MS] before its hold watchdog (`hold`) from the note's strike, timed for the tempo the
 *   piece starts at ([capMicros]), so the watchdog never has to cut it (that cut is abrupt and counts in `!trips`);
 * - **its key struck again**: the release gap of [Repeats] before its key's next onset (any channel), so the repeat
 *   sounds; [Repeats], after this, spaces what it holds as it spaces anything else;
 * - **the piece's end**.
 *
 * At most [MOST_HELD] keys stay held by the pedal at once (each held coil draws, about 0.5 A at full force): past that
 * the oldest strike is let go as the next comes. Notes the music itself holds don't count. Nothing else changes: no
 * onset, velocity or pedal event moves, and a note only ever ends later than the music has it, within those limits.
 */
internal object PedalHold {
    /** How long before the piano's hold watchdog every held note is let go. */
    const val MARGIN_MS = 100

    /** The most keys the pedal holds at once. */
    const val MOST_HELD = 10

    /** Where a pedal goes down (the router's and the firmware's switch point). */
    const val DOWN = 64

    /**
     * How long the pedal may hold a note from its strike, in the piece's microseconds: the piano's [holdMs] less
     * [MARGIN_MS], at a [tempoPct] the piece starts at (up to 100 %: faster, a note is held no longer than at 100 %, so a
     * later slowing to there keeps within it). 0 or less: the pedal holds nothing.
     */
    fun capMicros(holdMs: Int, tempoPct: Int): Long =
        (holdMs - MARGIN_MS) * MICROS_PER_MS * tempoPct.coerceIn(1, FULL_TEMPO) / FULL_TEMPO

    /**
     * Holds [t]'s notes in place for the pedal of [events] (the piece's own), each at most [capMicros] from its strike,
     * let go [releaseGapMicros] before its key strikes again.
     */
    fun shape(t: NoteTable, events: EventList, capMicros: Long, releaseGapMicros: Long) {
        if (capMicros <= 0L) return
        val stretches = stretches(events)
        if (stretches.isEmpty()) return
        t.holdCapMicros = capMicros
        // Each key's next onset, for the release before it.
        val groups = t.keyGroups()
        val next = LongArray(t.size) { Long.MAX_VALUE }
        for (k in 0 until NoteTable.KEYS) {
            for (j in groups.starts[k] until groups.starts[k + 1] - 1) next[groups.notes[j]] = t.onset[groups.notes[j + 1]]
        }
        // The notes the pedal would hold, each to the latest it may; keyed by when the music lets go, then by place.
        val until = LongArray(t.size)
        var held = 0
        val candidates = LongArray(t.size)
        for (i in 0 until t.size) {
            if (!t.kept[i] || !t.shapes(i)) continue
            val release = t.end[i]
            val up = upAfter(stretches, release)
            if (up == NONE_UP) continue
            var latest = minOf(up, t.onset[i] + capMicros, t.lastMicros)
            if (next[i] != Long.MAX_VALUE) latest = minOf(latest, next[i] - releaseGapMicros)
            if (latest <= release) continue
            until[i] = latest
            candidates[held++] = (release shl INDEX_BITS) or i.toLong()
        }
        if (held == 0) return
        // In the order the music lets go of them: at most MOST_HELD at once, the oldest strike out first.
        candidates.sort(0, held)
        val order = IntArray(held) { (candidates[it] and INDEX_MASK).toInt() }
        val holding = IntArray(MOST_HELD)
        var count = 0
        for (i in order) {
            val now = t.end[i]
            var kept = 0
            for (h in 0 until count) if (until[holding[h]] > now) holding[kept++] = holding[h]   // let go by now
            count = kept
            if (count == MOST_HELD) {
                var oldest = 0
                for (h in 1 until count) {
                    val a = holding[h]
                    val b = holding[oldest]
                    if (t.onset[a] < t.onset[b] || (t.onset[a] == t.onset[b] && a < b)) oldest = h
                }
                until[holding[oldest]] = maxOf(t.end[holding[oldest]], now)
                holding[oldest] = holding[--count]
            }
            holding[count++] = i
        }
        for (i in order) {
            if (until[i] <= t.end[i]) continue
            t.heldFrom[i] = t.end[i]
            t.end[i] = until[i]
            t.pedalled[i] = true
        }
    }

    /**
     * The pedal's stretches down in [events], as the router reads them (CC64, the last change wins whatever its channel,
     * the drum channel's aside): down and up times in turn, the last up at the piece's end if it never comes.
     */
    fun stretches(events: EventList): LongArray {
        val out = ArrayList<Long>()
        var down = false
        for (e in 0 until events.size) {
            if (events.command(e) != CONTROL_CHANGE || events.data1(e) != NoteRouter.SUSTAIN || events.channel(e) == NoteRouter.DRUM_CHANNEL) continue
            val now = events.data2(e) >= DOWN
            if (now == down) continue
            down = now
            out += events.atMicros(e)
        }
        if (down) out += events.lastMicros
        return out.toLongArray()
    }

    /** When the pedal lifts after a note let go at [release], if it is down then (down at or before it, up after); else [NONE_UP]. */
    private fun upAfter(stretches: LongArray, release: Long): Long {
        // The last stretch down at or before the release.
        var lo = 0
        var hi = stretches.size / 2
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (stretches[2 * mid] <= release) lo = mid + 1 else hi = mid
        }
        if (lo == 0) return NONE_UP
        val up = stretches[2 * (lo - 1) + 1]
        return if (release < up) up else NONE_UP
    }

    /** A note's place in a sort key, below its release time (under a day: 37 bits): eight million and more, as [NoteTable]'s. */
    private const val INDEX_BITS = 23
    private const val INDEX_MASK = (1L shl INDEX_BITS) - 1
    private const val CONTROL_CHANGE = 0xB0
    private const val MICROS_PER_MS = 1_000L
    private const val FULL_TEMPO = 100
    private const val NONE_UP = Long.MIN_VALUE
}
