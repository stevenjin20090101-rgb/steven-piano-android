// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** Visits, who played, the greeting and the recordings' retention (M90), on made-up sightings, plays and minutes. */
class PeopleRulesTest {
    private val min = 60_000L

    @Test
    fun `a visit is a person's sightings at most 5 minutes apart, worked out from the sightings`() {
        val sightings = listOf(
            Sighting(1, 7, 0, 30_000, bench = false),
            Sighting(2, 7, 4 * min, 5 * min, bench = true),
            Sighting(3, 7, 11 * min, 12 * min, bench = false),
            Sighting(4, 8, 2 * min, 3 * min, bench = false),
        )
        val visits = Visits.of(sightings)
        assertEquals(listOf(Visit(7, 0, 5 * min, 2), Visit(8, 2 * min, 3 * min, 1), Visit(7, 11 * min, 12 * min, 1)), visits)
        assertEquals(mapOf(LocalDate.of(1970, 1, 1) to (3 to 2)), Visits.perDay(visits, ZoneOffset.UTC))
        // Merging 8 into 7 rewrites the past: one visit of 7 covers both.
        assertEquals(2, Visits.of(sightings.map { it.copy(personId = 7) }).size)
    }

    @Test
    fun `someone at the bench during a piece started on the tablet played it, anyone else passed by`() {
        val plays = listOf(
            PlayRecord(1, 11, "Clair de lune", 10 * min, 15 * min, PlayOrigin.TABLET, personId = 7),
            PlayRecord(2, 12, "Gymnopédie No. 1", 20 * min, 23 * min, PlayOrigin.REMOTE, personId = null),
        )
        assertEquals(Role.PLAYER, Visits.role(Sighting(1, 7, 9 * min, 12 * min, bench = true), plays))
        assertEquals("not at the bench", Role.PASSER_BY, Visits.role(Sighting(2, 7, 11 * min, 12 * min, bench = false), plays))
        assertEquals("someone else at the bench", Role.PASSER_BY, Visits.role(Sighting(3, 8, 11 * min, 12 * min, bench = true), plays))
        assertEquals("started from the panel", Role.PASSER_BY, Visits.role(Sighting(4, 7, 21 * min, 22 * min, bench = true), plays))
        assertEquals(8L, Visits.player(mapOf(7L to 2, 8L to 9)))
        assertNull(Visits.player(emptyMap()))
    }

    @Test
    fun `the greeting comes once per visit, a few times a day, only for the ticked, only with the switch on`() {
        val g = Greeter()
        fun look(t: Long, person: Long = 1, strong: Boolean = true, ticked: Boolean = true, on: Boolean = true, day: Long = 0) =
            g.look(person, strong, ticked, on, t, day)
        assertFalse("one look is not enough", look(0))
        assertTrue(look(500))
        assertFalse("once per visit", look(1_000))
        assertFalse(look(4 * min))
        assertTrue("a new visit after a 5-minute gap", look(10 * min) || look(10 * min + 500))
        look(20 * min)
        assertTrue(look(20 * min + 500))
        look(30 * min)
        assertFalse("three a day at most", look(30 * min + 500))
        look(0, day = 1)
        assertTrue("a new day", look(500, day = 1))
        assertFalse("never for someone not ticked", look(0, person = 2, ticked = false) || look(500, person = 2, ticked = false))
        assertFalse("never with the switch off", look(0, person = 3, on = false) || look(500, person = 3, on = false))
        assertFalse("never off the bench or under 0.50", look(0, person = 4, strong = false) || look(500, person = 4, strong = false))
    }

    @Test
    fun `recordings keep a minute around activity, 7 days at most, within the smaller of 20 GB and a quarter of the free space`() {
        assertTrue(RecordingRetention.keep(before = true, during = false, after = false))
        assertTrue(RecordingRetention.keep(before = false, during = false, after = true))
        assertFalse(RecordingRetention.keep(before = false, during = false, after = false))
        val now = 30L * 24 * 60 * min
        val today = now / min
        val minutes = listOf(
            RecordedMinute(today - 8 * 24 * 60, 5_000_000),
            RecordedMinute(today - 3 * 24 * 60, 5_000_000),
            RecordedMinute(today - 60, 5_000_000),
            RecordedMinute(today - 1, 5_000_000),
        )
        assertEquals("only the 8-day-old one", listOf(minutes[0]), RecordingRetention.toDelete(minutes, now, freeBytes = 100_000_000_000))
        assertEquals("16 MB free: 4 MB may stay", minutes.take(4), RecordingRetention.toDelete(minutes, now, freeBytes = 16_000_000))
        assertEquals("40 MB free: two of 5 MB fit 10 MB", minutes.take(2), RecordingRetention.toDelete(minutes, now, freeBytes = 40_000_000))
        assertEquals(RecordingRetention.MAX_BYTES, RecordingRetention.cap(1_000_000_000_000))
    }

    @Test
    fun `motion is seen when part of the picture changes, not when nothing does`() {
        val w = 64
        val h = 48
        val still = ByteArray(w * h) { 80 }
        val moved = still.copyOf().also { for (y in 0 until 12) for (x in 0 until 16) it[y * w + x] = 200.toByte() }
        val motion = Motion()
        assertFalse(motion.moved(still, w, h, w))
        assertFalse(motion.moved(still, w, h, w))
        assertTrue(motion.moved(moved, w, h, w))
    }
}
