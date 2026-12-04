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

/**
 * Legato where a file on the grid leaves gaps (M88), with Expression in [Performance], after the pedal held by the keys
 * ([PedalHold]) and before [Repeats], whose spacing applies to it. Only on a file [StepEntry] finds on the grid; Expression
 * Light or Full ([LIGHT_OVERLAP_MICROS], [FULL_OVERLAP_MICROS]), never Off.
 *
 * A melody note (the melody of [Melody.sung], as Melody louder and Expression's roles have it) followed by the next
 * melody note after a small gap in the file (none up to an eighth of a beat, [MOST_GAP_MICROS] at most) is held on to
 * overlap that next one. Never:
 *
 * - into a re-strike of its own key: not when the next melody note is on its key, and always let go the release gap of
 *   [Repeats] before its key's next onset (any channel);
 * - past the piano's limit: [capMicros] from its strike, as the pedal's ([PedalHold.capMicros]); the [PlaybackEngine]
 *   lets it go at its real strike + the piano's `hold` less [PedalHold.MARGIN_MS] whatever the tempo, as it does the
 *   pedal's ([NoteTable.extended]);
 * - when the pedal (or Expression's phrase-end hold) holds it on already, nor past the piece's last event.
 *
 * Nothing else changes: no onset, velocity or pedal event moves, and a note only ever ends later than it did.
 */
internal object Legato {
    const val LIGHT_OVERLAP_MICROS = 25_000L
    const val FULL_OVERLAP_MICROS = 40_000L

    /** The longest gap closed, whatever the beat. */
    const val MOST_GAP_MICROS = 120_000L

    /** The longest gap closed, as a share of the beat: an eighth. */
    const val BEAT_SHARE = 8

    /**
     * Holds [t]'s melody notes ([sung]) over the small gaps the file leaves, at [level], each at most [capMicros] from its
     * strike, let go [releaseGapMicros] before its key strikes again.
     */
    fun shape(t: NoteTable, piece: MidiPiece, sung: BooleanArray, level: ExpressionLevel, capMicros: Long, releaseGapMicros: Long) {
        if (level == ExpressionLevel.OFF || capMicros <= 0L || sung.size != t.size) return
        val overlap = if (level == ExpressionLevel.FULL) FULL_OVERLAP_MICROS else LIGHT_OVERLAP_MICROS
        // The melody notes in the file's order (its onsets rise), grouped as Expression's clusters are.
        var count = 0
        for (i in 0 until t.size) if (sung[i] && t.kept[i] && t.shapes(i)) count++
        if (count < 2) return
        val melody = IntArray(count)
        count = 0
        for (i in 0 until t.size) if (sung[i] && t.kept[i] && t.shapes(i)) melody[count++] = i
        val starts = ArrayList<Int>()
        var p = 0
        while (p < melody.size) {
            starts += p
            val first = t.fileOnset[melody[p]]
            p++
            while (p < melody.size && t.fileOnset[melody[p]] - first <= Expression.CLUSTER_MICROS) p++
        }
        starts += melody.size
        // Each key's next onset (any channel), for the release before it.
        val groups = t.keyGroups()
        val next = LongArray(t.size) { Long.MAX_VALUE }
        for (k in 0 until NoteTable.KEYS) {
            for (j in groups.starts[k] until groups.starts[k + 1] - 1) next[groups.notes[j]] = t.onset[groups.notes[j + 1]]
        }
        val tempo = piece.tempoMap
        for (c in 0 until starts.size - 2) {
            val from = starts[c + 1]
            val to = starts[c + 2]
            var fileNext = Long.MAX_VALUE
            var nextOnset = Long.MAX_VALUE
            for (q in from until to) {
                fileNext = minOf(fileNext, t.fileOnset[melody[q]])
                nextOnset = minOf(nextOnset, t.onset[melody[q]])
            }
            val beat = tempo.tempoAt(tempo.microsToTicks(fileNext)).toLong()
            val most = minOf(beat / BEAT_SHARE, MOST_GAP_MICROS)
            for (q in starts[c] until from) {
                val i = melody[q]
                if (t.heldFrom[i] != NoteTable.NOT_HELD) continue   // the pedal, or the phrase's end, holds it on
                val gap = fileNext - t.fileEnd[i]
                if (gap < 0L || gap >= most) continue
                var restrike = false
                for (r in from until to) if (t.key[melody[r]] == t.key[i]) restrike = true
                if (restrike) continue
                val limit = if (capMicros > Long.MAX_VALUE - t.onset[i]) Long.MAX_VALUE else t.onset[i] + capMicros
                var until = minOf(nextOnset + overlap, limit, t.lastMicros)
                if (next[i] != Long.MAX_VALUE) until = minOf(until, next[i] - releaseGapMicros)
                if (until <= t.end[i]) continue
                t.heldFrom[i] = t.end[i]
                t.end[i] = until
                t.extended[i] = true
                if (capMicros < t.holdCapMicros) t.holdCapMicros = capMicros   // and Repeats keeps the limit from a strike that stands for it
            }
        }
    }
}
