// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Two people, the smaller id first: how pairs are kept (`not_same`) and compared. */
data class PersonPair(val a: Long, val b: Long) {
    companion object {
        fun of(x: Long, y: Long): PersonPair = if (x < y) PersonPair(x, y) else PersonPair(y, x)
    }
}

/** A look-alike the People page asks about ("Is this X?"): [likeness] is the average of their pictures' likenesses. */
data class Suggestion(val a: Long, val b: Long, val likeness: Float)

/**
 * Duplicates (M90, Palm's way): the People page suggests look-alikes from [SUGGEST] (0.30) and a "no" is remembered
 * (`not_same`); merging by itself joins only two UNNAMED people (average likeness [MERGE_AVERAGE] 0.62 or more and their
 * closest pair of pictures [MERGE_CLOSEST] 0.66 or more), never a named one, and never two seen in the same frame (kept as
 * `not_same` too).
 */
object Duplicates {
    const val SUGGEST = 0.30f
    const val MERGE_AVERAGE = 0.62f
    const val MERGE_CLOSEST = 0.66f

    /** The average and the closest likeness between two people's pictures. */
    fun likeness(a: Known, b: Known): Pair<Float, Float> {
        var sum = 0f
        var n = 0
        var best = -1f
        for (x in a.pictures) for (y in b.pictures) {
            val c = FaceMath.cosine(x, y)
            sum += c
            n++
            if (c > best) best = c
        }
        return (if (n == 0) -1f else sum / n) to best
    }

    /** The next automatic merge, (from, into), the newer into the older, or null. */
    fun nextMerge(people: Map<Long, Known>, notSame: Set<PersonPair>): Pair<Long, Long>? {
        val unnamed = people.filterValues { !it.named }.keys.sorted()
        var best: Triple<Long, Long, Float>? = null
        for (i in unnamed.indices) for (j in i + 1 until unnamed.size) {
            val a = unnamed[i]
            val b = unnamed[j]
            if (PersonPair.of(a, b) in notSame) continue
            val (average, closest) = likeness(people.getValue(a), people.getValue(b))
            if (average >= MERGE_AVERAGE && closest >= MERGE_CLOSEST && (best == null || average > best.third)) best = Triple(b, a, average)
        }
        return best?.let { it.first to it.second }
    }

    /** Look-alikes for the People page, the likest first: never two named people, never a pair answered "no". */
    fun suggestions(people: Map<Long, Known>, notSame: Set<PersonPair>, limit: Int = 50): List<Suggestion> {
        val ids = people.keys.sorted()
        val out = ArrayList<Suggestion>()
        for (i in ids.indices) for (j in i + 1 until ids.size) {
            val a = people.getValue(ids[i])
            val b = people.getValue(ids[j])
            if ((a.named && b.named) || PersonPair.of(ids[i], ids[j]) in notSame) continue
            val (average, _) = likeness(a, b)
            if (average >= SUGGEST) out += Suggestion(ids[i], ids[j], average)
        }
        return out.sortedByDescending { it.likeness }.take(limit)
    }
}

/** One continuous sighting of a person ([Visits.EXTEND_MS] extends it), and whether they were at the bench in it. */
data class Sighting(val id: Long, val personId: Long, val start: Long, val end: Long, val bench: Boolean)

/** One person's visit: their sightings with at most [Visits.GAP_MS] between them. */
data class Visit(val personId: Long, val start: Long, val end: Long, val sightings: Int)

/** Where a piece was started: on the tablet's screen, from the panel (or the console), or neither (a quiet time's end, a channel). */
enum class PlayOrigin(val wire: String) {
    TABLET("tablet"),
    REMOTE("remote"),
    OTHER("other");

    companion object {
        fun of(wire: String?): PlayOrigin = entries.firstOrNull { it.wire == wire } ?: OTHER
    }
}

/** A piece played while the camera was on: who played it ([personId]) when it was started on the tablet. */
data class PlayRecord(val id: Long, val pieceId: Long, val title: String, val start: Long, val end: Long?, val origin: PlayOrigin, val personId: Long?)

/** What a sighting was: someone who played a piece, or someone passing by. */
enum class Role(val wire: String) { PLAYER("player"), PASSER_BY("passer-by") }

/**
 * Visits and who played (M90, Palm's way): a sighting grows while the person is seen again within [EXTEND_MS]; a visit is
 * one person's sightings with at most [GAP_MS] between them, worked out when asked (no table), so merges and deletions
 * apply to the past. Someone at the bench while a piece started on the tablet plays is its player; anyone else, a passer-by.
 */
object Visits {
    const val EXTEND_MS = 10_000L
    const val GAP_MS = 5 * 60_000L

    /** Every visit in [sightings], by person, then by time. */
    fun of(sightings: List<Sighting>): List<Visit> {
        val out = ArrayList<Visit>()
        for ((person, theirs) in sightings.groupBy { it.personId }) {
            var current: Visit? = null
            for (s in theirs.sortedBy { it.start }) {
                val v = current
                current = if (v != null && s.start - v.end <= GAP_MS) {
                    Visit(person, v.start, maxOf(v.end, s.end), v.sightings + 1)
                } else {
                    v?.let { out += it }
                    Visit(person, s.start, s.end, 1)
                }
            }
            current?.let { out += it }
        }
        return out.sortedWith(compareBy({ it.start }, { it.personId }))
    }

    /** Visits per day (by the day each began, in [zone]), and how many different people. */
    fun perDay(visits: List<Visit>, zone: ZoneId): Map<LocalDate, Pair<Int, Int>> =
        visits.groupBy { Instant.ofEpochMilli(it.start).atZone(zone).toLocalDate() }
            .mapValues { (_, day) -> day.size to day.map { it.personId }.toSet().size }
            .toSortedMap()

    /** [s]'s role: a player when they were at the bench during a piece started on the tablet that they were found to play. */
    fun role(s: Sighting, plays: List<PlayRecord>): Role =
        if (s.bench && plays.any { it.origin == PlayOrigin.TABLET && it.personId == s.personId && overlaps(s, it) }) Role.PLAYER else Role.PASSER_BY

    /** Who played a piece: the person seen at the bench the most while it played (none when no one was). */
    fun player(benchLooks: Map<Long, Int>): Long? = benchLooks.filterValues { it > 0 }.maxByOrNull { it.value }?.key

    private fun overlaps(s: Sighting, p: PlayRecord): Boolean = s.start <= (p.end ?: Long.MAX_VALUE) && s.end >= p.start
}

/**
 * The greeting's rule (M90): a person ticked Greet, matched at the bench ([Recognizer.NAME] or more on their own) on
 * [LOOKS] looks running, is greeted once per visit (a gap of [Visits.GAP_MS] starts a new one), at most [PER_DAY] times a
 * day, and only while the master switch is on. No one else is ever greeted, nor named on the tablet.
 */
class Greeter {
    private class State(var run: Int = 0, var lastBenchLook: Long = 0, var lastSeen: Long = 0, var greeted: Boolean = false, var day: Long = 0, var today: Int = 0)

    private val people = HashMap<Long, State>()

    /** One look at [personId] at [now]: true when the tablet greets them now. [day] is today's number (epoch days, local). */
    fun look(personId: Long, strongAtBench: Boolean, greetable: Boolean, switchOn: Boolean, now: Long, day: Long): Boolean {
        val s = people.getOrPut(personId) { State() }
        if (s.lastSeen == 0L || now - s.lastSeen > Visits.GAP_MS) s.greeted = false
        s.lastSeen = now
        if (s.day != day) {
            s.day = day
            s.today = 0
        }
        if (strongAtBench) {
            s.run = if (now - s.lastBenchLook <= RUNNING_MS) s.run + 1 else 1
            s.lastBenchLook = now
        } else {
            s.run = 0
        }
        if (!switchOn || !greetable || s.greeted || s.run < LOOKS || s.today >= PER_DAY) return false
        s.greeted = true
        s.today++
        return true
    }

    fun forget(personId: Long) {
        people.remove(personId)
    }

    companion object {
        const val LOOKS = 2
        const val PER_DAY = 3

        /** Two looks are running when the second comes within this of the first (a look every 0.5 s, one missed at most). */
        const val RUNNING_MS = 1_200L
    }
}
